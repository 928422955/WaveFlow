import { createServer } from 'node:http'
import { createHash } from 'node:crypto'
import { createReadStream, readFileSync, statSync } from 'node:fs'
import { once } from 'node:events'
import { Transform } from 'node:stream'
import { execFileSync } from 'node:child_process'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { setTimeout as sleep } from 'node:timers/promises'
import { designFixture } from './design-fixture.mjs'

const movie = new URL('../../../.local/fixture/WaveFlow%2001.mkv',import.meta.url)
const playbackTestSource=new URL('../../../.local/lumy-v070/server-fnos/src/test/kotlin/com/hesier/lumy/fnos/FnOsPlaybackTest.kt',import.meta.url)
const nativeSignatureFixture=[
  'var demo=(()=>{let e=new Uint8Array([103,104,121,117,116,115,100,44,106,100,120]),t=new Uint8Array(11);for(let n=0;n<11;n++)t[n]=e[n]^1;return new TextDecoder(`utf-8`).decode(t)})();',
  'var versionHeader=`X-Trim-Client-Version`,headers={[versionHeader]:`42`};',
  'var sign=(r,s,c,o,t)=>{let l=[`fixture-app`,r,s,c,o,t].join(`_`);return `nonce=signature`;};',
  'client({apiKey:demo,header:`authx`});'
].join('\n')

/** 仅为合成样片提供设备描述、内容目录、字幕和支持定位的媒体资源。 */
async function handleDlna(request,response,path,fixture,poster) {
  const stats=fixture.dlna??={offsets:[],streams:0,images:0,captions:0,auth:false,ranged:false}
  stats.auth ||= !!(request.headers.authorization || request.headers.cookie || request.headers['x-emby-token'])
  const service='urn:schemas-upnp-org:service:ContentDirectory:1'
  switch (path) {
    case '/dlna/root.xml':
      response.end('<root><device><friendlyName>Living Room</friendlyName><serviceList><service><serviceType>'+service+'</serviceType><controlURL>browse</controlURL></service></serviceList></device></root>')
      return
    case '/dlna/cover.jpg':
      stats.images++
      response.writeHead(200,{'Content-Type':'image/jpeg'}).end(poster)
      return
    case '/dlna/movie':
      stats.streams++
      stats.ranged ||= !!request.headers.range
      serveVideo(request,response)
      return
    case '/dlna/film.srt':
      stats.captions++
      response.end('1\n00:00:00,300 --> 00:00:20,000\nHarbour\n')
      return
    case '/dlna/browse':
      break
    default:
      response.writeHead(404).end()
      return
  }
  if (request.method!=='POST' || request.headers.soapaction!=='"'+service+'#Browse"') {
    response.writeHead(400).end()
    return
  }
  let body=''
  for await (const chunk of request) {
    body+=chunk
  }
  const id=body.match(/<ObjectID>(.*?)<\/ObjectID>/)?.[1]
  const offset=Number(body.match(/<StartingIndex>(\d+)<\/StartingIndex>/)?.[1])
  const metadata=body.includes('<BrowseFlag>BrowseMetadata</BrowseFlag>')
  const first='<item id="film1"><dc:title>Wind &amp; Sea</dc:title><dc:date>2023-01-01</dc:date><upnp:longDescription>Harbour</upnp:longDescription><upnp:genre>Drama</upnp:genre><upnp:albumArtURI>cover.jpg</upnp:albumArtURI>'+
    '<res protocolInfo="http-get:*:video/x-matroska:*" duration="0:00:30.000">movie?temporary=1</res><res protocolInfo="http-get:*:application/x-subrip:*">film.srt</res></item>'
  let rows=[]
  let total=1
  if (metadata) {
    rows=id==='film1'?[first]:[]
  } else {
    switch (id) {
      case '0':
        rows=['<container id="A&amp;B"><dc:title>Films</dc:title></container>']
        break
      case 'A&amp;B':
        stats.offsets.push(offset)
        total=3
        rows=offset===0?[first,'<item id="music"><dc:title>Album</dc:title><res protocolInfo="http-get:*:audio/aac:*">album.aac</res></item>']:
          ['<item id="film2"><dc:title>Port</dc:title><res protocolInfo="http-get:*:video/mp4:*">movie</res></item>']
        break
      default:
        response.writeHead(400).end()
        return
    }
  }
  const update=stats.changePage && offset>0?5:4
  const xml='<DIDL-Lite xmlns:dc="dc" xmlns:upnp="upnp">'+rows.join('')+'</DIDL-Lite>'
  response.writeHead(200,{'Content-Type':'text/xml'}).end('<s:Envelope xmlns:s="soap"><s:Body><u:BrowseResponse xmlns:u="'+service+'"><Result>'+
    xml.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;')+'</Result><NumberReturned>'+rows.length+'</NumberReturned><TotalMatches>'+total+
    '</TotalMatches><UpdateID>'+update+'</UpdateID></u:BrowseResponse></s:Body></s:Envelope>')
}

/** 与原生请求边界一致地计算测试签名，用于验证回环服务收到的 authx。 */
function md5(value) {
  return createHash('md5').update(value,'utf8').digest('hex')
}

/** 只读取固定版本上游自带的合成测试数据，缺失时明确终止专项测试。 */
function readPlaybackFixture() {
  const source=readFileSync(playbackTestSource,'utf8')
  const fixture=source.match(/private val FIXTURE = """([\s\S]+?)"""/)?.[1]
  if (!fixture) {
    throw new Error('Missing native playback test fixture')
  }
  return fixture
}

