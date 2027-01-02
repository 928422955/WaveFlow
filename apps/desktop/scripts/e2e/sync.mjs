import { assert, spawn, execFileSync, copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync, rm, once, createSocket, basename, dirname, resolve, fileURLToPath, sleep, createServer, serveBuild, chromium, startMediaServer, bufferBenchmark, makeBenchmarkFilm, playbackPerformance, localFirst, largeHome, coldHome, subtitleServer, verifyFiltering, recordLibrarySample, root, fixture, testRoot, sandbox, exe, webPort, webOrigin, checks, errors, chosenPicture, app, browser, page, vite, mediaServer, launchCopy, subtitleFixture, subtitleMock, stage, until, syncWarnings, expectSilentSync, freePort, startRenderer, launch, restartLibrary, by, expectNotice, settings, closeSettings, verifyPanelScroll, assertSingleHighlight, requestSourceRemoval, assertTransportLayout, dropEvent, captureWindow, verifyComposite, preview, snapshot, signal, verify, add, playbackResources, verifyPlaybackResources, benchmarkSwitch, setStage, setMediaServer, setSubtitleFixture } from './runtime.mjs'
import { watchTimeline } from './timeline.mjs'

/** 外端改变进度后，不先打开播放器，分别核对首页、季目录、统一首页和实际起播位置。 */
export async function syncLibraryProgress() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  const shelf={items:[],reads:0,unsupported:true}
  server.resumeShelf=shelf
  await add('fn','Library',mediaServer.url+'/')
  await by('folder').waitFor()
  await page.evaluate(async()=>{
    const invoke=window.__TAURI_INTERNALS__.invoke
    const [source]=await invoke('sources')
    for (const title of [{key:'video:film',name:'潮线',position:9},{key:'video:ep2',name:'Show · Alpha',season:'season:show:season1',seasonNumber:1,episode:2,seriesName:'Show',position:6}]) {
      await invoke('save_title',{remove:false,title:{...title,id:source.id,version:'stream-A',duration:30,pinned:false}})
    }
  })
  const masked=process.env.WAVEFLOW_HIDE_SPOILERS==='1'
  server.episodeArt=true
  if (masked) {
    await page.evaluate(()=>{
      localStorage.setItem('hideSpoilers','on')
      localStorage.setItem('poster.network','on')
    })
  }
  await page.reload()
  const film=by('continue').filter({hasText:'潮线'})
  const episode=by('continue').filter({hasText:masked?'S01E02':'Alpha'})
  await film.waitFor()
  assert.match(await film.innerText(),/00:21/)
  assert.match(await episode.innerText(),/00:24/)
  if (masked) {
    assert.doesNotMatch(await episode.evaluate(element=>element.outerHTML),/Alpha/)
  }
  const date=seconds=>new Date(Date.now()+seconds*1000).toISOString()
  const progress=(position,seconds)=>({MediaSourceId:'stream-A',Played:false,PlaybackPositionTicks:position*10000000,LastPlayedDate:date(seconds)})
  const entry={Id:'ep2',Name:'Alpha',Type:'Episode',SeriesName:'Show',SeriesId:'show',SeasonId:'season1',ParentIndexNumber:1,IndexNumber:2,RunTimeTicks:300000000}
  setStage('shelf-refresh-without-resume-api')
  server.remote=180000000
  server.remoteDate=date(5)
  shelf.episode={...entry,UserData:progress(13,6)}
  await by('source-menu').click()
  await by('refresh').click()
  await until(async()=> (await film.innerText()).includes('00:12') && (await episode.innerText()).includes('00:17'),4500)
  assert.equal(await by('continue').count(),2)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  setStage('shelf-focus-backwards')
  const cards=await page.evaluateHandle(()=>Array.from(document.querySelectorAll('[data-card]')).filter(card=>card.getBoundingClientRect().width>0))
  server.cardReads=[]
  const directories=server.directoryRequests
  server.remote=110000000
  server.remoteDate=date(9)
  shelf.unsupported=false
  shelf.items=[{...entry,Id:'ep3',Name:'Horizon',SeasonId:'season2',ParentIndexNumber:2,IndexNumber:1,UserData:progress(7,10)}]
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await until(async()=> (await film.innerText()).includes('00:19'),4500)
  await by('continue').filter({hasText:masked?'S02E01':'Horizon'}).waitFor()
  const reuse=await cards.evaluate(async nodes=>{
    await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))
    return {visible:nodes.length,remounted:nodes.filter(node=>!node.isConnected).length}
  })
  await cards.dispose()
  checks.push({masked,reuse,reads:server.cardReads.slice()})
  assert(reuse.visible>=2)
  assert.equal(reuse.remounted,0)
  assert.deepEqual(server.cardReads.filter(path=>!path.includes('/ep3/')),[])
  assert.equal(server.directoryRequests,directories)
  assert.equal(await by('continue').count(),3)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  setStage('shelf-season-navigation')
  if (masked) {
    setStage('spoiler-detail')
    await episode.locator('..').locator('.tile-info').click()
    await by('reveal-episode').waitFor()
    assert.doesNotMatch(await page.locator('.topbar strong').innerText(),/Alpha/)
    assert.doesNotMatch(await by('movie-detail').innerText(),/Alpha/)
    await by('nav-back').click()
    await episode.waitFor()
    checks.push(stage)
    setStage('spoiler-search-queue')
    await by('folder').click()
    await by('season').click()
    await by('season-season:show:season1').click()
    await by('reveal-episode').waitFor()
    await page.keyboard.press('Control+k')
    await by('find-term').fill('Alpha')
    await by('find-hit').first().waitFor()
    assert.doesNotMatch(await by('find-hit').first().evaluate(element=>element.outerHTML),/Alpha/)
    await page.keyboard.press('Escape')
    await by('video').first().click()
    await until(async()=> (await snapshot()).loaded)
    await by('contents').click()
    await by('queue-entry').first().waitFor()
    assert.doesNotMatch((await by('queue-entry').allTextContents()).join(''),/Alpha|Zulu/)
    assert.doesNotMatch(await page.locator('.player header strong').innerText(),/Alpha|Zulu/)
    await by('back').click()
    await by('season').waitFor()
    checks.push(stage)
    await settings('playback')
    await by('hide-spoilers').uncheck()
    await closeSettings()
    await by('video').filter({hasText:'Alpha'}).waitFor()
    return
  }
  await by('folder').click()
  await by('season').waitFor()
  assert.equal(await by('season').getAttribute('data-value'),'season:show:season2')
  assert.match(await by('video').filter({hasText:'Horizon'}).innerText(),/00:23/)
  setStage('episode-spoilers')
  await settings('playback')
  await by('hide-spoilers').check()
  await closeSettings()
  await by('reveal-episode').waitFor()
  assert.doesNotMatch(await by('feature').innerText(),/Horizon/)
  assert.doesNotMatch(await by('video').first().evaluate(element=>element.outerHTML),/Horizon/)
  await by('reveal-episode').click()
  assert.match(await by('episode-title').innerText(),/Horizon/)
  await by('season').click()
  await by('season-season:show:season1').click()
  await by('reveal-episode').waitFor()
  assert.doesNotMatch(await by('feature').innerText(),/Alpha|Zulu|Story/)
  assert.doesNotMatch((await by('video').allTextContents()).join(''),/Alpha|Zulu/)
  assert.equal(server.cardReads.some(path=>/\/ep[12]\//.test(path)),false)
  await settings('playback')
  await by('hide-spoilers').uncheck()
  await closeSettings()
  await until(()=>server.cardReads.some(path=>path.includes('/ep2/Images/')))
  checks.push(stage)
  setStage('shelf-season-navigation')
  assert.match(await by('video').filter({hasText:'Alpha'}).innerText(),/00:17/)
  setStage('shelf-unseen-episode')
  shelf.unsupported=true
  shelf.firstReads=0
  shelf.firstEpisode={...entry,Id:'ep1',Name:'Zulu',IndexNumber:1,UserData:progress(18,12)}
  const beforeFocus=server.directoryRequests
  const firstEpisode=by('video').filter({hasText:'Zulu'})
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await until(async()=> (await firstEpisode.innerText()).includes('00:12'),4500)
  assert.equal(shelf.firstReads,1)
  assert.equal(server.directoryRequests,beforeFocus)
  shelf.firstEpisode.UserData=progress(9,13)
  await by('refresh-view').click()
  await until(async()=> (await firstEpisode.innerText()).includes('00:21'),4500)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  setStage('shelf-season-navigation')
  shelf.unsupported=false
  await by('nav-back').click()
  if (await by('season').count()) {
    await by('nav-back').click()
  }
  assert.match(await film.innerText(),/00:19/)
  assert.match(await by('continue').filter({hasText:'Zulu'}).innerText(),/00:21/)
  checks.push(stage)
  setStage('shelf-overlapping-focus')
  const horizon=by('continue').filter({hasText:'Horizon'})
  const horizonEntry=shelf.items[0]
  shelf.hold=true
  shelf.items=[{...horizonEntry,UserData:progress(19,30)}]
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await until(()=>!!shelf.release)
  shelf.hold=false
  shelf.items=[{...horizonEntry,UserData:progress(14,11)}]
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await until(async()=> (await horizon.innerText()).includes('00:16'))
  shelf.release()
  await page.waitForTimeout(250)
  assert.match(await horizon.innerText(),/00:16/)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  setStage('shelf-failed-read')
  server.offline=true
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await until(()=>shelf.failedReads>=4)
  server.offline=false
  assert.match(await film.innerText(),/00:19/)
  assert.match(await horizon.innerText(),/00:16/)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  setStage('shelf-unified-finished')
  await add('http','Direct',mediaServer.url+'/network.mkv')
  await by('tab-unified').click()
  await episode.waitFor()
  shelf.episode={...entry,UserData:{...progress(0,12),Played:true}}
  await by('source-menu').click()
  await by('refresh').click()
  await by('finished').filter({hasText:'Alpha'}).waitFor()
  assert.equal(await episode.count(),0)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  setStage('shelf-clock')
  await film.click()
  await until(async()=> (await snapshot()).position>=11)
  assert((await snapshot()).position<13)
  await by('back').click()
  checks.push(stage)
}


/** 模拟本机离线、另一端完播后重看及起播时仅详情不可用，核对原生时钟和本机落盘。 */
export async function replayConflict() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  await add('fn','Replay',mediaServer.url+'/')
  await by('folder').waitFor()
  const id=await page.evaluate(async()=>{
    const invoke=window.__TAURI_INTERNALS__.invoke
    const [source]=await invoke('sources')
    const title={id:source.id,key:'video:film',name:'潮线',version:'stream-A',position:19,duration:30,pinned:false}
    await invoke('save_title',{remove:false,title})
    return source.id
  })
  const local=()=>page.evaluate(id=>window.__TAURI_INTERNALS__.invoke('saved_progress',{id,key:'video:film',version:'stream-A'}),id)
  const baseline=(await local()).updatedAt*1000
  const update=(seconds,delay,finished=false)=>server.movieProgress.set(undefined,{
    PlaybackPositionTicks:seconds*10000000,MediaSourceId:'stream-A',Played:finished,LastPlayedDate:new Date(baseline+delay).toISOString()
  })
  const film=by('continue').filter({hasText:'潮线'})
  const finished=by('finished').filter({hasText:'潮线'})
  setStage('replay-offline')
  server.offline=true
  await page.reload()
  await by('offline-source').waitFor()
  await film.waitFor()
  assert.match(await film.innerText(),/00:11/)
  server.offline=false
  update(0,-5000,true)
  await page.evaluate(()=>window.dispatchEvent(new Event('online')))
  await by('offline-source').waitFor({state:'detached'})
  assert.match(await film.innerText(),/00:11/)
  checks.push(stage)
  setStage('replay-finished')
  update(0,1250,true)
  await by('refresh-view').click()
  await finished.waitFor()
  assert.equal(await film.count(),0)
  checks.push(stage)
  setStage('replay-backwards')
  update(8,1750)
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await film.waitFor()
  assert.match(await film.innerText(),/00:22/)
  assert.equal(await finished.count(),0)
  assert.equal((await local()).position,19)
  assert.equal(server.reports.length,0)
  await film.locator('..').locator('.tile-info').click()
  await until(async()=> (await by('detail-play').innerText()).includes('00:08'))
  await by('nav-back').click()
  checks.push(stage)
  setStage('replay-detail-fallback')
  server.failMovieDetail=true
  const resumeWarnings=syncWarnings('ResumeUnavailable')
  await film.click()
  const first=await until(async()=>{
    const state=await snapshot()
    return state.loaded && !state.paused && !state.seeking && state.position>=8 && state
  })
  assert(first.position<10,'Playback should use the last confirmed replay position')
  await expectSilentSync('ResumeUnavailable',resumeWarnings)
  assert.equal(server.reports.length,0)
  setStage('replay-resumed-clock')
  await until(async()=> (await snapshot()).position>10)
  setStage('replay-save-on-exit')
  await by('back').click()
  await film.waitFor()
  const saved=(await local())?.position
  assert(saved>=10 && saved<14,'Unexpected saved replay position: '+saved)
  assert.equal(syncWarnings('ResumeUnavailable'),resumeWarnings+1)
  assert.equal(server.reports.length,0)
  checks.push('replay-detail-fallback',stage)
  setStage('replay-cross-cut-pause')
  server.failMovieDetail=false
  update(12,30000)
  await film.click()
  await until(()=>server.reports.some(report=>report.path==='/Sessions/Playing'))
  assert.equal(server.reports[0].MediaSourceId,'stream-A')
  const otherCut={MediaSourceId:'stream-B',PlaybackPositionTicks:0,Played:true,LastPlayedDate:new Date(baseline+40000).toISOString()}
  server.movieProgress.set(undefined,otherCut)
  const reads=server.detailRequests
  const warnings=syncWarnings('RemoteChanged')
  await by('toggle').click()
  await until(()=>server.detailRequests>reads && server.reports.at(-1)?.EventName==='Pause')
  const reports=server.reports.length
  await by('toggle').click()
  await expectSilentSync('RemoteChanged',warnings)
  await until(async()=> (await snapshot()).position>=13)
  await by('back').click()
  await by('folder').waitFor()
  assert.equal(server.reports.length,reports)
  assert.equal(server.movieProgress.get(undefined),otherCut)
  assert.equal(syncWarnings('RemoteChanged'),warnings+1)
  assert((await local()).position>=13)
  checks.push(stage)
  setStage('removed-version-preserves-progress')
  const original=await local()
  server.removedVersion='stream-A'
  update(15,50000)
  await by('refresh-view').click()
  await film.waitFor()
  const reportsBefore=server.reports.length
  const opened=mediaServer.played.length
  await film.click()
  await by('play-alternative').waitFor()
  assert.equal(mediaServer.played.length,opened)
  assert.equal(server.reports.length,reportsBefore)
  await by('play-alternative').click()
  const replacement=await until(async()=>{
    const state=await snapshot()
    return state.loaded && !state.paused && state.position>0.3 && state
  })
  assert(replacement.position<5)
  assert.equal(mediaServer.played.at(-1),'stream-B')
  await by('back').click()
  await by('folder').waitFor()
  assert.equal((await local()).position,original.position)
  checks.push(stage)
}


