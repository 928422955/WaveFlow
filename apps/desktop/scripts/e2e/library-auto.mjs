import { assert, spawn, execFileSync, copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync, rm, once, createSocket, basename, dirname, resolve, fileURLToPath, sleep, createServer, serveBuild, chromium, startMediaServer, bufferBenchmark, makeBenchmarkFilm, playbackPerformance, localFirst, largeHome, coldHome, subtitleServer, verifyFiltering, recordLibrarySample, root, fixture, testRoot, sandbox, exe, webPort, webOrigin, checks, errors, chosenPicture, app, browser, page, vite, mediaServer, launchCopy, subtitleFixture, subtitleMock, stage, until, syncWarnings, expectSilentSync, freePort, startRenderer, launch, restartLibrary, by, expectNotice, settings, closeSettings, verifyPanelScroll, assertSingleHighlight, requestSourceRemoval, assertTransportLayout, dropEvent, captureWindow, verifyComposite, preview, snapshot, signal, verify, add, playbackResources, verifyPlaybackResources, benchmarkSwitch, setStage, setMediaServer, setSubtitleFixture } from './runtime.mjs'
import { audioFixtures, followTaiwanAudio } from './editions.mjs'



/** 匹配特别篇只用同剧的明确标题，不让重复标题、缺季或不同集序跳到错误影片。 */
export async function specialEditions() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  server.movieGroups=true
  for (const kind of ['emby','jellyfin']) {
    await add(kind,kind,mediaServer.url+'/'+kind)
    await by('video').waitFor()
  }
  for (const mode of ['absent','duplicate','reordered']) {
    setStage('special-'+mode)
    server.specials=mode
    await page.reload()
    await by('video').waitFor()
    await by('tab-unified').click()
    await by('folder').click()
    await by('show-copy').waitFor()
    await by('season').click()
    await by('season-season:show:season0').click()
    await by('episode-title').filter({hasText:'Origin'}).waitFor()
    await by('show-copy').click()
    await by('show-copy-menu').getByRole('option').filter({hasText:'emby'}).click()
    if (mode==='reordered') {
      await until(async()=> (await by('show-copy').innerText()).includes('emby'))
      await by('episode-title').filter({hasText:'#02 · Origin'}).waitFor()
      await by('nav-back').click()
    } else {
      await by('special-mismatch').waitFor({timeout:2500})
    }
    await by('episode-title').filter({hasText:'#01 · Origin'}).waitFor()
    assert.match(await by('show-copy').innerText(),/jellyfin/)
    assert.equal(server.playbackInfo.length,0)
    assert.equal(server.reports.length,0)
    checks.push(stage)
  }
}


