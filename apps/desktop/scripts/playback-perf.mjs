import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdirSync } from 'node:fs'
import { resolve } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'

/** 生成 90 秒合成片，避免片尾 30 秒阈值干扰后台降频采样。 */
function makeLongFilm(sandbox) {
  const folder=resolve(sandbox,'perf-media')
  mkdirSync(folder,{recursive:true})
  const film=resolve(folder,'perf-long.mkv')
  execFileSync('ffmpeg',['-v','error','-y',
    '-f','lavfi','-i','color=c=0x101418:s=640x360:r=24:d=90',
    '-f','lavfi','-i','anullsrc=cl=stereo:r=48000:d=90',
    '-c:v','libx264','-preset','ultrafast','-g','240','-pix_fmt','yuv420p',
    '-c:a','aac','-shortest',film],{windowsHide:true})
  return folder
}

/** 统计真实原生命令调用，调试构建才累加，发布构建返回空计数。 */
export async function playbackPerformance(context) {
  const {sandbox,by,page,add,checks,until,snapshot}=context
  const folder=makeLongFilm(sandbox)
  const metrics=reset=>page.evaluate(reset=>window.__TAURI_INTERNALS__.invoke('ipc_metrics',{reset}),reset)
  const wake=()=>page.evaluate(()=>document.querySelector('.player')?.dispatchEvent(
    new PointerEvent('pointermove',{bubbles:true,clientX:160,clientY:160})))
  const immersive=()=>page.evaluate(()=>document.querySelector('.player')?.getAttribute('data-immersive')==='true')
  const paused=()=>page.evaluate(()=>document.querySelector('.player')?.getAttribute('data-paused')==='true')
  const viewport=()=>page.evaluate(()=>{
    const rect=document.querySelector('.viewport').getBoundingClientRect()
    const scale=window.devicePixelRatio
    return {
      left:Math.round(rect.left*scale),
      top:Math.round(rect.top*scale),
      width:Math.round(rect.width*scale),
      height:Math.round(rect.height*scale),
      innerWidth:window.innerWidth,
      innerHeight:window.innerHeight,
      scale
    }
  })
  const surfaceRect=()=>page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_rect'))
  const setSize=(width,height)=>page.evaluate(({width,height})=>window.__TAURI_INTERNALS__.invoke(
    'plugin:window|set_size',{label:'main',value:{Logical:{width,height}}}),{width,height})
  const rectMatches=async()=>{
    const target=await viewport()
    const actual=await surfaceRect()
    return actual && Math.abs(actual[0]-target.left)<=1 && Math.abs(actual[1]-target.top)<=1 &&
      Math.abs(actual[2]-target.width)<=2 && Math.abs(actual[3]-target.height)<=2
  }
  const sample=async(ms,keepAwake)=>{
    await metrics(true)
    const start=performance.now()
    let nextWake=0
    while (performance.now()-start<ms) {
      if (keepAwake && performance.now()>=nextWake) {
        await wake()
        nextWake=performance.now()+300
      }
      await sleep(100)
    }
    return metrics()
  }

  await add('local','Playback perf',folder)
  await by('video').first().waitFor()

  await metrics(true)
  const openStart=performance.now()
  await by('video').first().click()
  await by('player').waitFor()
  await until(async()=>{
    const state=await snapshot()
    return state.loaded && state.frameReady && !state.seeking && !state.paused && state.position>0.4
  })
  const openMs=Math.round(performance.now()-openStart)
  const opening=await metrics()

  await wake()
  const visible=await sample(5000,true)
  await until(immersive,8000)
  const hidden=await sample(6000,false)

  const woke=performance.now()
  await metrics(true)
  await wake()
  await until(async()=>!(await immersive()),2000)
  const wakeMs=Math.round(performance.now()-woke)
  let refreshMs
  const refreshDeadline=performance.now()+1200
  while (performance.now()<refreshDeadline) {
    const counters=await metrics()
    if (counters.snapshot>0) {
      refreshMs=Math.round(performance.now()-woke)
      break
    }
    await sleep(30)
  }
  assert(refreshMs && refreshMs<600,'Waking controls did not refresh playback state promptly')

  const pauseStart=performance.now()
  await page.evaluate(()=>document.activeElement?.blur())
  await page.keyboard.press('Space')
  await until(paused,2000)
  const pauseMs=Math.round(performance.now()-pauseStart)
  const resumeStart=performance.now()
  await page.keyboard.press('Space')
  await until(async()=>!(await paused()),2000)
  const resumeMs=Math.round(performance.now()-resumeStart)
  const beforeSeek=(await snapshot()).position
  const seekStart=performance.now()
  await page.keyboard.press('ArrowRight')
  await until(async()=>{
    const state=await snapshot()
    return !state.seeking && state.position>=beforeSeek+8
  },3000)
  const seekMs=Math.round(performance.now()-seekStart)

  checks.push({
    phase:'steady-state',
    openMs,
    openSnapshots:opening.snapshot,
    visibleSnapshots:visible.snapshot,
    visibleSnapshotMs:Number((visible.snapshotNs/1e6/Math.max(1,visible.snapshot)).toFixed(3)),
    hiddenSnapshots:hidden.snapshot,
    hiddenSnapshotMs:Number((hidden.snapshotNs/1e6/Math.max(1,hidden.snapshot)).toFixed(3)),
    wakeMs,refreshMs,pauseMs,resumeMs,seekMs
  })

  await wake()
  await until(rectMatches,3000)
  const start=await viewport()
  const steps=16
  const delta=160
  await metrics(true)
  for (let step=1; step<=steps; step++) {
    await setSize(Math.round(start.innerWidth-delta*step/steps),start.innerHeight)
    await sleep(45)
  }
  await until(rectMatches,3000)
  const widthDrag=await metrics()
  const afterWidth=await viewport()
  assert(Math.abs(afterWidth.innerWidth-(start.innerWidth-delta))<=2,'Window width did not change')

  await metrics(true)
  await setSize(afterWidth.innerWidth,afterWidth.innerHeight-100)
  await until(rectMatches,3000)
  const heightResize=await metrics()
  const afterHeight=await viewport()
  assert(Math.abs(afterHeight.innerHeight-(start.innerHeight-100))<=3,'Window height did not change')
  assert(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')))

  const result={
    openMs,
    openSnapshots:opening.snapshot,
    visibleSnapshots:visible.snapshot,
    visibleSnapshotMs:Number((visible.snapshotNs/1e6/Math.max(1,visible.snapshot)).toFixed(3)),
    hiddenSnapshots:hidden.snapshot,
    hiddenSnapshotMs:Number((hidden.snapshotNs/1e6/Math.max(1,hidden.snapshot)).toFixed(3)),
    wakeMs,refreshMs,pauseMs,resumeMs,seekMs,
    widthDragSurfaceCalls:widthDrag.surface,
    widthDragSurfaceMs:Number((widthDrag.surfaceNs/1e6).toFixed(3)),
    heightResizeSurfaceCalls:heightResize.surface,
    surface:await surfaceRect()
  }
  checks.push(result)

  await setSize(start.innerWidth,start.innerHeight)
  await until(rectMatches,3000)
  assert(result.visibleSnapshots>=10,'Visible controls did not poll playback state')
  assert(result.hiddenSnapshots<=9,'Hidden playback kept the visible polling rate')
  assert(result.widthDragSurfaceCalls<=1,'Window drag still synced the surface through the renderer')
  assert(result.heightResizeSurfaceCalls<=2,'Window height change did not settle native bounds')
  assert(result.pauseMs<2000 && result.resumeMs<2000 && result.seekMs<3000)
}
