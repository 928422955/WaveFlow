import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createReadStream, linkSync, mkdirSync, statSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { resolve } from 'node:path'
import { once } from 'node:events'
import { setTimeout as sleep } from 'node:timers/promises'

async function renderBenchmark({sandbox,by,page,checks,dropEvent},film,profile,audio,interlaced) {
  const deband=profile.endsWith('deband') || profile.endsWith('both')
  const upscale=profile.endsWith('upscale') || profile.endsWith('both')
  await page.evaluate(({deband,upscale})=>{
    localStorage.setItem('autoDeinterlace','on')
    localStorage.setItem('hqUpscale',upscale?'on':'off')
    localStorage.setItem('reduceBanding',deband?'on':'off')
  },{deband,upscale})
  const replay=resolve(sandbox,'warm.mkv')
  linkSync(film,replay)
  for (const [phase,path] of [['cold',film],['warm',replay]]) {
    await by('add').waitFor()
    await page.evaluate(()=>performance.mark('test:drop'))
    await dropEvent('drop',[path])
    const sample=await page.evaluate(async()=>{
      const start=performance.getEntriesByName('test:drop').at(-1).startTime
      let frameMs
      let first
      while (performance.now()-start<12000) {
        const state=await window.__TAURI_INTERNALS__.invoke('snapshot')
        if (state.failed) {
          throw new Error('Failed to decode fixture')
        }
        if (state.loaded && state.frameReady && !state.seeking && state.width>0) {
          frameMs??=Math.round(performance.now()-start)
          if (!first && state.position>=1) {
            first=state
          }
          if (state.position>=4) {
            const {signal}=await window.__TAURI_INTERNALS__.invoke('snapshot',{details:true})
            return {frameMs,first,state,signal}
          }
        }
        await new Promise(resolve=>setTimeout(resolve,first?50:16))
      }
      throw new Error('No stable playback segment')
    })
    const {frameMs,first,state,signal}=sample
    const {startup,render,audioOutput,estimatedFps}=signal
    const drops=[first.dropped,state.dropped-first.dropped]
    const decoderDrops=[first.decoderDropped,state.decoderDropped-first.decoderDropped]
    checks.push({phase,frameMs,firstAt:first.position,endAt:state.position,drops,decoderDrops,
      avsync:state.avsync,decoder:state.decoder,audioOutput,estimatedFps,startup,render})
    assert(first.position<1.5 && state.position<4.5)
    assert.equal(state.width,interlaced?640:3840)
    assert.equal(signal.deinterlacing,interlaced)
    assert.equal(signal.deband,deband)
    assert.equal(signal.upscaler,upscale?'ewa_lanczossharp':'lanczos')
    assert.equal(signal.audioRate,audio?48000:null)
    if (audio) {
      assert(state.muted && audioOutput && signal.audioChannels==='stereo')
    }
    assert(render?.width>0 && render.height>0,'Missing measured output dimensions')
    assert.equal(render.width>state.width,interlaced)
    assert(render.initMs>=render.libraryMs+render.initializeMs)
    if (phase==='warm') {
      assert(startup.engineReused)
    }
    await by('back').click()
    await by('player').waitFor({state:'detached'})
  }
}

export function makeBenchmarkFilm(sandbox) {
  const profile=process.env.WAVEFLOW_BUFFER_TEST
  const compare=/^(4k|sd)-/.test(profile)
  const interlaced=profile.startsWith('sd-')
  const audio=['audio','4k-audio','4k-both'].includes(profile)
  const film=resolve(sandbox,'benchmark.mkv')
  const duration=compare || profile==='launch'?8:36
  const source=interlaced?'640x360:r=50':'3840x2160:r=24'
  const video=interlaced
    ?['-vf','tinterlace=interleave_top','-flags','+ildct+ilme','-preset','veryfast','-x264-params','tff=1:threads=3']
    :['-preset','ultrafast','-threads:v','6','-b:v','80M','-maxrate','80M','-minrate','80M',
      '-bufsize','8M','-x264-params','nal-hrd=cbr:keyint=48']
  execFileSync('ffmpeg',['-v','error','-f','lavfi','-i','testsrc2=s='+source+':d='+duration,
    ...(audio?['-f','lavfi','-i','sine=frequency=440:sample_rate=48000:duration='+duration]:[]),
    '-c:v','libx264',...video,...(audio?['-ac','2','-c:a','aac','-b:a','192k']:['-an']),film],{windowsHide:true})
  return {film,profile,compare,interlaced,audio}
}