/** 推进真实界面的定时任务，验证静默检查、关闭取消、不同来源隔离和前后导航。 */
export async function automaticLibrary() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  await page.clock.install()
  const automatic=by('auto-library')
  setStage('auto-season-default')
  await add('emby','Shows',mediaServer.url+'/emby')
  await by('folder').click()
  await by('season').waitFor()
  await by('nav-back').click()
  await by('folder').waitFor()
  const batch={calls:[],events:[],active:0,peak:0,cancelled:0,added:true,remote:true}
  server.seasonBatch=batch
  await page.clock.fastForward(31000)
  assert.deepEqual(batch.calls,[])
  await settings('sources')
  await automatic.waitFor({timeout:3500})
  assert.equal(await automatic.isChecked(),false)
  await automatic.check()
  await closeSettings()
  checks.push(stage)
  setStage('auto-season-new')
  await page.clock.fastForward(31000)
  await by('folder').filter({hasText:'更新 1 集'}).waitFor()
  const startedElsewhere=by('continue').filter({hasText:'Delta'})
  await startedElsewhere.waitFor({timeout:3000})
  assert.match(await startedElsewhere.innerText(),/00:19/)
  assert.equal(await by('season-status').count(),0)
  await by('nav-forward').click()
  await by('new-episode').waitFor()
  assert.deepEqual(batch.calls,['season1'])
  await by('nav-back').click()
  await page.clock.fastForward(60000)
  assert.equal(batch.calls.length,1)
  checks.push(stage)
  setStage('auto-dav-consent')
  await add('dav','Archive',mediaServer.url+'/archive/')
  await by('folder').waitFor()
  assert.equal(await automatic.count(),0)
  await by('mode').click()
  await by('start-scan').click()
  await by('episodes').click()
  await by('season').waitFor()
  const before=server.davFolders
  await settings('sources')
  assert.equal(await automatic.isChecked(),false)
  await automatic.check()
  server.delayDav=true
  await page.clock.fastForward(31000)
  await until(()=>server.releaseDav)
  assert.equal(await by('cancel-scan').count(),0)
  await automatic.uncheck()
  await until(()=>server.davCancelled===1,3000)
  server.delayDav=false
  server.releaseDav()
  assert.equal(await by('video').count(),2)
  checks.push(stage)
  setStage('auto-dav-refresh')
  server.extraEpisode=true
  await automatic.check()
  await closeSettings()
  await page.clock.fastForward(31000)
  await by('new-episode').waitFor()
  assert.equal(await by('video').count(),3)
  assert.equal(server.davFolders,before+4)
  assert.equal(server.davVideos,0)
  await by('nav-back').click()
  await by('episodes').click()
  await by('season').waitFor()
  assert.equal(await by('video').count(),3)
  assert.equal(server.davFolders,before+4)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  setStage('auto-local-new')
  const folder=new URL('.local/auto-library-'+process.pid+'-'+Date.now()+'/',root)
  const first=new URL('Coast.S01E01.mkv',folder)
  const second=new URL('Coast.S01E02.mkv',folder)
  mkdirSync(folder)
  try {
    writeFileSync(first,'',{flag:'wx'})
    await add('local','Disk',fileURLToPath(folder))
    await by('video').waitFor()
    await by('mode').click()
    await by('episodes').click()
    await by('season').waitFor()
    await settings('sources')
    assert.equal(await automatic.isChecked(),false)
    await automatic.check()
    await closeSettings()
    writeFileSync(second,'',{flag:'wx'})
    await page.clock.fastForward(31000)
    await by('new-episode').waitFor()
    assert.equal(await by('video').count(),2)
    await by('nav-back').click()
    await by('folder').filter({hasText:'更新 1 集'}).waitFor()
    await by('nav-forward').click()
    await by('new-episode').waitFor()
    assert.equal(await by('video').count(),2)
    assert.equal(server.davFolders,before+4)
  } finally {
    rmSync(second,{force:true})
    rmSync(first,{force:true})
    rmdirSync(folder)
  }
  checks.push(stage)
}


/** 注入大量已浏览季的基线，检查失败后自动重试且不产生重复提醒。 */
export async function automaticSeasonRetry() {
  setMediaServer(await startMediaServer())
  const batch={calls:[],events:[],active:0,peak:0,cancelled:0,added:true,invalid:'season17',many:true}
  mediaServer.fixture.seasonBatch=batch
  await add('fn','Shows',mediaServer.url+'/')
  await by('folder').waitFor()
  const count=48
  const schedule=await page.evaluate(async count=>{
    const [source]=await window.__TAURI_INTERNALS__.invoke('sources')
    const rows=Array.from({length:count},(_,index)=>['series:show',index+1,[1],[],'season:show:season'+(index+1)])
    localStorage.setItem(JSON.stringify(['episodeUpdates',source.id]),JSON.stringify(rows))
    return JSON.stringify(['libraryRefresh',source.id])
  },count)
  await page.reload()
  await by('folder').waitFor()
  await page.clock.install()
  await settings('sources')
  await by('auto-library').check()
  await closeSettings()
  setStage('auto-batch-partial')
  const start=performance.now()
  await page.clock.fastForward(31000)
  const remaining=()=>page.evaluate(key=>Number(localStorage.getItem(key))-Date.now(),schedule)
  await until(async()=> (await remaining())>0)
  const elapsed=Math.round(performance.now()-start)
  assert.equal(batch.peak,2)
  assert.equal(new Set(batch.calls).size,count)
  assert.equal(batch.calls.length,count)
  assert.equal(await by('season-status').count(),0)
  assert.equal(await by('offline-source').count(),0)
  assert((await remaining())<=1800000)
  await by('folder').filter({hasText:'更新 47 集'}).waitFor()
  checks.push({stage,count,elapsed,peak:batch.peak})
  setStage('auto-batch-retry')
  batch.invalid=null
  await page.clock.fastForward(1801000)
  await until(async()=> (await remaining())>21000000)
  await by('folder').filter({hasText:'更新 48 集'}).waitFor()
  assert.deepEqual(batch.calls.slice(count),['season17'])
  assert.equal(mediaServer.fixture.reports.length,0)
  assert.equal(await by('season-status').count(),0)
  checks.push(stage)
}


