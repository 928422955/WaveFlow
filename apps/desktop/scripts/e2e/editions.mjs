import { assert, spawn, execFileSync, copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync, rm, once, createSocket, basename, dirname, resolve, fileURLToPath, sleep, createServer, serveBuild, chromium, startMediaServer, bufferBenchmark, makeBenchmarkFilm, playbackPerformance, localFirst, largeHome, coldHome, subtitleServer, verifyFiltering, recordLibrarySample, root, fixture, testRoot, sandbox, exe, webPort, webOrigin, checks, errors, chosenPicture, app, browser, page, vite, mediaServer, launchCopy, subtitleFixture, subtitleMock, stage, until, syncWarnings, expectSilentSync, freePort, startRenderer, launch, restartLibrary, by, expectNotice, settings, closeSettings, verifyPanelScroll, assertSingleHighlight, requestSourceRemoval, assertTransportLayout, dropEvent, captureWindow, verifyComposite, preview, snapshot, signal, verify, add, playbackResources, verifyPlaybackResources, benchmarkSwitch, setStage, setMediaServer, setSubtitleFixture } from './runtime.mjs'
import { stableLoopPoint } from './queue.mjs'



/** 两种剪辑分别使用拖入文件与服务器字幕，切回临时轨道后仍需恢复正确的来源。 */
export async function subtitleEditions() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  const shorter=resolve(sandbox,'short-cut.mkv')
  execFileSync('ffmpeg',['-v','error','-y','-ss','4','-i',fixture+'WaveFlow 01.mkv','-map','0:v','-map','0:a','-map','0:s','-c','copy',shorter])
  server.editionFiles={'stream-B':shorter}
  await add('fn','Cuts',mediaServer.url+'/')
  await by('quick-play').click()
  await until(async()=> (await snapshot()).position>0.5)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)

  /** 切换前关闭面板，等待新版本首个可操作的播放快照。 */
  async function switchCut(version) {
    const played=mediaServer.played.length
    await by('picture').click()
    await by('versions').click()
    await by('versions-'+version).click()
    await until(async()=>mediaServer.played.slice(played).includes(version) && (await snapshot()).loaded && await by('tracks').isEnabled())
    assert((await snapshot()).paused)
  }

  /** 对照原生选轨和轨道总数，切换不能重复挂载。 */
  async function selected(title) {
    const selected=await until(async()=> (await snapshot()).tracks.find(track=>track.kind==='sub' && track.selected && track.title===title),4500)
    const current=await snapshot()
    assert.equal(current.tracks.filter(track=>track.kind==='sub').length,3)
    return selected.id
  }

  /** 关闭后从字幕面板重新选回外挂，不通过拖放或重新下载恢复。 */
  async function reselect(title) {
    const track=await selected(title)
    await by('tracks').click()
    await by('subtitle-0').click()
    await until(async()=>!(await snapshot()).tracks.some(entry=>entry.kind==='sub' && entry.selected))
    await by('subtitle-'+track).click()
    await selected(title)
    await page.keyboard.press('Escape')
  }

  setStage('cut-local-attach')
  await by('contents').click()
  await by('bookmark-add').click()
  await by('bookmark-jump').waitFor()
  await page.keyboard.press('Escape')
  await dropEvent('drop',[fileURLToPath(new URL('.local/fixture/en.srt',root))])
  await reselect('en.srt')
  const originalDuration=(await snapshot()).duration
  await by('tracks').click()
  await by('sub-style').click()
  await by('delay-plus').click()
  await until(async()=> (await snapshot()).subDelay===0.1)
  await by('tracks').click()
  await switchCut('stream-B')
  const shorterState=await snapshot()
  assert(originalDuration-shorterState.duration>3)
  assert.equal(await page.locator('.bookmark-mark').count(),0)
  assert.equal(shorterState.subDelay,0)
  assert.equal((await snapshot()).tracks.filter(track=>track.kind==='sub').length,2)
  setStage('cut-remote-attach')
  await by('tracks').click()
  await by('find-subs').click()
  const beforePreview=(await snapshot()).tracks.filter(track=>track.kind==='sub' && track.selected).map(track=>track.id)
  await page.locator('.sub-hit').filter({hasText:'字幕库'}).first().getByTestId('preview-sub').click()
  await by('cue-0').waitFor()
  assert.match(await by('cue-0').innerText(),/合并测试/)
  await by('cue-bad').click()
  assert.equal(await by('cue-bad').getAttribute('aria-pressed'),'true')
  await by('cue-good').click()
  assert.equal(await by('cue-good').getAttribute('aria-pressed'),'true')
  assert.equal(await by('cue-bad').getAttribute('aria-pressed'),'false')
  await page.keyboard.press('Escape')
  await until(async()=>by('preview-sub').first().evaluate(button=>button===document.activeElement))
  assert.match(await by('sub-result').first().innerText(),/匹配此版本/)
  await by('preview-sub').first().click()
  await by('apply-preview').waitFor()
  assert.equal(await by('cue-good').getAttribute('aria-pressed'),'true')
  assert.deepEqual((await snapshot()).tracks.filter(track=>track.kind==='sub' && track.selected).map(track=>track.id),beforePreview)
  await by('apply-preview').click()
  checks.push('subtitle-preview-without-switch')
  await by('online-panel').waitFor({state:'detached'})
  await reselect('Film.chs.srt')
  assert.equal(server.subtitleDownloads,1)
  setStage('cut-local-reselect')
  await switchCut('stream-A')
  await selected('en.srt')
  assert.equal(await page.locator('.bookmark-mark').count(),1)
  checks.push('bookmark-editions')
  await until(async()=> (await snapshot()).subDelay===0.1)
  assert.equal((await snapshot()).duration,originalDuration)
  await stableLoopPoint(14)
  assert.equal((await snapshot()).subtitleVisible,false)
  await stableLoopPoint(17)
  await until(async()=> (await snapshot()).subtitleVisible)
  checks.push(stage)
  setStage('cut-remote-reselect')
  await switchCut('stream-B')
  await selected('Film.chs.srt')
  assert.equal((await snapshot()).subDelay,0)
  assert.equal((await snapshot()).duration,shorterState.duration)
  await stableLoopPoint(14)
  await until(async()=> (await snapshot()).subtitleVisible)
  await stableLoopPoint(1)
  assert.equal(server.subtitleDownloads,1)
  checks.push(stage)
  setStage('cut-restored-track')
  await reselect('Film.chs.srt')
  await by('tracks').click()
  await by('sub-style').click()
  await by('secondary-sub').click()
  await by('secondary-sub-1').click()
  await until(async()=> (await snapshot()).secondarySubtitle===1)
  await by('tracks').click()
  await by('back').click()
  await by('quick-play').click()
  await selected('Film.chs.srt')
  await until(async()=> (await snapshot()).secondarySubtitle===1)
  assert.equal(server.subtitleDownloads,1)
  checks.push(stage)
  setStage('cut-explicit-off')
  await by('tracks').click()
  await by('subtitle-0').click()
  await until(async()=>!(await snapshot()).tracks.some(entry=>entry.kind==='sub' && entry.selected))
  await page.keyboard.press('Escape')
  await by('back').click()
  await by('quick-play').click()
  await until(async()=> (await snapshot()).position>0.6)
  assert(!(await snapshot()).tracks.some(entry=>entry.kind==='sub' && entry.selected))
  assert.equal((await snapshot()).secondarySubtitle,0)
  assert.equal(server.subtitleDownloads,1)
  await by('tracks').click()
  await by('subtitle-2').click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.id===2 && track.lang==='eng' && track.selected))
  await page.keyboard.press('Escape')
  await by('back').click()
  checks.push(stage)
  setStage('cut-remux')
  setSubtitleFixture(fileURLToPath(new URL('.local/cut-subs-'+process.pid+'/',root)))
  mkdirSync(subtitleFixture,{recursive:true})
  const remux=subtitleFixture+'WaveFlow.mkv'
  execFileSync('ffmpeg',['-v','error','-y','-i',fixture+'WaveFlow 01.mkv','-map','0:v','-map','0:a','-map','0:s:1','-map','0:s:0','-c','copy',remux])
  server.editionFiles={'stream-B':remux}
  await by('quick-play').click()
  await until(async()=> (await snapshot()).position>0.6)
  const track=(await snapshot()).tracks.find(entry=>entry.kind==='sub' && entry.selected)
  assert.equal(track?.lang,'eng')
  assert.equal(track?.id,1)
  await by('back').click()
  checks.push(stage)
  setStage('cut-missing-cache')
  execFileSync('ffmpeg',['-v','error','-y','-i',fixture+'WaveFlow 01.mkv','-map','0:v','-map','0:a','-map','0:s:0','-c','copy',remux])
  server.editionFiles={'stream-A':remux}
  const missingKey=await page.evaluate(async()=>{
    const [source]=await window.__TAURI_INTERNALS__.invoke('sources')
    const key=JSON.stringify(['assrt',source.id,'video:film','stream-A'])
    localStorage.setItem(key,JSON.stringify({id:0,index:0,name:'missing.srt',provider:'remote'}))
    localStorage.setItem('preferredSub','en')
    return key
  })
  await by('quick-play').click()
  await until(async()=> (await snapshot()).position>0.6)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  await switchCut('stream-A')
  await until(async()=> (await snapshot()).tracks.some(entry=>entry.selected && entry.title==='Source SRT'))
  assert.equal(await page.evaluate(key=>localStorage.getItem(key),missingKey),null)
  assert.equal(server.subtitleDownloads,1)
  checks.push(stage)
  setStage('cut-source-with-file-secondary')
  await dropEvent('drop',[fileURLToPath(new URL('.local/fixture/en.srt',root))])
  const attached=await selected('en.srt')
  await by('tracks').click()
  await by('server-subs-0').click()
  await selected('Source SRT')
  await by('sub-style').click()
  await by('secondary-sub').click()
  await by('secondary-sub-'+attached).click()
  await until(async()=> (await snapshot()).secondarySubtitle===attached)
  await by('tracks').click()
  await by('back').click()
  await by('quick-play').click()
  await selected('Source SRT')
  await until(async()=>{
    const status=await snapshot()
    return status.tracks.some(entry=>entry.kind==='sub' && entry.title==='en.srt' && entry.id===status.secondarySubtitle)
  })
  await by('tracks').click()
  await by('sub-style').click()
  await by('secondary-sub').click()
  await by('secondary-sub-0').click()
  await until(async()=> (await snapshot()).secondarySubtitle===0)
  await by('tracks').click()
  await by('back').click()
  checks.push(stage)
  setStage('cut-manual-priority')
  server.delaySubtitle=true
  await by('quick-play').click()
  await until(()=>server.releaseSubtitle)
  await by('tracks').click()
  await by('subtitle-1').click()
  await until(async()=> (await snapshot()).tracks.some(entry=>entry.kind==='sub' && entry.id===1 && entry.selected))
  server.delaySubtitle=false
  server.releaseSubtitle()
  await until(()=>by('server-subs-0').isEnabled())
  const subs=(await snapshot()).tracks.filter(entry=>entry.kind==='sub')
  assert.equal(subs.length,1)
  assert(subs[0].selected)
  await page.keyboard.press('Escape')
  await by('back').click()
  await by('quick-play').click()
  await until(async()=> (await snapshot()).position>0.6)
  assert((await snapshot()).tracks.some(entry=>entry.kind==='sub' && entry.lang!=='eng' && entry.selected))
  checks.push(stage)
  await by('tracks').click()
  await by('sub-style').click()
  setStage('cut-server-secondary')
  await by('secondary-sub').click()
  await by('secondary-sub-source-0').click()
  /** 主轨始终是中文，外部英文仅作为顶部副轨挂载。 */
  const serverSecondary=async()=>{
    const state=await snapshot()
    const subtitles=state.tracks.filter(track=>track.kind==='sub')
    return subtitles.length===2 && subtitles.some(track=>track.id===1 && track.selected) &&
      subtitles.some(track=>track.id===state.secondarySubtitle && track.title==='Source SRT')
  }
  await until(serverSecondary)
  await by('tracks').click()
  await by('back').click()
  checks.push(stage)
  setStage('cut-server-secondary-restore')
  await by('quick-play').click()
  await until(serverSecondary)
  await by('tracks').click()
  await by('sub-style').click()
  await by('secondary-sub').click()
  await by('secondary-sub-0').click()
  await until(async()=> (await snapshot()).secondarySubtitle===0)
  await by('tracks').click()
  await by('back').click()
  await by('quick-play').click()
  await until(async()=> (await snapshot()).position>0.6)
  assert.equal((await snapshot()).secondarySubtitle,0)
  assert.equal((await snapshot()).tracks.filter(track=>track.kind==='sub').length,1)
  checks.push(stage)
  setStage('cut-server-secondary-cancel')
  server.releaseSubtitle=undefined
  server.delaySubtitle=true
  await by('tracks').click()
  await by('sub-style').click()
  await by('secondary-sub').click()
  await by('secondary-sub-source-0').click()
  await until(()=>server.releaseSubtitle)
  await by('style-back').click()
  await by('subtitle-0').click()
  await until(async()=> !(await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected))
  server.delaySubtitle=false
  server.releaseSubtitle()
  await until(()=>by('server-subs-0').isEnabled())
  assert.equal((await snapshot()).tracks.filter(track=>track.kind==='sub').length,1)
  assert.equal((await snapshot()).secondarySubtitle,0)
  await by('tracks').click()
  await by('back').click()
  checks.push(stage)
}


