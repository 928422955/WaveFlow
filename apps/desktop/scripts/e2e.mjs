import { page, app, browser, vite, mediaServer, subtitleMock, subtitleFixture, launchCopy, sandbox, testRoot, stage, errors, checks, by, snapshot, signal, once, sleep, rmSync, rmdirSync, basename, dirname, realpathSync, rm } from './e2e/runtime.mjs'
import { runPhaseA } from './e2e/exercise-a.mjs'
import { runPhaseB } from './e2e/exercise-b.mjs'
import { runPhaseC } from './e2e/exercise-c.mjs'
import { runPhaseD } from './e2e/exercise-d.mjs'
import { runPhaseE } from './e2e/exercise-e.mjs'

async function exercise() {
  if (await runPhaseA()) {
    return
  }
  if (await runPhaseB()) {
    return
  }
  if (await runPhaseC()) {
    return
  }
  await runPhaseD()
  await runPhaseE()
}

try {
  await exercise()
  console.log(JSON.stringify({ok:true,checks}))
} catch (error) {
  process.exitCode=1
  if (page && !page.isClosed() && stage.startsWith('bounded-poster-')) {
    errors.push(await page.locator('[data-rail=unwatched]').evaluateAll(rails=>rails.map(rail=>({
      left:rail.scrollLeft,width:rail.clientWidth,total:rail.scrollWidth,count:rail.children.length,
      visible:[...rail.querySelectorAll('.cover-card')].flatMap(card=>{
        const bounds=rail.getBoundingClientRect()
        const rect=card.getBoundingClientRect()
        if(rect.right<=bounds.left || rect.left>=bounds.right){return []}
        return [{index:Number(/Film (\d+)/.exec(card.textContent)?.[1]),offset:Math.round(rect.left-bounds.left)}]
      }),
      before:rail.style.getPropertyValue('--rail-before'),after:rail.style.getPropertyValue('--rail-after')
    }))))
  }
  if (['limited-original','manual-decode'].includes(stage) && page && !page.isClosed()) {
    const {width,height,paused,buffering,cache,position}=await snapshot()
    const {bytesPerSecond}=await signal()
    errors.push({width,height,paused,buffering,cache,position,bytesPerSecond,bitrate:mediaServer.fixture.selectedBitrate})
  }
  if (stage.startsWith('batch-') && mediaServer?.fixture.seasonBatch) {
    const {calls,active,cancelled,peak,events}=mediaServer.fixture.seasonBatch
    errors.push({requests:calls.length,active,cancelled,peak,events})
  }
  if (page && !page.isClosed() && stage.startsWith('native-loop')) {
    errors.push(await by('save-intro').evaluateAll(buttons=>buttons.map(button=>{
      const rect=button.getBoundingClientRect()
      const list=button.closest('.track-scroll')
      const target=document.elementFromPoint(rect.left+rect.width/2,rect.top+rect.height/2)
      return {disabled:button.disabled,top:rect.top,bottom:rect.bottom,offset:list.scrollTop,
        visibleBottom:list.getBoundingClientRect().bottom,target:target?.closest('button')?.dataset.testid}
    })))
    const {position,paused,loaded,seeking}=await snapshot()
    errors.push({position,paused,loaded,seeking,label:await by('loop-range').textContent(),status:await by('contents-panel').getByRole('status').allTextContents()})
  }
  if (page && !page.isClosed() && stage.startsWith('context-')) {
    errors.push(await page.locator('.play-menu,.play-menu [data-highlighted],.play-menu [data-state=open]').evaluateAll(nodes=>nodes.map(node=>{
      const {x,y,width,height}=node.getBoundingClientRect()
      return {node:node.dataset.testid,x,y,width,height,pointer:getComputedStyle(node).pointerEvents}
    })))
  }
  if (page && !page.isClosed() && stage.startsWith('layout-')) {
    const {tracks,loaded}=await snapshot()
    errors.push({loaded,count:tracks.length,alert:await page.getByRole('alert').count()})
  }
  if (page && !page.isClosed() && stage.startsWith('quality-')) {
    const {width,height,position,paused,loaded,failed,duration,seeking}=await snapshot()
    const {selectedBitrate,stoppedTranscode,segmentsRead}=mediaServer.fixture
    errors.push({width,height,position,paused,loaded,failed,duration,seeking,selectedBitrate,stoppedTranscode,segmentsRead})
  }
  if (page && !page.isClosed() && (stage==='pause-seek-tracks' || stage.startsWith('select-') || stage.startsWith('pgs-'))) {
    const {position,paused,speed,subtitleVisible,tracks}=await snapshot()
    errors.push({position,paused,speed,subtitleVisible,selected:tracks.filter(track=>track.selected).map(track=>[track.kind,track.id])})
  }
  if (page && !page.isClosed() && (stage.startsWith('jump-subtitle') || stage==='open-with')) {
    const {position,paused,subDelay,subtitleVisible}=await snapshot()
    const {loaded,failed}=await snapshot()
    errors.push({position,paused,subDelay,subtitleVisible,loaded,failed,alert:await page.getByRole('alert').count(),prompt:await by('resume').count()})
  }
  if (page && !page.isClosed() && (stage.includes('immersion') || stage==='fullscreen-keyboard')) {
    const focus=await page.evaluate(()=>({
      target:document.activeElement?.getAttribute('data-testid'),
      keyboard:document.activeElement?.matches(':focus-visible'),
      immersive:document.querySelector('.player')?.getAttribute('data-immersive'),
      preview:!!document.querySelector('.timeline output'),
      panels:document.querySelectorAll('.stage aside:not([style*="display: none"])').length
    }))
    const {loaded,paused,buffering,seeking,ended,position,cursor}=await snapshot()
    errors.push({focus,loaded,paused,buffering,seeking,ended,position,cursor})
  }
  if (page && !page.isClosed() && error.name==='TimeoutError') {
    errors.push(await page.evaluate(()=>({
      panel:!!document.querySelector('.track-panel'),menu:!!document.querySelector('.choice-list'),
      open:document.querySelector('.choice-trigger[data-state=open]')?.getAttribute('data-testid'),
      version:document.querySelector('[data-testid=versions]')?.getAttribute('data-value'),
      focused:document.activeElement?.getAttribute('data-testid'),
      immersive:document.querySelector('.player')?.getAttribute('data-immersive'),
      header:document.querySelector('.player header')?.offsetHeight
    })))
  }
  const assertion=typeof error.actual==='number'?{actual:error.actual,expected:error.expected}:undefined
  const line=error.stack?.match(/e2e\.mjs:(\d+):/)?.[1]
  console.error(JSON.stringify({ok:false,stage,checks,errors,assertion,line,reason:error.message.split('\n')[0]}))
} finally {
  mediaServer?.close()
  subtitleMock?.close()
  if (page && app?.exitCode===null) {
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('plugin:window|close',{label:'main'})).catch(()=>{})
    if (app.exitCode===null) {
      await Promise.race([once(app,'exit'),sleep(2500)])
    }
  }
  await browser?.close().catch(()=>{})
  if (app && app.exitCode===null) {
    app.kill()
    await Promise.race([once(app,'exit'),sleep(2000)])
  }
  await vite?.close()
  if (subtitleFixture) {
    rmSync(subtitleFixture+'WaveFlow.mkv',{force:true})
    rmdirSync(subtitleFixture)
  }
  if (launchCopy) {
    rmSync(launchCopy,{force:true})
  }
  if (dirname(sandbox)===testRoot && basename(sandbox).startsWith('desktop-session-') && realpathSync(sandbox)===sandbox) {
    await rm(sandbox,{recursive:true,maxRetries:8,retryDelay:150})
  }
}