/** 批量检查只覆盖已打开的三季；故障、取消和播放都不能留下后台请求。 */
export async function seasonCheck() {
  setMediaServer(await startMediaServer())
  const fixture=mediaServer.fixture
  await add('http','Direct',mediaServer.url+'/network.mkv')
  await by('video').waitFor()
  await add('emby','Library',mediaServer.url+'/emby')
  await by('folder').waitFor()
  assert.equal(await by('check-seasons').count(),0)
  await by('folder').click()
  await by('season').waitFor()
  for (const number of [2,3]) {
    await by('season').click()
    await by('season-season:show:season'+number).click()
    await until(async()=>await by('season').getAttribute('data-value')==='season:show:season'+number)
    await by('video').first().waitFor()
  }
  const batch={calls:[],events:[],active:0,peak:0,cancelled:0,added:true,invalid:'season2'}
  fixture.seasonBatch=batch
  await page.reload()
  await by('tab-shows').click()
  await by('folder').waitFor()
  assert.deepEqual(batch.calls,[])
  setStage('batch-switch')
  batch.hold=true
  await by('source-menu').click()
  await by('check-seasons').click()
  await until(()=>batch.active===2)
  await by('source-menu').click()
  await by('source').filter({hasText:'Direct'}).click()
  await by('video').waitFor()
  await until(()=>batch.cancelled===2)
  assert.equal(batch.active,0)
  assert.equal(batch.calls.length,2)
  assert.equal(await by('season-status').count(),0)
  await by('source-menu').click()
  await by('source').filter({hasText:'Library'}).click()
  await by('tab-shows').click()
  await by('folder').waitFor()
  checks.push(stage)
  setStage('batch-reload-start')
  await by('source-menu').click()
  await by('check-seasons').click()
  await until(()=>batch.active===2)
  setStage('batch-reload')
  batch.events.push(['reload',Math.round(performance.now())])
  await page.reload()
  await by('tab-shows').click()
  await by('folder').waitFor()
  await until(()=>batch.cancelled===4,3000)
  assert.equal(batch.active,0)
  assert.equal(batch.calls.length,4)
  assert.equal(await by('season-status').count(),0)
  batch.calls=[]
  batch.hold=false
  checks.push(stage)
  setStage('batch-partial')
  await by('source-menu').click()
  await by('check-seasons').click()
  await by('season-status').filter({hasText:'1 季检查失败'}).waitFor()
  assert.equal(batch.peak,2)
  assert.deepEqual([...batch.calls].sort(),['season1','season2','season3'])
  await by('folder').filter({hasText:'更新 1 集'}).click()
  await by('new-episode').waitFor()
  assert.equal(await by('video').count(),3)
  assert.equal(batch.calls.length,3)
  await by('read-episodes').click()
  checks.push(stage)
  setStage('batch-repeat')
  batch.invalid=null
  await by('source-menu').click()
  await by('check-seasons').click()
  await by('season-status').filter({hasText:'暂无新集'}).waitFor()
  assert.equal(await by('new-episode').count(),0)
  checks.push(stage)
  batch.hold=true
  for (const mode of ['cancel','play']) {
    setStage('batch-'+mode)
    const before=batch.calls.length
    const cancelled=batch.cancelled
    await by('source-menu').click()
    await by('check-seasons').click()
    await until(()=>batch.active===2)
    if (mode==='cancel') {
      await by('season-status').click()
    } else {
      await by('video').first().locator('.cover').click()
      await until(async()=> (await snapshot()).position>0.25)
    }
    await until(()=>batch.cancelled===cancelled+2)
    assert.equal(batch.active,0)
    assert.equal(batch.calls.length,before+2)
    assert.equal(await by('season-status').count(),0)
    checks.push(stage)
  }
  await by('back').click()
  setStage('batch-offline')
  fixture.offline=true
  await by('source-menu').click()
  await by('check-seasons').click()
  await by('offline-source').waitFor()
  assert.equal(await by('season-status').count(),0)
  assert.equal(await by('video').count(),3)
  checks.push(stage)
}


