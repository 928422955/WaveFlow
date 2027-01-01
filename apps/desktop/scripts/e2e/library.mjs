import { assert, spawn, execFileSync, copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync, rm, once, createSocket, basename, dirname, resolve, fileURLToPath, sleep, createServer, serveBuild, chromium, startMediaServer, bufferBenchmark, makeBenchmarkFilm, playbackPerformance, localFirst, largeHome, coldHome, subtitleServer, verifyFiltering, recordLibrarySample, root, fixture, testRoot, sandbox, exe, webPort, webOrigin, checks, errors, chosenPicture, app, browser, page, vite, mediaServer, launchCopy, subtitleFixture, subtitleMock, stage, until, syncWarnings, expectSilentSync, freePort, startRenderer, launch, restartLibrary, by, expectNotice, settings, closeSettings, verifyPanelScroll, assertSingleHighlight, requestSourceRemoval, assertTransportLayout, dropEvent, captureWindow, verifyComposite, preview, snapshot, signal, verify, add, playbackResources, verifyPlaybackResources, benchmarkSwitch, setStage, setMediaServer, setSubtitleFixture } from './runtime.mjs'
import { measureLibrary } from './library-measure.mjs'



/** 记录当前进程工作集，不枚举其他应用。 */
export function memoryMb() {
  const output=execFileSync('powershell.exe',['-NoProfile','-Command','(Get-Process -Id '+app.pid+').WorkingSet64'],{encoding:'utf8',windowsHide:true})
  return Math.round(Number(output.trim())/1024/1024)
}