/** 仅发送请求的区间，定位与重新缓冲均使用真实媒体字节。 */
function serveVideo(request, response, file=movie, throttle=false, interruption,limit=Infinity) {
  const size=Math.min(statSync(file).size,limit)
  const range=/^bytes=(\d+)-(\d*)$/.exec(request.headers.range??'')
  const start=range?Number(range[1]):0
  const end=range?.[2]?Math.min(Number(range[2]),size-1):size-1
  if (start>end) {
    response.writeHead(416).end()
    return
  }
  if (range) {
    response.setHeader('Content-Range','bytes '+start+'-'+end+'/'+size)
  }
  const continuation=interruption && request.headers['if-range']==='"network-fixture"' && start===interruption.offset
  if (interruption) {
    response.setHeader('ETag','"network-fixture"')
    if (continuation) {
      interruption.resumed++
      interruption.offsets.push(start)
    }
  }
  response.writeHead(range?206:200,{'Content-Length':end-start+1,'Content-Type':'video/x-matroska','Accept-Ranges':'bytes'})
  const cut=interruption && (!interruption.offset || continuation && interruption.resumed<interruption.cuts) && end-start>2*1024*1024
  const stream=createReadStream(file,{start,end:cut?start+1024*1024-1:end})
  if (cut) {
    interruption.offset=start+1024*1024
    stream.once('end',()=>{
      if (continuation) {
        setTimeout(()=>response.destroy(),50)
        return
      }
      interruption.disconnect=()=>response.destroy()
    })
  }
  response.once('close',()=>stream.destroy())
  if (typeof throttle==='number') {
    let burst=process.env.WAVEFLOW_ADAPTIVE==='1'?4*1024*1024:0
    const limited=new Transform({
      /** 逐块延迟输出，模拟播放器持续占用受限链路。 */
      transform(chunk,encoding,done) {
        if (burst>0) {
          burst-=chunk.length
          done(null,chunk)
          return
        }
        setTimeout(()=>done(null,chunk),throttle)
      }
    })
    response.once('close',()=>limited.destroy())
    stream.pipe(limited).pipe(response)
    return
  }
  if (throttle) {
    stream.on('data',()=>{
      stream.pause()
      setTimeout(()=>stream.resume(),15)
    })
  }
  stream.pipe(response,{end:!cut})
}

/** 按固定节奏延迟响应并间歇返回 503，记录实际接收的非零 Range。 */
async function networkVideo(request,response,fixture,file) {
  const attempt=fixture.networkRequests++
  await sleep([25,90,40,60][attempt%4])
  if (response.destroyed) {
    return
  }
  if (attempt%5===0) {
    fixture.networkFailures++
    response.writeHead(503).end()
    return
  }
  if (/^bytes=[1-9]/.test(request.headers.range??'')) {
    fixture.networkSeeks++
  }
  serveVideo(request,response,file,true,fixture.interruption)
}