/** 构造多于一轮补查的本机历史，验证深处的旧条目可被轮询和手动刷新重新发现。 */
export async function longShelfProgress() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  const history={keys:[],positions:{}}
  server.archive=history
  await add('fn','Archive',mediaServer.url+'/')
  await by('folder').waitFor()
  await page.evaluate(async()=>{
    const invoke=window.__TAURI_INTERNALS__.invoke
    const [source]=await invoke('sources')
    for (let index=0;index<45;index++) {
      const title={id:source.id,key:'video:archive'+index,name:'Archive #'+index+' ·',position:9,duration:30,version:'stream-A',pinned:false}
      await invoke('save_title',{title,remove:false})
    }
  })
  setStage('shelf-rotation')
  await page.reload()
  await by('folder').waitFor()
  await until(()=>history.keys.length>=24)
  assert.equal(history.keys.includes('archive0'),false)
  history.positions.archive20=17
  history.keys=[]
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  const updated=by('continue').filter({hasText:'Archive #20 ·'})
  await until(async()=>await updated.count() && (await updated.innerText()).includes('00:13'),4000)
  assert.equal(history.keys.length,24)
  checks.push(stage)
  setStage('shelf-manual-deep')
  history.positions.archive0=12
  history.keys=[]
  await by('refresh-view').click()
  const oldest=by('continue').filter({hasText:'Archive #0 ·'})
  await until(async()=>await oldest.count() && (await oldest.innerText()).includes('00:18'),4000)
  assert.equal(new Set(history.keys).size,45)
  assert.equal(history.keys.length,45)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  setStage('shelf-cancel-on-play')
  await by('tab-movies').click()
  await by('video').click()
  await by('detail-play').waitFor()
  history.keys=[]
  history.cancelled=0
  history.hold=true
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await until(()=>history.keys.length===3)
  await by('detail-play').click()
  await until(()=>history.cancelled===3,2000)
  await until(async()=> (await snapshot()).position>0.25)
  assert.equal(history.keys.length,3)
  await by('back').click()
  checks.push(stage)
}