/** 弱网首段超时或服务端登录过期，不允许污染当前集，切到下一集时才处理恢复。 */
export async function prefetchRecovery() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  await page.evaluate(()=>{
    localStorage.setItem('preloadOpening','on')
    localStorage.setItem('autoplay','on')
  })
  await add('fn','Shows',mediaServer.url+'/')
  await by('folder').click()
  for (const mode of ['timeout','expired']) {
    setStage('prefetch-'+mode)
    server.openingRanges=[]
    server.holdOpening=true
    server.openingCancelled=false
    const reports=server.reports.length
    await by('video').first().locator('.cover').click()
    await until(async()=> (await snapshot()).position>0.4)
    assert.deepEqual(server.openingRanges,[])
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await by('up-next').waitFor()
    await until(()=>server.openingRanges.length===1)
    if (mode==='timeout') {
      await until(()=>server.openingCancelled,4000)
    } else {
      server.expired=true
    }
    assert.equal(await by('playback-issue').count(),0)
    assert(!server.reports.slice(reports).some(item=>item.ItemId==='ep2'))
    setStage('prefetch-'+mode+'-switch')
    await by('up-next').getByRole('button').first().click()
    if (mode==='expired') {
      setStage('prefetch-expired-renew')
      await by('playback-login').waitFor({timeout:4500})
      await by('playback-login').click()
      await by('username').fill('demo')
      await by('password').fill('fixture')
      await by('save').click()
      await by('playback-issue').waitFor({state:'detached'})
    }
    await until(async()=> (await page.locator('.player header strong').innerText()).includes('Alpha') && (await snapshot()).position>0.4 && !(await snapshot()).ended)
    await until(()=>server.reports.slice(reports).some(item=>item.ItemId==='ep2' && item.path.endsWith('/Playing')))
    assert.equal(server.reports.slice(reports).filter(item=>item.ItemId==='ep2' && item.path.endsWith('/Playing')).length,1)
    assert.equal(server.openingRanges.filter(([range])=>range==='bytes=0-1048575').length,1)
    await page.mouse.move(4,4)
    await by('back').click()
    await by('video').first().waitFor()
    checks.push(stage)
  }
}


