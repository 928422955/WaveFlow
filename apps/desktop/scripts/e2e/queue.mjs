import { assert, spawn, execFileSync, copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync, rm, once, createSocket, basename, dirname, resolve, fileURLToPath, sleep, createServer, serveBuild, chromium, startMediaServer, bufferBenchmark, makeBenchmarkFilm, playbackPerformance, localFirst, largeHome, coldHome, subtitleServer, verifyFiltering, recordLibrarySample, root, fixture, testRoot, sandbox, exe, webPort, webOrigin, checks, errors, chosenPicture, app, browser, page, vite, mediaServer, launchCopy, subtitleFixture, subtitleMock, stage, until, syncWarnings, expectSilentSync, freePort, startRenderer, launch, restartLibrary, by, expectNotice, settings, closeSettings, verifyPanelScroll, assertSingleHighlight, requestSourceRemoval, assertTransportLayout, dropEvent, captureWindow, verifyComposite, preview, snapshot, signal, verify, add, playbackResources, verifyPlaybackResources, benchmarkSwitch, setStage, setMediaServer, setSubtitleFixture } from './runtime.mjs'



/** 核对本机 24 小时时间、画面中线与左右控件边界，允许读数瞬间恰好跨分钟。 */
export async function checkPlayerClock() {
  const clock=by('player-clock')
  await clock.waitFor()
  await until(async()=>clock.evaluate(element=>{
    const header=element.closest('header')
    const rect=element.getBoundingClientRect()
    const now=Date.now()
    const local=[now,now-1000].map(stamp=>new Date(stamp).toTimeString().slice(0,5))
    return local.includes(element.textContent) && Math.abs(rect.left+rect.width/2-innerWidth/2)<1 &&
      header.querySelector('.now-playing').getBoundingClientRect().right<rect.left &&
      header.querySelector('.player-tools').getBoundingClientRect().left>rect.right
  }),2500)
}


/** 定点打标前同时等待原生和界面时钟，避免沿用上一次循环末尾的快照。 */
export async function stableLoopPoint(position) {
  await page.evaluate(value=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value}}),position)
  await until(async()=>{
    const state=await snapshot()
    return state.paused && !state.seeking && Math.abs(state.position-position)<0.08 &&
      Math.abs(Number(await by('seek').inputValue())-position)<0.08
  })
}


