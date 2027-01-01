import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { md5 } from './fixtures.mjs'

/** 通过同一播放任务更新主清单，分片尺寸不同以便核对真实解码结果。 */
export async function handleQuality(request,response,url,fixture) {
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
