import { assert, spawn, execFileSync, copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync, rm, once, createSocket, basename, dirname, resolve, fileURLToPath, sleep, createServer, serveBuild, chromium, startMediaServer, bufferBenchmark, makeBenchmarkFilm, playbackPerformance, localFirst, largeHome, coldHome, subtitleServer, verifyFiltering, recordLibrarySample, root, fixture, testRoot, sandbox, exe, webPort, webOrigin, checks, errors, chosenPicture, app, browser, page, vite, mediaServer, launchCopy, subtitleFixture, subtitleMock, stage, until, syncWarnings, expectSilentSync, freePort, startRenderer, launch, restartLibrary, by, expectNotice, settings, closeSettings, verifyPanelScroll, assertSingleHighlight, requestSourceRemoval, assertTransportLayout, dropEvent, captureWindow, verifyComposite, preview, snapshot, signal, verify, add, playbackResources, verifyPlaybackResources, benchmarkSwitch, setStage, setMediaServer, setSubtitleFixture } from './runtime.mjs'
import { stableLoopPoint } from './queue.mjs'
import { watchTimeline } from './timeline.mjs'

export async function runPhaseB() {
  if (process.env.WAVEFLOW_QUALITY==='1') {
    setStage('quality-original')
    setMediaServer(await startMediaServer(undefined,sandbox))
    const qualityServer=mediaServer.fixture
    const limited=process.env.WAVEFLOW_LIMITED_QUALITY==='1'
    const dual=process.env.WAVEFLOW_QUALITY_DUAL==='1'
    /** 分辨率切换和同档码率调整分开操作，失败场景不等待被拒绝的目标生效。 */
    async function selectQuality(choice) {
      const [resolution,bitrate]=choice.split(':')
      if (bitrate && await by('quality').getAttribute('data-value')===resolution) {
        if (await by('quality-menu').count()) {
          await page.keyboard.press('Escape')
          await by('quality-menu').waitFor({state:'detached'})
        }
        await by('quality-bitrate').click()
        assert.equal(await by('quality-bitrate-'+bitrate).count(),1)
        await by('quality-bitrate-'+bitrate).click()
        return
      }
      if (!await by('quality-menu').count()) {
        await by('quality').click()
      }
      await by('quality-'+resolution).click()
    }
    /** 成功切档必须同时核对两个选择器，防止仅靠解码尺寸掩盖码率错误。 */
    async function expectQuality(choice) {
      const [resolution,bitrate]=choice.split(':')
      await until(async()=>await by('quality').isEnabled() &&
        await by('quality').getAttribute('data-value')===resolution &&
        await by('quality-bitrate').getAttribute('data-value')===(bitrate??'direct'))
    }
    /** 打开画面面板后选择目标画质。 */
    async function pickQuality(choice) {
      if (!await by('picture-panel').count()) {
        await by('picture').click()
      }
      await selectQuality(choice)
    }
    /** 画质选择后面板保持打开，需要时用 Esc 关闭以恢复播放器快捷键。 */
    async function closePicture() {
      if (await by('picture-back').count()) {
        await by('picture-back').click()
      }
      if (await by('picture-panel').count()) {
        await page.keyboard.press('Escape')
        await by('picture-panel').waitFor({state:'detached'})
      }
    }
    /** 两条本机外挂使用独立轨号，回读内核确认副轨生效。 */
    async function attachDual() {
      await dropEvent('drop',[fixture+'en.srt'])
      const english=await until(async()=> (await snapshot()).tracks.find(track=>track.title==='en.srt' && track.selected))
      await dropEvent('drop',[fixture+'zh.srt'])
      await until(async()=> (await snapshot()).tracks.some(track=>track.title==='zh.srt' && track.selected))
      await by('tracks').click()
      await by('sub-style').click()
      await by('secondary-sub').click()
      await by('secondary-sub-'+english.id).click()
      await until(async()=> (await snapshot()).secondarySubtitle===english.id)
      await by('tracks').click()
    }
    /** 在真实播放时钟上先做两点校准，再叠加分段修正，便于区分步骤丢失和重复应用。 */
    async function calibrateDual() {
      await by('tracks').click()
      await by('sub-style').click()
      await by('dialogue').click()
      await by('syncDrift').click()
      await stableLoopPoint(0.3)
      await by('align-0').click()
      await stableLoopPoint(17)
      await by('align-1').click()
      await until(async()=>await by('cue-1').getAttribute('data-start')==='17')
      await by('syncCut').click()
      await stableLoopPoint(19)
      await by('align-1').click()
      await until(async()=>await by('cue-1').getAttribute('data-start')==='19')
      await by('tracks').click()
      await stableLoopPoint(12)
    }
    /** 验证切档后不是只保留校准标记，撤销和重置能分别找回上一步和原始对白。 */
    async function checkCalibrationHistory() {
      await by('tracks').click()
      await by('sub-style').click()
      await by('dialogue').click()
      await until(async()=>await by('cue-1').getAttribute('data-start')==='19')
      await by('undo-align').click()
      await until(async()=>await by('cue-1').getAttribute('data-start')==='17')
      await by('reset-align').click()
      await until(async()=>await by('cue-1').getAttribute('data-start')==='16')
      await by('tracks').click()
      assert(!(await snapshot()).tracks.some(track=>track.calibrated))
    }
    if (qualityServer.hd) {
      for (let index=0;index<17;index++) {
        const resolution=index<5?'360p':index<10?'480p':index<14?'720p':'1080p'
        qualityServer.profiles.push({resolution,bitrate:250000+index*200000})
      }
    }
    if (limited) {
      qualityServer.limitedLink={files:new Map(),active:new Map(),overlaps:0,delay:750}
    }
    await add('fn','Cinema',mediaServer.url+'/')
    await by('quick-play').click()
    await until(async()=> (await snapshot()).position>0.3)
    if (limited) {
      setStage('limited-original')
      assert.equal((await snapshot()).height,720)
      assert(!qualityServer.created)
      if (dual) {
        await by('toggle').click()
        await until(async()=> (await snapshot()).paused)
        await attachDual()
        await calibrateDual()
        await stableLoopPoint(1)
        await by('toggle').click()
      }
      const verifyOriginal=await watchTimeline('limited-original-clock')
      const stalled=await until(async()=>{
        const status=await snapshot()
        assert(!qualityServer.created)
        assert.equal(status.height,720)
        return status.buffering && status.position>1 && status
      },18000)
      await sleep(1200)
      qualityServer.limitedLink.delay=0
      const resumed=await until(async()=>{
        const status=await snapshot()
        assert.equal(status.height,720)
        assert(!qualityServer.created)
        return !status.buffering && status.position>stalled.position+0.5 && status
      },10000)
      assert(!(await signal()).transcoding)
      await verifyOriginal()
      checks.push({stage,stalled:stalled.position,resumed:resumed.position,transcodes:qualityServer.created??0})
      await page.keyboard.press('Shift')
      await by('picture').click()
      await by('quality').click()
      assert.equal(await by('quality').getAttribute('data-value'),'direct')
      assert.equal(await by('quality-auto').count(),0)
      setStage('manual-decode')
      const verifyTimeline=await watchTimeline('manual-clock')
      await by('quality-360p').click()
      const decoded=await until(async()=>{
        const status=await snapshot()
        return status.loaded && !status.seeking && !status.paused && status.height===360 && status
      },22000)
      assert.equal(qualityServer.selectedBitrate,600000)
      if (dual) {
        assert(decoded.tracks.some(track=>track.selected && track.calibrated && track.title==='zh.srt'))
        assert(decoded.tracks.some(track=>track.id===decoded.secondarySubtitle && track.title==='en.srt'))
        checks.push('manual-dual-files')
      }
      assert((await signal()).transcoding)
      assert(decoded.position>=qualityServer.qualityRequest.startTimestamp-0.2)
      await until(async()=> (await snapshot()).position>decoded.position+1)
      await verifyTimeline()
      assert.equal(qualityServer.created,1)
      if (!await by('picture-panel').count()) {
        await by('picture').click()
      }
      assert.equal(await by('quality').getAttribute('data-value'),'360p')
      qualityServer.limitedLink=undefined
      await by('quality').click()
      await by('quality-direct').click()
      await until(async()=> (await snapshot()).height===720 && !(await signal()).transcoding)
      assert.equal(qualityServer.created,1)
      await closePicture()
      if (dual) {
        await until(async()=> (await snapshot()).tracks.some(track=>track.selected && track.calibrated))
        await checkCalibrationHistory()
      }
      await by('back').click()
      checks.push(stage)
      return true
    }
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:12}}))
    await until(async()=>Math.abs(Number(await by('seek').inputValue())-12)<0.15)
    if (dual) {
      setStage('quality-dual-files')
      await attachDual()
      await calibrateDual()
      const dub=resolve(sandbox,'dub.zh.flac')
      const alternate=resolve(sandbox,'alternate.en.m4a')
      execFileSync('ffmpeg',['-v','error','-f','lavfi','-i','sine=frequency=330:duration=30','-c:a','aac',alternate])
      await dropEvent('drop',[alternate])
      await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='audio' && track.external && track.selected))
      execFileSync('ffmpeg',['-v','error','-f','lavfi','-i','sine=frequency=660:duration=30','-c:a','flac',dub])
      await dropEvent('drop',[dub])
      const hasDub=async()=> (await snapshot()).tracks.some(track=>track.kind==='audio' && track.external && track.selected)
      const dubs=async()=> (await snapshot()).tracks.filter(track=>track.kind==='audio' && track.external)
      await until(async()=> (await dubs()).length===2 && (await dubs()).some(track=>track.lang==='zh' && track.selected))
      await by('tracks').click()
      await by('audio-tab').click()
      await by('audio-plus').click()
      await until(async()=>Math.abs((await snapshot()).audioDelay-0.1)<0.001)
      await by('tracks').click()
      await by('picture').click()
      await by('frame-options').click()
      await by('frame-zoom').press('ArrowRight')
      await by('cropX').press('ArrowRight')
      await closePicture()
      for (const [choice,height] of [['360p:600000',360],['480p:1500000',480],['direct',720]]) {
        setStage('quality-dual-'+choice)
        if (height===480) {
          qualityServer.badSegment=true
          await pickQuality(choice)
          await by('quality-rejected').waitFor()
          await expectQuality('360p:600000')
          assert((await snapshot()).tracks.some(track=>track.selected && track.calibrated))
          qualityServer.badSegment=false
          await closePicture()
          await page.keyboard.press('v')
          await until(async()=>!(await snapshot()).subEnabled)
        }
        await by('picture').click()
        await pickQuality(choice)
        await until(async()=>{
          const state=await snapshot()
          return state.loaded && state.paused && !state.seeking && state.height===height && Math.abs(state.position-12)<0.25 &&
            await by('toggle').isEnabled()
        })
        await expectQuality(choice)
        const status=await snapshot()
        assert(await hasDub(),'missing dub: '+choice)
        assert.equal((await dubs()).length,2)
        assert((await dubs()).some(track=>track.lang==='zh' && track.selected))
        assert.equal(status.audioDelay,0.1)
        const roles=status.tracks.filter(track=>track.kind==='sub').map(track=>[track.title,track.id,track.selected])
        assert(status.tracks.some(track=>track.title==='zh.srt' && track.selected),JSON.stringify(roles))
        assert(status.tracks.some(track=>track.title==='zh.srt' && track.selected && track.calibrated),'lost calibration: '+choice)
        assert.equal(status.tracks.filter(track=>track.calibrated).length,1)
        assert.equal(status.subDelay,0)
        assert(status.tracks.some(track=>track.title==='en.srt' && track.id===status.secondarySubtitle),JSON.stringify([roles,status.secondarySubtitle]))
        assert.equal(status.subEnabled,height===360)
        await closePicture()
        await by('picture').click()
        await by('frame-options').click()
        assert.equal(await by('frame-zoom').inputValue(),'105')
        assert.equal(await by('cropX').inputValue(),'1')
        await closePicture()
        checks.push(stage)
      }
      await checkCalibrationHistory()
      await calibrateDual()
      await by('tracks').click()
      await by('audio-tab').click()
      const dubTrack=(await dubs()).find(track=>track.selected)
      await by('remove-audio-'+dubTrack.id).click()
      await until(async()=>!await hasDub() && (await snapshot()).audioDelay===0)
      await by('tracks').click()
      checks.push('quality-dub-restore')
      await by('back').click()
      await by('quick-play').click()
      await until(async()=> (await snapshot()).tracks.some(track=>track.title==='zh.srt' && track.selected))
      assert(!(await snapshot()).tracks.some(track=>track.calibrated))
      await by('back').click()
      checks.push('quality-calibration-session-isolated')
      return true
    }
    if (qualityServer.compatibleHls) {
      setStage('fn-hls-menu')
      assert.equal(qualityServer.masterReads,0)
      await by('picture').click()
      await by('quality').click()
      assert.equal(await by('quality-360p').count(),1)
      assert.equal(await by('quality-480p').count(),1)
      assert.equal(await by('quality-menu').locator('.choice-entry').count(),3)
      assert.equal(qualityServer.masterReads,1)
      assert(!qualityServer.segmentsRead)
      checks.push(stage)
      setStage('fn-hls-expired')
      qualityServer.removedRate=900000
      await by('quality-360p').click()
      await by('quality-rejected').waitFor()
      assert.equal((await snapshot()).height,720)
      assert(!qualityServer.segmentsRead)
      qualityServer.removedRate=undefined
      checks.push(stage)
      setStage('fn-hls-denied')
      qualityServer.qualityDenied=true
      await pickQuality('360p:900000')
      await by('quality-denied').waitFor()
      assert.equal((await snapshot()).height,720)
      assert(!qualityServer.segmentsRead)
      assert.equal(qualityServer.nativeReads,0)
      qualityServer.qualityDenied=false
      await page.keyboard.press('Escape')
      await by('picture-panel').waitFor({state:'detached'})
      checks.push(stage)
      for (const [choice,height] of [['360p:900000',360],['360p:600000',360],['480p:1500000',480],['direct',720]]) {
        setStage('fn-hls-'+choice)
        if (!await by('picture-panel').count()) {
          await by('picture').click()
        }
        await pickQuality(choice)
        await expectQuality(choice)
        await until(async()=>{
          const state=await snapshot()
          return state.loaded && state.paused && !state.seeking && state.height===height && Math.abs(state.position-12)<0.25
        })
        assert.equal((await signal()).transcoding,choice!=='direct')
        await closePicture()
        checks.push(stage)
      }
      await by('toggle').click()
      await until(async()=> (await snapshot()).position>13)
      await by('back').click()
      assert.equal(qualityServer.nativeReads,0)
      assert.equal(qualityServer.otherReads,0)
      assert(qualityServer.segmentsRead>0)
      checks.push('fn-hls-resumed')
      return true
    }
    if (qualityServer.playbackFixture) {
      setStage('fn-quality-list')
      await by('tracks').click()
      await by('audio-tab').click()
      await by('audio-2').click()
      await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='audio' && track.id===2 && track.selected))
      await page.keyboard.press('Escape')
      await by('track-panel').waitFor({state:'detached'})
      await by('picture').click()
      await by('quality').waitFor()
      assert(qualityServer.bootstrapReads>=2,'Expected the native playback provider')
      assert(!qualityServer.created)
      checks.push(stage)
      for (const [choice,height] of [['360p:600000',360],['480p:1500000',480],['direct',720]]) {
        setStage('fn-quality-'+choice)
        if (!await by('picture-panel').count()) {
          await by('picture').click()
        }
        await pickQuality(choice)
        await until(async()=>{
          const state=await snapshot()
          return state.loaded && state.paused && !state.seeking && state.height===height && Math.abs(state.position-12)<0.25
        })
        assert.equal((await signal()).transcoding,choice!=='direct')
        if (choice!=='direct') {
          assert.equal(qualityServer.qualityRequest.audio_guid,'second')
          assert.equal(qualityServer.qualityRequest.bitrate,Number(choice.split(':')[1]))
          assert.equal(qualityServer.qualityRequest.startTimestamp,12)
        }
        await closePicture()
        checks.push(stage)
      }
      await until(()=>qualityServer.tasks.size===0)
      assert.equal(qualityServer.created,2)
      assert.equal(new Set(qualityServer.stoppedLinks).size,2)
      await by('back').click()
      checks.push('fn-quality-cleanup')
      return true
    }
    if (qualityServer.hd) {
      const original=await snapshot()
      assert.deepEqual([original.width,original.height],[2560,1440])
      /** 手动切档后核对实际解码尺寸和播放时钟，避免回到片头后等到原位置才通过。 */
      async function switchHd(paused) {
        for (const [choice,width,height] of [['720p:3000000',1280,720],['1080p:6000000',1920,1080],['direct',2560,1440]]) {
          setStage((paused?'quality-hd-':'quality-hd-playing-')+choice)
          await by('picture').click()
          await by('quality').click()
          const before=await snapshot()
          assert.equal(before.paused,paused)
          const menu=by('quality-menu')
          assert.equal(await menu.locator('.choice-entry').count(),5)
          assert.equal(await menu.locator('.choice-entry[data-state=checked]').count(),1)
          if (paused && choice==='720p:3000000') {
            assert.equal(await by('quality-1080p').count(),1)
            assert.equal(await by('quality-720p').count(),1)
            assert.equal(await by('quality-1080p-6000000').count(),0)
            checks.push('quality-19-profiles')
          }
          const started=performance.now()
          await selectQuality(choice)
          await expectQuality(choice)
          await expectNotice(choice==='direct'?/原画/:new RegExp(height+'p'))
          const decoded=await until(async()=>{
            const state=await snapshot()
            return state.loaded && !state.seeking && state.width===width && state.height===height && state.paused===paused &&
              (!paused || Math.abs(state.position-12)<0.25) && state
          })
          assert.equal((await signal()).transcoding,choice!=='direct')
          if (paused) {
            assert(Math.abs(decoded.position-12)<0.25)
          } else {
            const elapsed=(performance.now()-started)/1000
            assert(decoded.position>=before.position-0.25 && decoded.position<=before.position+elapsed+0.25)
            await until(async()=>{
              const state=await snapshot()
              return !state.paused && !state.seeking && state.width===width && state.height===height && state.position>decoded.position+0.5
            },4000)
          }
          await closePicture()
          checks.push(stage)
        }
      }
      await switchHd(true)
      assert.equal(qualityServer.created,1)
      assert.deepEqual(qualityServer.resetRates,[6000000])
      await until(()=>qualityServer.tasks.size===0)
      setStage('quality-hd-wrong-encoding')
      qualityServer.wrongEncoding=true
      await by('picture').click()
      await pickQuality('720p:3000000')
      await closePicture()
      await until(async()=>{
        const state=await snapshot()
        return qualityServer.created===2 && qualityServer.tasks.size===0 &&
          state.loaded && state.paused && !state.seeking && state.width===2560 && state.height===1440 && Math.abs(state.position-12)<0.25
      })
      assert(!(await signal()).transcoding)
      checks.push(stage)
      qualityServer.wrongEncoding=false
      await by('toggle').click()
      await until(async()=> (await snapshot()).position>13)
      checks.push('quality-hd-resumed')
      await switchHd(false)
      await until(()=>qualityServer.tasks.size===0)
      await by('back').click()
      return true
    }
    await by('tracks').click()
    await by('audio-tab').click()
    await by('audio-2').click()
    await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='audio' && track.id===2 && track.selected))
    await by('subtitle-tab').click()
    await by('subtitle-1').click()
    await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.id===1 && track.selected))
    await page.keyboard.press('Escape')
    await by('track-panel').waitFor({state:'detached'})
    const switches=[
      ['360p:600000',360],
      ['360p:500000',360],
      ['480p:1500000',360,'oversized'],
      ['480p:1500000',360,'truncated'],
      ['480p:1500000',360,'rollback'],
      ['480p:1500000',480],
      ['direct',720]
    ]
    for (const [choice,height,failure] of switches) {
      const scenario='quality-'+(failure??choice)
      setStage(scenario)
      qualityServer.badSegment=failure==='rollback'
      qualityServer.oversized=failure==='oversized'
      qualityServer.truncated=failure==='truncated'
      await by('picture').click()
      await selectQuality(choice)
      if (choice==='360p:500000' || failure) {
        await by('quality-rejected').waitFor()
        if (failure==='rollback') {
          assert.match(qualityServer.invalidPart,/^1500000-[56]\.ts$/)
        }
        if (failure) {
          assert.deepEqual(qualityServer.resetRates.slice(-2),[1500000,600000])
        } else {
          assert.equal(qualityServer.resetRequest.quality.bitrate,500000)
        }
        assert.equal(qualityServer.selectedBitrate,600000)
        await expectQuality('360p:600000')
        assert(!mediaServer.fixture.stoppedTranscode)
        await page.keyboard.press('Escape')
        await by('picture-panel').waitFor({state:'detached'})
      } else {
        setStage('quality-reload-'+choice)
        await until(async()=>await by('toggle').isEnabled() && await by('picture-panel').count()===1 &&
          (choice==='direct'?mediaServer.fixture.stoppedTranscode:mediaServer.fixture.selectedBitrate===Number(choice.split(':')[1])))
        await expectQuality(choice)
        await closePicture()
      }
      setStage(scenario)
      await until(async()=>{
        const state=await snapshot()
        return state.loaded && state.paused && !state.seeking && state.height===height && Math.abs(state.position-12)<0.25
      })
      if (choice==='360p:600000') {
        assert.equal(qualityServer.qualityRequest.audio_guid,'second')
        assert.equal(qualityServer.qualityRequest.subtitle_guid,'english')
        assert.equal(qualityServer.qualityRequest.startTimestamp,12)
        assert.equal(qualityServer.streamQueries,2)
        assert.equal(qualityServer.qualityQueries??0,0)
        assert.equal(qualityServer.qualityRequest.media_guid,'film')
        const details=await signal()
        assert(details.network && details.transcoding)
        await by('tracks').click()
        await by('audio-tab').click()
        await by('audio-1').click()
        await page.keyboard.press('Escape')
        await by('track-panel').waitFor({state:'detached'})
        await by('toggle').click()
        await until(()=>mediaServer.fixture.reports.some(report=>report.PlayMethod==='Transcode'))
        await by('toggle').click()
        await until(async()=> (await snapshot()).paused)
        await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:12}}))
        await until(async()=>Math.abs(Number(await by('seek').inputValue())-12)<0.15)
      }
      if (choice==='480p:1500000' && !failure) {
        assert.equal(qualityServer.created,1)
        assert.equal(qualityServer.resetRequest.startTimestamp,12)
        assert.equal(qualityServer.resetRequest.clearCache,true)
        assert(!qualityServer.quitRequests)
      }
      checks.push(stage)
    }
    assert.equal(qualityServer.quitRequests,2)
    assert((await snapshot()).tracks.some(track=>track.kind==='audio' && track.id===2 && track.selected))
    setStage('quality-expired-choice')
    await by('picture').click()
    await by('quality').click()
    const previousJobs=qualityServer.created
    qualityServer.qualityDenied=true
    await selectQuality('360p:600000')
    await by('quality-denied').waitFor()
    assert.equal(await by('quality').count(),0)
    assert.equal(qualityServer.created,previousJobs)
    assert.equal((await snapshot()).height,720)
    await page.keyboard.press('Escape')
    await by('picture-panel').waitFor({state:'detached'})
    checks.push(stage)
    setStage('quality-authorization')
    const before=qualityServer.streamQueries
    mediaServer.fixture.qualityDenied=true
    await by('picture').click()
    await by('quality-denied').waitFor()
    assert.equal(qualityServer.streamQueries,before+1)
    assert.equal(qualityServer.qualityQueries??0,0)
    assert.equal(await by('quality').count(),0)
    assert.equal((await snapshot()).height,720)
    await page.keyboard.press('Escape')
    await by('picture-panel').waitFor({state:'detached'})
    checks.push(stage)
    setStage('quality-incompatible')
    qualityServer.qualityDenied=false
    qualityServer.incompatibleClient=true
    await by('picture').click()
    await by('quality-incompatible').waitFor()
    await until(()=>syncWarnings('choices Incompatible')===1)
    assert.equal(await by('quality-denied').count(),0)
    assert.equal(qualityServer.qualityQueries??0,0)
    await page.keyboard.press('Escape')
    await by('picture-panel').waitFor({state:'detached'})
    checks.push(stage)
    setStage('quality-wrong-file')
    qualityServer.incompatibleClient=false
    qualityServer.otherFile=true
    await by('picture').click()
    await until(()=>qualityServer.streamQueries===before+3)
    await until(async()=>await by('direct-quality').getAttribute('data-state')==='unavailable')
    assert.equal(await by('quality').count(),0)
    assert.equal(qualityServer.created,previousJobs)
    await page.keyboard.press('Escape')
    await by('picture-panel').waitFor({state:'detached'})
    checks.push(stage)
    setStage('quality-new-job')
    qualityServer.otherFile=false
    qualityServer.noReset=true
    for (const [choice,height] of [['360p:600000',360],['480p:1500000',480],['direct',720]]) {
      await by('picture').click()
      await by('quality').click()
      if (choice==='480p:1500000') {
        setStage('quality-new-job-failed')
        qualityServer.truncated=true
        await selectQuality(choice)
        await by('quality-rejected').waitFor()
        await until(()=>qualityServer.stoppedLinks.length===2)
        assert.deepEqual([...qualityServer.tasks.entries()],[['/quality-preset-2.m3u8',600000]])
        assert.equal((await snapshot()).height,360)
        await expectQuality('360p:600000')
        checks.push(stage)
        setStage('quality-new-job')
        qualityServer.truncated=false
        await by('quality').click()
      }
      await selectQuality(choice)
      await until(async()=>{
        const state=await snapshot()
        return state.loaded && state.paused && !state.seeking && state.height===height && Math.abs(state.position-12)<0.25
      })
      await expectQuality(choice)
      await closePicture()
    }
    assert.equal(qualityServer.created,previousJobs+3)
    assert.equal(qualityServer.qualityRequest.audio_guid,'second')
    assert.equal(qualityServer.qualityRequest.subtitle_guid,'english')
    await until(()=>qualityServer.stoppedLinks.length===4)
    assert.deepEqual(qualityServer.stoppedLinks,['/quality-preset-1.m3u8','/quality-preset-3.m3u8','/quality-preset-2.m3u8','/quality-preset-4.m3u8'])
    assert.equal(qualityServer.tasks.size,0)
    checks.push(stage)
    setStage('quality-separate')
    qualityServer.noReset=false
    qualityServer.separateQuality=true
    await by('back').click()
    await by('quick-play').click()
    await until(async()=>{
      const state=await snapshot()
      return state.loaded && !state.paused && state.position>0.3
    })
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    const separateBefore=qualityServer.streamQueries
    await by('picture').click()
    await by('quality').waitFor()
    assert.equal(qualityServer.streamQueries,separateBefore+1)
    assert.equal(qualityServer.qualityQueries,1)
    checks.push(stage)
    setStage('quality-original-paused')
    await by('quality').click()
    assert.equal(await by('quality-auto').count(),0)
    assert.equal(await by('quality').getAttribute('data-value'),'direct')
    const jobs=qualityServer.created
    await sleep(350)
    assert.equal(qualityServer.created,jobs)
    assert.equal((await snapshot()).height,720)
    await page.keyboard.press('Escape')
    checks.push(stage)
    setStage('quality-exit-during-prepare')
    qualityServer.holdTranscode=true
    await by('quality').click()
    await selectQuality('360p:600000')
    await until(()=>qualityServer.releaseTranscode)
    assert.equal(qualityServer.streamQueries,separateBefore+2)
    assert.equal(qualityServer.qualityQueries,2)
    await page.keyboard.press('Escape')
    await by('back').click()
    await by('player').waitFor({state:'detached'})
    const count=qualityServer.quitRequests
    qualityServer.releaseTranscode()
    await until(()=>qualityServer.quitRequests===count+1)
    assert.equal(await by('player').count(),0)
    assert(!(await snapshot()).loaded)
    checks.push(stage)
    return true
  }
  return false
}