/** 无 ETag 的短文件保留容器时长，迫使真实播放器遇到提前 EOF 并重新解析原片。 */
export async function reopenNetworkStream() {
  setMediaServer(await startMediaServer())
  const fixture=mediaServer.fixture
  fixture.remoteDate='2025-01-01T00:00:00Z'
  await add('fn','Interrupted',mediaServer.url+'/')
  for (const mode of ['restore','updated','seek','retry','renew','other-cut','cancel']) {
    const cancel=mode==='cancel'
    if (mode!=='restore') {
      setStage('reopened-session-stop')
      if (mode!=='cancel') {
        await until(()=>fixture.reports.at(-1)?.path.endsWith('/Stopped'))
      }
      await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('clear_history'))
      fixture.remote=0
      fixture.remoteDate='2025-01-01T00:00:00Z'
    }
    const plays=fixture.playbackInfo.length
    fixture.truncated=true
    fixture.releasePlayback=undefined
    setStage(mode+'-reopen-launch')
    if (mode==='renew') {
      setStage('renew-open-detail')
      await by('video').click()
      setStage('renew-detail-play')
      await by('detail-play').click()
    } else {
      await by('quick-play').click()
    }
    await until(async()=> (await snapshot()).position>1)
    const verifyTimeline=mode==='restore'?await watchTimeline('reopen-clock'):undefined
    fixture.delayPlayback=true
    if (mode==='renew') {
      setStage('renew-choose-audio')
      await by('tracks').click()
      await by('audio-tab').click()
      await by('audio-2').click()
      await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='audio' && track.id===2 && track.selected))
      await page.keyboard.press('Escape')
      setStage('renew-choose-speed')
      await by('speed').click()
      await by('speed-1.25').click()
      await until(async()=> (await snapshot()).speed===1.25)
      setStage('renew-attach-file')
      await dropEvent('drop',[fileURLToPath(new URL('.local/fixture/en.srt',root))])
      await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected && track.title==='en.srt'))
      setStage('renew-dual-subtitles')
      await by('tracks').click()
      await by('sub-style').click()
      await by('secondary-sub').click()
      await by('secondary-sub-1').click()
      await until(async()=> (await snapshot()).secondarySubtitle===1)
      await by('tracks').click()
    }
    setStage(cancel?'cancel-reopen-wait':'restore-reopen-wait')
    await until(()=>fixture.releasePlayback,20000)
    const heldPosition=Number(await by('seek').inputValue())
    assert(!fixture.reports.some(event=>event.PositionTicks>=290000000))
    if (mode==='seek') {
      setStage('reconnect-seek')
      const seek=by('seek')
      assert(await seek.isEnabled())
      const track=await seek.boundingBox()
      const middle=track.y+track.height/2
      const origin=Number(await seek.inputValue())
      assert(origin>2 && origin<8)
      await page.mouse.move(track.x+track.width/2,middle)
      await page.mouse.down()
      await page.mouse.move(track.x+track.width*0.8,middle,{steps:6})
      await by('drag-delta').waitFor()
      await page.keyboard.press('Escape')
      await page.mouse.up()
      assert(Math.abs(Number(await seek.inputValue())-origin)<0.12)
      await page.mouse.click(track.x+7+(track.width-14)*0.7,middle)
      await until(async()=>Math.abs(Number(await seek.inputValue())-21)<0.12)
      await by('back').focus()
      await page.keyboard.press('ArrowLeft')
      await until(async()=>Math.abs(Number(await seek.inputValue())-11)<0.12)
      await page.mouse.click(track.x+7+(track.width-14)*0.5,middle)
      await until(async()=>Math.abs(Number(await seek.inputValue())-15)<0.12)
      assert(!fixture.reports.some(event=>event.PositionTicks>=140000000))
      const shelf=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('personal_shelf'))
      assert(!shelf.some(entry=>entry.key==='video:film' && entry.position>=14))
      checks.push(stage)
      setStage('reconnect-pause')
      assert(await by('toggle').isEnabled())
      await by('back').blur()
      await page.keyboard.press('Space')
      await until(async()=>await by('player').getAttribute('data-paused')==='true',2000)
      await by('toggle').click()
      await until(async()=>await by('player').getAttribute('data-paused')==='false',2000)
      await by('toggle').click()
      await until(async()=>await by('player').getAttribute('data-paused')==='true',2000)
    }
    fixture.delayPlayback=false
    fixture.truncated=false
    if (cancel) {
      setStage('cancel-reopen')
      await by('back').click()
      await by('player').waitFor({state:'detached'})
      await by('folder').click()
      await by('hero-play').click()
      await until(async()=> (await snapshot()).position>0.3)
      const streams=fixture.streams.length
      fixture.releasePlayback()
      await sleep(800)
      assert(!fixture.streams.slice(streams).includes('/Videos/film/stream'))
      assert.match(await page.locator('.player header strong').innerText(),/Zulu/)
    } else {
      setStage(mode+'-reopen')
      const before=fixture.reports.length
      const warnings=syncWarnings('ResumeUnavailable')
      if (mode==='other-cut') {
        await page.evaluate(async()=>{
          const invoke=window.__TAURI_INTERNALS__.invoke
          const [source]=await invoke('sources')
          const title={id:source.id,key:'video:film',name:'潮线',version:'stream-B',position:18,duration:30,pinned:false}
          await invoke('save_title',{remove:false,title})
        })
        fixture.movieProgress.set(undefined,{
          MediaSourceId:'stream-B',PlaybackPositionTicks:90000000,Played:false,
          LastPlayedDate:new Date(Date.now()+5000).toISOString()
        })
      }
      if (mode==='updated') {
        fixture.remote=120000000
        fixture.remoteDate=new Date().toISOString()
      }
      fixture.expired=mode==='renew'
      fixture.unavailable=mode==='retry'
      let released=performance.now()
      fixture.releasePlayback()
      if (mode==='retry') {
        setStage('exhausted-retries')
        await by('playback-issue').waitFor({timeout:12000})
        await sleep(750)
        assert.equal(fixture.playbackInfo.length-plays,4)
        assert.equal(fixture.reports.length,before)
        assert.equal(await by('playback-login').count(),0)
        const held=Number(await by('seek').inputValue())
        assert(held>2 && held<8)
        fixture.unavailable=false
        released=performance.now()
        await by('playback-issue').getByRole('button',{name:'重试'}).click()
        await by('playback-issue').waitFor({state:'detached'})
        assert.equal(fixture.playbackInfo.length-plays,5)
        checks.push(stage)
      }
      if (mode==='renew') {
        const requests=fixture.directoryRequests
        const attempts=fixture.playbackInfo.length
        await by('playback-login').click()
        await by('username').waitFor()
        await page.keyboard.press('Escape')
        await by('username').waitFor({state:'hidden'})
        assert.equal(await by('player').count(),1)
        assert.equal(fixture.playbackInfo.length,attempts)
        await by('playback-login').click()
        await by('username').fill('demo')
        await by('password').fill('fixture')
        released=performance.now()
        await by('save').click()
        await by('playback-issue').waitFor({state:'detached'})
        assert.equal(fixture.directoryRequests,requests+1)
      }
      if (mode==='seek') {
        await until(async()=>{
          const status=await snapshot()
          return status.loaded && !status.seeking && status.paused && Math.abs(status.position-15)<0.15
        })
        await sleep(550)
        const held=await snapshot()
        assert(held.paused && Math.abs(held.position-15)<0.15)
        await by('toggle').click()
        checks.push('reconnect-pause')
      }
      const recovered=await until(async()=>{
        const state=await snapshot()
        return state.loaded && !state.seeking && !state.buffering && !state.paused && !state.ended && state.position>0.25 && state
      })
      checks.push({mode,reopenMs:Math.round(performance.now()-released),position:Number(recovered.position.toFixed(2))})
      if (mode==='updated' || mode==='seek') {
        const target=mode==='updated'?12:15
        assert(recovered.position>=target-0.1 && recovered.position<target+2)
      } else {
        assert(recovered.position>2 && recovered.position<8)
      }
      assert(!recovered.paused)
      if (mode==='renew') {
        assert(recovered.tracks.some(track=>track.kind==='audio' && track.id===2 && track.selected))
        assert(recovered.tracks.some(track=>track.kind==='sub' && track.selected && track.title==='en.srt'))
        assert.equal(recovered.secondarySubtitle,1)
        assert.equal(recovered.speed,1.25)
      }
      setStage('reopened-session-start')
      if (mode==='other-cut') {
        setStage('reopened-different-version')
        await expectSilentSync('ResumeUnavailable',warnings)
        await until(async()=> (await snapshot()).position>recovered.position+0.5)
        await by('back').click()
        await by('player').waitFor({state:'detached'})
        assert.equal(fixture.reports.length,before)
        assert.equal(fixture.movieProgress.get(undefined).PlaybackPositionTicks,90000000)
        await until(async()=>{
          const records=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('personal_shelf'))
          const film=records.filter(record=>record.key==='video:film')
          const original=film.find(record=>record.version==='stream-A')
          const alternate=film.find(record=>record.version==='stream-B')
          return original?.position>=5 && original.position<8 && alternate?.position===18
        })
        fixture.movieProgress.delete(undefined)
        checks.push(stage)
        continue
      }
      await until(()=>fixture.reports.slice(before).some(event=>event.path==='/Sessions/Playing'))
      if (verifyTimeline) {
        await verifyTimeline()
        assert(recovered.position>=heldPosition-0.15)
        const start=fixture.reports.slice(before).find(event=>event.path==='/Sessions/Playing')
        assert(start.PositionTicks/1e7>=heldPosition-0.15)
      }
      if (mode==='seek') {
        const start=fixture.reports.slice(before).find(event=>event.path==='/Sessions/Playing')
        assert(start.PositionTicks>=149000000 && start.PositionTicks<175000000)
        await until(async()=>{
          const shelf=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('personal_shelf'))
          return shelf.some(entry=>entry.key==='video:film' && entry.position>=14.9 && entry.position<17.5)
        })
      }
      await until(async()=> (await snapshot()).position>recovered.position+0.5)
      setStage(mode+'-reopen')
    }
    checks.push(stage)
    await by('back').click()
    await by('player').waitFor({state:'detached'})
    if (mode==='renew') {
      await by('movie-detail').waitFor()
      await by('nav-back').click()
    }
  }
}


