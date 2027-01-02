import { assert, spawn, execFileSync, copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync, rm, once, createSocket, basename, dirname, resolve, fileURLToPath, sleep, createServer, serveBuild, chromium, startMediaServer, bufferBenchmark, makeBenchmarkFilm, playbackPerformance, localFirst, largeHome, coldHome, subtitleServer, verifyFiltering, recordLibrarySample, root, fixture, testRoot, sandbox, exe, webPort, webOrigin, checks, errors, chosenPicture, app, browser, page, vite, mediaServer, launchCopy, subtitleFixture, subtitleMock, stage, until, syncWarnings, expectSilentSync, freePort, startRenderer, launch, restartLibrary, by, expectNotice, settings, closeSettings, verifyPanelScroll, assertSingleHighlight, requestSourceRemoval, assertTransportLayout, dropEvent, captureWindow, verifyComposite, preview, snapshot, signal, verify, add, playbackResources, verifyPlaybackResources, benchmarkSwitch, setStage, setMediaServer, setSubtitleFixture } from './runtime.mjs'
import { localStreamLink, settingsPlayback, longPlayback } from './playback.mjs'
import { bitmapPlayback, dualSubtitles } from './subtitles.mjs'
import { syncLibraryProgress, replayConflict, longShelfProgress, reopenNetworkStream } from './sync.mjs'
import { seasonFolders } from './season-folders.mjs'
import { longQueue, timeBookmarks, centeredLoading, playbackTools } from './queue.mjs'
import { mergedMovies, discovery } from './movies.mjs'
import { specialEditions, automaticLibrary, automaticSeasonRetry, seasonCheck, prefetchRecovery, benchmarkNext } from './library-auto.mjs'
import { subtitleEditions, audioEditions, discPlayback, pictureProcessing, decodeMatrix, displayLevels, dlnaLibrary } from './editions.mjs'
import { verifyInstance } from './desktop-instance.mjs'
import { verifyAlignment } from './alignment.mjs'
import { cinemaTools } from './cinema-tools.mjs'
import { posterStream } from './poster-stream.mjs'
import { reviewLayout } from './review-layout.mjs'
import { detailFocus } from './detail-focus.mjs'

