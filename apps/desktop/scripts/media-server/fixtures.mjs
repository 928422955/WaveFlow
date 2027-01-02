import { createHash } from 'node:crypto'
import { createReadStream, readFileSync, statSync } from 'node:fs'
import { Transform } from 'node:stream'
import { setTimeout as sleep } from 'node:timers/promises'

export const movie = new URL('../../../../.local/fixture/WaveFlow%2001.mkv',import.meta.url)
const playbackTestSource=new URL('../../../../.local/lumy-v070/server-fnos/src/test/kotlin/com/hesier/lumy/fnos/FnOsPlaybackTest.kt',import.meta.url)
export const nativeSignatureFixture=[
  'var demo=(()=>{let e=new Uint8Array([103,104,121,117,116,115,100,44,106,100,120]),t=new Uint8Array(11);for(let n=0;n<11;n++)t[n]=e[n]^1;return new TextDecoder(`utf-8`).decode(t)})();',
  'var versionHeader=`X-Trim-Client-Version`,headers={[versionHeader]:`42`};',
  'var sign=(r,s,c,o,t)=>{let l=[`fixture-app`,r,s,c,o,t].join(`_`);return `nonce=signature`;};',
  'client({apiKey:demo,header:`authx`});'
].join('\n')

/** 与原生请求边界一致地计算测试签名，用于验证回环服务收到的 authx。 */
export function md5(value) {
  return createHash('md5').update(value,'utf8').digest('hex')
}

/** 只读取固定版本上游自带的合成测试数据，缺失时明确终止专项测试。 */
export function readPlaybackFixture() {
  const source=readFileSync(playbackTestSource,'utf8')
  const fixture=source.match(/private val FIXTURE = """([\s\S]+?)"""/)?.[1]
  if (!fixture) {
    throw new Error('Missing native playback test fixture')
  }
  return fixture
}

/** 仅发送请求的区间，定位与重新缓冲均使用真实媒体字节。 */
export function serveVideo(request, response, file=movie, throttle=false, interruption,limit=Infinity) {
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
  if (typeof throttle==='number' || typeof throttle==='function') {
    let burst=typeof throttle==='function'?4*1024*1024:0
    const limited=new Transform({
      /** 逐块延迟输出，模拟播放器持续占用受限链路。 */
      transform(chunk,encoding,done) {
        if (burst>0) {
          burst-=chunk.length
          done(null,chunk)
          return
        }
        const delay=typeof throttle==='function'?throttle():throttle
        if (!delay) {
          done(null,chunk)
          return
        }
        setTimeout(()=>done(null,chunk),delay)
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
export async function networkVideo(request,response,fixture,file) {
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