/** 使用已知时间窗的重复样片交替远距离定位，期间服务端有抖动和短暂不可用。 */
export async function networkPlayback() {
  const rounds=Number(process.env.WAVEFLOW_NETWORK_ROUNDS)
  assert(Number.isInteger(rounds) && rounds>=6 && rounds<=1200)
  const file=fileURLToPath(new URL('.local/network-'+process.pid+'.mkv',root))
  const deadline=Number(process.env.WAVEFLOW_STOP_EPOCH??0)*1000
  const timings=[]
  try {
    execFileSync('ffmpeg',['-v','error','-y','-stream_loop','9','-i',fixture+'WaveFlow 01.mkv','-map','0:v','-map','0:a:0','-map','0:s:0','-map_chapters','-1','-c','copy',file])
    setMediaServer(await startMediaServer(file))
    const cuts=Number(process.env.WAVEFLOW_NETWORK_CUTS??1)
    assert(Number.isInteger(cuts) && cuts>=1 && cuts<=3)
    const interruption={offset:0,resumed:0,cuts,offsets:[]}
    mediaServer.fixture.interruption=interruption
    await add('http','Network',mediaServer.url+'/network.mkv')
    await by('video').click()
    await until(async()=> (await snapshot()).position>0.5)
    setStage('network-resume-paused')
    await by('toggle').click()
    const paused=await until(async()=>{
      const status=await snapshot()
      return status.paused && status.position
    })
    await until(()=>interruption.disconnect)
    assert.equal(interruption.resumed,0)
    if (process.env.WAVEFLOW_LONG_PAUSE==='1') {
      setStage('network-long-pause')
      const started=performance.now()
      const initial=await snapshot()
      const selected=initial.tracks.filter(track=>track.selected).map(track=>[track.kind,track.id])
      let samples=0
      let drift=0
      while (performance.now()-started<65000) {
        await sleep(1000)
        const current=await snapshot()
        assert(current.loaded && current.paused && !current.failed && !current.ended)
        assert.deepEqual(current.tracks.filter(track=>track.selected).map(track=>[track.kind,track.id]),selected)
        drift=Math.max(drift,Math.abs(current.position-paused))
        samples++
      }
      assert(drift<0.12)
      assert(interruption.resumed>0)
      checks.push({pausedMs:Math.round(performance.now()-started),samples,driftMs:Math.round(drift*1000),resumed:interruption.resumed})
    } else {
      interruption.disconnect()
    }
    await until(()=>interruption.resumed>=cuts)
    const offsets=interruption.offsets
    assert.deepEqual(offsets,Array.from({length:cuts},(_,index)=>offsets[0]+index*1024*1024))
    if (cuts>1) {
      checks.push({cuts,offsets})
    }
    const restored=await snapshot()
    assert(restored.paused && Math.abs(restored.position-paused)<0.12)
    const unpaused=performance.now()
    await by('toggle').click()
    await until(async()=> (await snapshot()).position>paused+0.25)
    if (process.env.WAVEFLOW_LONG_PAUSE==='1') {
      checks.push({resumeClockMs:Math.round(performance.now()-unpaused)})
    }
    checks.push('network-resume-paused')
    const targets=[272,57,186,88,228,27]
    let maxAvMs=0
    for (let index=0;index<rounds;index++) {
      assert(!deadline || Date.now()<deadline,'Network deadline reached')
      const target=targets[index%targets.length]
      setStage('network-seek-'+index)
      const start=performance.now()
      const readings=await by('seek').evaluate(async(input,time)=>{
        input.value=String(time)
        input.dispatchEvent(new Event('input',{bubbles:true}))
        input.dispatchEvent(new Event('change',{bubbles:true}))
        const values=[]
        const start=performance.now()
        while (performance.now()-start<320) {
          await new Promise(requestAnimationFrame)
          values.push(Number(input.value))
        }
        return values
      },target)
      assert(readings.every(value=>value>=target-0.15 && value<target+1.5))
      const state=await until(async()=>{
        const status=await snapshot()
        assert(!status.failed)
        return status.loaded && !status.seeking && !status.buffering && status.position>target+0.25 && status.position<target+1.5 && status
      })
      timings.push(Math.round(performance.now()-start))
      assert.equal(state.subtitleVisible,index%2===0)
      assert.equal(state.decoder,'d3d11va')
      assert(Number.isFinite(state.avsync))
      maxAvMs=Math.max(maxAvMs,Math.abs(state.avsync)*1000)
    }
    const {networkRequests,networkFailures,networkSeeks}=mediaServer.fixture
    const last=await snapshot()
    timings.sort((left,right)=>left-right)
    const stats={rounds,networkRequests,networkFailures,networkSeeks,maxAvMs,p50:timings[Math.floor(rounds/2)],p95:timings[Math.ceil(rounds*0.95)-1],dropped:last.dropped,decoderDropped:last.decoderDropped}
    checks.push(stats)
    writeFileSync(new URL('.local/network.json',root),JSON.stringify(stats))
    assert(networkSeeks>0 && networkFailures>0 && maxAvMs<50)
    await page.keyboard.press('Shift')
    await by('back').click()
    await by('player').waitFor({state:'detached'})
  } finally {
    mediaServer?.close()
    setMediaServer(undefined)
    rmSync(file,{force:true})
  }
}