/** 两季实际封装的中文配音轨更换编号，第二季的旧编号换成导演评论。 */
export function audioFixtures(missingTaiwan=false) {
  const folder=new URL('.local/audio-editions/',root)
  mkdirSync(folder,{recursive:true})
  const seasons=[['陆配普通话','台配国语 5.1'],['陆配普通话','台配 · 導演講評','台灣國語']]
  if (missingTaiwan) {
    seasons[1].pop()
  }
  for (const [index,titles] of seasons.entries()) {
    const file=fileURLToPath(new URL('Port.S0'+(index+1)+'E01.mkv',folder))
    execFileSync('ffmpeg',['-v','error','-y','-i',fixture+'WaveFlow 01.mkv','-map','0:v:0',
      ...titles.flatMap(()=>['-map','0:a:0']),'-c','copy',
      ...titles.flatMap((title,track)=>['-metadata:s:a:'+track,'language=chi','-metadata:s:a:'+track,'title='+title,
        '-disposition:a:'+track,track===0?'default':'0']),file])
  }
  return folder
}


/** 在真实播放面板选定配音并开启本剧跟随。 */
export async function followTaiwanAudio() {
  await by('tracks').click()
  await by('audio-tab').click()
  await by('audio-2').click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.selected && track.title==='台配国语 5.1'))
  await by('subtitle-tab').click()
  await by('playback-defaults').click()
  await by('preferred-audio').click()
  await by('preferred-audio-follow').click()
  await by('defaults-back').click()
  await page.keyboard.press('Escape')
}