/** 在同一片源交替测量普通切集和已预取的切集，结束点为新集时钟开始前进。 */
export async function benchmarkNext() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  const mode=process.env.WAVEFLOW_BENCH_NEXT
  if (['season','limited','fallback'].includes(mode)) {
    if (mode!=='season') {
      const folder=audioFixtures(mode==='fallback')
      server.limitedLink={delay:55,overlaps:0,active:new Map(),files:new Map([
        ['/Videos/ep2/stream',new URL('Port.S01E01.mkv',folder)],
        ['/Videos/ep3/stream',new URL('Port.S02E01.mkv',folder)]
      ])}
    }
    await page.evaluate(()=>localStorage.setItem('preloadOpening','on'))
    await nextSeasonOpening(server)
    return
  }
  const opening=process.env.WAVEFLOW_BENCH_NEXT==='opening'
  const delayedStream=opening || process.env.WAVEFLOW_BENCH_NEXT==='stream'
  server.nextLatency=delayedStream?0:300
  server.nextStreamLatency=delayedStream?300:0
  await add('fn','Next',mediaServer.url+'/')
  await by('folder').click()
  const cold=[]
  const prepared=[]
  for (const prefetch of [false,true,true,false,false,true]) {
    const run=(prefetch?'prepared-next-':'cold-next-')+(cold.length+prepared.length+1)
    setStage(run+'-start')
    const before=server.playbackInfo.length
    const streams=server.streams.length
    const reports=server.reports.length
    if (opening) {
      server.openingRanges=[]
    }
    await page.evaluate(enabled=>localStorage.setItem('autoplay',enabled?'on':'off'),opening || prefetch)
    if (opening) {
      await settings('playback')
      if (!cold.length && !prepared.length) {
        assert(!await by('preload-opening').isChecked())
      }
      await by('preload-opening').setChecked(prefetch)
      await closeSettings()
    }
    await by('video').first().locator('.cover').click()
    await until(async()=> (await snapshot()).position>0.3)
    if (opening) {
      assert.deepEqual(server.openingRanges,[])
    }
    setStage(run+'-finish')
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await until(async()=> (await snapshot()).ended)
    if (prefetch || opening) {
      await by('up-next').waitFor()
    }
    await sleep(server.nextLatency+(opening?server.nextStreamLatency:0)+180)
    setStage(run+'-switch')
    const requests=()=>server.playbackInfo.slice(before).filter(path=>path==='/Items/ep2/PlaybackInfo').length
    if (!opening) {
      assert.equal(requests(),Number(prefetch))
    }
    if (opening && prefetch) {
      assert.deepEqual(server.openingRanges,[['bytes=0-1048575',undefined]])
    } else {
      assert(!server.streams.slice(streams).includes('/Videos/ep2/stream'))
    }
    assert(!server.reports.slice(reports).some(event=>event.ItemId==='ep2'))
    const elapsed=await by('queue-next').evaluate(async button=>{
      const start=performance.now()
      button.click()
      while (performance.now()-start<5000) {
        await new Promise(requestAnimationFrame)
        if (!document.querySelector('.player header strong')?.textContent.includes('Alpha')) {
          continue
        }
        const snap=await window.__TAURI_INTERNALS__.invoke('snapshot')
        if (snap.loaded && !snap.ended && !snap.paused && snap.position>0 && snap.position<3) {
          return Math.round(performance.now()-start)
        }
      }
      throw Error('Next episode timeout')
    })
    if (opening && prefetch) {
      await until(()=>server.openingRanges.length>1)
      assert.match(server.openingRanges[1][0],/^bytes=1048576-/)
      assert.equal(server.openingRanges[1][1],'"opening"')
    }
    if (!opening) {
      assert.equal(requests(),1)
    }
    assert(server.streams.slice(streams).includes('/Videos/ep2/stream'))
    const timings=prefetch?prepared:cold
    timings.push(elapsed)
    setStage(run+'-clock')
    await until(async()=> (await snapshot()).position>0.6)
    setStage(run+'-stop')
    await by('back').click()
    await until(()=>server.reports.slice(reports).some(event=>event.ItemId==='ep2' && event.path.endsWith('/Stopped')))
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('clear_history'))
    server.remote=0
  }
  checks.push({descriptionDelayMs:server.nextLatency,streamDelayMs:server.nextStreamLatency,coldMs:cold,preparedMs:prepared})
  if (opening) {
    server.holdOpening=true
    for (const mode of ['cancel','immediate']) {
      setStage('opening-'+mode)
      server.openingRanges=[]
      server.openingCancelled=false
      await by('video').first().locator('.cover').click()
      await until(async()=> (await snapshot()).position>0.6)
      assert.deepEqual(server.openingRanges,[])
      await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
      await by('up-next').waitFor()
      await until(()=>server.openingRanges.length===1)
      const started=performance.now()
      await by(mode==='cancel'?'cancel-next':'queue-next').click()
      await until(()=>server.openingCancelled,1800)
      if (mode==='immediate') {
        await until(async()=>server.openingRanges.length>1 && (await snapshot()).position>0.3 && !(await snapshot()).ended)
        assert([undefined,'bytes=0-'].includes(server.openingRanges[1][0]))
        assert.equal(server.openingRanges[1][1],undefined)
        const switchMs=Math.round(performance.now()-started)
        assert(switchMs<2500)
        checks.push({switchMs})
      }
      await by('back').click()
      checks.push(stage)
    }
    setStage('opening-no-validator')
    server.openingRanges=[]
    server.holdOpening=false
    server.noOpeningTag=true
    await by('video').first().locator('.cover').click()
    await until(async()=> (await snapshot()).position>0.4)
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await by('up-next').waitFor()
    await until(()=>server.openingRanges.length===1)
    await sleep(server.nextStreamLatency+180)
    await by('queue-next').click()
    await until(async()=>server.openingRanges.length>1 && (await snapshot()).position>0.6 && !(await snapshot()).ended)
    assert.equal(server.openingRanges[0][0],'bytes=0-1048575')
    assert([undefined,'bytes=0-'].includes(server.openingRanges[1][0]))
    assert.equal(server.openingRanges[1][1],undefined)
    await by('back').click()
    checks.push(stage)
    setStage('opening-replaced')
    server.openingRanges=[]
    server.noOpeningTag=false
    server.replaceOpening=true
    server.remote=0
    const requests=server.playbackInfo.length
    await by('video').first().locator('.cover').click()
    await until(async()=> (await snapshot()).position>0.4)
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await by('up-next').waitFor()
    await until(()=>server.openingRanges.length===1)
    await sleep(server.nextStreamLatency+180)
    await by('queue-next').click()
    await until(()=>server.playbackInfo.slice(requests).filter(path=>path==='/Items/ep2/PlaybackInfo').length===2)
    await until(()=>server.openingRanges.length>1)
    assert.equal(server.openingRanges[1][1],'"opening"')
    setStage('opening-replaced-fresh-stream')
    await until(()=>server.openingRanges.slice(2).some(([range,tag])=>[undefined,'bytes=0-'].includes(range) && !tag))
    await until(async()=>{
      const state=await snapshot()
      return state.loaded && !state.ended && state.position>2 && state.position<25
    })
    await by('back').click()
    server.replaceOpening=false
    checks.push('opening-replaced')
    await nextSeasonOpening(server)
  }
}


