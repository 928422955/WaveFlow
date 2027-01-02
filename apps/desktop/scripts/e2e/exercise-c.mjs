import { assert, spawn, execFileSync, copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync, rm, once, createSocket, basename, dirname, resolve, fileURLToPath, sleep, createServer, serveBuild, chromium, startMediaServer, bufferBenchmark, makeBenchmarkFilm, playbackPerformance, localFirst, largeHome, coldHome, subtitleServer, verifyFiltering, recordLibrarySample, root, fixture, testRoot, sandbox, exe, webPort, webOrigin, checks, errors, chosenPicture, app, browser, page, vite, mediaServer, launchCopy, subtitleFixture, subtitleMock, stage, until, syncWarnings, expectSilentSync, freePort, startRenderer, launch, restartLibrary, by, expectNotice, settings, closeSettings, verifyPanelScroll, assertSingleHighlight, requestSourceRemoval, assertTransportLayout, dropEvent, captureWindow, verifyComposite, preview, snapshot, signal, verify, add, playbackResources, verifyPlaybackResources, benchmarkSwitch, setStage, setMediaServer, setSubtitleFixture } from './runtime.mjs'
import { subtitlePresets, subtitleWorkspace } from './subtitles.mjs'
import { endurance, designReview, libraryBench } from './library.mjs'
import { networkPlayback } from './sync.mjs'
import { posterStack, automaticSubtitles, communityPlayback, publicSubtitles, checkNextHint, mediaEcosystem } from './ecosystem.mjs'