/** 核对跨季、不同来源及同片不同剪辑的音轨选择。 */
export async function audioEditions() {
  const folder=audioFixtures()
  await add('local','Audio',fileURLToPath(folder))
  await by('mode').click()
  await by('episodes').click()
  await by('season').waitFor()
  await by('hero-play').click()
  await until(async()=> (await snapshot()).position>0.3)
  await followTaiwanAudio()
  await by('back').click()
  await by('season').click()
  await by('season-season:.local:02').click()
  await until(async()=>await by('video').innerText().then(title=>title.includes('S02E01')))
  await by('hero-play').click()
  await until(async()=> (await snapshot()).position>0.5)
  const audio=(await snapshot()).tracks.filter(track=>track.kind==='audio')
  assert.equal(audio.length,3)
  assert.equal(audio.find(track=>track.selected)?.id,3)
  await by('back').click()
  checks.push('audio-edition-season')
  setStage('audio-edition-isolation')
  const other=new URL('.local/audio-editions-other/',root)
  mkdirSync(other,{recursive:true})
  for (const name of ['Port.S01E01.mkv','Port.S02E01.mkv']) {
    copyFileSync(new URL(name,folder),new URL(name,other))
  }
  await add('local','Other',fileURLToPath(other))
  await by('mode').click()
  await by('episodes').click()
  await by('season').click()
  await by('season-season:.local:02').click()
  await until(async()=>await by('video').innerText().then(title=>title.includes('S02E01')))
  await by('hero-play').click()
  await until(async()=> (await snapshot()).position>0.5)
  const selected=(await snapshot()).tracks.find(track=>track.kind==='audio' && track.selected)
  assert.equal(selected?.id,1)
  assert.equal(selected?.title,'陆配普通话')
  await by('back').click()
  checks.push(stage)
  setStage('audio-cut-match')
  setMediaServer(await startMediaServer())
  const files={'stream-A':new URL('Port.S01E01.mkv',folder),'stream-B':new URL('Port.S02E01.mkv',folder)}
  mediaServer.fixture.editionFiles=files
  await add('emby','Cuts',mediaServer.url+'/emby')
  await by('quick-play').click()
  await until(async()=> (await snapshot()).position>0.4)
  await by('tracks').click()
  await by('audio-tab').click()
  await by('audio-2').click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.selected && track.title==='台配国语 5.1'))
  await page.keyboard.press('Escape')
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  const point=(await snapshot()).position

  /** 等实际媒体版本和音轨同时就绪，不能把菜单显示值当作内核选择。 */
  async function cut(version,title) {
    const previous=mediaServer.played.length
    await by('picture').click()
    await by('versions').click()
    await by('versions-'+version).click()
    await until(async()=>{
      const current=await snapshot()
      return mediaServer.played.slice(previous).includes(version) && current.loaded && current.paused &&
        Math.abs(current.position-point)<0.2 && current.tracks.some(track=>track.kind==='audio' && track.selected && track.title===title)
    })
  }

  await cut('stream-B','台灣國語')
  checks.push(stage)
  setStage('audio-cut-override')
  await by('tracks').click()
  await by('audio-tab').click()
  await by('audio-1').click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.selected && track.title==='陆配普通话'))
  await page.keyboard.press('Escape')
  await cut('stream-A','台配国语 5.1')
  await cut('stream-B','陆配普通话')
  checks.push(stage)
  setStage('audio-remux')
  files['stream-A']=files['stream-B']
  await cut('stream-A','台灣國語')
  await by('back').click()
  checks.push(stage)
}