export async function bufferBenchmark(context) {
  const {sandbox,by,page,add,checks,until,snapshot,signal,dropEvent}=context
  const {film,profile,compare,interlaced,audio}=makeBenchmarkFilm(sandbox)
  if (audio) {
    await page.evaluate(()=>localStorage.setItem('mute','true'))
  }
  if (compare) {
    return renderBenchmark(context,film,profile,audio,interlaced)
  }
  const size=statSync(film).size
  let reads=0
  let gate=Infinity
  const server=createServer(async(req,res)=>{
    const range=/^bytes=(\d+)-(\d*)$/.exec(req.headers.range??'')
    const start=Number(range?.[1]??0)
    const end=Math.min(Number(range?.[2]||size-1),size-1)
    if (start>end || req.url!=='/film.mkv') {
      res.writeHead(416).end()
      return
    }
    reads++
    res.writeHead(range?206:200,{'Content-Type':'video/x-matroska','Content-Length':end-start+1,
      'Accept-Ranges':'bytes',...(range?{'Content-Range':'bytes '+start+'-'+end+'/'+size}:{})})
    const stream=createReadStream(film,{start,end,highWaterMark:256*1024})
    res.on('close',()=>stream.destroy())
    let offset=start
    try {
      for await (const chunk of stream) {
        while (offset>=gate && offset<size-1024*1024 && !res.destroyed) {
          await sleep(20)
        }
        if (res.destroyed) {
          return
        }
        if (!res.write(chunk)) {
          await new Promise(done=>{
            /** 同步移除另一事件，避免大量分块累积监听器。 */
            const resume=()=>{
              res.off('drain',resume)
              res.off('close',resume)
              done()
            }
            res.once('drain',resume)
            res.once('close',resume)
          })
        }
        offset+=chunk.length
      }
      res.end()
    } catch (error) {
      res.destroy(error)
    }
  })
  const drag=process.env.WAVEFLOW_BUFFER_TEST==='drag'
  const direct=drag || process.env.WAVEFLOW_BUFFER_TEST==='file'
  try {
    if (!direct) {
      server.listen(0,'127.0.0.1')
      await once(server,'listening')
      const folder=resolve(sandbox,'test-library')
      mkdirSync(folder)
      writeFileSync(resolve(folder,'Buffer.strm'),'http://127.0.0.1:'+server.address().port+'/film.mkv')
      await add('local','Buffer',folder)
    }
    const samples=[]
    const frames=[]
    const startupOnly=direct || profile==='startup' || audio
    for (let round=0;round<6;round++) {
      await by(direct?'add':'video').waitFor()
      assert.equal(await by('player').count(),0)
      if (drag && !round) {
        await page.evaluate(()=>{performance.mark('test:enter')})
        await dropEvent('enter',[film])
        await by('drop-hint').waitFor()
        await sleep(50)
        const probe=await page.evaluate(async()=>{
          const start=performance.now()
          const state=await window.__TAURI_INTERNALS__.invoke('snapshot')
          return {loaded:state.loaded,waitMs:Math.round(performance.now()-start)}
        })
        checks.push(probe)
        assert.equal(probe.loaded,false)
        assert(probe.waitMs<100,'Snapshot blocked during engine preparation')
        await sleep(100)
        assert.equal(await by('player').count(),0)
      }
      if (!round) {
        assert.equal(reads,0,'Media requested before opening')
      }
      if (direct) {
        await page.evaluate(()=>{performance.mark('test:click')})
        await dropEvent('drop',[film])
      } else {
        await page.evaluate(()=>{
          window.addEventListener('click',()=>performance.mark('test:click'),{capture:true,once:true})
        })
        await by('video').click()
      }
      const elapsed=await page.evaluate(async()=>{
        const start=performance.getEntriesByName('test:click').at(-1).startTime
        let frame
        while (performance.now()-start<8000) {
          const snap=await window.__TAURI_INTERNALS__.invoke('snapshot')
          if (snap.loaded && snap.frameReady && !snap.seeking && snap.width>0) {
            frame??=Math.round(performance.now()-start)
          }
          if (frame!=null && snap.loaded && !snap.paused && snap.position>0) {
            return {frame,clock:Math.round(performance.now()-start)}
          }
          await new Promise(resolve=>setTimeout(resolve,16))
        }
        throw new Error('Missing playback clock')
      })
      samples.push(elapsed.clock)
      frames.push(elapsed.frame)
      if (drag && !round) {
        const hoverMs=await page.evaluate(()=>Math.round(performance.measure('hover','test:enter','test:click').duration))
        checks.push({hoverMs,enterToFrameMs:hoverMs+elapsed.frame})
      }
      if (!round || round===5) {
        const opening=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('snapshot',{opening:true}))
        assert.equal(opening.sourceFps,24)
        assert.equal(opening.signal,undefined)
        const startup=await until(async()=>{
          const current=await signal()
          return current?.startup?.clockMs!=null && current.startup
        })
        checks.push({round,...startup})
        if (audio) {
          const current=await signal()
          assert.equal(current.audioRate,48000)
          assert.equal(current.audioChannels,'stereo')
          assert(current.audioOutput)
          assert((await snapshot()).muted)
        }
        assert.equal(startup.firstByteMs===null,direct)
        if (round || !direct || drag) {
          assert(startup.engineReused)
        }
        if (direct && !round) {
          assert(startup.sessionWaitMs<100,'Opening was blocked by the playback session lock')
        }
        assert(startup.viewMs<=startup.beforePlayMs)
        assert(startup.beforePlayMs<=startup.dispatchMs)
        assert(startup.dispatchMs<=startup.loadedMs)
        assert(startup.loadedMs<=startup.decodedMs && startup.decodedMs<=startup.frameMs)
        assert(startup.videoConfigMs!=null && startup.videoConfigMs>=startup.dispatchMs)
        assert(startup.frameMs<=startup.clockMs)
      }
      if (round<5) {
        await by('back').click()
        await by('player').waitFor({state:'detached'})
      }
    }
    const hot=samples.slice(1).sort((left,right)=>left-right)
    const hotFrames=frames.slice(1).sort((left,right)=>left-right)
    checks.push({frameCold:frames[0],hotFrames,frameP50:hotFrames[2],frameP95:hotFrames[4]})
    checks.push({cold:samples[0],hot,p50:hot[2],p95:hot[4]})
    if (startupOnly) {
      await by('back').click()
      return
    }
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    await sleep(1400)
    const info=await signal()
    const before=reads
    const seekMs=await page.evaluate(async()=>{
      const start=performance.now()
      await window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:6}})
      while (performance.now()-start<5000) {
        const snap=await window.__TAURI_INTERNALS__.invoke('snapshot')
        if (snap.frameReady && !snap.seeking && Math.abs(snap.position-6)<0.1) {
          return Math.round(performance.now()-start)
        }
        await new Promise(resolve=>setTimeout(resolve,16))
      }
      throw new Error('Missing target frame')
    })
    checks.push({limit:info.bufferBytes,forward:info.forwardBytes,seconds:info.cacheSeconds,seekMs,extraReads:reads-before,startup:info.startup})
    assert.equal(reads,before)
    assert(info.cacheSeconds>18)
    assert(info.forwardBytes>160*1024*1024)
    assert(info.startup.firstByteMs!=null && info.startup.frameMs!=null)
    assert(info.startup.clockMs>=info.startup.frameMs)
    await by('back').click()
    await by('player').waitFor({state:'detached'})
    gate=32*1024*1024
    await by('video').click()
    await page.locator('.prompt .restart').click()
    const waits=[]
    const report={waits,stages:[]}
    checks.push(report)
    for (const next of [96*1024*1024,Infinity]) {
      const state={}
      report.stages.push(state)
      await until(async()=>{
        const {buffering,paused,seeking,position,failed,cache,conserve}=await snapshot()
        Object.assign(state,{buffering,paused,seeking,position,failed,cache,conserve,reads})
        return buffering && position>0 && !seeking
      })
      await sleep(350)
      const stalled=await signal()
      state.limit=stalled.bufferBytes
      waits.push(stalled.recoverySeconds)
      assert.equal(state.conserve,true)
      assert(stalled.bufferBytes>=info.bufferBytes)
      gate=next
      await until(async()=>!(await snapshot()).buffering)
    }
    report.stalls=(await signal()).stalls
    assert.deepEqual(waits,[2,5])
    assert.equal((await signal()).stalls,2)
    await by('back').click()
  } finally {
    if (server.listening) {
      server.close()
      server.closeAllConnections()
    }
  }
}