export async function runPhaseC() {
  if (process.env.WAVEFLOW_LOCAL_FIRST==='cold') {
    setMediaServer(await startMediaServer())
    await verify('cold-home',()=>coldHome({page,by,add,until,server:mediaServer,checks}))
    return true
  }
  if (process.env.WAVEFLOW_LOCAL_FIRST==='large') {
    setMediaServer(await startMediaServer())
    await verify('large-home',()=>largeHome({by,add,until,server:mediaServer,checks,restartLibrary}))
    return true
  }
  if (process.env.WAVEFLOW_LOCAL_FIRST==='1') {
    setMediaServer(await startMediaServer())
    await verify('local-first',()=>localFirst({page,by,add,until,server:mediaServer,checks,restartLibrary}))
    return true
  }
  if (process.env.WAVEFLOW_OFFLINE==='1') {
    setMediaServer(await startMediaServer())
    mediaServer.fixture.brokenShowPoster=true
    await add('fn','Offline',mediaServer.url+'/')
    await by('video').waitFor()
    await until(()=>by('video').locator('img').first().evaluate(image=>image.naturalWidth>0))
    setStage('missing-poster-fallback')
    await until(()=>mediaServer.fixture.showPosterFailed)
    await by('folder').locator('.contour').waitFor()
    assert.match(await by('folder').locator('.poster-name').innerText(),/雾港来信/)
    mediaServer.fixture.brokenShowPoster=false
    checks.push(stage)
    setStage('offline-snapshot')
    mediaServer.fixture.offline=true
    await page.reload()
    await by('offline-source').waitFor()
    await by('video').waitFor()
    await until(()=>by('video').locator('img').first().evaluate(image=>image.naturalWidth>0))
    assert.equal(mediaServer.fixture.offlineImages??0,0)
    checks.push('offline-poster')
    await by('tab-favorites').click()
    await by('favorites-empty').waitFor()
    assert.equal(await page.getByRole('alert').count(),0)
    assert.equal(await by('offline-page').count(),0)
    assert.equal(await page.locator('.library-nav [aria-current=page]').count(),1)
    await by('offline-source').click()
    await until(()=>by('offline-source').isEnabled())
    assert(await by('favorites-empty').isVisible())
    mediaServer.fixture.offline=false
    await page.evaluate(()=>window.dispatchEvent(new Event('online')))
    await by('offline-source').waitFor({state:'detached'})
    assert(await by('favorites-empty').isVisible())
    await by('tab-home').click()
    await by('video').waitFor()
    checks.push('offline-snapshot','favorites-isolation','online-reconnect')
    mediaServer.fixture.offline=true
    await by('folder').click()
    await by('offline-page').waitFor()
    await by('offline-signal').locator('svg').waitFor()
    checks.push('offline-lottie-svg')
    assert.equal(await page.getByRole('alert').count(),0)
    await by('retry-source').click()
    await until(()=>by('retry-source').isEnabled())
    await by('tab-favorites').click()
    await by('favorites-empty').waitFor()
    await by('tab-home').click()
    await by('video').waitFor()
    mediaServer.fixture.offline=false
    mediaServer.fixture.expired=true
    await page.reload()
    await by('reconnect-alert').waitFor()
    assert.equal(await by('video').count(),0)
    assert.equal(await page.getByRole('alert').count(),0)
    checks.push('offline-no-cache','reauth-no-snapshot')
    return true
  }
  if (process.env.WAVEFLOW_NEXT_HINT==='1') {
    setMediaServer(await startMediaServer())
    await add('fn','Next',mediaServer.url+'/')
    await by('folder').click()
    await by('hero-play').click()
    await until(async()=> (await snapshot()).position>0.3)
    const bar=page.locator('.player footer')
    const height=await bar.evaluate(element=>element.offsetHeight)
    setStage('small-next-hint')
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await checkNextHint()
    assert.equal(await bar.evaluate(element=>element.offsetHeight),height)
    await by('cancel-next').click()
    await by('up-next').waitFor({state:'detached'})
    await sleep(5100)
    assert((await snapshot()).ended)
    assert.equal(await by('autoplay').getAttribute('aria-pressed'),'true')
    checks.push('small-next-hint','cancel-once')
    return true
  }
  if (process.env.WAVEFLOW_ECOSYSTEM==='1') {
    await verify('media-ecosystem',mediaEcosystem)
    return true
  }
  if (process.env.WAVEFLOW_SUB_PRESETS==='1') {
    await verify('subtitle-presets',subtitlePresets)
    return true
  }
  if (subtitleMock) {
    const directory=resolve(sandbox,'subtitle-movie')
    mkdirSync(directory)
    copyFileSync(fixture+'WaveFlow 01.mkv',resolve(directory,'Avengers.Doomsday.2026.2160p.WEB-DL.H265.mkv'))
    await add('local','Fixtures',directory)
    await by('video').first().click()
    await until(async()=> (await snapshot()).position>0.2)
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    await verify('subtitle-filtering',()=>verifyFiltering({by,page,until,snapshot,server:subtitleMock,checks}))
    return true
  }
  if (process.env.WAVEFLOW_SUB_LAYOUT==='1') {
    await verify('subtitle-workspace',subtitleWorkspace)
    return true
  }
  if (process.env.WAVEFLOW_BENCH_SWITCH==='1') {
    await verify('playback-switch-ms',benchmarkSwitch)
    return true
  }
  if (process.env.WAVEFLOW_DESIGN==='1') {
    await verify('design-window',designReview)
    return true
  }
  if (process.env.WAVEFLOW_STACK==='1') {
    await verify('poster-stack',posterStack)
    return true
  }
  if (process.env.WAVEFLOW_COMMUNITY==='1') {
    await verify('community-playback',communityPlayback)
    return true
  }
  if (process.env.WAVEFLOW_SUB_AUTO==='1') {
    await verify('automatic-subtitles',automaticSubtitles)
    return true
  }
  if (process.env.WAVEFLOW_SUB_SEARCH==='1' || process.env.WAVEFLOW_SUB_XUNLEI==='1') {
    const provider=process.env.WAVEFLOW_SUB_XUNLEI==='1'?'xunlei':'open'
    await verify('public-subtitles',()=>publicSubtitles(provider))
    return true
  }
  if (process.env.WAVEFLOW_COMPOSITE==='1') {
    return true
  }
  if (process.env.WAVEFLOW_NETWORK_ROUNDS) {
    await verify('network-playback',networkPlayback)
    return true
  }
  if (process.env.WAVEFLOW_BENCH_LIBRARY==='1') {
    await verify('library-10000',libraryBench)
    return true
  }
  if(process.env.WAVEFLOW_SOAK_SECONDS) {
    await verify('endurance',endurance)
    return true
  }
  return false
}