/** 使用隔离双列表原盘，确认切换不串进度、再次打开恢复选择、失效编号回退主片。 */
export async function discPlayback() {
  const folder=resolve(process.env.WAVEFLOW_TEST_DISC,'Film')
  const key=resolve(folder,'BDMV/index.bdmv')
  const image=resolve(process.env.WAVEFLOW_TEST_DISC,'Disc.iso')
  await dropEvent('drop',[folder])
  await until(async()=> (await snapshot()).position>5.5)
  await page.keyboard.press('Shift')
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  await by('picture').click()
  assert.equal(await by('versions').getAttribute('data-value'),'mpls:00007')
  await by('versions').click()
  assert.match(await by('versions-mpls:00008').innerText(),/00:00:16/)
  await by('versions-mpls:00008').click()
  await until(async()=>Math.abs((await snapshot()).duration-16)<0.2 && await by('tracks').isEnabled())
  assert((await snapshot()).position<1)
  assert((await snapshot()).paused)
  await by('back').click()
  await by('player').waitFor({state:'detached'})
  await dropEvent('drop',[key])
  await until(async()=> (await snapshot()).position>0.4)
  assert(Math.abs((await snapshot()).duration-16)<0.2)
  await by('picture').click()
  await by('versions').click()
  await by('versions-mpls:00007').click()
  await until(async()=> (await snapshot()).duration>24 && (await snapshot()).position>=5)
  assert((await snapshot()).position<10)
  await by('back').click()
  await by('player').waitFor({state:'detached'})
  await page.evaluate(path=>localStorage.setItem(JSON.stringify(['version',null,path]),'mpls:99999'),image)
  await dropEvent('drop',[image])
  await until(async()=> (await snapshot()).position>0.4)
  assert((await snapshot()).duration>24)
  assert.equal(await page.evaluate(path=>localStorage.getItem(JSON.stringify(['version',null,path])),image),'mpls:00007')
  await by('back').click()
  await by('player').waitFor({state:'detached'})
  setStage('disc-library')
  await add('local','Blu-ray',folder)
  await by('video').waitFor()
  await by('video').click()
  await until(async()=> (await snapshot()).position>0.4)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  await stableLoopPoint(12)
  await by('back').click()
  await by('continue').first().waitFor()
  const shelf=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('personal_shelf'))
  assert(shelf.some(entry=>entry.version==='mpls:00007' && entry.position===12 && entry.key.endsWith('index.bdmv')))
  await by('continue').first().click()
  await until(async()=> (await snapshot()).position>=12 && (await snapshot()).position<14)
  await by('back').click()
  checks.push(stage)
}


