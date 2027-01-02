import { setTimeout as sleep } from 'node:timers/promises'
import { serveVideo } from './fixtures.mjs'

/** 模拟飞牛的分页、独立媒体源 ID、设备标识和令牌校验。 */
export async function handleFn(request,response,url,played,fixture) {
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
    case '/Users/demo/Items/actor1':
      response.end(JSON.stringify({Id:'actor1',Type:'Person',ProductionLocations:['Oslo'],Overview:'Fixture biography'}))
      return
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
      if (fixture.detailBarrier) {
        await fixture.detailBarrier
      }
      if (fixture.holdDetails) {
        response.once('close',()=>{fixture.detailCancelled=true})
        return
      }
      if (fixture.failMovieDetail) {
        response.writeHead(503).end()
        return
      }
      response.end(JSON.stringify({Id:'film',Type:'Movie',Chapters:server==='emby'?[{MarkerType:'IntroStart',StartPositionTicks:0},{MarkerType:'IntroEnd',StartPositionTicks:110000000}]:[],Overview:fixture.filmSynopsis??'潮汐退去后，一段被遗忘的航程重新浮现。',Genres:['剧情'],CommunityRating:8.7,RunTimeTicks:(fixture.filmDuration??30)*10000000,
        UserData:fixture.movieProgress.get(server)??{PlaybackPositionTicks:fixture.remote,MediaSourceId:'stream-A',Played:false,LastPlayedDate:fixture.remoteDate??new Date().toISOString()},
        MediaSources:[{Id:'stream-A',DisplayTitle:'Original'},{Id:'stream-B',DisplayTitle:'Director cut'}]
          .filter(item=>item.Id!==fixture.removedVersion)}))
      return
    case '/Users/demo/Views':
      fixture.rootReads=(fixture.rootReads??0)+1
      response.end(JSON.stringify({Items:[{Id:'library',Type:'CollectionFolder',Name:'Home'}]}))
      return
    case '/Users/demo/Items': {
      const params=url.searchParams
      const folder=fixture.seasonFolders?.[params.get('ParentId')]
      if (folder) {
        folder.reads++
        if (folder.failed) {
          response.writeHead(503).end()
          return
        }
        response.end(JSON.stringify({Items:folder.items,TotalRecordCount:folder.items.length}))
        return
      }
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
      response.end(JSON.stringify({Items:episodes.map(entry=>({
        Id:'ep'+entry.number,Type:'Episode',Name:entry.name,SeriesName:fixture.autoSeries,
        ParentIndexNumber:fixture.autoSeries?1:undefined,IndexNumber:entry.number,
        RunTimeTicks:(27+entry.number)*600000000,CommunityRating:7+entry.number/10,Overview:'Story '+entry.number,
        ImageTags:fixture.episodeArt?{Primary:'still'+entry.number}:undefined
      }))}))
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
      playbackInfo.MediaSources=playbackInfo.MediaSources.filter(item=>item.Id!==fixture.removedVersion)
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
        const throttle=link && process.env.WAVEFLOW_LIMITED_QUALITY==='1'?()=>link.delay:link?.delay
        serveVideo(request,response,file,throttle,undefined,fixture.truncated?4*1024*1024:Infinity)
        return
      }
      break
  }
  response.writeHead(400).end()
}