/** 连续观测已知字幕时间窗和音视频时钟，跳过边界附近的采样误差。 */
export async function endurance() {
  const seconds=Number(process.env.WAVEFLOW_SOAK_SECONDS)
  assert(Number.isInteger(seconds) && seconds>=30 && seconds<=14400)
  await add('local','Soak',fileURLToPath(new URL('.local/soak/',root)))
  await by('video').click()
  await until(async()=> (await snapshot()).position>0.5)
  await until(()=>page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')))
  const deadline=Number(process.env.WAVEFLOW_STOP_EPOCH??0)*1000
  const start=performance.now()
  const metrics={seconds:0,wallSeconds:0,maxClockDrift:0,samples:0,missingAv:0,maxMs:0,over50ms:0,subtitleMismatch:0,shown:0,hidden:0,dropped:0,decoderDropped:0,memoryMb:[],decoder:'',complete:false}
  const report=new URL(webPort===1420?'.local/soak.json':'.local/soak-'+webPort+'.json',root)
  let previous=0
  let advancedAt=Date.now()
  while(metrics.seconds<seconds) {
    assert(!deadline || Date.now()<deadline,'Timeline deadline reached')
    assert(performance.now()-start<(seconds+25)*1000)
    const state=await snapshot()
    assert(state.loaded && !state.failed)
    if(state.position>previous) {
      advancedAt=Date.now()
    }
    assert(Date.now()-advancedAt<5000)
    previous=state.position
    metrics.seconds=state.position
    metrics.wallSeconds=(performance.now()-start)/1000
    metrics.maxClockDrift=Math.max(metrics.maxClockDrift,Math.abs(metrics.wallSeconds-state.position))
    if (metrics.maxClockDrift>3 || state.speed!==1) {
      writeFileSync(report,JSON.stringify(metrics))
      throw new Error('Playback clock diverged from elapsed time')
    }
    metrics.decoder=state.decoder
    metrics.samples++
    metrics.dropped=state.dropped
    metrics.decoderDropped=state.decoderDropped
    if (state.avsync===null) {
      metrics.missingAv++
    } else {
      const ms=Math.abs(state.avsync)*1000
      metrics.maxMs=Math.max(metrics.maxMs,ms)
      if(ms>50) {
        metrics.over50ms++
      }
    }
    const phase=state.position%10
    if(Math.abs(phase-1)>0.35 && Math.abs(phase-6)>0.35) {
      const expected=phase>1 && phase<6
      metrics[expected?'shown':'hidden']++
      if(expected!==state.subtitleVisible) {
        metrics.subtitleMismatch++
      }
    }
    if(metrics.samples%60===1) {
      assert.equal(await by('player').getAttribute('data-loaded'),'true')
      assert(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')))
      const uiTime=await by('seek').inputValue()
      assert(Math.abs(Number(uiTime)-state.position)<2)
      metrics.memoryMb.push(memoryMb())
      writeFileSync(report,JSON.stringify(metrics))
    }
    await sleep(480)
  }
  metrics.memoryMb.push(memoryMb())
  writeFileSync(report,JSON.stringify(metrics))
  checks.push(metrics)
  assert.equal(metrics.subtitleMismatch,0)
  assert(metrics.missingAv<metrics.samples/10 && metrics.shown>0 && metrics.hidden>0)
  assert(metrics.over50ms<metrics.samples/100)
  await page.keyboard.press('Shift')
  await by('back').click()
  await by('player').waitFor({state:'detached'})
  assert.equal((await snapshot()).loaded,false)
  metrics.complete=true
  writeFileSync(report,JSON.stringify(metrics))
}


/** 用真实窗口和独立素材核对画板尺寸，交互断言不依赖截图。 */
export async function designReview() {
  setMediaServer(await startMediaServer())
  const session=await page.context().newCDPSession(page)
  await session.send('Emulation.setDeviceMetricsOverride',{width:1200,height:800,deviceScaleFactor:1,mobile:false})
  await add('fn','飞牛影视',mediaServer.url+'/')
  await by('shortcut-catalog').waitFor()
  await page.mouse.move(4,4)
  await until(async()=>await page.locator('.resume img').count()===3 && await page.locator('.poster img').count()>=7)
  const dimensions=await page.evaluate(()=>['.library-nav','.topbar','.resume .cover','.shortcuts .cover','.poster .cover'].map(selector=>{
    const {x:left,y:top,width,height}=document.querySelector(selector).getBoundingClientRect()
    return [left,top,width,height].map(Math.round)
  }))
  checks.push({dimensions})
  assert(Math.abs(dimensions[2][2]-360)<10)
  assert(Math.abs(dimensions[4][2]-120)<5)
  await preview('v3-home')
  await by('tab-movies').click()
  await until(async()=>await page.locator('.poster img').count()>=10)
  assert.equal(await page.locator('.poster').evaluate(element=>getComputedStyle(element).gridTemplateColumns.split(' ').length),5)
  await preview('v3-grid')
  await by('tab-genres').click()
  await page.locator('.genres img').first().waitFor()
  await preview('v3-genres')
  await by('tab-shows').click()
  await by('folder').click()
  await by('episode-title').waitFor()
  await until(async()=>await page.locator('.details img,.wide img').count()===6)
  assert.match(await by('episode-title').innerText(),/永生/)
  await preview('v3-series')
  await session.detach()
}


/** 模拟外端回退断点，按 WebView 帧时钟计到首页可见，不允许重新拉目录或重建统一片库。 */
export async function benchShelfRefresh() {
  setStage('library-progress')
  const server=mediaServer.fixture
  const requests=server.directoryRequests
  const samples=[]
  const stamp=Date.now()
  for (const [round,position] of [18,9,18,9,18].entries()) {
    server.resumeShelf={reads:0,items:[{
      Id:'film5',Type:'Movie',Name:'Film 9994',RunTimeTicks:300000000,
      UserData:{MediaSourceId:'stream-A',PlaybackPositionTicks:position*10000000,Played:false,
        LastPlayedDate:new Date(stamp+round*1000).toISOString()}
    }]}
    const elapsed=await page.evaluate(async remaining=>{
      const prior=performance.getEntriesByName('waveflow:library').at(-1)?.startTime
      const start=performance.now()
      window.dispatchEvent(new Event('focus'))
      while (performance.now()-start<5000) {
        await new Promise(requestAnimationFrame)
        const card=[...document.querySelectorAll('[data-testid="continue"]')].find(entry=>entry.innerText.includes('Film 9994'))
        if (card?.innerText.includes(remaining)) {
          await new Promise(requestAnimationFrame)
          if (performance.getEntriesByName('waveflow:library').at(-1)?.startTime!==prior) {
            throw new Error('Unexpected library reload')
          }
          return Math.round(performance.now()-start)
        }
      }
      throw new Error('Progress card did not refresh')

    },position===18?'00:12':'00:21')
    assert(server.resumeShelf.reads>0)
    samples.push(elapsed)
  }
  assert.equal(server.directoryRequests,requests)
  checks.push(stage)
  return samples
}


/** 四源时增加一台独立回环服务，异常时也回收端口。 */
export async function libraryBench() {
  const count=Number(process.env.WAVEFLOW_BENCH_SOURCES??2)
  assert([1,2,4].includes(count))
  const extra=count===4?await startMediaServer():undefined
  try {
    if (extra && process.env.WAVEFLOW_BENCH_VARIETY) {
      await measureDistribution(extra,Number(process.env.WAVEFLOW_BENCH_VARIETY))
      return
    }
    await measureLibrary(count,extra)
  } finally {
    extra?.close()
  }
}


/** 四源各一万条，按同一组编号交叠比例核对归组数、首张图、主线程停顿和小窗连续性。 */
export async function measureDistribution(extra,shared) {
  assert([0,5000,10000].includes(shared))
  setStage('distribution-'+shared)
  setMediaServer(await startMediaServer())
  extra.fixture.archive=true
  for (const [server,kind,name] of [[mediaServer,'fn','Large'],[mediaServer,'emby','Mirror'],[extra,'emby','Archive'],[extra,'jellyfin','Last']]) {
    await add(kind,name,server.url+'/'+(kind==='fn'?'':kind))
    await by('video').first().waitFor({timeout:30000})
  }
  await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('search_titles',{term:''}))
  const requests=[mediaServer,extra].map(server=>server.fixture.directoryRequests)
  const total=40000-3*shared
  const cold=await measureUnified()
  assert.equal(await page.locator('.shelf:has([data-rail=movies]) h2 small').innerText(),String(total))
  assert.equal(cold.mounted,24)
  assert.equal(cold.cached,false)
  if (process.env.WAVEFLOW_BENCH_SERIES==='before') {
    checks.push({shared,total,cold})
    writeFileSync(new URL('.local/distribution-before-'+shared+'.json',root),JSON.stringify({shared,total,cold}))
    return
  }
  await by('tab-home').click()
  await by('video').first().waitFor()
  await by('search').fill('Film 9999')
  await until(async()=>await by('video').count()===1)
  await by('video').click()
  await by('detail-play').click()
  await until(async()=> (await snapshot()).position>0.25)
  await by('mini-window').click()
  await by('movie-detail').waitFor()
  await by('nav-back').click()
  await by('search').fill('')
  const before=await snapshot()
  const warm=await measureUnified()
  assert.equal(warm.cached,true)
  assert.equal(warm.mounted,24)
  await page.locator('[data-rail=movies] [data-testid=video]').first().click()
  await by('movie-detail').waitFor()
  await by('nav-back').click()
  for (const name of ['Large','Mirror','Archive','Last']) {
    await by('source-menu').click()
    await by('source').filter({hasText:name}).click()
    await page.locator('[data-rail=unwatched]').waitFor()
  }
  await by('tab-unified').click()
  await page.locator('[data-rail=movies]').waitFor()
  assert.deepEqual([mediaServer,extra].map(server=>server.fixture.directoryRequests),requests)
  await until(async()=> (await snapshot()).position>before.position+0.5)
  const pip=await until(()=>browser.contexts().flatMap(context=>context.pages()).find(tab=>tab!==page && tab.url().includes('pip')))
  if (shared===0) {
    setStage('pip-remove-other')
    await by('source-menu').click()
    await by('source').filter({hasText:'Large'}).click()
    await page.locator('[data-rail=unwatched]').waitFor()
    await by('source-menu').click()
    await requestSourceRemoval(by('source').filter({hasText:'Large'}))
    await by('confirm-remove').click()
    await until(async()=>await by('source').count()===3)
    await pip.getByTestId('pip-toggle').click({timeout:5000})
    await until(async()=> (await snapshot()).paused,3000)
    setStage('pip-remove-owner')
    await by('source-menu').click()
    await requestSourceRemoval(by('source').filter({hasText:'Last'}))
    await by('confirm-remove').click()
    await until(async()=>await by('source').count()===2)
    await until(async()=>!(await snapshot()).loaded)
    assert(!await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('plugin:window|is_visible',{label:'pip'})))
  } else {
    await pip.getByTestId('pip-close').click({timeout:5000})
    await until(async()=>!(await snapshot()).loaded)
    await page.locator('[data-rail=movies]').waitFor()
  }
  const result={shared,total,cold,warm}
  checks.push(result)
  writeFileSync(new URL('.local/distribution-'+shared+'.json',root),JSON.stringify(result))
}