/** 用同一段隔行素材对照自动处理和原始输出，采样实际解码时钟与丢帧。 */
export async function pictureProcessing() {
  for (const [enabled,enhance] of [[false,false],[true,false],[true,true]]) {
    const file=resolve(sandbox,'interlaced-'+enabled+'-'+enhance+'.mkv')
    execFileSync('ffmpeg',['-v','error','-y','-f','lavfi','-i','testsrc2=size=640x360:rate=50:duration=6',
      '-vf','tinterlace=interleave_top','-flags','+ildct+ilme','-c:v','libx264','-preset','veryfast','-x264-params','tff=1:threads=3',file])
    await page.evaluate(({enabled,enhance})=>{
      localStorage.setItem('autoDeinterlace',enabled?'on':'off')
      localStorage.setItem('hqUpscale',enhance?'on':'off')
      localStorage.setItem('reduceBanding',enhance?'on':'off')
      localStorage.removeItem('decoder')
    },{enabled,enhance})
    await dropEvent('drop',[file])
    await until(async()=> (await snapshot()).position>1.3)
    const warm=await snapshot()
    await until(async()=> (await snapshot()).position>4.5)
    const info=await signal()
    const snap=await snapshot()
    const startup=warm.dropped+warm.decoderDropped
    checks.push({enabled,enhance,decoder:snap.decoder,deint:info.deinterlacing,scale:info.upscaler,rate:info.estimatedFps,startup,steady:snap.dropped+snap.decoderDropped-startup})
    assert.equal(info.deinterlacing,enabled)
    assert.equal(info.deband,enhance)
    assert.equal(info.upscaler,enhance?'ewa_lanczossharp':'lanczos')
    await by('back').click()
    await by('player').waitFor({state:'detached'})
  }
}


