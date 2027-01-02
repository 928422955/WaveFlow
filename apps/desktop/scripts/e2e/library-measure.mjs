import { assert, spawn, execFileSync, copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync, rm, once, createSocket, basename, dirname, resolve, fileURLToPath, sleep, createServer, serveBuild, chromium, startMediaServer, bufferBenchmark, makeBenchmarkFilm, playbackPerformance, localFirst, largeHome, coldHome, subtitleServer, verifyFiltering, recordLibrarySample, root, fixture, testRoot, sandbox, exe, webPort, webOrigin, checks, errors, chosenPicture, app, browser, page, vite, mediaServer, launchCopy, subtitleFixture, subtitleMock, stage, until, syncWarnings, expectSilentSync, freePort, startRenderer, launch, restartLibrary, by, expectNotice, settings, closeSettings, verifyPanelScroll, assertSingleHighlight, requestSourceRemoval, assertTransportLayout, dropEvent, captureWindow, verifyComposite, preview, snapshot, signal, verify, add, playbackResources, verifyPlaybackResources, benchmarkSwitch, setStage, setMediaServer, setSubtitleFixture } from './runtime.mjs'
import { benchShelfRefresh } from './library.mjs'
import { stressPosterRail } from './poster-rebase.mjs'



/** 使用一万条分页模拟记录验证首屏挂载预算和尾部精确搜索。 */
export async function measureLibrary(count,extra) {
  setMediaServer(await startMediaServer())
  const posters=mediaServer.fixture.posters
  await page.evaluate(withPosters=>{
    document.addEventListener('submit',()=>performance.mark('source-submit'),{once:true,capture:true})
    if (withPosters) {
      /** 首张图片加载与下一帧之间的间隔可区分网络和渲染停顿。 */
      function onImage(event) {
        if (event.target.closest?.('[data-rail=unwatched] .artwork')) {
          performance.mark('poster-loaded')
          document.removeEventListener('load',onImage,true)
        }
      }
      document.addEventListener('load',onImage,true)
      const tasks=new PerformanceObserver(list=>{
        for (const entry of list.getEntries()) {
          performance.mark('poster-task',{startTime:entry.startTime,detail:Math.round(entry.duration)})
        }
      })
      tasks.observe({type:'longtask'})
      document.addEventListener('waveflow-posters-ready',()=>tasks.disconnect(),{once:true})
    }
    let previousFrame=0
    let longestFrame=0
    let frames=0
    /** 首屏只计入横向片架与视口交集内实际解码的海报。 */
    function measurePosters() {
      const now=performance.now()
      if (previousFrame) {
        longestFrame=Math.max(longestFrame,now-previousFrame)
      }
      previousFrame=now
      frames++
      const rail=document.querySelector('[data-rail=unwatched]')
      const bounds=rail.getBoundingClientRect()
      const visible=[...rail.querySelectorAll('.artwork')].filter(element=>{
        const rect=element.getBoundingClientRect()
        return rect.left<Math.min(innerWidth,bounds.right) && rect.right>Math.max(0,bounds.left)
          && rect.top<Math.min(innerHeight,bounds.bottom) && rect.bottom>Math.max(0,bounds.top)
      })
      const loaded=visible.filter(element=>element.querySelector('img')?.naturalWidth)
      if (loaded.length && !performance.getEntriesByName('first-poster').length) {
        performance.mark('first-poster',{detail:{frames,longestFrameMs:Math.round(longestFrame)}})
      }
      if (loaded.length && loaded.length===visible.length) {
        performance.mark('visible-posters',{detail:visible.length})
        document.dispatchEvent(new Event('waveflow-posters-ready'))
        return
      }
      requestAnimationFrame(measurePosters)
    }
    const observer=new MutationObserver(()=>{
      if (!document.querySelector('[data-testid="video"]')) {
        return
      }
      observer.disconnect()
      performance.mark('cards-mounted',{detail:document.querySelectorAll('[data-rail=unwatched] .contour').length})
      requestAnimationFrame(()=>requestAnimationFrame(()=>performance.mark('first-cards')))
      if (withPosters) {
        requestAnimationFrame(measurePosters)
      }
    })
    observer.observe(document.body,{childList:true,subtree:true})
  },!!posters)
  const started=performance.now()
  await add('fn','Large',mediaServer.url+'/')
  await by('video').first().waitFor({timeout:30000})
  const readyMs=Math.round(performance.now()-started)
  await page.waitForFunction(()=>performance.getEntriesByName('first-cards').length)
  const cardsMs=await page.evaluate(()=>Math.round(performance.measure('submit-to-cards','source-submit','first-cards').duration))
  const mounted=await by('video').count()
  assert(mounted>0 && mounted<=24)
  if (!process.env.WAVEFLOW_BENCH_SERIES) {
    assert.equal(mediaServer.fixture.rootReads,1,'Adding a source must reuse the validated root')
  }
  const unwatched=await page.locator('.shelf:has([data-rail=unwatched]) h2 small').innerText()
  assert.equal(unwatched.trim(),'10000')
  if (mediaServer.fixture.pages) {
    assert(mediaServer.fixture.pages.length<=16,'Expected fewer than 17 requests for 10,000 movies')
    assert.deepEqual(mediaServer.fixture.pages.map(({start,limit})=>[start,limit]),
      [[0,200],...Array.from({length:13},(_,index)=>[200+index*800,800])])
  }
  let posterStats
  if (posters) {
    setStage('poster-first-screen')
    await page.waitForFunction(()=>performance.getEntriesByName('visible-posters').length,null,{timeout:8000})
    await until(()=>posters.active===0)
    posterStats=await page.evaluate(()=>({
      fallbacks:performance.getEntriesByName('cards-mounted')[0].detail,
      mountedMs:Math.round(performance.measure('mounted','source-submit','cards-mounted').duration),
      imageMs:performance.getEntriesByName('poster-loaded').length?Math.round(performance.measure('image','source-submit','poster-loaded').duration):undefined,
      longTasks:performance.getEntriesByName('poster-task').map(entry=>entry.detail),
      ...performance.getEntriesByName('first-poster')[0].detail,
      firstMs:Math.round(performance.measure('first','source-submit','first-poster').duration),
      visibleMs:Math.round(performance.measure('visible','source-submit','visible-posters').duration),
      visible:performance.getEntriesByName('visible-posters')[0].detail
    }))
    posterStats.requests=posters.paths.length
    if (posterStats.imageMs!==undefined) {
      posterStats.frameWaitMs=posterStats.firstMs-posterStats.imageMs
    }
    posterStats.requestDelayMs=Math.round(posters.started-mediaServer.fixture.directoryEnd)
    posterStats.requestsMs=Math.round(posters.finished-posters.started)
    posterStats.peak=posters.peak
    assert(posters.peak>0 && posters.peak<=4)
    assert(posters.paths.length>=posterStats.visible && posters.paths.length<mounted)
    assert.equal(new Set(posters.paths).size,posters.paths.length)
    if (!process.env.WAVEFLOW_BENCH_SERIES) {
      assert.equal(posterStats.fallbacks,0,'Known posters should not paint fallback artwork while loading')
    }
    checks.push(stage)
  }
  setStage('rail-history')
  const requests=mediaServer.fixture.directoryRequests
  const rail=page.locator('[data-rail=unwatched]')
  const shortcuts=page.locator('[data-rail=shortcuts]')
  if (process.env.WAVEFLOW_POSTER_REBASE) {
    await stressPosterRail(rail)
    assert.equal(mediaServer.fixture.directoryRequests,requests)
    return
  }
  setStage('poster-density')
  const first=rail.locator('.tile').first()
  const initialWidth=await first.evaluate(element=>element.clientWidth)
  const shortcutWidth=await shortcuts.locator('button').first().evaluate(element=>element.clientWidth)
  await by('home-layout').click()
  await by('layout-editor').waitFor()
  await by('poster-compact').click()
  await until(async()=>await first.evaluate(element=>element.clientWidth)<initialWidth)
  await by('poster-large').click()
  await until(async()=>await first.evaluate(element=>element.clientWidth)>initialWidth)
  assert.equal(await page.evaluate(()=>localStorage.getItem('posterSize')),'large')
  assert.equal(await shortcuts.locator('button').first().evaluate(element=>element.clientWidth),shortcutWidth)
  assert.equal(await by('video').count(),mounted)
  assert.equal(mediaServer.fixture.directoryRequests,requests)
  await by('poster-regular').click()
  await page.keyboard.press('Escape')
  await by('layout-editor').waitFor({state:'hidden'})
  await until(async()=>await first.evaluate(element=>element.clientWidth)===initialWidth)
  checks.push(stage)
  if (!process.env.WAVEFLOW_BENCH_SERIES) {
    setStage('bounded-poster-rail')
    const firstKey=await rail.locator('.cover-card').first().getAttribute('data-card')
    const mountedInRail=await rail.locator('.tile').count()
    assert(await rail.evaluate(element=>element.scrollWidth<40000))
    setStage('bounded-poster-rebase')
    await rail.evaluate(element=>{
      const [first,second]=element.querySelectorAll('.tile')
      element.scrollLeft=(second.getBoundingClientRect().left-first.getBoundingClientRect().left)*95
    })
    await until(async()=>await rail.locator('.cover-card').first().getAttribute('data-card')!==firstKey)
    await until(async()=>rail.evaluate(element=>{
      const bounds=element.getBoundingClientRect()
      return [...element.querySelectorAll('.cover-card')].some(card=>{
        const rect=card.getBoundingClientRect()
        return card.textContent.includes('Film 95') && rect.left>=bounds.left && rect.right<=bounds.right
      })
    }))
    setStage('bounded-poster-tail')
    await rail.evaluate(element=>{element.scrollLeft=element.scrollWidth})
    await until(async()=> (await rail.locator('.cover-card').last().innerText()).includes('Film 9999'))
    assert.equal(await rail.locator('.tile').count(),mountedInRail)
    assert(await rail.evaluate(element=>element.scrollWidth-element.scrollLeft-element.clientWidth<2))
    const tail=await rail.locator('.cover-card').last().getAttribute('data-card')
    setStage('bounded-poster-history')
    await by('tab-movies').click()
    await by('nav-back').click()
    await until(async()=>await rail.locator('.cover-card').last().getAttribute('data-card')===tail)
    assert(await rail.evaluate(element=>element.scrollWidth-element.scrollLeft-element.clientWidth<2))
    setStage('bounded-poster-start')
    await rail.evaluate(element=>{element.scrollLeft=0})
    await until(async()=>await rail.locator('.cover-card').first().getAttribute('data-card')===firstKey)
    assert.equal(mediaServer.fixture.directoryRequests,requests)
    checks.push('bounded-poster-rail')
  }
  setStage('rail-history')
  await shortcuts.evaluate(element=>element.scrollLeft=element.scrollWidth)
  const shortcutOffset=await shortcuts.evaluate(element=>element.scrollLeft)
  assert(shortcutOffset>0)
  const left=await rail.evaluate(async element=>{
    element.scrollLeft=element.clientWidth
    await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))
    return element.scrollLeft
  })
  assert(left>0)
  await by('tab-movies').click()
  const viewport=page.locator('.cinema')
  await by('video').nth(24).focus()
  const top=await viewport.evaluate(element=>element.scrollTop)
  assert(top>0)
  await page.keyboard.press('Enter')
  await by('movie-detail').waitFor()
  setStage('rail-history-grid')
  await by('nav-back').click()
  await until(async()=>Math.abs(await viewport.evaluate(element=>element.scrollTop)-top)<2)
  setStage('rail-history-horizontal')
  await by('nav-back').click()
  await until(async()=>Math.abs(await rail.evaluate(element=>element.scrollLeft)-left)<2)
  assert(Math.abs(await shortcuts.evaluate(element=>element.scrollLeft)-shortcutOffset)<2)
  await settings('general')
  await closeSettings()
  setStage('rail-history-forward')
  await by('nav-forward').click()
  await until(async()=>Math.abs(await viewport.evaluate(element=>element.scrollTop)-top)<2)
  assert.equal(requests,mediaServer.fixture.directoryRequests)
  const cachedMs=await by('tab-home').evaluate(async button=>{
    const start=performance.now()
    button.click()
    while (!document.querySelector('[data-rail=unwatched] [data-testid=video]')) {
      if (performance.now()-start>3000) {
        throw new Error('Cached home did not render')
      }
      await new Promise(requestAnimationFrame)
    }
    await new Promise(requestAnimationFrame)
    return Math.round(performance.now()-start)
  })
  assert.equal(requests,mediaServer.fixture.directoryRequests)
  assert(cachedMs<=500,'cached home: '+cachedMs+'ms')
  assert.equal(await by('nav-forward').count(),0)
  checks.push('two-axis-history')
  if (count===1) {
    const progressMs=await benchShelfRefresh()
    const result={sources:count,total:10000,mounted,readyMs,cardsMs,posterStats,cachedMs,progressMs}
    checks.push(result)
    writeFileSync(new URL('.local/library-bench.json',root),JSON.stringify(result))
    recordLibrarySample(root,result)
    await by('source-menu').click()
    await requestSourceRemoval(by('source'))
    await by('confirm-remove').click()
    await by('source').waitFor({state:'detached'})
    return
  }
  setStage('library-search')
  const searchMs=await page.evaluate(async()=>{
    const input=document.querySelector('[data-testid=search]')
    const before=performance.now()
    input.value='Film 9999'
    input.dispatchEvent(new Event('input',{bubbles:true}))
    while (performance.now()-before<3000) {
      const results=document.querySelectorAll('[data-testid=video]')
      if (results.length===1 && results[0].textContent.includes(input.value)) {
        break
      }
      await new Promise(requestAnimationFrame)
    }
    await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))
    return Math.round(performance.now()-before)
  })
  assert.equal(await by('video').count(),1)
  assert.match(await by('video').innerText(),/Film 9999/)
  setStage('filtered-playback-return')
  await by('video').click()
  await by('movie-detail').waitFor()
  const beforePlay=mediaServer.fixture.directoryRequests
  await by('detail-play').evaluate(button=>{window.detailPlaybackButton=button})
  await by('detail-play').press('Enter')
  await until(async()=> (await snapshot()).position>0.25)
  if (!process.env.WAVEFLOW_BENCH_SERIES) {
    assert.equal(await by('movie-detail').count(),0)
    assert.equal(await by('sidebar').count(),0)
  }
  await by('back').click()
  await by('movie-detail').waitFor()
  setStage('detail-playback-focus')
  assert(await by('detail-play').evaluate(button=>{
    const same=button===window.detailPlaybackButton
    delete window.detailPlaybackButton
    return same
  }))
  await until(async()=>by('detail-play').evaluate(button=>button===document.activeElement),2500)
  setStage('filtered-history-focus')
  await page.keyboard.press('Escape')
  assert.equal(await by('search').inputValue(),'Film 9999')
  await until(async()=>by('video').evaluate(button=>button===document.activeElement),2500)
  assert.equal(mediaServer.fixture.directoryRequests,beforePlay)
  checks.push('filtered-playback-return')
  const globalStart=performance.now()
  setStage('global-query')
  await by('find-all').click()
  assert.equal(await by('find-term').inputValue(),'Film 9999')
  await by('find-hit').waitFor()
  const globalMs=Math.round(performance.now()-globalStart)
  assert.match(await by('find-hit').innerText(),/Film 9999/)
  assert.equal(await by('find-term').evaluate(input=>input.value.slice(input.selectionStart,input.selectionEnd)),'Film 9999')
  await by('find-term').fill('Film 9998')
  await by('find-term').fill('Film 9997')
  await until(async()=>await by('find-hit').count()===1 && (await by('find-hit').innerText()).includes('Film 9997'))
  setStage('global-dismiss')
  await page.keyboard.press('Escape')
  await page.locator('dialog.finder').waitFor({state:'hidden'})
  const {directoryStart,directoryEnd,directoryRequests}=mediaServer.fixture
  setStage('unified-benchmark')
  await add('emby','Mirror',mediaServer.url+'/emby')
  await by('video').first().waitFor({timeout:30000})
  if (mediaServer.fixture.pages) {
    setStage('directory-page-fallback')
    const pages=mediaServer.fixture.pages.filter(page=>page.server==='emby')
    assert.equal(pages.filter(page=>page.limit>200).length,1)
    assert.equal(pages[1].start,200)
    assert.deepEqual(pages.filter(page=>page.limit===200).map(page=>page.start),
      Array.from({length:50},(_,index)=>index*200))
    assert.equal(await page.locator('.shelf:has([data-rail=unwatched]) h2 small').innerText(),'10000')
    checks.push(stage)
  }
  if (extra) {
    for (const kind of ['emby','jellyfin']) {
      await add(kind,'Archive '+kind,extra.url+'/'+kind)
      await by('video').first().waitFor({timeout:30000})
    }
  }
  const beforeMerge=mediaServer.fixture.directoryRequests
  const extraRequests=extra?.fixture.directoryRequests
  const flushStart=performance.now()
  await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('search_titles',{term:''}))
  const indexFlushMs=Math.round(performance.now()-flushStart)
  const {unifiedMs,phases}=await by('tab-unified').evaluate(async button=>{
    const start=performance.now()
    button.click()
    while (!document.querySelector('[data-rail=movies] [data-testid=video]')) {
      if (performance.now()-start>10000) {
        throw new Error('Unified library did not render')
      }
      await new Promise(requestAnimationFrame)
    }
    await new Promise(requestAnimationFrame)
    const end=performance.now()
    const mark=performance.getEntriesByName('waveflow:library').at(-1)
    const {waitMs,indexMs,ipcMs,decodeMs,groupMs,bytes}=mark.detail
    return {unifiedMs:Math.round(end-start),phases:{waitMs,indexMs,ipcMs,decodeMs,groupMs,bytes,viewMs:Math.round(end-mark.detail.end)}}
  })
  assert.equal(await page.locator('.shelf:has([data-rail=movies]) h2 small').innerText(),'10000')
  assert.equal(await by('video').count(),24)
  assert((await by('poster-facts').first().innerText()).includes(count+' 个片源'))
  if (!process.env.WAVEFLOW_BENCH_SERIES) {
    phases.unsharedBytes=await page.evaluate(async()=>(await window.__TAURI_INTERNALS__.invoke('movie_library')).byteLength)
    assert(phases.bytes<phases.unsharedBytes,'Identical directory entries must share payloads')
  }
  if (process.env.WAVEFLOW_BENCH_SOURCES) {
    phases.progressMs=await benchShelfRefresh()
    setStage('cached-library-tabs')
    phases.tabMs=await page.evaluate(async()=>{
      const prior=performance.getEntriesByName('waveflow:library').at(-1).startTime
      const samples=[]
      for (let round=0;round<3;round++) {
        for (const [tab,rail] of [['home','unwatched'],['unified','movies']]) {
          const start=performance.now()
          document.querySelector('[data-testid="tab-'+tab+'"]').click()
          while (!document.querySelector('[data-rail="'+rail+'"] [data-testid=video]')) {
            if (performance.now()-start>5000) {
              throw new Error('Cached library tab missing: '+tab)
            }
            await new Promise(requestAnimationFrame)
          }
          await new Promise(requestAnimationFrame)
          samples.push(Math.round(performance.now()-start))
        }
      }
      if (performance.getEntriesByName('waveflow:library').at(-1).startTime!==prior) {
        throw new Error('Cached navigation reloaded the library')
      }
      return samples
    })
    checks.push(stage)
  }
  if (process.env.WAVEFLOW_BENCH_REREAD==='1') {
    setStage('same-index-replay')
    phases.reread=await page.evaluate(async sources=>{
      const timings=[]
      let previous
      for (let round=0;round<5;round++) {
        const started=performance.now()
        const bytes=await window.__TAURI_INTERNALS__.invoke('movie_library')
        const received=performance.now()
        const text=new TextDecoder().decode(bytes)
        const [items,waitMs,indexMs]=JSON.parse(text)
        const decoded=performance.now()
        const content=text.slice(0,text.lastIndexOf('],')+1)
        const size=items.reduce((count,row)=>count+(Array.isArray(row)?row[2].length:1),0)
        if (!content || size!==sources*10000 || (previous && previous!==content)) {
          throw new Error('Library changed between reads')
        }
        previous=content
        timings.push({indexMs,ipcMs:Math.round(received-started)-waitMs-indexMs,decodeMs:Math.round(decoded-received)})
      }
      return timings
    },count)
    setStage('same-index-search')
    phases.titleSearchMs=await page.evaluate(async sources=>{
      const timings=[]
      for (let round=0;round<5;round++) {
        const started=performance.now()
        const hits=await window.__TAURI_INTERNALS__.invoke('search_titles',{term:'Film 9999'})
        timings.push(Math.round(performance.now()-started))
        if (hits.length!==sources || new Set(hits.map(hit=>hit.id)).size!==sources || hits.some(hit=>hit.item.name!=='Film 9999')) {
          throw new Error('Expected matching titles from all sources')
        }
      }
      return timings
    },count)
    checks.push('same-index-replay',stage)
  }
  setStage('unified-return')
  await by('expand-movies').click()
  await by('video').nth(24).focus()
  const unifiedTop=await viewport.evaluate(element=>element.scrollTop)
  assert(unifiedTop>0)
  await page.keyboard.press('Enter')
  await by('movie-detail').waitFor()
  const unifiedBackMs=await by('nav-back').evaluate(async (button,top)=>{
    const start=performance.now()
    button.click()
    while (document.querySelector('[data-testid=movie-detail]') || Math.abs(document.querySelector('.cinema').scrollTop-top)>=2) {
      if (performance.now()-start>3000) {
        throw new Error('Unified scroll position not restored')
      }
      await new Promise(requestAnimationFrame)
    }
    await new Promise(requestAnimationFrame)
    return Math.round(performance.now()-start)
  },unifiedTop)
  assert(unifiedBackMs<=500,'unified return: '+unifiedBackMs+'ms')
  if (process.env.WAVEFLOW_BENCH_SOURCES) {
    const settled=process.env.WAVEFLOW_BENCH_MENU==='settled'
    setStage(settled?'settled-source-switch':'cached-source-switch')
    const names=extra?['Large','Archive emby','Mirror','Archive jellyfin']:['Large','Mirror']
    const beforeSwitch=await page.evaluate(()=>performance.getEntriesByName('waveflow:library').at(-1).startTime)
    phases.sourceMs=[]
    phases.menu=settled?'settled':'immediate'
    phases.sourcePhases=[]
    for (let round=0;round<3;round++) {
      for (const name of names) {
        await by('source-menu').click()
        const choice=by('source').filter({hasText:name})
        const sample=await choice.evaluate(async (button,settled)=>{
          if (settled) {
            const animations=button.closest('.popover').getAnimations()
            await Promise.all(animations.map(animation=>animation.finished))
          }
          const started=performance.now()
          let previous=started
          let longestFrame=0

          /** 记录从点击到首张目标卡片绘制期间的最长帧等待。 */
          async function nextFrame() {
            await new Promise(resolve=>requestAnimationFrame(resolve))
            const now=performance.now()
            longestFrame=Math.max(longestFrame,now-previous)
            previous=now
          }

          button.click()
          const clicked=performance.now()
          await Promise.resolve()
          const flushed=performance.now()
          await nextFrame()
          while (!document.querySelector('[data-rail=unwatched] [data-testid=video]') ||
                 document.querySelector('[data-testid=source-menu] .cut')?.textContent!==button.title) {
            if (performance.now()-started>5000) {
              throw new Error('Selected source did not display its home rail')
            }
            await nextFrame()
          }
          const ready=performance.now()
          await nextFrame()
          const end=performance.now()
          const card=document.querySelector('[data-rail=unwatched] [data-testid=video]')
          if (!card || JSON.parse(card.dataset.card)[1]!==localStorage.getItem('lastSource')) {
            throw new Error('First poster belongs to a different source')
          }
          return {
            total:Math.round(end-started),click:Math.round(clicked-started),flush:Math.round(flushed-clicked),
            ready:Math.round(ready-flushed),frame:Math.round(end-ready),longestFrame:Math.round(longestFrame)
          }
        },settled)
        assert.equal(await choice.getAttribute('aria-current'),'true')
        phases.sourceMs.push(sample.total)
        phases.sourcePhases.push(sample)
      }
    }
    assert.equal(await page.evaluate(()=>performance.getEntriesByName('waveflow:library').at(-1).startTime),beforeSwitch)
    checks.push(stage)
  }
  assert.equal(mediaServer.fixture.directoryRequests,beforeMerge)
  assert.equal(extra?.fixture.directoryRequests,extraRequests)
  setStage('remove-mirrors')
  const inactive=extra?['Archive emby','Mirror','Large']:['Large']
  for (const [index,name] of inactive.entries()) {
    await by('source-menu').click()
    await requestSourceRemoval(by('source').filter({hasText:name}))
    await by('confirm-remove').click()
    await until(async()=>await by('source').count()===count-index-1)
  }
  const result={sources:count,total:10000,mounted,readyMs,cardsMs,posterStats,cachedMs,directoryMs:Math.round(directoryEnd-directoryStart),directoryRequests,searchMs,globalMs,indexFlushMs,unifiedMs,phases,unifiedBackMs}
  checks.push(result)
  writeFileSync(new URL('.local/library-bench.json',root),JSON.stringify(result))
  recordLibrarySample(root,result)
  setStage('global-remove')
  await by('source-menu').click()
  await requestSourceRemoval(by('source'))
  await by('confirm-remove').click()
  await by('source').waitFor({state:'detached'})
}
