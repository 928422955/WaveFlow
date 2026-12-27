import { createServer } from 'node:http'
import { createReadStream, readFileSync, statSync } from 'node:fs'
import { once } from 'node:events'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { setTimeout as sleep } from 'node:timers/promises'
import { designFixture } from './design-fixture.mjs'

const movie = new URL('../../../.local/fixture/WaveFlow%2001.mkv',import.meta.url)

/** 仅发送请求的区间，定位与重新缓冲均使用真实媒体字节。 */
function serveVideo(request, response, file=movie, throttle=false) {
  const size=statSync(file).size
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
  response.writeHead(range?206:200,{'Content-Length':end-start+1,'Content-Type':'video/x-matroska','Accept-Ranges':'bytes'})
  const stream=createReadStream(file,{start,end})
  response.once('close',()=>stream.destroy())
  if (throttle) {
    stream.on('data',()=>{
      stream.pause()
      setTimeout(()=>stream.resume(),15)
    })
  }
  stream.pipe(response)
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
  serveVideo(request,response,file,true)
}

/** 仅本地合成片生成两档码率选择，真实送入 libmpv 的低码率视频为 360p。 */
async function handleQuality(request,response,url,fixture) {
  const match=/^\/quality-(\d+\.ts|index\.m3u8)$/.exec(url.pathname)
  if (match) {
    fixture.segmentsRead=(fixture.segmentsRead??0)+1
    response.end(readFileSync(new URL('../../../.local/quality-'+match[1],import.meta.url)))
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
  const body=JSON.parse(raw)
  response.setHeader('Content-Type','application/json')
  if (url.pathname==='/v/api/v1/stream' && body.media_guid==='film') {
    if (fixture.qualityDenied) {
      response.end(JSON.stringify({code:5000,msg:'invalid sign',data:null}))
      return
    }
    response.end(JSON.stringify({code:0,data:{video_stream:{guid:'video'},audio_streams:[{guid:'audio',is_default:1}],
      qualities:[{resolution:'360p',bitrate:600000},{resolution:'360p',bitrate:900000}]}}))
    return
  }
  if (url.pathname==='/v/api/v1/play/play' && body.media_guid==='film' && body.video_guid==='video' && body.audio_guid==='audio' && body.resolution==='360p') {
    fixture.selectedBitrate=body.bitrate
    if (body.bitrate!==600000) {
      response.end(JSON.stringify({code:5000}))
      return
    }
    response.end(JSON.stringify({code:0,data:{play_link:'/quality-index.m3u8'}}))
    return
  }
  if (url.pathname==='/v/api/v1/media/p' && body.req==='media.quit') {
    fixture.stoppedTranscode=true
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
    if (['/Items','/Items/film'].includes(url.pathname) && url.searchParams.get('UserId')==='demo') {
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
    if (url.pathname.endsWith('/Stopped')) {
      fixture.remote=report.PositionTicks
    }
    response.writeHead(204).end()
    return
  }
  if (['/Users/demo/Items','/Users/demo/Views','/Shows/show/Seasons','/Shows/show/Episodes'].includes(url.pathname)) {
    fixture.directoryRequests++
  }
  switch(url.pathname) {
    case '/Users/demo/Items/ep2':
      response.end(JSON.stringify({Id:'ep2',Type:'Episode',SeriesId:'show',IndexNumber:2,ParentIndexNumber:1,SeriesName:fixture.autoSeries}))
      return
    case '/Users/demo/Items/show':
      response.end(JSON.stringify({Id:'show',Type:'Series',OriginalTitle:fixture.originalTitle,ProviderIds:fixture.providerIds}))
      return
    case '/Users/demo/Items/film':
      fixture.detailRequests++
      response.end(JSON.stringify({Id:'film',Type:'Movie',Chapters:server==='emby'?[{MarkerType:'IntroStart',StartPositionTicks:0},{MarkerType:'IntroEnd',StartPositionTicks:110000000}]:[],Overview:'潮汐退去后，一段被遗忘的航程重新浮现。',Genres:['剧情'],CommunityRating:8.7,RunTimeTicks:300000000,
        UserData:{PlaybackPositionTicks:fixture.remote,MediaSourceId:'stream-A',Played:false,LastPlayedDate:fixture.remoteDate??new Date().toISOString()},
        MediaSources:[{Id:'stream-A',DisplayTitle:'Original'},{Id:'stream-B',DisplayTitle:'Director cut'}]}))
      return
    case '/Users/demo/Views':
      response.end(JSON.stringify({Items:[{Id:'library',Type:'CollectionFolder',Name:'Home'}]}))
      return
    case '/Users/demo/Items': {
      const params=url.searchParams
      if (params.get('ParentId')!=='library' || !params.has('Limit')) {
        response.writeHead(400).end()
        return
      }
      if (fixture.design) {
        response.end(JSON.stringify({Items:fixture.design.entries}))
        return
      }
      if (process.env.WAVEFLOW_BENCH_LIBRARY==='1') {
        const start=Number(params.get('StartIndex')??0)
        const count=Math.min(Number(params.get('Limit')),10000-start)
        const items=Array.from({length:count},(_,index)=>({Id:'film'+(start+index),Name:'Film '+(9999-start-index),Type:'Movie',ProductionYear:2026}))
        response.end(JSON.stringify({Items:items,TotalRecordCount:10000}))
        return
      }
      const item=params.get('StartIndex')==='1'
        ?{Id:'film',Type:'Movie',Name:'潮线',ImageTags:{Primary:'cover'},IndexNumber:0,ProductionYear:2026,RunTimeTicks:70200000000,Overview:'一段被遗忘的航程。',CommunityRating:8.7,GenreItems:[{Name:'剧情'}]}
        :{Id:'show',Type:'Series',Name:fixture.autoSeries??'雾港来信',ChildCount:fixture.stackTest?undefined:2,ImageTags:{Primary:'poster'},BackdropImageTags:['wide'],CommunityRating:8.4,ProductionYear:2026,GenreItems:[{Name:'悬疑'},{Name:'剧情'}],Overview:'海雾笼罩灯塔的那一晚，港口收到了一封来自十年前的信。'}
      response.end(JSON.stringify({Items:[item],TotalRecordCount:2}))
      return
    }
    case '/Shows/show/Seasons':
      response.end(JSON.stringify({Items:(server || fixture.stackTest?[1,2,3]:[1,3]).map(index=>({Id:'season'+index,Name:'Season '+index,Type:'Season',IndexNumber:index}))}))
      return
    case '/Shows/show/Episodes': {
      if (fixture.design) {
        response.end(JSON.stringify({Items:fixture.design.episodes}))
        return
      }
      const season=url.searchParams.get('SeasonId')
      if (season==='season2' && server) {
        response.end(JSON.stringify({Items:[{Id:'ep3',Type:'Episode',Name:'Horizon',SeriesName:'Show',ParentIndexNumber:2,IndexNumber:1}]}))
        return
      }
      const episodes=season==='season1'?[{number:2,name:'Alpha'},{number:1,name:'Zulu'}]:[{number:4,name:'Harbor'}]
      response.end(JSON.stringify({Items:episodes.map(entry=>({Id:'ep'+entry.number,Type:'Episode',Name:entry.name,SeriesName:fixture.autoSeries,ParentIndexNumber:fixture.autoSeries?1:undefined,IndexNumber:entry.number,RunTimeTicks:(27+entry.number)*600000000,CommunityRating:7+entry.number/10,Overview:'Story '+entry.number}))}))
      return
    }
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
      response.writeHead(200,{'Content-Type':'text/plain'}).end('1\n00:00:00,000 --> 00:00:28,000\n合并测试\n')
      return
    case '/Items/ep1/PlaybackInfo':
    case '/Items/ep2/PlaybackInfo':
    case '/Items/ep3/PlaybackInfo':
    case '/Items/ep4/PlaybackInfo':
    case '/Items/film/PlaybackInfo':
      if (fixture.unavailable) {
        response.writeHead(503).end()
        return
      }
      if (fixture.delayPlayback) {
        await new Promise(resolve=>{fixture.releasePlayback=resolve})
      }
      response.end(JSON.stringify({PlaySessionId:server==='jellyfin'?undefined:'fixture-session',MediaSources:[
        {Id:'stream-A',DisplayTitle:'Original',Bitrate:6500000,MediaStreams:[{Type:'Video',Width:1280,Height:720,Codec:'h264'},{Type:'Subtitle',Index:9,IsExternal:true,Codec:'subrip',Language:'eng',DisplayTitle:'Source SRT'}]},
        {Id:'stream-B',DisplayTitle:'Director cut',Bitrate:4200000,MediaStreams:[{Type:'Video',Width:1280,Height:720,Codec:'h264'}]}
      ]}))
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
    case '/Videos/film/stream':
      if (url.searchParams.get('Static')==='true' && ['stream-A','stream-B'].includes(url.searchParams.get('MediaSourceId'))) {
        if (server && !url.searchParams.get('PlaySessionId')) {
          response.writeHead(400).end()
          return
        }
        played.push(url.searchParams.get('MediaSourceId'))
        serveVideo(request,response,fixture.silentVideo)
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
    await new Promise(resolve=>{fixture.releaseDav=resolve})
  }
  const names=root?['Tide%20Line/']:['S01E02.mkv','S03E09.mkv','S01E01.mkv']
  const entries=names.map(name=>'<d:response><d:href>'+path+name+'</d:href></d:response>')
  response.writeHead(207,{'Content-Type':'application/xml'}).end('<d:multistatus xmlns:d="DAV:">'+entries.join('')+'</d:multistatus>')
}

/** 建立仅本机可访问的测试服务；不使用用户登录信息，不接触 NAS。 */
export async function startMediaServer(networkFile) {
  const played=[]
  const fixture={subtitleQueries:[],subtitleDownloads:0,expired:false,unavailable:false,delayPlayback:false,delaySubtitle:false,davFolders:0,davVideos:0,remote:0,reports:[],directoryRequests:0,detailRequests:0}
  if (process.env.WAVEFLOW_DESIGN==='1') {
    fixture.design=designFixture()
  }
  if (process.env.WAVEFLOW_QUALITY==='1') {
    execFileSync('ffmpeg',['-v','error','-y','-i',fileURLToPath(movie),'-map','0:v','-map','0:a:0','-vf','scale=640:360','-c:v','libx264','-preset','ultrafast','-b:v','600k','-g','48','-c:a','aac','-f','hls','-hls_list_size','0','-hls_time','2','-hls_segment_filename','quality-%d.ts','quality-index.m3u8'],{cwd:fileURLToPath(new URL('../../../.local/',import.meta.url))})
  }
  const poster=execFileSync('ffmpeg',['-v','error','-i',fileURLToPath(movie),'-frames:v','1','-f','image2pipe','-vcodec','mjpeg','pipe:1'])
  const server=createServer((request,response)=>{
    const url=new URL(request.url,'http://localhost')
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
    if (url.pathname.includes('/Images/') && fixture.offline) {
      fixture.offlineImages=(fixture.offlineImages??0)+1
      response.writeHead(503).end()
      return
    }
    if (url.pathname.includes('/Images/') && url.searchParams.get('tag') && (request.headers['x-emby-token']==='test-only' || request.headers.authorization?.includes('Token="test-only"'))) {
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