/** 同一合成样片分别走自动、兼容、软解，记录实际选择而非要求机器具备特定硬件。 */
export async function decodeMatrix() {
  for (const [codec,encoder,extra] of [
    ['h264','libx264',['-preset','ultrafast']],
    ['hevc','libx265',['-preset','ultrafast','-x265-params','pools=2:log-level=error']],
    ['av1','libaom-av1',['-cpu-used','8','-usage','realtime']],
    ['vp9','libvpx-vp9',['-deadline','realtime','-cpu-used','8']]
  ]) {
    const file=resolve(sandbox,'decode-'+codec+'.mkv')
    execFileSync('ffmpeg',['-v','error','-y','-f','lavfi','-i','testsrc2=size=320x180:rate=24000/1001',
      '-f','lavfi','-i','anullsrc=cl=5.1:r=48000','-t','5','-threads','3','-c:v',encoder,...extra,
      '-pix_fmt',codec==='h264'?'yuv420p':'yuv420p10le','-c:a','ac3',file])
    for (const [decoder,expected] of [['auto','auto-safe'],['compatible','auto-copy'],['software','no']]) {
      setStage('decode-'+codec+'-'+decoder)
      await page.evaluate(policy=>{
        localStorage.setItem('decoder',policy)
        localStorage.setItem('soundProfile','voice')
        localStorage.setItem('channels','stereo')
        localStorage.setItem('mute','true')
      },decoder)
      const start=Date.now()
      await dropEvent('drop',[file])
      await until(async()=> (await snapshot()).position>0.1)
      const firstClock=Date.now()-start
      await until(async()=> (await snapshot()).position>0.65)
      const snap=await snapshot()
      const info=await signal()
      checks.push({stage,firstClock,actual:snap.decoder,format:info.pixelFormat,drops:snap.dropped+snap.decoderDropped,avsync:snap.avsync})
      assert.equal(snap.codec,codec)
      assert.equal(snap.width,320)
      assert.equal(info.soundProfile,'voice')
      assert.equal(info.channelMode,'stereo')
      assert.equal(info.decodePolicy,expected)
      assert.equal(info.audioChannels.startsWith('5.1'),true)
      assert.equal(info.speakers,'stereo')
      if (decoder==='software') {
        assert(['no',''].includes(snap.decoder))
      }
      await by('back').click()
      await by('player').waitFor({state:'detached'})
    }
  }
}