/** 通过同一播放任务更新主清单，分片尺寸不同以便核对真实解码结果。 */
async function handleQuality(request,response,url,fixture) {
  if (fixture.compatibleHls) {
    if (url.pathname.startsWith('/v/api/v1/')) {
      fixture.nativeReads++
      response.writeHead(403).end()
      return
    }
    if (request.headers['x-emby-token']!=='test-only' || !request.headers['x-emby-authorization']?.includes('DeviceId=')) {
      response.writeHead(401).end()
      return
    }
    if (url.pathname==='/quality-other.m3u8') {
      fixture.otherReads++
      response.writeHead(404).end()
      return
    }
    if (url.pathname==='/quality-master.m3u8') {
      fixture.masterReads++
      if (fixture.qualityDenied) {
        response.writeHead(403).end()
        return
      }
      const entries=[]
      for (const [rate,size] of fixture.sizes) {
        if (rate!==fixture.removedRate) {
          entries.push('#EXT-X-STREAM-INF:CODECS="avc1.42E01E,mp4a.40.2",BANDWIDTH='+rate+',RESOLUTION='+size,'quality-'+rate+'-index.m3u8')
        }
      }
      response.end(['#EXTM3U',...entries,''].join('\n'))
      return
    }
  }
  if (fixture.tasks.has(url.pathname)) {
    const bitrate=fixture.tasks.get(url.pathname)
    const size=fixture.oversized?'1280x720':fixture.sizes.get(bitrate)
    const encoded=fixture.wrongEncoding?6000000:bitrate
    response.end('#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH='+bitrate+',RESOLUTION='+size+'\nquality-'+encoded+'-index.m3u8\n')
    return
  }
  const match=/^\/quality-((\d+)-(?:\d+\.ts|index\.m3u8))$/.exec(url.pathname)
  if (match && fixture.sizes.has(Number(match[2]))) {
    fixture.segmentsRead=(fixture.segmentsRead??0)+1
    if (fixture.badSegment && match[1].endsWith('.ts')) {
      fixture.invalidPart=match[1]
      response.end('<html>unavailable</html>')
      return
    }
    const content=readFileSync(join(fixture.qualityDir,'quality-'+match[1]))
    if (fixture.truncated && match[1].endsWith('.m3u8')) {
      response.end(content.toString().replace(/(?:#EXTINF:[^\n]+\n[^\n]+\n){3}/,''))
      return
    }
    response.end(content)
    return
  }
  if (request.headers.authorization!=='test-only' || request.method!=='POST') {
    response.writeHead(401).end()
    return
  }
  let raw=''
  for await (const chunk of request) {
    raw+=chunk
  }
  const authx=/^nonce=([1-9]\d{5})&timestamp=(\d+)&sign=([0-9a-f]{32})$/.exec(request.headers.authx??'')
  const expected=authx && md5(['fixture-app',url.pathname,authx[1],authx[2],md5(raw),'fixture-key'].join('_'))
  if (request.headers['x-trim-client']!=='web' || !authx || authx[3]!==expected) {
    response.writeHead(403).end()
    return
  }
  const body=JSON.parse(raw)
  response.setHeader('Content-Type','application/json')
  const profiles=fixture.profiles
  if (url.pathname==='/v/api/v1/play/quality' && body.media_guid==='film') {
    fixture.qualityQueries=(fixture.qualityQueries??0)+1
    if (!fixture.separateQuality) {
      response.writeHead(404).end()
      return
    }
    response.end(JSON.stringify({code:0,data:profiles}))
    return
  }
  if (url.pathname==='/v/api/v1/stream' && body.media_guid==='film') {
    fixture.streamQueries=(fixture.streamQueries??0)+1
    if (fixture.qualityDenied) {
      response.writeHead(403).end()
      return
    }
    if (fixture.incompatibleClient) {
      response.end(JSON.stringify({code:5000,msg:'invalid sign',data:null}))
      return
    }
    response.end(JSON.stringify({code:0,data:{media_guid:fixture.otherFile?'other':'film',video_stream:{guid:'video'},
      audio_streams:[{guid:'first',index:1,is_default:1},{guid:'second',index:2,codec_name:'aac',channels:2}],
      subtitle_streams:[{guid:'english',index:3},{guid:'chinese',index:4}],
      qualities:fixture.separateQuality?[]:profiles}}))
    return
  }
  if (url.pathname==='/v/api/v1/play/play' && body.media_guid==='film' && body.video_guid==='video') {
    fixture.created=(fixture.created??0)+1
    const link='/quality-preset-'+fixture.created+'.m3u8'
    fixture.tasks.set(link,body.bitrate)
    fixture.qualityRequest=body
    fixture.selectedBitrate=body.bitrate
    if (fixture.holdTranscode) {
      await new Promise(resolve=>{fixture.releaseTranscode=resolve})
    }
    response.end(JSON.stringify({code:0,data:{play_link:link}}))
    return
  }
  if (url.pathname==='/v/api/v1/media/p' && body.req==='media.resetQuality' && fixture.tasks.has(body.playLink)) {
    if (fixture.noReset) {
      response.writeHead(404).end()
      return
    }
    fixture.resetRequest=body
    fixture.resetRates??=[]
    fixture.resetRates.push(body.quality.bitrate)
    if (body.quality.bitrate===fixture.rejectedRate) {
      response.end(JSON.stringify({code:0,data:{result:'fail',updateM3u8:false}}))
      return
    }
    fixture.selectedBitrate=body.quality.bitrate
    fixture.tasks.set(body.playLink,body.quality.bitrate)
    response.end(JSON.stringify({code:0,data:{result:'succ',updateM3u8:false}}))
    return
  }
  if (url.pathname==='/v/api/v1/media/p' && body.req==='media.quit') {
    fixture.quitRequests=(fixture.quitRequests??0)+1
    if (fixture.quitRequests===1) {
      response.writeHead(503).end()
      return
    }
    fixture.stoppedTranscode=true
    fixture.tasks.delete(body.playLink)
    fixture.stoppedLinks??=[]
    fixture.stoppedLinks.push(body.playLink)
    response.end(JSON.stringify({code:0,data:{result:'succ'}}))
    return
  }
  response.writeHead(400).end()
}

/** 模拟飞牛的分页、独立媒体源 ID、设备标识和令牌校验。 */
async function handleFn(request,response,url,played,fixture) {
  const server=/^\/(emby|jellyfin)\//.exec(url.pathname)?.[1]
  const client=server?request.headers.authorization:request.headers['x-emby-authorization']
  if (server) {
    if (!client?.startsWith(server==='emby'?'Emby ':'MediaBrowser ') || request.headers['x-emby-authorization'] || url.searchParams.has('api_key')) {
      response.writeHead(401).end()
      return
    }
    url.pathname=url.pathname.slice(server.length+1)
  }
  if (!client?.includes('DeviceId=')) {
    response.writeHead(400).end()
    return
  }
  response.setHeader('Content-Type','application/json')
  if (url.pathname==='/Users/AuthenticateByName' && request.method==='POST') {
    let body=''
    for await (const chunk of request) {
      body+=chunk
    }
    const credentials=JSON.parse(body)
    if (credentials.Username!=='demo' || credentials.Pw!=='fixture') {
      response.writeHead(401).end()
      return
    }
    fixture.expired=false
    response.end(JSON.stringify({AccessToken:'test-only',User:{Id:'demo'}}))
    return
  }
  const signed=server==='jellyfin'?client.includes('Token="test-only"') && !request.headers['x-emby-token']:request.headers['x-emby-token']==='test-only'
  if (fixture.offline) {
    if (fixture.resumeShelf) {
      fixture.resumeShelf.failedReads=(fixture.resumeShelf.failedReads??0)+1
    }
    response.writeHead(503).end()
    return
  }
  if (fixture.expired || !signed || (server==='emby' && !client.includes('UserId="demo"'))) {
    response.writeHead(401).end()
    return
  }
  if (server==='jellyfin') {
    if (url.pathname.startsWith('/Users/')) {
      response.writeHead(404).end()
      return
    }
    if (url.pathname==='/MediaSegments/film') {
      response.end(JSON.stringify({Items:[{Type:'Intro',StartTicks:0,EndTicks:110000000}]}))
      return
    }
    if (url.pathname==='/UserViews' && url.searchParams.get('userId')==='demo') {
      url.pathname='/Users/demo/Views'
    }
    if (['/Items','/Items/film','/Items/ep2','/Items/ep3'].includes(url.pathname) && url.searchParams.get('UserId')==='demo') {
      url.pathname='/Users/demo'+url.pathname
    }
  }
  if (url.pathname.startsWith('/Sessions/Playing') && request.method==='POST') {
    let payload=''
    for await (const chunk of request) {
      payload+=chunk
    }
    const report=JSON.parse(payload)
    fixture.reports.push({path:url.pathname,...report})
    if (fixture.rejectReport) {
      response.writeHead(401).end()
      return
    }
    if (url.pathname.endsWith('/Stopped') && report.ItemId==='film') {
      if (server || fixture.movieGroups) {
        fixture.movieProgress.set(server,{PlaybackPositionTicks:report.PositionTicks,MediaSourceId:report.MediaSourceId,Played:false,LastPlayedDate:new Date().toISOString()})
      } else {
        fixture.remote=report.PositionTicks
      }
    }
    response.writeHead(204).end()
    return
  }
  if (url.pathname==='/Users/demo/Items' && url.searchParams.has('PersonIds') && fixture.people) {
    const role=url.searchParams.get('PersonTypes')
    fixture.peopleQueries.push(role)
    if (url.searchParams.get('PersonIds')!=='actor1' || !url.searchParams.get('Fields')?.includes('People') || fixture.peopleFailed) {
      response.writeHead(503).end()
      return
    }
    if (fixture.holdActor && role==='Actor') {
      await new Promise(resolve=>{fixture.releaseActor=resolve})
    }
    const entries=fixture.design.entries.filter(entry=>entry.Type==='Movie').map(entry=>({
      ...entry,People:fixture.people[entry.Id]??[]
    }))
    response.end(JSON.stringify({Items:entries,TotalRecordCount:entries.length}))
    return
  }
  if (fixture.archive && url.pathname.startsWith('/Users/demo/Items/archive')) {
    const Id=url.pathname.split('/').at(-1)
    fixture.archive.keys.push(Id)
    if (fixture.archive.hold) {
      response.once('close',()=>{
        if (!response.writableEnded) {
          fixture.archive.cancelled++
        }
      })
      return
    }
    const seconds=fixture.archive.positions[Id]??0
    response.end(JSON.stringify({Id,Type:'Movie',RunTimeTicks:300000000,UserData:{
      PlaybackPositionTicks:seconds*10000000,MediaSourceId:'stream-A',LastPlayedDate:new Date(Date.now()+5000).toISOString()
    }}))
    return
  }
  if (['/Users/demo/Items','/Users/demo/Views','/Shows/show/Seasons','/Shows/show/Episodes'].includes(url.pathname)) {
    fixture.directoryRequests++
    if (fixture.movieGroups) {
      fixture.directoryTrace??=[]
      fixture.directoryTrace.push([server,url.pathname,url.searchParams.get('StartIndex')])
    }
  }
  switch(url.pathname) {
    case '/Users/demo/Items/Resume':
    case '/UserItems/Resume': {
      const shelf=fixture.resumeShelf
      if (!shelf || shelf.unsupported) {
        response.writeHead(404).end()
        return
      }
      shelf.reads++
      const Items=shelf.items
      if (shelf.hold) {
        await new Promise(resolve=>{shelf.release=resolve})
      }
      response.end(JSON.stringify({Items}))
      return
    }
    case '/Users/demo/Items/first':
      response.end(JSON.stringify({...fixture.design.entries.find(entry=>entry.Id==='first'),People:fixture.people.first}))
      return
    case '/Users/demo/Items/ep1':
      if (fixture.resumeShelf?.firstEpisode) {
        fixture.resumeShelf.firstReads++
        response.end(JSON.stringify(fixture.resumeShelf.firstEpisode))
        return
      }
      response.writeHead(404).end()
      return
    case '/Users/demo/Items/ep2':
      if (fixture.resumeShelf?.episode) {
        response.end(JSON.stringify(fixture.resumeShelf.episode))
        return
      }
      response.end(JSON.stringify({Id:'ep2',Type:'Episode',SeriesId:'show',IndexNumber:2,ParentIndexNumber:1,SeriesName:fixture.autoSeries}))
      return
    case '/Users/demo/Items/ep3':
      response.end(JSON.stringify({Id:'ep3',Type:'Episode',SeriesId:'show',IndexNumber:1,ParentIndexNumber:2,SeriesName:'Show'}))
      return
    case '/Users/demo/Items/one':
      response.end(JSON.stringify({Id:'one',Type:'Episode',MediaSources:[{Id:'episode',MediaStreams:[{Type:'Video',Codec:'av1'}]}]}))
      return
    case '/Users/demo/Items/show':
      response.end(JSON.stringify({Id:'show',Type:'Series',OriginalTitle:fixture.originalTitle,ProviderIds:fixture.providerIds,
        Studios:['Coast Studio'],People:fixture.people?.first}))
      return
    case '/Users/demo/Items/film0':
      response.end(JSON.stringify({Id:'film0',Name:'Film 9999',Type:'Movie',RunTimeTicks:300000000,MediaSources:[{Id:'stream-A',DisplayTitle:'Original'}]}))
      return
    case '/Users/demo/Items/film':
      fixture.detailRequests++
      if (fixture.holdDetails) {
        response.once('close',()=>{fixture.detailCancelled=true})
        return
      }
      if (fixture.failMovieDetail) {
        response.writeHead(503).end()
        return
      }
      response.end(JSON.stringify({Id:'film',Type:'Movie',Chapters:server==='emby'?[{MarkerType:'IntroStart',StartPositionTicks:0},{MarkerType:'IntroEnd',StartPositionTicks:110000000}]:[],Overview:'潮汐退去后，一段被遗忘的航程重新浮现。',Genres:['剧情'],CommunityRating:8.7,RunTimeTicks:(fixture.filmDuration??30)*10000000,
        UserData:fixture.movieProgress.get(server)??{PlaybackPositionTicks:fixture.remote,MediaSourceId:'stream-A',Played:false,LastPlayedDate:fixture.remoteDate??new Date().toISOString()},
        MediaSources:[{Id:'stream-A',DisplayTitle:'Original'},{Id:'stream-B',DisplayTitle:'Director cut'}]}))
      return
    case '/Users/demo/Views':
      fixture.rootReads=(fixture.rootReads??0)+1
      response.end(JSON.stringify({Items:[{Id:'library',Type:'CollectionFolder',Name:'Home'}]}))
      return
    case '/Users/demo/Items': {
      const params=url.searchParams
      const home=fixture.home?.[server??'fn']
      if (home && params.get('ParentId')==='library') {
        home.reads++
        await home.gate?.ready
        const start=Number(params.get('StartIndex')??0)
        const limit=Number(params.get('Limit')??200)
        if (start>0 && home.tail) {
          await home.tail.ready
          if (home.failTail) {
            response.writeHead(503).end()
            return
          }
        }
        response.end(JSON.stringify({Items:home.entries.slice(start,start+limit),TotalRecordCount:home.entries.length}))
        return
      }
      if (params.get('ParentId')!=='library' || !params.has('Limit')) {
        response.writeHead(400).end()
        return
      }
      if (fixture.design) {
        response.end(JSON.stringify({Items:fixture.design.entries}))
        return
      }
      if (process.env.WAVEFLOW_BENCH_LIBRARY==='1') {
        fixture.directoryStart??=performance.now()
        const start=Number(params.get('StartIndex')??0)
        const limit=Number(params.get('Limit'))
        if (process.env.WAVEFLOW_BENCH_PAGES==='1') {
          fixture.pages??=[]
          fixture.pages.push({server,start,limit})
          if (server==='emby' && limit>200) {
            response.writeHead(400).end()
            return
          }
        }
        const count=Math.min(limit,10000-start)
        const shared=Number(process.env.WAVEFLOW_BENCH_VARIETY??10000)
        const source=fixture.archive?(server==='emby'?2:3):server==='emby'?1:0
        const items=Array.from({length:count},(_,index)=>({
          Id:'film'+(start+index),Name:'Film '+(9999-start-index)+(start+index>=shared?' · '+source:''),Type:'Movie',ProductionYear:2026,
          ProviderIds:{Tmdb:start+index+1+(start+index>=shared?source*10000:0)},ImageTags:fixture.posters?{Primary:'cover'+(start+index)}:undefined
        }))
        response.end(JSON.stringify({Items:items,TotalRecordCount:10000}))
        fixture.directoryEnd=performance.now()
        return
      }
      const item=params.get('StartIndex')==='1'
        ?{Id:'film',Type:'Movie',Name:'潮线',ImageTags:{Primary:'cover'},IndexNumber:0,ProductionYear:2026,RunTimeTicks:70200000000,Overview:'一段被遗忘的航程。',CommunityRating:8.7,GenreItems:[{Name:'剧情'}]}
        :{Id:'show',Type:'Series',Name:fixture.autoSeries??'雾港来信',ChildCount:fixture.stackTest?undefined:2,ImageTags:{Primary:'poster'},BackdropImageTags:['wide'],CommunityRating:8.4,ProductionYear:2026,GenreItems:[{Name:'悬疑'},{Name:'剧情'}],Overview:'海雾笼罩灯塔的那一晚，港口收到了一封来自十年前的信。'}
      if (fixture.movieGroups && item.Type==='Movie' && params.get('Fields')?.includes('ProviderIds')) {
        item.ProviderIds=server==='emby'?{Imdb:'tt1234567',Tmdb:'325'}:{TMDB:325}
        item.Name=server==='emby'?'潮线':'Tide Line'
      }
      if (fixture.movieGroups && item.Type==='Series') {
        item.ProviderIds={Tmdb:325}
        item.Name=server==='emby'?'雾港来信':'Fog Harbour'
      }
      response.end(JSON.stringify({Items:[item],TotalRecordCount:2}))
      return
    }
    case '/Shows/show/Seasons':
      if (fixture.specials) {
        const numbers=server==='emby' && fixture.specials==='absent'?[1]:[0,1]
        response.end(JSON.stringify({Items:numbers.map(number=>({
          Id:'season'+number,Type:'Season',Name:number?'Season 1':'Specials',IndexNumber:number
        }))}))
        return
      }
      response.end(JSON.stringify({Items:(server || fixture.stackTest || fixture.resumeShelf?[1,2,3]:[1,3]).map(index=>({Id:'season'+index,Name:'Season '+index,Type:'Season',IndexNumber:index}))}))
      return
    case '/Shows/show/Episodes': {
      if (fixture.specials && url.searchParams.get('SeasonId')==='season0') {
        const titles=server==='jellyfin'?['Origin','Snowfall']:['Snowfall','Origin']
        if (server==='emby' && fixture.specials==='duplicate') {
          titles.push('Origin')
        }
        response.end(JSON.stringify({Items:titles.map((Name,index)=>({
          Name,Type:'Episode',Id:'extra'+index,SeriesName:'Show',ParentIndexNumber:0,IndexNumber:index+1
        }))}))
        return
      }
      const batch=fixture.seasonBatch
      if (batch) {
        const season=url.searchParams.get('SeasonId')
        batch.calls.push(season)
        batch.events.push([season,'open',Math.round(performance.now())])
        batch.active++
        batch.peak=Math.max(batch.peak,batch.active)
        response.once('close',()=>{
          batch.active--
          if (!response.writableEnded) {
            batch.cancelled++
            batch.events.push([season,'cancel',Math.round(performance.now())])
          }
        })
        if (batch.hold) {
          return
        }
        await sleep(80)
        if (season===batch.invalid) {
          response.end(JSON.stringify({Items:[],TotalRecordCount:3}))
          return
        }
        if (batch.many) {
          const Items=[1,2].map(number=>({
            Id:season+'-'+number,Name:'Part '+number,Type:'Episode',
            ParentIndexNumber:Number(season.slice(6)),IndexNumber:number
          }))
          response.end(JSON.stringify({Items}))
          return
        }
        if (season==='season1' && batch.added) {
          const Items=['Zulu','Alpha','Delta'].map((Name,index)=>({
            Id:'ep'+(index+1),Name,Type:'Episode',ParentIndexNumber:1,IndexNumber:index+1
          }))
          if (batch.remote) {
            Object.assign(Items[2],{SeriesName:'Show',RunTimeTicks:300000000,UserData:{
              MediaSourceId:'stream-A',PlaybackPositionTicks:110000000,LastPlayedDate:new Date().toISOString()
            }})
          }
          response.end(JSON.stringify({Items}))
          return
        }
      }
      if (fixture.episodePages) {
        const start=Number(url.searchParams.get('StartIndex'))
        const all=fixture.design.episodes
        const entries=start && fixture.failEpisodePage?[]:all.slice(start,start+1)
        response.end(JSON.stringify({Items:entries,TotalRecordCount:all.length}))
        return
      }
      if (fixture.design) {
        response.end(JSON.stringify({Items:fixture.design.episodes}))
        return
      }
      const season=url.searchParams.get('SeasonId')
      if (season==='season2' && (server || fixture.resumeShelf)) {
        response.end(JSON.stringify({Items:[{Id:'ep3',Type:'Episode',Name:'Horizon',SeriesName:'Show',ParentIndexNumber:2,IndexNumber:1}]}))
        return
      }
      const episodes=season==='season1'?[{number:2,name:'Alpha'},{number:1,name:'Zulu'}]:[{number:4,name:'Harbor'}]
      if (season==='season3' && server) {
        episodes.push({number:1,name:'Tide'})
      }
      response.end(JSON.stringify({Items:episodes.map(entry=>({Id:'ep'+entry.number,Type:'Episode',Name:entry.name,SeriesName:fixture.autoSeries,ParentIndexNumber:fixture.autoSeries?1:undefined,IndexNumber:entry.number,RunTimeTicks:(27+entry.number)*600000000,CommunityRating:7+entry.number/10,Overview:'Story '+entry.number}))}))
      return
    }
    case '/Items/ep2/RemoteSearch/Subtitles/chi':
      fixture.subtitleQueries.push('ep2')
      response.once('close',()=>{
        fixture.subtitleTimedOut=!response.writableEnded
      })
      return
    case '/Items/film/RemoteSearch/Subtitles/chi':
    case '/Items/film/RemoteSearch/Subtitles/eng': {
      if (request.method!=='GET' || url.searchParams.get('MediaSourceId')!=='stream-B') {
        response.writeHead(400).end()
        return
      }
      const language=url.pathname.split('/').at(-1)
      fixture.subtitleQueries.push(language)
      response.end(JSON.stringify([
        {Id:'fix-1',Name:'Film.chs',Language:'zh-CN',ProviderName:'字幕侠',Format:'srt'},
        {Id:'zmk-1',Name:'Film.chs',Language:'zh-CN',ProviderName:'字幕库',Format:'srt'},
        {Id:'fix-2',Name:'Film.Cut.chs',Language:'zh-CN',ProviderName:'字幕侠',Format:'srt'},
        {Id:'en-1',Name:'Film.eng',Language:'eng',ProviderName:'English fixture',Format:'srt'},
        {Id:'cht-1',Name:'Film.cht',Language:'zh-TW',ProviderName:'Traditional fixture',Format:'srt'}
      ]))
      return
    }
    case '/Providers/Subtitles/Subtitles/zmk-1':
      if (request.method!=='GET') {
        response.writeHead(405).end()
        return
      }
      fixture.subtitleDownloads++
      response.writeHead(200,{'Content-Type':'text/plain'}).end(Buffer.from('\ufeff1\n00:00:00,000 --> 00:00:28,000\n合并测试\n','utf16le'))
      return
    case '/Items/ep1/PlaybackInfo':
    case '/Items/ep2/PlaybackInfo':
    case '/Items/ep3/PlaybackInfo':
    case '/Items/ep4/PlaybackInfo':
    case '/Items/film0/PlaybackInfo':
    case '/Items/film/PlaybackInfo':
      fixture.playbackInfo.push(url.pathname)
      if (fixture.nextLatency && url.pathname==='/Items/ep2/PlaybackInfo') {
        await sleep(fixture.nextLatency)
      }
      if (fixture.delayPlayback) {
        await new Promise(resolve=>{fixture.releasePlayback=resolve})
      }
      if (fixture.unavailable) {
        response.writeHead(503).end()
        return
      }
      if (fixture.expired) {
        response.writeHead(401).end()
        return
      }
      const playbackInfo={PlaySessionId:server==='jellyfin'?undefined:'fixture-session',MediaSources:[
        {Id:'stream-A',DisplayTitle:'Original',Bitrate:fixture.hd?16000000:6500000,MediaStreams:[{Type:'Video',Width:fixture.hd?2560:1280,Height:fixture.hd?1440:720,Codec:'h264'},{Type:'Subtitle',Index:9,IsExternal:true,Codec:'subrip',Language:'eng',DisplayTitle:'Source SRT'}]},
        {Id:'stream-B',DisplayTitle:'Director cut',Bitrate:4200000,MediaStreams:[{Type:'Video',Width:1280,Height:720,Codec:'h264'}]}
      ]}
      if (fixture.compatibleHls) {
        Object.assign(playbackInfo.MediaSources[0],{SupportsTranscoding:true,TranscodingSubProtocol:'HLS',TranscodingUrl:'/quality-master.m3u8'})
        playbackInfo.MediaSources[1].TranscodingUrl='/quality-other.m3u8'
        if (fixture.masterReads) {
          playbackInfo.MediaSources.reverse()
        }
      }
      response.end(JSON.stringify(playbackInfo))
      return
    case '/Videos/film/stream-A/Subtitles/9/0/Stream.srt':
      if (fixture.delaySubtitle) {
        await new Promise(resolve=>{fixture.releaseSubtitle=resolve})
      }
      response.writeHead(200,{'Content-Type':'text/plain'}).end('1\n00:00:00,000 --> 00:00:28,000\nSource fixture\n')
      return
    case '/Videos/ep1/stream':
    case '/Videos/ep2/stream':
    case '/Videos/ep3/stream':
    case '/Videos/ep4/stream':
    case '/Videos/film0/stream':
    case '/Videos/film/stream':
      fixture.streams.push(url.pathname)
      if (fixture.openingRanges && url.pathname===(fixture.openingPath??'/Videos/ep2/stream')) {
        fixture.openingRanges.push([request.headers.range,request.headers['if-range']])
        if (fixture.holdOpening && request.headers.range==='bytes=0-1048575') {
          response.once('close',()=>{fixture.openingCancelled=!response.writableEnded})
          return
        }
        if (!fixture.noOpeningTag) {
          response.setHeader('ETag',fixture.replaceOpening && fixture.openingRanges.length>1?'"replacement"':'"opening"')
        }
      }
      if (fixture.nextStreamLatency && url.pathname==='/Videos/ep2/stream') {
        await sleep(fixture.nextStreamLatency)
        if (response.destroyed) {
          return
        }
      }
      if (url.searchParams.get('Static')==='true' && ['stream-A','stream-B'].includes(url.searchParams.get('MediaSourceId'))) {
        if (server && !url.searchParams.get('PlaySessionId')) {
          response.writeHead(400).end()
          return
        }
        played.push(url.searchParams.get('MediaSourceId'))
        fixture.playedBy=server??'fn'
        const link=fixture.limitedLink
        if (link) {
          const path=url.pathname
          const other=path==='/Videos/ep3/stream'?'/Videos/ep2/stream':'/Videos/ep3/stream'
          if (link.active.get(other)>0) {
            link.overlaps++
          }
          link.active.set(path,(link.active.get(path)??0)+1)
          response.once('close',()=>link.active.set(path,link.active.get(path)-1))
        }
        const file=link?.files.get(url.pathname)??fixture.editionFiles?.[url.searchParams.get('MediaSourceId')]??fixture.silentVideo
        serveVideo(request,response,file,link?.delay,undefined,fixture.truncated?4*1024*1024:Infinity)
        return
      }
      break
  }
  response.writeHead(400).end()
}

/** 嵌套 WebDAV 测试目录可以暂停第二层响应，分别统计目录请求与视频读取。 */
async function handleDav(request,response,path,fixture) {
  if (request.method==='GET' && path.endsWith('.mkv')) {
    fixture.davVideos++
    serveVideo(request,response)
    return
  }
  if (request.method!=='PROPFIND' || request.headers.depth!=='1') {
    response.writeHead(400).end()
    return
  }
  fixture.davFolders++
  const root=path==='/archive/'
  if (!root && fixture.delayDav) {
    response.once('close',()=>{
      if (!response.writableEnded) {
        fixture.davCancelled=(fixture.davCancelled??0)+1
      }
    })
    await new Promise(resolve=>{fixture.releaseDav=resolve})
  }
  const names=root?['Tide%20Line/']:['S01E02.mkv','S03E09.mkv','S01E01.mkv']
  if (!root && fixture.extraEpisode) {
    names.push('S01E03.mkv')
  }
  const entries=names.map(name=>'<d:response><d:href>'+path+name+'</d:href></d:response>')
  response.writeHead(207,{'Content-Type':'application/xml'}).end('<d:multistatus xmlns:d="DAV:">'+entries.join('')+'</d:multistatus>')
}

/** 建立仅本机可访问的测试服务；不使用用户登录信息，不接触 NAS。 */
export async function startMediaServer(networkFile,qualityDir) {
  const played=[]
  const fixture={playbackInfo:[],streams:[],subtitleQueries:[],subtitleDownloads:0,expired:false,unavailable:false,delayPlayback:false,delaySubtitle:false,davFolders:0,davVideos:0,remote:0,movieProgress:new Map(),reports:[],directoryRequests:0,detailRequests:0}
  if (process.env.WAVEFLOW_DESIGN==='1') {
    fixture.design=designFixture()
  }
  if (process.env.WAVEFLOW_QUALITY==='1') {
    if (process.env.WAVEFLOW_FN_HLS==='1') {
      Object.assign(fixture,{compatibleHls:true,nativeReads:0,masterReads:0,otherReads:0})
    }
    if (process.env.WAVEFLOW_FN_QUALITY==='1') {
      fixture.playbackFixture=readPlaybackFixture()
    }
    fixture.qualityDir=qualityDir
    fixture.tasks=new Map()
    fixture.hd=process.env.WAVEFLOW_QUALITY_HD==='1'
    fixture.sizes=new Map(fixture.hd?[[3000000,'1280x720'],[6000000,'1920x1080']]:[[600000,'640x360'],[1500000,'854x480']])
    if (fixture.compatibleHls) {
      fixture.sizes.set(900000,'640x360')
    }
    fixture.profiles=Array.from(fixture.sizes,([bitrate,size])=>({resolution:size.split('x')[1]+'p',bitrate}))
    if (fixture.hd) {
      const original=join(qualityDir,'original.mkv')
      execFileSync('ffmpeg',['-v','error','-y','-i',fileURLToPath(movie),'-map','0','-vf','scale=2560:1440','-c','copy','-c:v','libx264','-preset','ultrafast','-g','48',original])
      fixture.editionFiles={'stream-A':original}
    }
    if (!fixture.hd && !fixture.compatibleHls && process.env.WAVEFLOW_ADAPTIVE!=='1') {
      fixture.rejectedRate=500000
      fixture.profiles.push({resolution:'360p',bitrate:fixture.rejectedRate})
    }
    for (const [bitrate,size] of fixture.sizes) {
      const base='quality-'+bitrate+'-'
      execFileSync('ffmpeg',['-v','error','-y','-i',fileURLToPath(movie),'-map','0:v','-map','0:a:1','-vf','scale='+size,'-c:v','libx264','-preset','ultrafast','-b:v',String(bitrate),'-g','48','-c:a','aac','-f','hls','-hls_list_size','0','-hls_time','2','-hls_segment_filename',base+'%d.ts',base+'index.m3u8'],{cwd:qualityDir})
    }
  }
  if (process.env.WAVEFLOW_BENCH_LIBRARY==='1' && process.env.WAVEFLOW_BENCH_POSTERS==='1') {
    fixture.posters={paths:[],active:0,peak:0}
  }
  const poster=execFileSync('ffmpeg',['-v','error','-i',fileURLToPath(movie),'-frames:v','1','-f','image2pipe','-vcodec','mjpeg','pipe:1'])
  const server=createServer((request,response)=>{
    const url=new URL(request.url,'http://localhost')
    if (url.pathname.startsWith('/dlna/')) {
      void handleDlna(request,response,url.pathname,fixture,poster)
      return
    }
    if (process.env.WAVEFLOW_QUALITY==='1' && request.method==='GET' && ['/v','/v/','/v/index.html','/v/sign.js'].includes(url.pathname)) {
      fixture.bootstrapReads=(fixture.bootstrapReads??0)+1
      response.end(url.pathname.endsWith('.js')?fixture.playbackFixture??nativeSignatureFixture:'<script src="/v/sign.js"></script>')
      return
    }
    if (process.env.WAVEFLOW_QUALITY==='1' && (url.pathname.startsWith('/v/api/v1/') || url.pathname.startsWith('/quality-'))) {
      void handleQuality(request,response,url,fixture)
      return
    }
    if (networkFile && url.pathname==='/network.mkv') {
      void networkVideo(request,response,fixture,networkFile)
      return
    }
    if (url.pathname.startsWith('/archive/')) {
      void handleDav(request,response,url.pathname,fixture)
      return
    }
    if (fixture.home && url.searchParams.get('tag')==='replacement') {
      fixture.failedReplacement=true
      response.writeHead(404).end()
      return
    }
    if (fixture.brokenShowPoster && url.pathname==='/Items/show/Images/Primary') {
      fixture.showPosterFailed=true
      response.writeHead(404).end()
      return
    }
    if (url.pathname.includes('/Images/') && fixture.offline) {
      fixture.offlineImages=(fixture.offlineImages??0)+1
      response.writeHead(503).end()
      return
    }
    if (url.pathname.includes('/Images/') && url.searchParams.get('tag') && (request.headers['x-emby-token']==='test-only' || request.headers.authorization?.includes('Token="test-only"'))) {
      if (fixture.posters) {
        const stats=fixture.posters
        stats.started??=performance.now()
        stats.paths.push(url.pathname)
        stats.active++
        stats.peak=Math.max(stats.peak,stats.active)
        response.once('close',()=>{
          stats.active--
          stats.finished=performance.now()
        })
        setTimeout(()=>response.writeHead(200,{'Content-Type':'image/jpeg'}).end(poster),40)
        return
      }
      response.writeHead(200,{'Content-Type':'image/jpeg'}).end(fixture.design?.images.get(url.searchParams.get('tag'))??poster)
      return
    }
    if (url.pathname==='/dav/' && request.method==='PROPFIND' && request.headers.depth==='1') {
      response.writeHead(207,{'Content-Type':'application/xml'}).end(
        '<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href></d:response><d:response><d:href>/dav/Test%2001.mkv</d:href></d:response><d:response><d:href>/dav/Test%2001.en.srt</d:href></d:response></d:multistatus>'
      )
      return
    }
    if (url.pathname==='/dav/Test%2001.en.srt') {
      response.writeHead(200,{'Content-Type':'text/plain'}).end('1\n00:00:00,000 --> 00:00:28,000\nDAV fixture\n')
      return
    }
    if (url.pathname==='/dav/Test%2001.mkv' || url.pathname==='/direct.mkv') {
      if (url.pathname==='/direct.mkv') {
        fixture.directReads=(fixture.directReads??0)+1
        fixture.directAuth ||= !!request.headers.authorization || !!request.headers.cookie
      }
      serveVideo(request,response)
      return
    }
    void handleFn(request,response,url,played,fixture)
  })
  server.listen(0,'127.0.0.1')
  Object.assign(fixture,{networkRequests:0,networkFailures:0,networkSeeks:0})
  await once(server,'listening')
  return {url:'http://127.0.0.1:'+server.address().port,played,fixture,close(){
    fixture.releasePlayback?.()
    fixture.releaseSubtitle?.()
    fixture.releaseDav?.()
    server.close()
    server.closeAllConnections()
  }}
}