/** 以点击为起点，区分本次读取和之前缓存的计时标记，热缓存不沿用历史耗时。 */
export async function measureUnified() {
  return by('tab-unified').evaluate(async button=>{
    const start=performance.now()
    let last=start
    let longest=0
    let ready=0
    button.click()
    while (performance.now()-start<15000) {
      await new Promise(requestAnimationFrame)
      const now=performance.now()
      longest=Math.max(longest,now-last)
      last=now
      const cards=document.querySelectorAll('[data-rail=movies] [data-testid=video]')
      if (!cards.length) {
        continue
      }
      ready ||= now-start
      if (![...cards].some(card=>card.querySelector('img')?.naturalWidth)) {
        continue
      }
      const {waitMs,indexMs,ipcMs,decodeMs,groupMs,mapMs,bytes,end}=performance.getEntriesByName('waveflow:library').at(-1).detail
      const cached=end<start
      return {cached,...(cached?{}:{waitMs,indexMs,ipcMs,decodeMs,groupMs,mapMs,bytes}),mounted:cards.length,readyMs:Math.round(ready),
        firstImageMs:Math.round(now-start),longestFrameMs:Math.round(longest),viewMs:Math.round(start+ready-Math.max(start,end))}
    }
    throw new Error('No unified poster')
  })
}