/** 用固定元数据的合成色条回读输入和显示信号，不采集桌面，也不读取私人影片。 */
export async function displayLevels() {
  for (const [levels,flag,primaries,transfer,matrix] of [
    ['limited','tv','bt709','bt709','bt709'],
    ['full','pc','bt709','bt709','bt709'],
    ['limited','tv','bt2020','smpte2084','bt2020nc'],
    ['limited','tv','bt2020','arib-std-b67','bt2020nc']
  ]) {
    setStage('levels-'+flag+'-'+transfer)
    const file=resolve(sandbox,stage+'.mkv')
    const video=transfer==='smpte2084'
      ?['-c:v','libx265','-x265-params','log-level=error:pools=2','-pix_fmt','yuv420p10le']
      :['-c:v','libx264','-pix_fmt','yuv420p']
    execFileSync('ffmpeg',['-v','error','-y','-f','lavfi','-i','smptebars=size=640x360:rate=24','-t','30',
      '-vf','scale=in_range=tv:out_range='+flag+',setparams=range='+flag+':color_primaries='+primaries+':color_trc='+transfer+':colorspace='+matrix,...video,'-preset','ultrafast',
      '-color_range',flag,'-color_primaries',primaries,'-color_trc',transfer,'-colorspace',matrix,file])
    const stream=JSON.parse(execFileSync('ffprobe',['-v','error','-show_entries','stream=color_transfer,color_range','-of','json',file])).streams[0]
    assert.deepEqual([stream.color_transfer,stream.color_range],[transfer,flag],JSON.stringify(stream))
    await dropEvent('drop',[file])
    await until(async()=> (await snapshot()).position>0.3)
    await by('toggle').click()
    const source=await signal()
    checks.push([stage,source.primaries,source.transfer,source.inputLevels,source.targetPrimaries,source.targetTransfer,source.outputLevels].join(':'))
    assert.equal(source.inputLevels,levels)
    assert.equal(source.transfer==='pq',transfer==='smpte2084')
    assert.equal(source.sdrShader,transfer==='bt709' && source.targetPrimaries==='bt.709')
    if (transfer==='arib-std-b67') {
      assert.equal(source.dynamicRange,'HLG')
    }
    if (transfer==='smpte2084') {
      assert.match(source.dynamicRange,/^HDR/)
    }
    assert.equal(source.outputLevels,'full')
    assert.deepEqual([source.brightness,source.contrast,source.saturation],[0,0,0])
    await by('picture').click()
    await by('picture-output').click()
    await by('hdr').click()
    await by('hdr-sdr').click()
    await until(async()=> (await signal()).targetTrc==='srgb')
    assert.equal((await signal()).inputLevels,levels)
    await by('hdr').click()
    await by('hdr-auto').click()
    await until(async()=> (await signal()).targetTrc==='auto')
    await by('picture-back').click()
    await page.keyboard.press('Escape')
    await by('picture-panel').waitFor({state:'detached'})
    await by('back').click()
    await by('player').waitFor({state:'detached'})
  }
}