export async function runPhaseA() {
  await verify('launch',launch)
  if (process.env.WAVEFLOW_DETAIL_FOCUS==='1') {
    await verify('detail-focus',detailFocus)
    return true
  }
  if (process.env.WAVEFLOW_REVIEW_LAYOUT) {
    await verify('review-layout',reviewLayout)
    return true
  }
  if (process.env.WAVEFLOW_POSTER_STREAM) {
    await verify('poster-stream',posterStream)
    return true
  }
  if (process.env.WAVEFLOW_CINEMA_TOOLS) {
    await verify('cinema-tools',cinemaTools)
    return true
  }
  if (process.env.WAVEFLOW_ALIGN) {
    await verify('alignment',verifyAlignment)
    return true
  }
  if (process.env.WAVEFLOW_TEST_INSTANCE) {
    await verify('desktop-instance',verifyInstance)
    return true
  }
  if (process.env.WAVEFLOW_BUFFER_TEST==='launch') {
    return true
  }
  if (process.env.WAVEFLOW_BUFFER_TEST) {
    await verify('buffer',()=>bufferBenchmark({sandbox,by,page,add,checks,until,snapshot,signal,dropEvent}))
    return true
  }
  if (process.env.WAVEFLOW_PLAYBACK_PERF==='1') {
    await verify('playback-perf',()=>playbackPerformance({sandbox,by,page,add,checks,until,snapshot}))
    return true
  }
  if (process.env.WAVEFLOW_TEST_DISC) {
    await verify('disc',discPlayback)
    return true
  }
  if (process.env.WAVEFLOW_DECODE_MATRIX==='1') {
    await verify('decode-matrix',decodeMatrix)
    await verify('interlaced',pictureProcessing)
    return true
  }
  if (process.env.WAVEFLOW_COLOR_LEVELS==='1') {
    await verify('color-levels',displayLevels)
    return true
  }
  if (process.env.WAVEFLOW_DLNA==='1') {
    await verify('dlna',dlnaLibrary)
    return true
  }
  if (process.env.WAVEFLOW_LONG_PLAYBACK==='1') {
    await verify('long-playback',longPlayback)
    return true
  }
  if (process.env.WAVEFLOW_SUB_BITMAP==='1') {
    await verify('bitmap-subtitles',bitmapPlayback)
    return true
  }
  if (process.env.WAVEFLOW_DUAL_ASS==='1') {
    await verify('dual-subtitles',dualSubtitles)
    return true
  }
  if (process.env.WAVEFLOW_STRM==='1') {
    await verify('local-stream-link',localStreamLink)
    return true
  }
  if (process.env.WAVEFLOW_SETTINGS==='1') {
    await verify('settings-playback',settingsPlayback)
    return true
  }
  if (process.env.WAVEFLOW_SHELF_SYNC==='replay') {
    await verify('shelf-replay',replayConflict)
    return true
  }
  if (process.env.WAVEFLOW_SHELF_SYNC==='long') {
    await verify('shelf-deep',longShelfProgress)
    return true
  }
  if (process.env.WAVEFLOW_SHELF_SYNC==='1') {
    await verify('shelf-sync',syncLibraryProgress)
    return true
  }
  if (process.env.WAVEFLOW_SUB_EDITIONS==='1') {
    await verify('subtitle-editions',subtitleEditions)
    return true
  }
  if (process.env.WAVEFLOW_AUTO_LIBRARY==='1') {
    await verify('auto-library',automaticLibrary)
    return true
  }
  if (process.env.WAVEFLOW_AUTO_LIBRARY==='batch') {
    await verify('auto-batch',automaticSeasonRetry)
    return true
  }
  if (process.env.WAVEFLOW_SEASON_FOLDERS==='1') {
    await verify('season-folders',seasonFolders)
    return true
  }
  if (process.env.WAVEFLOW_SEASON_CHECK==='1') {
    await verify('season-check',seasonCheck)
    return true
  }
  if (process.env.WAVEFLOW_BENCH_NEXT==='recovery') {
    await verify('prefetch-recovery',prefetchRecovery)
    return true
  }
  if (['1','stream','opening','season','limited','fallback'].includes(process.env.WAVEFLOW_BENCH_NEXT)) {
    await verify('next-episode-ms',benchmarkNext)
    return true
  }
  if (process.env.WAVEFLOW_AUDIO_EDITIONS==='1') {
    await verify('audio-editions',audioEditions)
    return true
  }
  if (process.env.WAVEFLOW_DISCOVERY==='1') {
    await verify('discovery',discovery)
    return true
  }
  if (process.env.WAVEFLOW_MOVIE_GROUPS==='special') {
    await verify('special-editions',specialEditions)
    return true
  }
  if (process.env.WAVEFLOW_MOVIE_GROUPS==='1') {
    await verify('movie-groups',mergedMovies)
    return true
  }
  if (process.env.WAVEFLOW_REOPEN==='1') {
    await verify('reopen-network-stream',reopenNetworkStream)
    return true
  }
  if (process.env.WAVEFLOW_BOOKMARKS==='1') {
    await verify('time-bookmarks',timeBookmarks)
    return true
  }
  if (process.env.WAVEFLOW_LONG_QUEUE==='1') {
    await verify('long-queue',longQueue)
    return true
  }
  if (process.env.WAVEFLOW_TOOLS==='1') {
    const folder=new URL('.local/series-fixture/',root)
    mkdirSync(folder,{recursive:true})
    for (const index of ['S01E01','S01E02','S03E09']) {
      copyFileSync(new URL('.local/fixture/WaveFlow%2001.mkv',root),new URL('WaveFlow.'+index+'.mkv',folder))
    }
    await verify('file-drop-events',playbackTools)
    return true
  }
  if (process.env.WAVEFLOW_CONTEXT==='1') {
    return true
  }
  if (process.env.WAVEFLOW_MENUS==='1') {
    await add('local','Quick menus',fixture)
    await by('video').first().click()
    await until(async()=> (await snapshot()).position>0.3)
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    await verify('quick-menu-layout',async()=>{
      for (const name of ['picture','speed','picture','speed']) {
        await by(name).click()
        const popup=by(name==='picture'?'picture-panel':'speed-menu')
        await popup.waitFor()
        assert.equal(await page.locator('.track-panel').count(),1)
        assert.equal(await popup.locator('.panel-head').count(),0)
        assert.equal(await by(name).locator('svg').count(),0)
        assert(await popup.locator('.panel-scroll').evaluate(list=>list.clientHeight===list.scrollHeight && list.clientWidth===list.scrollWidth))
      }
      await page.keyboard.press('Escape')
      await by('speed-menu').waitFor({state:'detached'})
      await by('picture').click()
      await by('surface').click({position:{x:200,y:240}})
      await by('picture-panel').waitFor({state:'detached'})
      await sleep(300)
      assert((await snapshot()).paused)
      await by('speed').click()
      await by('speed-1.5').click()
      await until(async()=> (await snapshot()).speed===1.5)
      await by('speed-menu').waitFor({state:'detached'})
    })
    await verify('pinned-panel-headers',async()=>{
      await by('picture').click()
      await by('picture-colors').click()
      await verifyPanelScroll(by('picture-panel'),'.panel-scroll')
      await page.keyboard.press('Escape')
      await by('picture-colors').waitFor()
      const popup=by('picture-panel')
      const width=await popup.evaluate(element=>element.offsetWidth)
      for (const [trigger,control] of [['live-picture','live-sharpen'],['picture-output','hdr'],['frame-options','frame-zoom']]) {
        await by(trigger).click()
        await by(control).waitFor()
        await verifyPanelScroll(popup,'.panel-scroll')
        assert.equal(await popup.evaluate(element=>element.offsetWidth),width)
        assert.equal(await popup.locator('.panel-head').count(),1)
        assert.equal(await by('picture-actions').count(),1)
        await page.keyboard.press('Escape')
        await by(trigger).waitFor()
        assert(await by(trigger).evaluate(button=>button===document.activeElement))
      }
      await by('tracks').click()
      await by('sub-style').click()
      await by('style-back').waitFor()
      await verifyPanelScroll(by('track-panel'),'.panel-scroll')
      await page.keyboard.press('Escape')
      await by('subtitle-tab').waitFor()
      await page.keyboard.press('Escape')
      await by('track-panel').waitFor({state:'detached'})
      await by('contents').click()
      await verifyPanelScroll(by('contents-panel'),'.track-scroll')
    })
    return true
  }
  if (process.env.WAVEFLOW_LOADING==='1') {
    setStage('loading')
    setMediaServer(await startMediaServer())
    await add('emby','Cinema',mediaServer.url+'/emby')
    await centeredLoading()
    mediaServer.fixture.delayPlayback=false
    mediaServer.fixture.releasePlayback()
    await by('buffering').waitFor({state:'detached'})
    return true
  }
  return false
}