/** 从第一季末集等到倒计时结束，核对跨季衔接的实际请求和播放上报。 */
export async function nextSeasonOpening(server) {
  setStage('season-start')
  server.openingRanges=[]
  server.openingPath='/Videos/ep3/stream'
  server.noOpeningTag=false
  server.nextStreamLatency=0
  server.remote=0
  const reports=server.reports.length
  await add('emby','Seasons',mediaServer.url+'/emby')
  await by('folder').click()
  await by('video').filter({hasText:'Alpha'}).locator('.cover').click()
  await until(async()=> (await snapshot()).position>0.4)
  setStage('season-queue')
  await until(async()=>await by('queue-next').isEnabled())
  if (server.limitedLink) {
    setStage('season-limited-audio')
    await followTaiwanAudio()
    await until(async()=> (await snapshot()).position>2)
    assert(server.limitedLink.active.get('/Videos/ep2/stream')>0,'Expected current stream to remain active')
    assert(!server.streams.includes('/Videos/ep3/stream'))
  }
  assert.deepEqual(server.openingRanges,[])
  await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
  setStage('season-countdown')
  await by('up-next').waitFor()
  setStage('season-prime')
  await until(()=>server.openingRanges.length===1)
  assert.deepEqual(server.openingRanges,[['bytes=0-1048575',undefined]])
  assert(!server.reports.slice(reports).some(event=>event.ItemId==='ep3'))
  setStage('season-autoplay')
  if (server.limitedLink) {
    setStage('season-limited-first-clock')
    const playing=await until(async()=>{
      if (!(await page.locator('.player header strong').innerText()).includes('Horizon')) {
        return
      }
      const state=await snapshot()
      return state.loaded && !state.ended && !state.paused && state.position>0 && state.position<4 && state
    })
    const selected=playing.tracks.find(track=>track.kind==='audio' && track.selected)
    const fallback=process.env.WAVEFLOW_BENCH_NEXT==='fallback'
    assert.equal(selected?.id,fallback?1:3)
    assert.equal(selected.title,fallback?'陆配普通话':'台灣國語')
    assert.equal(server.limitedLink.overlaps,0)
    checks.push({stage,position:playing.position,track:selected.id,fallback,overlaps:server.limitedLink.overlaps})
  }
  await until(async()=> (await page.locator('.player header strong').innerText()).includes('Horizon') && (await snapshot()).position>0.5)
  await until(()=>server.openingRanges.length>1)
  assert.match(server.openingRanges[1][0],/^bytes=1048576-/)
  assert.equal(server.openingRanges[1][1],'"opening"')
  setStage('season-report')
  await until(()=>server.reports.slice(reports).some(event=>event.ItemId==='ep3' && event.path.endsWith('/Playing')))
  await by('back').click()
  checks.push('opening-next-season')
}