/** 用独立回环设备核对 SOAP 分页、原片和外挂，不访问局域网设备。 */
export async function dlnaLibrary() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  setStage('dlna-connect')
  await by('add').click()
  await by('kind-dlna').waitFor()
  const picker=page.locator('.provider-picker')
  const viewport=await page.context().newCDPSession(page)
  await viewport.send('Emulation.setDeviceMetricsOverride',{width:860,height:480,deviceScaleFactor:1,mobile:false})
  await until(async()=>picker.evaluate(element=>element.scrollHeight>element.clientHeight && !element.getAnimations().length))
  assert(await picker.evaluate(element=>{
    const header=element.parentElement.querySelector('.sheet-bar')
    const top=header.getBoundingClientRect().top
    element.scrollTop=element.scrollHeight
    const bounds=element.querySelector('[data-testid="direct-open"]').getBoundingClientRect()
    return element.scrollTop>0 && header.getBoundingClientRect().top===top && top>=0 &&
      bounds.top>=header.getBoundingClientRect().bottom && bounds.bottom<=Math.min(innerHeight,element.getBoundingClientRect().bottom)
  }))
  await viewport.send('Emulation.clearDeviceMetricsOverride')
  await viewport.detach()
  assert(await picker.evaluate(element=>{
    const buttons=[...element.querySelectorAll('.protocols button')]
    return element.scrollWidth<=element.clientWidth && buttons.length===8 &&
      buttons.every(button=>button.scrollWidth<=button.clientWidth && button.offsetHeight<=76)
  }))
  await by('kind-dlna').click()
  assert.equal(await by('password').count(),0)
  await by('endpoint').fill(mediaServer.url+'/dlna/invalid.xml')
  await by('save').click()
  await page.locator('.add-source .error').waitFor()
  assert.equal((await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('sources'))).length,0)
  await by('provider-back').click()
  await page.keyboard.press('Escape')
  await add('dlna','',mediaServer.url+'/dlna/root.xml')
  await by('folder').waitFor()
  const [source]=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('sources'))
  assert.equal(source.name,'Living Room')
  assert.equal(source.secured,false)
  assert.match(await by('folder').innerText(),/Films/)
  await by('folder').click()
  setStage('dlna-pagination')
  await until(async()=>await by('video').count()===2)
  assert.deepEqual(server.dlna.offsets,[0,2])
  await until(()=>server.dlna.images>0)
  const film=by('video').filter({hasText:'Wind & Sea'})
  await film.click()
  assert.match(await by('synopsis').innerText(),/Harbour/)
  await by('nav-back').click()
  await film.waitFor()
  assert.deepEqual(server.dlna.offsets,[0,2])
  const hits=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('search_titles',{term:'Wind & Sea'}))
  assert.equal(hits.length,1)
  assert.equal(hits[0].item.detail,'2023')
  assert(!JSON.stringify(hits).includes('temporary='))
  checks.push(stage)
  setStage('dlna-snapshot')
  server.dlna.changePage=true
  const cached=await page.evaluate(async id=>{
    const invoke=window.__TAURI_INTERNALS__.invoke
    const request={id,key:'dlna:A&B'}
    const previous=await invoke('directory_snapshot',request)
    const error=await invoke('browse',request).then(()=>null,reason=>reason)
    return {previous,error,after:await invoke('directory_snapshot',request)}
  },source.id)
  server.dlna.changePage=false
  assert.equal(cached.error,'protocol')
  assert.equal(cached.previous.length,2)
  assert.deepEqual(cached.after,cached.previous)
  checks.push(stage)
  setStage('dlna-play')
  await film.click()
  await by('detail-play').click()
  await until(async()=> (await snapshot()).position>0.2)
  await by('toggle').click()
  await stableLoopPoint(12)
  assert(server.dlna.streams>0)
  assert(server.dlna.ranged)
  await by('tracks').click()
  await by('server-subs-0').click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.external && track.selected && track.title==='SRT 1'))
  assert.equal(server.dlna.captions,1)
  await by('tracks').click()
  await by('back').click()
  checks.push(stage)
  setStage('dlna-resume')
  await until(async()=>await by('player').count()===0)
  const position=await page.evaluate(id=>window.__TAURI_INTERNALS__.invoke('position',{id,key:'dlna:film1'}),source.id)
  assert.equal(position,12)
  await page.reload()
  await by('folder').waitFor()
  await by('folder').click()
  await film.click()
  await by('detail-play').click()
  const restored=await until(async()=>{
    const state=await snapshot()
    return state.loaded && !state.seeking && state.position>=11.8 && state
  },5000)
  assert(restored.position<14)
  await by('back').click()
  checks.push(stage)
  setStage('dlna-remove')
  await by('source-menu').click()
  await requestSourceRemoval(by('source').first())
  await by('confirm-remove').click()
  await until(async()=>!(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('sources'))).length)
  assert.equal(server.dlna.auth,false)
  assert.equal(await page.evaluate(id=>window.__TAURI_INTERNALS__.invoke('position',{id,key:'dlna:film1'}),source.id),null)
  assert.equal(server.reports.length,0)
  assert.equal((await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('search_titles',{term:'Wind & Sea'}))).length,0)
  checks.push(stage)
}