/** 用同卷硬链接创建长队列，验证跨页焦点、筛选、移除和撤销不改变播放状态。 */
export async function longQueue() {
  const files=Array.from({length:121},(_,index)=>resolve(sandbox,'Episode '+String(index+1).padStart(3,'0')+'.mkv'))
  for (const file of files) {
    linkSync(fixture+'WaveFlow 01.mkv',file)
  }
  await dropEvent('drop',files)
  await until(async()=> (await snapshot()).position>0.4)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  const before=await snapshot()
  await by('contents').click()
  setStage('queue-browse')
  const entries=by('queue-entry')
  await by('queue-page-next').click()
  assert.match(await entries.first().innerText(),/021/)
  await by('queue-current').click()
  assert.match(await page.locator('.queue-item button:focus').innerText(),/001/)
  await by('queue-page-next').click()
  await page.keyboard.press('ArrowUp')
  assert.match(await page.locator('.queue-item button:focus').innerText(),/020/)
  await page.keyboard.press('PageDown')
  assert.match(await page.locator('.queue-item button:focus').innerText(),/040/)
  await page.keyboard.press('Home')
  assert.equal(await entries.first().getAttribute('aria-pressed'),'true')
  await page.keyboard.press('Delete')
  assert.equal(await by('queue-undo').count(),0)
  await by('playback-notice').waitFor({state:'detached',timeout:3000})
  await by('queue-filter').fill('episode')
  await by('queue-filter').press('b')
  assert.equal(await page.locator('.bookmark-mark').count(),0)
  assert.equal(await by('playback-notice').count(),0)
  await by('queue-filter').press('Backspace')
  await by('queue-filter').press('ArrowDown')
  await page.keyboard.press('End')
  assert.match(await page.locator('.queue-item button:focus').innerText(),/121/)
  assert.equal(await entries.count(),1)
  checks.push(stage)
  setStage('queue-undo')
  await page.keyboard.press('Delete')
  assert.match(await page.locator('.queue-item button:focus').innerText(),/120/)
  await page.keyboard.press('Control+z')
  assert.match(await page.locator('.queue-item button:focus').innerText(),/121/)
  await by('queue-filter').fill('121')
  await entries.first().hover()
  await by('queue-remove').click()
  await by('queue-empty').waitFor()
  await by('queue-undo').click()
  assert.match(await page.locator('.queue-item button:focus').innerText(),/121/)
  const after=await snapshot()
  assert(after.paused && after.volume===before.volume && Math.abs(after.position-before.position)<0.08)
  await page.keyboard.press('Enter')
  await until(async()=> (await page.locator('.player header strong').innerText()).includes('121'))
  await until(async()=> (await snapshot()).position>0.4)
  await by('contents').click()
  assert.equal(await entries.first().getAttribute('aria-pressed'),'true')
  assert.match(await entries.first().innerText(),/121/)
  checks.push(stage)
  setStage('contents-lookup')
  await page.keyboard.press('Control+f')
  assert(await by('queue-filter').evaluate(element=>element===document.activeElement))
  await by('queue-filter').fill('missing')
  await by('queue-empty').waitFor()
  await by('queue-current').click()
  assert.equal(await by('queue-filter').inputValue(),'')
  assert.match(await page.locator('.queue-item button:focus').innerText(),/121/)
  await by('queue-filter').fill('HARBOUR')
  assert.equal(await entries.count(),0)
  assert.equal(await by('chapter').count(),1)
  assert.equal(await by('queue-empty').count(),0)
  await by('queue-filter').press('ArrowDown')
  assert.equal(await by('chapter').evaluate(element=>element===document.activeElement),true)
  await page.keyboard.press('Enter')
  await until(async()=>Math.abs((await snapshot()).position-10)<1)
  await until(async()=>by('contents').evaluate(element=>element===document.activeElement))
  await by('contents').click()
  await by('queue-filter').fill('00:20')
  assert.match(await by('chapter').innerText(),/Nightfall/)
  await by('queue-filter').evaluate(input=>input.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',isComposing:true,bubbles:true})))
  assert(await by('contents-panel').isVisible())
  await page.keyboard.press('Escape')
  await by('contents-panel').waitFor({state:'detached'})
  assert(await by('contents').evaluate(element=>element===document.activeElement))
  await by('back').click()
  checks.push(stage)
}


/** 通过真实暂停时钟与重开流程确认书签排序、定位、文件隔离及删除。 */
export async function timeBookmarks() {
  const files=['First.mkv','Second.mkv'].map(name=>resolve(sandbox,name))
  for (const file of files) {
    linkSync(fixture+'WaveFlow 01.mkv',file)
  }
  setStage('bookmark-write')
  await dropEvent('drop',files)
  await until(async()=> (await snapshot()).position>0.4)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  await stableLoopPoint(17)
  setStage('shortcut-playback')
  await page.keyboard.press('ArrowDown')
  await expectNotice(/音量/)
  await page.keyboard.press('ArrowUp')
  await expectNotice(/%/)
  await page.keyboard.press('BracketRight')
  await expectNotice(/1\.25×/)
  await page.keyboard.press('BracketLeft')
  await expectNotice(/1×/)
  await page.keyboard.press('ArrowLeft')
  await expectNotice(/后退/)
  await until(async()=>!(await snapshot()).seeking && (await snapshot()).position<16)
  await page.keyboard.press('ArrowRight')
  await expectNotice(/快进/)
  await until(async()=>!(await snapshot()).seeking)
  await stableLoopPoint(17)
  checks.push(stage)
  setStage('bookmark-write')
  await page.keyboard.press('b')
  await expectNotice(/00:17/)
  await page.keyboard.press('c')
  await expectNotice(/目录/)
  await by('bookmark-add').waitFor()
  assert(await by('bookmark-add').isDisabled())
  await stableLoopPoint(3)
  await by('bookmark-add').click()
  assert.deepEqual(await by('bookmark-jump').allTextContents(),['00:03','00:17'])
  assert.equal(await page.locator('.bookmark-mark').count(),2)
  checks.push(stage)
  setStage('bookmark-seek')
  await by('bookmark-jump').last().click()
  await until(async()=>{
    const state=await snapshot()
    return state.paused && !state.seeking && Math.abs(state.position-17)<0.08
  })
  await by('contents-panel').waitFor({state:'detached'})
  await by('contents').click()
  await by('queue-entry').last().click()
  await until(async()=> (await page.locator('.player header strong').innerText()).includes('Second'))
  await until(async()=> (await snapshot()).position>0.4 && (await snapshot()).position<10)
  await by('contents').click()
  assert.equal(await by('bookmark-jump').count(),0)
  await by('back').click()
  checks.push(stage)
  setStage('bookmark-reopen')
  await by('add').waitFor()
  await dropEvent('drop',[files[0]])
  await by('resume').click()
  await until(async()=> (await snapshot()).position>=17)
  await by('contents').click()
  assert.deepEqual(await by('bookmark-jump').allTextContents(),['00:03','00:17'])
  await by('bookmark-remove').first().click()
  await by('bookmark-remove').click()
  assert.equal(await page.locator('.bookmark-mark').count(),0)
  await by('back').click()
  await by('add').waitFor()
  await dropEvent('drop',[files[0]])
  await by('resume').click()
  await by('contents').click()
  assert.equal(await by('bookmark-jump').count(),0)
  await by('back').click()
  checks.push(stage)
}


/** 延迟起播时只保留居中的指示器，不渲染圆形底板，也不占用鼠标事件。 */
export async function centeredLoading() {
  mediaServer.fixture.delayPlayback=true
  await by('quick-play').click()
  await until(()=>mediaServer.fixture.releasePlayback)
  await by('buffering').waitFor()
  assert(await by('buffering').evaluate(element=>{
    const bounds=element.getBoundingClientRect()
    const style=getComputedStyle(element)
    return Math.abs(bounds.left+bounds.width/2-innerWidth/2)<1 && Math.abs(bounds.top+bounds.height/2-innerHeight/2)<1 &&
      style.backgroundColor==='rgba(0, 0, 0, 0)' && style.boxShadow==='none' && style.backdropFilter==='none' &&
      bounds.width===36 && bounds.height===36 && style.pointerEvents==='none' && !document.querySelector('.player header')?.textContent.includes('正在缓冲')
  }))
  checks.push('centered-loading')
}


/** 使用本地静音样片检查队列操作、真实时钟回环和切片。 */
export async function playbackTools() {
  const files=['S01E01','S01E02','S03E09'].map(episode=>fileURLToPath(new URL('.local/series-fixture/WaveFlow.'+episode+'.mkv',root)))
  await dropEvent('enter',files)
  await by('drop-hint').waitFor()
  await dropEvent('drop',files)
  await until(async()=> (await snapshot()).position>0.5)
  await dropEvent('enter',[fileURLToPath(new URL('.local/fixture/en.srt',root))])
  await expectNotice(/^松开加载字幕$/)
  await dropEvent('drop',[fileURLToPath(new URL('.local/fixture/en.srt',root))])
  await expectNotice(/^字幕.*en\.srt/s)
  await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.id===3 && track.selected))
  await by('contents').click()
  setStage('queue-edit')
  assert.equal(await by('queue-entry').count(),3)
  await by('queue-entry').last().hover()
  await by('queue-up').last().click()
  assert.match(await by('queue-entry').nth(1).innerText(),/S03E09/)
  await by('queue-entry').last().hover()
  await by('queue-remove').last().click()
  assert.equal(await by('queue-entry').count(),2)
  setStage('native-loop')
  const narrow=await page.context().newCDPSession(page)
  await narrow.send('Emulation.setDeviceMetricsOverride',{width:860,height:480,deviceScaleFactor:1,mobile:false})
  await by('loop-range').click()
  await until(async()=>await by('loop-range').getAttribute('aria-pressed')==='true')
  const mark=(await snapshot()).position
  await until(async()=> (await snapshot()).position>mark+1.6)
  setStage('native-loop-wrap')
  await by('loop-range').evaluate(button=>button.scrollIntoView({block:'end'}))
  await by('loop-range').click()
  let previous=0
  let wraps=0
  await until(async()=>{
    const state=await snapshot()
    if (!state.seeking && state.position>0) {
      if (state.position<previous-0.6) {
        wraps++
      }
      previous=state.position
    }
    return wraps>=2
  },12000)
  setStage('native-loop-clear')
  const hit=await by('save-intro').evaluate(button=>{
    const bounds=button.getBoundingClientRect()
    const viewport=button.closest('.track-scroll').getBoundingClientRect()
    const target=document.elementFromPoint(bounds.left+bounds.width/2,bounds.top+bounds.height/2)
    return bounds.top>=viewport.top-1 && bounds.bottom<=viewport.bottom+1 && button.contains(target)
  })
  assert(hit,'Save intro is obscured after setting B')
  await by('save-intro').click()
  await by('custom-intro').waitFor()
  assert.equal(await by('loop-range').getAttribute('aria-pressed'),'false')
  await narrow.send('Emulation.clearDeviceMetricsOverride')
  await narrow.detach()
  setStage('native-loop-keyboard')
  await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'pause',value:true}}))
  await stableLoopPoint(2)
  await until(()=>by('loop-range').isEnabled())
  await page.keyboard.press('l')
  await expectNotice(/循环起点/)
  await until(async()=>await by('loop-range').getAttribute('aria-pressed')==='true')
  await stableLoopPoint(4)
  await until(()=>by('loop-range').isEnabled())
  await page.keyboard.press('l')
  await expectNotice(/00:02.*00:04/)
  await by('save-intro').waitFor()
  await until(async()=>await by('loop-range').isEnabled())
  await until(async()=>!(await snapshot()).seeking && Math.abs((await snapshot()).position-2)<0.08)
  await page.keyboard.press('l')
  await until(async()=>await by('loop-range').getAttribute('aria-pressed')==='false')
  await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'pause',value:false}}))
  await until(async()=> (await snapshot()).position>2.25)
  checks.push('queue-edit','native-loop')
  setStage('frame-export')
  const folder=resolve(sandbox,'WaveFlow-test-'+app.pid,'WaveFlow')
  await by('capture').click()
  await by('capture-result').waitFor()
  assert.equal(readdirSync(folder).length,1)
  await by('capture-burst').click()
  await until(async()=>await by('capture-burst').isEnabled() && readdirSync(folder).length===4)
  for (const name of readdirSync(folder)) {
    assert.match(name,/^WaveFlow-\d+-\w+\.jpg$/)
    const path=resolve(folder,name)
    const resolution=execFileSync('ffprobe',['-v','error','-select_streams','v:0','-show_entries','stream=width,height','-of','csv=p=0',path],{encoding:'utf8',windowsHide:true})
    assert.equal(resolution.trim(),'1280,720')
    rmSync(path)
  }
  checks.push('frame-export')
  await by('queue-entry').last().click()
  await until(async()=> (await page.locator('.player header strong').innerText()).includes('S03E09'))
  await until(async()=>{
    const state=await snapshot()
    return state.loaded && state.tracks.length===4
  })
  setStage('custom-intro-restore')
  await by('contents').click()
  assert.equal(await by('custom-intro').count(),0)
  await by('queue-entry').first().click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected && track.title==='en.srt'))
  checks.push('drop-subtitle-restore')
  await by('contents').click()
  await by('custom-intro').click()
  await by('skip-segment').waitFor()
  await by('skip-segment').click()
  await until(async()=> (await snapshot()).position>mark+1.2)
  await by('contents').click()
  await by('clear-intro').click()
  await by('custom-intro').waitFor({state:'detached'})
  checks.push(stage)
  await by('back').click()
  assert.equal(await by('source').count(),0)
}
