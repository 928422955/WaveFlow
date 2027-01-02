import { createServer } from 'node:http'
import { once } from 'node:events'
import { execFileSync } from 'node:child_process'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { designFixture } from './design-fixture.mjs'
import { movie, nativeSignatureFixture, networkVideo, readPlaybackFixture, serveVideo } from './media-server/fixtures.mjs'
import { handleDlna } from './media-server/dlna.mjs'
import { handleQuality } from './media-server/quality.mjs'
import { handleFn } from './media-server/fnos.mjs'
import { handleDav } from './media-server/dav.mjs'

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
    if (!fixture.hd && !fixture.compatibleHls && process.env.WAVEFLOW_LIMITED_QUALITY!=='1') {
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
    if (fixture.cardReads && /\/(Images|Videos)\//i.test(url.pathname)) {
      fixture.cardReads.push(url.pathname)
    }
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
