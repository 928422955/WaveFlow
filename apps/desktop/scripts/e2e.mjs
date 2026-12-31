import assert from 'node:assert/strict'
import { spawn, execFileSync } from 'node:child_process'
import { copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync } from 'node:fs'
import { rm } from 'node:fs/promises'
import { once } from 'node:events'
import { createServer as createSocket } from 'node:net'
import { basename, dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { setTimeout as sleep } from 'node:timers/promises'
import { createServer, preview as serveBuild } from 'vite'
import { chromium } from 'playwright-core'
import { startMediaServer } from './media-server.mjs'
import { bufferBenchmark,makeBenchmarkFilm } from './buffer-benchmark.mjs'
import { playbackPerformance } from './playback-perf.mjs'
import { localFirst,largeHome,coldHome } from './local-first.mjs'
import { subtitleServer, verifyFiltering } from './subtitle-filtering.mjs'
import { recordLibrarySample } from './library-metrics.mjs'
import './fixture.mjs'

const root = new URL('../../../',import.meta.url)
const fixture = fileURLToPath(new URL('.local/fixture/',root))
const testRoot=realpathSync(fileURLToPath(new URL('.local/',root)))
const sandbox=mkdtempSync(resolve(testRoot,'desktop-session-'))
const exe = resolve(process.env.CARGO_TARGET_DIR ?? fileURLToPath(new URL('target/',root)),'debug/waveflow.exe')
const webPort=Number(process.env.WAVEFLOW_TEST_PORT??1420)
const webOrigin='http://127.0.0.1:'+webPort
const checks = []
const errors = []
const chosenPicture=fileURLToPath(new URL('.local/discovery-art-'+process.pid+'-'+Date.now()+'.jpg',root))
let app
let browser
let page
let vite
let mediaServer
let launchCopy
let subtitleFixture
let subtitleMock
let stage='setup'

/** 限制轮询时间，失败只报告阶段名称，不输出用户媒体路径或凭据。 */
async function until(read, timeout=15000) {
  const deadline = Date.now()+timeout
  while (Date.now()<deadline) {
    const result=await read()
    if (result) {
      return result
    }
    await sleep(100)
  }
  throw new Error('Timeout: '+stage)
}

/** 只读当前测试进程的日志，限制每条记录只能包含时间、级别和固定原因。 */
function syncWarnings(reason) {
  const file=resolve(sandbox,'WaveFlow-test-'+app.pid,'logs','waveflow_rCURRENT.log')
  let content
  try {
    content=readFileSync(file,'utf8')
  } catch (error) {
    if (error.code==='ENOENT') {
      return 0
    }
    throw error
  }
  const lines=content.split(/\r?\n/).slice(0,-1)
  for (const line of lines) {
    if (/^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d WARN update_failed stage=[a-z]+ (reason=[a-z]+ http=\d{1,3} received=\d+ total=\d+|io=[A-Za-z]+)$/.test(line)) {
      continue
    }
    assert(/^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d WARN (quality_failed (choices|prepare) (Incompatible|Denied|Unavailable|Rejected|Rollback|Network|Track|Protocol)|background_failed (Metadata|Scan|Subtitles|Update)|progress_sync (MissingSession|ResumeUnavailable|SourceUnavailable|ReportFailed|CheckpointUnavailable|RemoteChanged|QueueUnavailable))$/.test(line),'Unexpected log payload')
  }
  return lines.filter(line=>line.endsWith(' '+reason)).length
}

/** 等本次真实异常写入，再确认播放器没有展示同步提示或暂停。 */
async function expectSilentSync(reason,before) {
  await until(()=>syncWarnings(reason)>before)
  assert.equal(syncWarnings(reason),before+1)
  assert.equal(await by('sync-failed').count(),0)
  assert(!(await snapshot()).paused)
}

/** 在本机选择空闲调试端口，不改全局 WebView2 设置。 */
async function freePort() {
  const socket=createSocket()
  socket.listen(0,'127.0.0.1')
  await once(socket,'listening')
  const port=socket.address().port
  await new Promise(resolve=>socket.close(resolve))
  return port
}

/** 分包采样直接服务本次构建的静态文件，不开启 HMR 或重编译模块。 */
async function startRenderer() {
  const source=process.env.WAVEFLOW_TEST_ROOT??process.cwd()
  const server={host:'127.0.0.1',port:webPort,strictPort:true}
  if (process.env.WAVEFLOW_BENCH_BUILT==='1') {
    assert(process.env.WAVEFLOW_TEST_ROOT && process.env.WAVEFLOW_BENCH_SERIES)
    return serveBuild({configFile:false,root:source,build:{outDir:source},preview:server,logLevel:'error'})
  }
  const dev=await createServer({
    root:source,
    resolve:{alias:{'@':resolve(source,'src')}},
    configFile:fileURLToPath(new URL('../vite.config.ts',import.meta.url)),
    cacheDir:fileURLToPath(new URL('.local/vite-'+webPort,root)),
    server:{...server,watch:null,hmr:false},
    logLevel:'error'
  })
  await dev.listen()
  return dev
}

/** 只连接本次进程的 WebView2，页面环境从本地 Vite 加载。 */
async function launch(restart=false) {
  const port=await freePort()
  if (process.env.WAVEFLOW_SUB_FILTER==='1') {
    subtitleMock=await subtitleServer()
    process.env.WAVEFLOW_TEST_SUBTITLE_PORT=String(subtitleMock.port)
  }
  vite??=await startRenderer()
  const args=[]
  if (!process.env.WAVEFLOW_BUFFER_TEST && !process.env.WAVEFLOW_LOCAL_FIRST && !process.env.WAVEFLOW_BENCH_SWITCH && !process.env.WAVEFLOW_DESIGN && !process.env.WAVEFLOW_BENCH_LIBRARY && !process.env.WAVEFLOW_SOAK_SECONDS && !process.env.WAVEFLOW_NETWORK_ROUNDS && !process.env.WAVEFLOW_PLAYBACK_PERF) {
    launchCopy=fileURLToPath(new URL('.local/启动测试 '+process.pid+'-'+Date.now()+'.mkv',root))
    copyFileSync(fixture+'WaveFlow 01.mkv',launchCopy)
    args.push(launchCopy,fixture+'en.srt','https://example.invalid/test.mkv',fixture+'WaveFlow 01.mkv')
  }
  const openWith=process.env.WAVEFLOW_BUFFER_TEST==='launch'
  if (openWith) {
    args.push(makeBenchmarkFilm(sandbox).film)
  }
  const launched=performance.now()
  app=spawn(exe,args,{windowsHide:true,stdio:'ignore',env:{
    ...process.env,WAVEFLOW_E2E:'1',TMP:sandbox,TEMP:sandbox,
    WAVEFLOW_E2E_ARTWORK:chosenPicture,
    WEBVIEW2_USER_DATA_FOLDER:resolve(sandbox,'webview'),
    WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS:'--remote-debugging-port='+port+' --remote-debugging-address=127.0.0.1 --disable-backgrounding-occluded-windows --disable-background-timer-throttling --disable-renderer-backgrounding'
  }})
  app.on('error',()=>errors.push('spawn'))
  const address='http://127.0.0.1:'+port
  await until(async()=>{
    if (app.exitCode!==null || errors.length) {
      throw new Error('Native startup failed: '+app.exitCode)
    }
    return fetch(address+'/json/version').then(result=>result.ok).catch(()=>false)
  })
  browser=await chromium.connectOverCDP(address)
  page=await until(()=>browser.contexts().flatMap(context=>context.pages()).find(tab=>new URL(tab.url()).origin===webOrigin))
  page.setDefaultTimeout(6000)
  if (!process.env.WAVEFLOW_PREVIEW && !process.env.WAVEFLOW_COMPOSITE && !process.env.WAVEFLOW_DESIGN) {
    const session=await page.context().newCDPSession(page)
    await session.send('Emulation.setFocusEmulationEnabled',{enabled:true})
    await page.waitForFunction(()=>!!window.__TAURI_INTERNALS__)
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('plugin:window|set_position',{label:'main',value:{Physical:{x:-16000,y:-16000}}}))
  }
  page.on('pageerror',error=>errors.push({stage,name:error.name,component:error.stack?.match(/[a-zA-Z]+\.vue[^\s)]*:\d+:\d+/)?.[0].split('?')[0]}))
  if (restart) {
    return
  }
  if (openWith) {
    await by('player').waitFor()
    await page.waitForFunction(async()=>{
      const state=await window.__TAURI_INTERNALS__.invoke('snapshot')
      return state.loaded && state.width===3840 && state.frameReady && !state.seeking
    },null,{polling:16})
    const processToFrameMs=Math.round(performance.now()-launched)
    const info=await until(async()=>{
      const current=await signal()
      return current?.startup?.clockMs!=null && current
    })
    checks.push({processToFrameMs,startup:info.startup,render:info.render})
    assert.deepEqual(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('startup_files')),[])
    const {engineMs,beforePlayMs,engineReused}=info.startup
    assert(engineReused && (!engineMs || info.render.initMs-engineMs>beforePlayMs),
      'Native warmup did not start before player navigation')
    return
  }
  if (launchCopy) {
    stage='open-with'
    await by('player').waitFor()
    await until(async()=> (await snapshot()).position>0.4)
    if (process.env.WAVEFLOW_COMPOSITE==='1') {
      await until(async()=> (await snapshot()).subInset>0)
      await verify('native-composite',verifyComposite)
      return
    }
    assert.match(await page.locator('.player header strong').innerText(),/启动测试/)
    if (process.env.WAVEFLOW_CONTEXT==='1') {
      await verify('player-context-menu',verifyContextMenu)
      return
    }
    await by('contents').click()
    assert.equal(await by('queue-entry').count(),2)
    assert.deepEqual(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('startup_files')),[])
    await by('back').click()
    await by('add').waitFor()
    assert.equal(await by('source').count(),0)
    checks.push('open-with')
    stage='launch'
  }
  await by('add').waitFor()
  await page.evaluate(startup=>{
    localStorage.clear()
    if (startup) {
      localStorage.setItem('automaticUpdates','off')
    }
  },!!process.env.WAVEFLOW_BUFFER_TEST)
  await page.reload()
  await by('add').waitFor()
}

/** 仅对临时片库做完整进程重启，最后一次正常关闭仍清理本轮凭据。 */
async function restartLibrary() {
  assert(process.env.WAVEFLOW_LOCAL_FIRST && dirname(sandbox)===testRoot)
  const marker=resolve(sandbox,'keep-catalog')
  const previous=app.pid
  writeFileSync(marker,'restart')
  try {
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('plugin:window|close',{label:'main'})).catch(()=>{})
    await until(()=>app.exitCode!==null,5000)
    await browser.close()
  } finally {
    rmSync(marker,{force:true})
  }
  await launch(true)
  assert.notEqual(app.pid,previous)
  return page
}

/** 以独立于界面翻译的标记定位交互目标。 */
function by(id) {
  return page.getByTestId(id)
}

/** 核对实际提示文本、左上角边界和点击穿透，不依赖截图或固定窗口尺寸。 */
async function expectNotice(pattern) {
  const notice=by('playback-notice')
  await until(async()=>await notice.count()===1 && pattern.test(await notice.innerText()),2500)
  await until(async()=>notice.evaluate(element=>{
    const bounds=element.getBoundingClientRect()
    const header=document.querySelector('.player header .now-playing')?.getBoundingClientRect()
    return bounds.left>=0 && bounds.left<=40 && bounds.top>=0 && bounds.top<100 &&
      bounds.right<=innerWidth && (!header?.height || bounds.top>=header.bottom) &&
      getComputedStyle(element).pointerEvents==='none'
  }),1000)
}

/** 从片库实际入口进入设置，等待目标分区切换完成。 */
async function settings(section) {
  await by('sidebar').waitFor({state:'attached'})
  assert.equal(await by('sidebar').getByTestId('settings').count(),1)
  assert.equal(await page.locator('.topbar [data-testid=settings]').count(),0)
  await by('settings').click()
  await by('settings-'+section).click()
  await until(async()=>await by('settings-'+section).getAttribute('aria-current')==='page')
}

/** 等过渡结束再操作片库，避免误点仍在退出的页面。 */
async function closeSettings() {
  await by('settings-close').click()
  await by('settings-page').waitFor({state:'detached'})
}

/** 故意压低浮层高度，验证滚动条只占用正文右侧，标题和操作按钮固定不动。 */
async function verifyPanelScroll(panel,selector) {
  const layout=await panel.evaluate(async (element,selector)=>{
    await Promise.all(element.getAnimations({subtree:true}).map(animation=>animation.finished.catch(()=>{})))
    const heading=element.querySelector('.panel-head')
    const list=element.querySelector(selector)
    const previous=element.style.maxHeight
    element.style.maxHeight='128px'
    try {
      list.scrollTop=0
      const top=heading.getBoundingClientRect()
      const actions=[...heading.querySelectorAll('button')].map(button=>button.getBoundingClientRect().top)
      list.scrollTop=list.scrollHeight
      const body=list.getBoundingClientRect()
      return {
        scrolls:list.scrollTop>0 && body.height>24,
        fixed:top.top===heading.getBoundingClientRect().top && element.scrollTop===0 &&
          [...heading.querySelectorAll('button')].every((button,index)=>button.getBoundingClientRect().top===actions[index]),
        below:body.top>=top.bottom,
        right:Math.abs(element.getBoundingClientRect().right-body.right)<=5,
        fits:list.scrollWidth<=list.clientWidth
      }
    } finally {
      list.scrollTop=0
      element.style.maxHeight=previous
    }
  },selector)
  const name=await panel.getAttribute('data-testid')
  for (const [property,passed] of Object.entries(layout)) {
    assert(passed,name+': '+property)
  }
}

/** 只计算可见行和行内按钮的底色，防止选中行与悬停行或父子控件同时绘制高亮。 */
async function assertSingleHighlight(selector) {
  const count=await page.locator(selector).evaluateAll(elements=>elements.filter(element=>
    element.getClientRects().length && getComputedStyle(element).backgroundColor!=='rgba(0, 0, 0, 0)'
  ).length)
  assert.equal(count,1,selector)
}

/** 移除入口只在指定行上操作，悬停期间不能切换当前源。 */
async function requestSourceRemoval(source) {
  const current=await by('source-menu').innerText()
  await source.hover()
  const row=source.locator('..')
  await row.getByTestId('remove').click()
  await by('confirm-remove').waitFor()
  assert.equal(await by('source-menu').innerText(),current)
  assert((await page.locator('#remove-title').innerText()).endsWith(await source.getAttribute('title')))
}

/** 检查悬停和拖动时的真实边界，文字与缩略图均不能压住控制栏。 */
async function assertTransportLayout() {
  const bounds=await page.locator('.seek-track output').evaluate(output=>{
    const bar=output.closest('footer').getBoundingClientRect()
    const preview=output.getBoundingClientRect()
    const play=document.querySelector('.transport .toggle').getBoundingClientRect()
    const skip=document.querySelector('.transport .skip').getBoundingClientRect()
    const track=document.querySelector('.seek-track').getBoundingClientRect()
    return {
      clearance:bar.top-preview.bottom,
      within:preview.left>=bar.left && preview.right<=bar.right && preview.top>=0,
      offset:Math.abs(play.left+play.width/2-bar.left-bar.width/2),
      primary:play.width>skip.width && play.height>skip.height,
      stacked:track.bottom<=play.top
    }
  })
  assert(bounds.clearance>=5 && bounds.within,JSON.stringify(bounds))
  assert(bounds.offset<1 && bounds.primary && bounds.stacked,JSON.stringify(bounds))
}

/** 通过正式事件总线注入文件路径，验证 WebView 到原生解码；不模拟系统鼠标。 */
async function dropEvent(type,paths) {
  await page.evaluate(({type,paths})=>window.__TAURI_INTERNALS__.invoke('plugin:event|emit_to',{
    target:{kind:'Webview',label:'main'},event:'tauri://drag-'+type,payload:{paths,position:{x:40,y:40}}
  }),{type,paths})
}

/** 只取本次测试程序的原生合成窗口，不捕获桌面或其他应用。 */
function captureWindow(output) {
  const handle=execFileSync('powershell.exe',['-NoProfile','-Command','(Get-Process -Id '+app.pid+').MainWindowHandle.ToInt64()'],{encoding:'utf8',windowsHide:true}).trim()
  assert(/^[1-9][0-9]*$/.test(handle))
  return execFileSync('ffmpeg',['-v','error','-y','-filter_complex','gfxcapture=hwnd='+handle+':capture_cursor=0,hwdownload,format=bgra','-frames:v','1',...output],{windowsHide:true,timeout:7000})
}

/** 只对已知的彩条片验证合成，采样颜色而非保存桌面，防止正常解码却被不透明窗口挡住。 */
async function verifyComposite() {
  await by('toggle').waitFor()
  const colors=captureWindow(['-s','60x36','-pix_fmt','rgb24','-f','rawvideo','pipe:1'])
  const bands=new Set()
  for (let column=0;column<60;column++) {
    const offset=(18*60+column)*3
    const red=colors[offset]>160
    const green=colors[offset+1]>160
    const blue=colors[offset+2]>160
    bands.add(Number(red)*4+Number(green)*2+Number(blue))
  }
  assert(bands.size>=5,'Native color bands not visible under WebView')
  await preview('playback')
}

/** 仅按需导出测试素材的设计预览，不用于功能断言，不接触用户影片。 */
async function preview(name) {
  if (process.env.WAVEFLOW_PREVIEW==='1') {
    if (name==='playback'||name==='subtitles') {
      await sleep(300)
      captureWindow([fileURLToPath(new URL('.local/'+name+'.png',root))])
      return
    }
    await page.screenshot({path:fileURLToPath(new URL('.local/'+name+'.png',root)),animations:'disabled'})
  }
}

/** 使用正式 IPC 命令读取真实内核，不从按钮状态推断播放。 */
async function snapshot() {
  return page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('snapshot'))
}

/** 按需读取实际音频、画面及色彩管线，不在常规快照追加采集成本。 */
async function signal() {
  return page.evaluate(async()=> (await window.__TAURI_INTERNALS__.invoke('snapshot',{details:true})).signal)
}

/** 当前阶段通过后才追加机器可读的结果。 */
async function verify(name,run) {
  stage=name
  await run()
  checks.push(name)
}

/** 选择来源类型并提交本地测试配置。 */
async function add(kind,name,endpoint) {
  await by('add').click()
  await by('kind-'+kind).click()
  await by('custom-name').click()
  await by('name').fill(name)
  await by('endpoint').fill(endpoint)
  if (['fn','emby','jellyfin'].includes(kind)) {
    await by('username').fill('demo')
    await by('password').fill('fixture')
  }
  await by('save').click()
  await by('save').waitFor({state:'hidden'})
}

/** 仅统计本次隔离 WebView 的窗口监听器、回收后堆大小及 DOM 数量。 */
async function playbackResources(session,round) {
  await session.send('HeapProfiler.collectGarbage')
  const {usedSize}=await session.send('Runtime.getHeapUsage')
  const {nodes}=await session.send('Memory.getDOMCounters')
  const {result}=await session.send('Runtime.evaluate',{
    expression:"['keydown','blur','beforeunload'].map(key=>(getEventListeners(window)[key]??[]).length)",
    includeCommandLineAPI:true,returnByValue:true
  })
  assert.equal(result.value?.length,3)
  return {round,usedSize,nodes,listeners:result.value}
}

/** 对比预热后的连续三个区间，过滤一次性初始化，不把单次堆波动当作泄漏。 */
function verifyPlaybackResources(samples) {
  const [first,...rest]=samples
  for (const sample of rest) {
    assert.deepEqual(sample.listeners,first.listeners,'Window listeners changed after leaving playback')
  }
  for (const [field,budget] of [['usedSize',4*1024*1024],['nodes',300]]) {
    const growing=rest.every((sample,index)=>sample[field]>samples[index][field])
    assert(!growing || rest.at(-1)[field]-first[field]<=budget,'Sustained playback growth: '+field)
  }
}

/** 在同一个 WebView 内按帧计时，开片以时钟前进为准，返回需片库可交互。 */
async function benchmarkSwitch() {
  await add('local','Switch',fixture)
  await by('video').first().waitFor()
  const lifecycle=process.env.WAVEFLOW_BENCH_LIFECYCLE==='1'
  const session=lifecycle?await page.context().newCDPSession(page):undefined
  const resources=[]
  const samples=[]
  for (let round=0;round<=(lifecycle?30:10);round++) {
    const sample=await page.evaluate(async()=>{
      const start=performance.now()
      const movie=()=>document.querySelector('[data-testid="video"]')
      movie().click()
      while (performance.now()-start<10000) {
        await new Promise(requestAnimationFrame)
        const state=await window.__TAURI_INTERNALS__.invoke('snapshot')
        if (!state.loaded || state.position<=0 || !document.querySelector('[data-testid="player"][data-loaded="true"]')) {
          continue
        }
        const opened=performance.now()
        document.querySelector('[data-testid="back"]').click()
        while (performance.now()-opened<5000) {
          await new Promise(requestAnimationFrame)
          if (!document.querySelector('[data-testid="player"]') && movie()?.offsetWidth && !movie().disabled) {
            return [Math.round(opened-start),Math.round(performance.now()-opened)]
          }
        }
        break
      }
      throw new Error('Playback switch timed out')
    })
    assert.equal((await snapshot()).loaded,false)
    samples.push(sample)
    await sleep(300)
    if (session && round%10===0) {
      resources.push(await playbackResources(session,round))
    }
  }
  if (session) {
    await session.detach()
    writeFileSync(new URL('.local/playback-lifecycle.json',root),JSON.stringify(resources,null,2))
    verifyPlaybackResources(resources)
  }
  const warm=samples.slice(1)
  const percentile=(column,ratio)=>warm.map(row=>row[column]).sort((left,right)=>left-right)[Math.ceil(warm.length*ratio)-1]
  checks.push({first:samples[0],warm,p50:[percentile(0,.5),percentile(1,.5)],p95:[percentile(0,.95),percentile(1,.95)]})
}

/** 读取本地 STRM 后通过回环播放；目录、历史和字幕查询只使用本机文件名。 */
async function localStreamLink() {
  mediaServer=await startMediaServer()
  const folder=resolve(sandbox,'WaveFlow-test-'+app.pid,'stream-links')
  mkdirSync(folder,{recursive:true})
  const name='Tide.2026.strm'
  writeFileSync(resolve(folder,name),'\ufeff'+mediaServer.url+'/direct.mkv\r\n')
  await add('local','Stream links',folder)
  await by('video').waitFor()
  assert(!mediaServer.fixture.directReads)
  await by('video').click()
  await until(async()=> (await snapshot()).position>0.4)
  assert((await signal()).network)
  assert(mediaServer.fixture.directReads>0)
  assert.equal(mediaServer.fixture.directAuth,false)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  await stableLoopPoint(14)
  await by('back').click()
  await by('player').waitFor({state:'detached'})
  await by('continue').first().waitFor()
  const shelf=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('personal_shelf'))
  assert(shelf.some(entry=>entry.key===name && entry.position===14))
  assert(!JSON.stringify(shelf).includes(mediaServer.url))
  await by('continue').first().click()
  await until(async()=>{
    const snap=await snapshot()
    return snap.loaded && !snap.seeking && snap.position>=14 && snap.position<16
  })
  await by('back').click()
}

/** 设置写入后从原生播放器读回，并验证重置会清理复用引擎中的旧值。 */
async function settingsPlayback() {
  await add('local','Settings',fixture)
  await by('video').first().waitFor()
  stage='settings-cache'
  const folder=resolve(sandbox,'WaveFlow-test-'+app.pid,'subtitles')
  mkdirSync(folder,{recursive:true})
  writeFileSync(resolve(folder,'remote-42.srt'),'cache')
  writeFileSync(resolve(folder,'my-sub.srt'),'personal')
  await page.keyboard.press('Control+,')
  await by('clear-subtitles').click()
  await by('cancel-clear-cache').click()
  assert.equal(readFileSync(resolve(folder,'remote-42.srt'),'utf8'),'cache')
  await by('clear-subtitles').click()
  await by('confirm-clear-cache').click()
  await until(()=>by('clear-subtitles').isDisabled())
  assert.deepEqual(readdirSync(folder),['my-sub.srt'])
  assert.equal(readFileSync(resolve(folder,'my-sub.srt'),'utf8'),'personal')
  checks.push(stage)
  await by('settings-layout').click()
  await by('layout-editor').waitFor()
  await page.keyboard.press('Escape')
  await by('settings-sources').click()
  const local=by('source-group-local').getByTestId('manage-source')
  assert.equal(await local.getAttribute('aria-expanded'),'true')
  await local.click()
  assert.equal(await by('settings-remove').count(),0)
  await local.click()
  assert.equal(await by('source-group-local').getByTestId('settings-remove').count(),1)
  await by('settings-remove').click()
  await by('confirm-remove').waitFor()
  await page.keyboard.press('Escape')
  await by('settings-playback').click()
  await by('default-speed').click()
  await by('default-speed-1.25').click()
  await by('forward-step').click()
  await by('forward-step-15').click()
  await by('back-step').click()
  await by('back-step-5').click()
  assert.equal(await by('network-buffer').getAttribute('data-value'),'0')
  await by('network-buffer').click()
  await by('network-buffer-1').click()
  await by('network-buffer').click()
  await by('network-buffer-512').click()
  await by('network-buffer').click()
  await by('network-buffer-32').click()
  await by('edit-shortcuts').click()
  await by('shortcut-mute').click()
  await page.keyboard.press('f')
  await by('shortcut-conflict').waitFor()
  await page.keyboard.press('Escape')
  assert.equal(await by('shortcut-mute').innerText(),'M')
  await by('shortcut-mute').click()
  await page.keyboard.press('a')
  assert.equal(await by('shortcut-mute').innerText(),'A')
  await by('settings-av').click()
  await by('default-decoder').click()
  await by('default-decoder-software').click()
  await by('processing').click()
  await by('hq-upscale').check()
  await by('reduce-banding').check()
  assert(await by('auto-deinterlace').isChecked())
  await by('match-refresh').check()
  await by('dim-displays').check()
  await by('default-night').check()
  await by('settings-colors').click()
  await by('settings-brightness').press('ArrowRight')
  await by('settings-subs').click()
  await by('hdr-subtitles').check()
  await by('default-preset').click()
  await by('default-preset-warm').click()
  await closeSettings()
  stage='settings-native-apply'
  await page.evaluate(()=>localStorage.setItem('audioDevice','disconnected-test-device'))
  await by('video').first().click()
  await until(async()=> (await snapshot()).position>0.3)
  const [active]=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('audio_devices'))
  assert.equal(active,'auto')
  assert.equal(await page.evaluate(()=>localStorage.getItem('audioDevice')),'disconnected-test-device')
  assert(Number.isInteger((await snapshot()).audioRevision))
  const first=await signal()
  assert.equal((await snapshot()).speed,1.25)
  assert.equal(first.bufferBytes,96*1024*1024)
  assert.equal(first.brightness,1)
  assert.equal(first.nightMode,true)
  assert.equal(first.decodePolicy,'no')
  assert.equal(first.upscaler,'ewa_lanczossharp')
  assert.equal(first.deband,true)
  assert.equal(first.deinterlace,'auto')
  assert.equal(first.deinterlacing,false)
  assert.equal(first.subtitlePeak,'140')
  assert.equal(first.bitmapPeak,'140')
  assert.match(first.subtitleStyle[0].toLowerCase(),/ffe2a6/)
  stage='settings-remap'
  assert.equal(await by('mute').getAttribute('data-key'),'A')
  await by('surface').click({button:'right'})
  await by('ctx-audio').hover()
  assert.equal(await by('ctx-mute').locator('kbd').innerText(),'A')
  await page.keyboard.press('Escape')
  await by('player-menu').waitFor({state:'detached'})
  await page.keyboard.press('a')
  await until(async()=> (await snapshot()).muted)
  await page.keyboard.press('m')
  await sleep(300)
  assert((await snapshot()).muted)
  await page.keyboard.press('a')
  await until(async()=>!(await snapshot()).muted)
  checks.push(stage)
  stage='settings-seek-steps'
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  const origin=(await snapshot()).position
  await page.keyboard.press('ArrowRight')
  await until(async()=>Math.abs((await snapshot()).position-origin-15)<0.5)
  await by('skip-back').click()
  await until(async()=>{
    const snap=await snapshot()
    return !snap.seeking && Math.abs(snap.position-origin-10)<0.5
  })
  await by('back').click()
  await until(async()=>{
    const shelf=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('personal_shelf'))
    return shelf.some(entry=>!entry.pinned && Math.abs(entry.position-origin-10)<1.1)
  })
  checks.push(stage)
  await settings('av')
  await by('default-night').uncheck()
  assert(await by('match-refresh').isChecked() && await by('dim-displays').isChecked())
  await by('match-refresh').uncheck()
  await by('dim-displays').uncheck()
  await by('default-decoder').click()
  await by('default-decoder-compatible').click()
  await by('processing').click()
  await by('hq-upscale').uncheck()
  await by('reduce-banding').uncheck()
  await by('auto-deinterlace').uncheck()
  stage='settings-reset-controls'
  await by('settings-colors').click()
  assert.equal(await by('settings-brightness').inputValue(),'1')
  const panel=page.locator('.settings-scroll')
  assert(await panel.evaluate(element=>element.getBoundingClientRect().bottom<=innerHeight+1))
  await by('settings-reset-colors').click()
  await by('settings-subs').click()
  await by('default-preset').click()
  await by('default-preset-standard').click()
  await by('hdr-subtitles').uncheck()
  await closeSettings()
  stage='settings-native-reset'
  await by('video').last().click()
  await by('resume').click()
  await until(async()=> (await snapshot()).position>=10)
  const second=await signal()
  assert.equal(second.brightness,0)
  assert.equal(second.nightMode,false)
  assert.equal(second.decodePolicy,'auto-copy')
  assert.equal(second.upscaler,'lanczos')
  assert.equal(second.deband,false)
  assert.equal(second.deinterlace,'no')
  assert.equal(second.subtitlePeak,'auto')
  assert.equal(second.bitmapPeak,'1000')
  assert.notEqual(second.subtitleStyle[0],first.subtitleStyle[0])
  await by('back').click()
  stage='settings-network-buffer'
  mediaServer=await startMediaServer()
  await add('fn','Buffer',mediaServer.url+'/')
  await by('quick-play').click()
  await until(async()=> (await snapshot()).position>0.3)
  assert.equal((await signal()).bufferBytes,32*1024*1024)
  await by('back').click()
  await settings('playback')
  assert.equal(await by('network-buffer').getAttribute('data-value'),'32')
  await by('edit-shortcuts').click()
  await by('reset-shortcuts').click()
  assert.equal(await by('shortcut-mute').innerText(),'M')
  await by('network-buffer').click()
  await by('network-buffer-256').click()
  await closeSettings()
  await by('quick-play').click()
  await until(async()=> (await snapshot()).position>0.3)
  assert.equal((await signal()).bufferBytes,256*1024*1024)
  await by('back').click()
  await by('source-menu').click()
  await by('source').filter({hasText:'Settings'}).click()
  await until(async()=> (await by('source-menu').innerText()).includes('Settings'))
  await by('video').last().click()
  await by('resume').click()
  await until(async()=> (await snapshot()).position>=10)
  assert.equal((await signal()).bufferBytes,96*1024*1024)
  await by('back').click()
  checks.push(stage)
  assert.deepEqual(errors,[])
}

/** 生成两段白色条形图和清屏事件，不依赖外部蓝光样片或字体。 */
function bitmapSubtitle(offset=0) {
  const packets=[]
  /** SUP 数据包以 90 kHz 时间戳标记显示时刻。 */
  function segment(seconds,type,bytes) {
    const header=Buffer.alloc(13)
    header.write('PG')
    header.writeUInt32BE((seconds+offset)*90000,2)
    header[10]=type
    header.writeUInt16BE(bytes.length,11)
    packets.push(header,Buffer.from(bytes))
  }
  const pixels=Array.from({length:12},()=>[0,0xc0,96,1,0,0]).flat()
  for (const [index,seconds] of [1,6,16,21].entries()) {
    const show=index%2===0
    const layout=[5,0,2,208,0x20,0,index,show?0x80:0,0,0]
    segment(seconds,0x16,show?[...layout,1,0,0,0,0,2,80,2,128]:[...layout,0])
    if (show) {
      segment(seconds,0x17,[1,0,2,80,2,128,0,96,0,12])
      segment(seconds,0x14,[0,0,1,235,128,128,255])
      segment(seconds,0x15,[0,0,0,0xc0,0,0,pixels.length+4,0,96,0,12,...pixels])
    }
    segment(seconds,0x80,[])
  }
  return Buffer.concat(packets)
}

/** 使用低码率长片校验跨小时图片字幕、损坏旁轨和跨端回退后的实际起播点。 */
async function longPlayback() {
  stage='long-fixture'
  const movie=resolve(sandbox,'Long.mkv')
  execFileSync('ffmpeg',['-v','error','-y','-f','lavfi','-i','color=s=320x180:r=8:d=7500',
    '-c:v','libx264','-threads','2','-preset','ultrafast','-g','8','-bf','0',movie],{windowsHide:true})
  const data=Buffer.concat([0,3600,7200,7476].map(offset=>bitmapSubtitle(offset)))
  const original=resolve(sandbox,'Long.zh.sup')
  writeFileSync(original,data)
  writeFileSync(resolve(sandbox,'Long.en.sup'),bitmapSubtitle(3606))
  writeFileSync(resolve(sandbox,'Long.fr.sup'),'PG')
  const indexes=()=>readdirSync(sandbox).filter(name=>name.endsWith('.mks'))
  const initial=indexes().length
  await dropEvent('drop',[movie])
  await until(async()=> (await snapshot()).position>0.4)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  const state=await snapshot()
  assert.equal(state.duration,7500)
  const primary=state.tracks.find(track=>track.kind==='sub' && track.title==='Long.zh.sup')
  assert(primary)
  assert.equal(indexes().length,initial+2)
  await by('tracks').click()
  await by('subtitle-'+primary.id).click()
  await page.keyboard.press('Escape')
  const timings=[]
  for (const offset of [3600,7476,0,7200,3600,0]) {
    for (const second of [17,9,3,23]) {
      const target=offset+second
      stage='long-pgs-'+target
      const started=performance.now()
      await stableLoopPoint(target)
      await until(async()=> (await snapshot()).subtitleVisible===(second===17 || second===3),2500)
      timings.push(Math.round(performance.now()-started))
    }
  }
  timings.sort((first,second)=>first-second)
  stage='long-pgs-rapid-seek'
  await by('seek').evaluate(async input=>{
    for (const target of [7217,9,7493,3617]) {
      input.value=String(target)
      input.dispatchEvent(new Event('input',{bubbles:true}))
      input.dispatchEvent(new Event('change',{bubbles:true}))
      await new Promise(requestAnimationFrame)
    }
  })
  await until(async()=>{
    const current=await snapshot()
    return current.paused && !current.seeking && Math.abs(current.position-3617)<0.08 && current.subtitleVisible
  })
  await sleep(500)
  assert(Math.abs(Number(await by('seek').inputValue())-3617)<0.08)
  checks.push(stage)
  await by('back').click()
  await by('add').waitFor()
  await until(()=>indexes().length===initial)
  assert.deepEqual(readFileSync(original),data)
  checks.push({stage:'long-pgs',jumps:timings.length,p50:timings[11],p95:timings[22]})

  stage='long-account'
  mediaServer=await startMediaServer()
  const server=mediaServer.fixture
  server.filmDuration=7500
  server.editionFiles={'stream-A':movie}
  server.remote=1080*10000000
  server.remoteDate=new Date(Date.now()+5000).toISOString()
  await add('fn','Long',mediaServer.url+'/')
  await by('folder').waitFor()
  await page.evaluate(async()=>{
    const invoke=window.__TAURI_INTERNALS__.invoke
    const [source]=await invoke('sources')
    const title={id:source.id,key:'video:film',name:'潮线',position:1080,duration:7500,version:'stream-A',pinned:false}
    await invoke('save_title',{title,remove:false})
  })
  await page.reload()
  const card=by('continue').filter({hasText:'潮线'})
  await card.waitFor()
  assert.match(await card.innerText(),/01:47:00/)
  await card.locator('..').locator('.tile-info').click()
  await until(async()=> (await by('detail-play').innerText()).includes('18:00'))
  stage='long-account-backwards'
  server.remote=540*10000000
  server.remoteDate=new Date(Date.now()+10000).toISOString()
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await until(async()=> (await by('detail-play').innerText()).includes('09:00'),4500)
  await by('nav-back').click()
  assert.match(await card.innerText(),/01:56:00/)
  assert.equal(server.reports.length,0)
  await card.click()
  const resumed=await until(async()=>{
    const current=await snapshot()
    return current.loaded && !current.paused && !current.seeking && current.position>0 && current
  })
  assert(Math.abs(resumed.position-540)<=1,String(resumed.position))
  await by('back').click()
  checks.push({stage,position:resumed.position})
}

/** 检查图片字幕挂载、定位、清屏和重开，不依赖界面截图或文本内容。 */
async function bitmapPlayback() {
  const movie=resolve(sandbox,'Bitmap.mkv')
  const file=resolve(sandbox,'Graphics.sup')
  writeFileSync(file,bitmapSubtitle())
  execFileSync('ffmpeg',['-v','error','-y','-copyts','-i',fixture+'WaveFlow 01.mkv','-i',file,
    '-map','0:v','-map','0:a:0','-map','0:s:1','-map','1:s','-c','copy','-metadata:s:s:1','language=zho',movie])
  await dropEvent('drop',[movie])
  await until(async()=> (await snapshot()).position>0.4)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  const track=(await snapshot()).tracks.find(entry=>entry.kind==='sub' && entry.selected)
  assert.match(track?.codec??'',/pgs/i)
  for (const [position,visible] of [[3,true],[9,false],[17,true],[23,false],[4,true]]) {
    stage='pgs-seek-'+position
    await stableLoopPoint(position)
    stage='pgs-cue-'+position
    await until(async()=> (await snapshot()).subtitleVisible===visible,3000)
  }
  checks.push('pgs-seek')
  await page.keyboard.press('v')
  await until(async()=> !(await snapshot()).subEnabled)
  await expectNotice(/已隐藏字幕/)
  assert.equal((await snapshot()).subtitleVisible,false)
  await page.keyboard.press('v')
  await until(async()=> (await snapshot()).subtitleVisible)
  await expectNotice(/已显示字幕/)
  stage='shortcut-notice'
  await page.keyboard.press('z')
  await expectNotice(/-0\.1 s/)
  const first=await by('playback-notice').elementHandle()
  await page.keyboard.press('x')
  await expectNotice(/0\.0 s/)
  assert(await first.evaluate(element=>element.isConnected))
  await page.keyboard.press('m')
  await expectNotice(/^静音$/)
  await page.keyboard.press('m')
  await expectNotice(/取消静音/)
  await by('playback-notice').waitFor({state:'detached',timeout:3000})
  checks.push(stage)
  await by('tracks').click()
  await by('sub-style').click()
  await by('sub-scale').waitFor()
  assert.equal(await by('sub-preset').count(),0)
  await by('style-back').click()
  await by('subtitle-1').click()
  await expectNotice(/^字幕/)
  await by('sub-style').click()
  await by('sub-preset').waitFor()
  await by('tracks').click()
  stage='pgs-sidecar'
  await dropEvent('drop',[file])
  await until(async()=> (await snapshot()).tracks.some(entry=>entry.title==='Graphics.sup' && entry.selected))
  await expectNotice(/Graphics\.sup/)
  for (const [position,visible] of [[17,true],[23,false],[3,true],[9,false],[17,true]]) {
    await stableLoopPoint(position)
    await until(async()=> (await snapshot()).subtitleVisible===visible,3000)
  }
  assert.deepEqual(readFileSync(file),bitmapSubtitle())
  await by('back').click()
  await by('add').waitFor()
  checks.push(stage)
  stage='pgs-resume'
  await dropEvent('drop',[movie])
  await until(async()=> (await snapshot()).tracks.some(entry=>entry.title==='Graphics.sup' && entry.selected))
  await by('resume').click()
  await until(async()=>{
    const state=await snapshot()
    return !state.seeking && state.position>=16.8 && state.position<20 && state.subtitleVisible
  })
  assert.equal((await snapshot()).tracks.filter(entry=>entry.title==='Graphics.sup').length,1)
  await by('back').click()
  checks.push(stage)
  stage='pgs-auto-detect'
  const localMovie=resolve(sandbox,'Same Name.mkv')
  const sidecar=resolve(sandbox,'Same Name.sup')
  execFileSync('ffmpeg',['-v','error','-y','-i',movie,'-map','0:v','-map','0:a:0','-c','copy',localMovie])
  writeFileSync(sidecar,bitmapSubtitle())
  await by('add').waitFor()
  await dropEvent('drop',[localMovie])
  await until(async()=> (await snapshot()).position>0.4)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  const automatic=(await snapshot()).tracks.filter(entry=>entry.kind==='sub')
  assert.equal(automatic.length,1)
  assert.match(automatic[0].codec,/pgs/i)
  assert(automatic[0].selected)
  checks.push(stage)
  for (const [position,visible] of [[17,true],[23,false],[3,true],[9,false],[17,true]]) {
    stage='pgs-auto-seek-'+position
    await stableLoopPoint(position)
    await until(async()=> (await snapshot()).subtitleVisible===visible,3000)
  }
  checks.push('pgs-auto-seek')
  stage='pgs-auto-reuse'
  await by('tracks').click()
  await by('subtitle-0').click()
  await until(async()=>!(await snapshot()).tracks.some(entry=>entry.kind==='sub' && entry.selected))
  await page.keyboard.press('Escape')
  await dropEvent('drop',[sidecar])
  await until(async()=> (await snapshot()).tracks.some(entry=>entry.selected && entry.id===automatic[0].id && entry.kind==='sub'))
  assert.equal((await snapshot()).tracks.filter(entry=>entry.kind==='sub').length,1)
  assert.deepEqual(readFileSync(sidecar),bitmapSubtitle())
  checks.push(stage)
  stage='pgs-auto-off'
  await by('tracks').click()
  await by('subtitle-0').click()
  await until(async()=>!(await snapshot()).tracks.some(entry=>entry.kind==='sub' && entry.selected))
  await page.keyboard.press('Escape')
  await by('back').click()
  await by('add').waitFor()
  await dropEvent('drop',[localMovie])
  await by('resume').click()
  await until(async()=> (await snapshot()).position>17.3)
  const reopened=(await snapshot()).tracks.filter(entry=>entry.kind==='sub')
  assert.equal(reopened.length,1)
  assert(!reopened[0].selected)
  await by('back').click()
  checks.push(stage)
  stage='pgs-languages'
  const episode=resolve(sandbox,'Series 01.mkv')
  copyFileSync(localMovie,episode)
  const languages=[['zh-Hans',0],['en',6]]
  for (const [language,offset] of languages) {
    writeFileSync(resolve(sandbox,'Series 01.'+language+'.sup'),bitmapSubtitle(offset))
  }
  writeFileSync(resolve(sandbox,'Series 02.zh.sup'),bitmapSubtitle())
  await by('add').waitFor()
  await dropEvent('drop',[episode])
  await until(async()=> (await snapshot()).position>0.4)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  const subtitles=(await snapshot()).tracks.filter(entry=>entry.kind==='sub')
  assert.equal(subtitles.length,2)
  for (const [language,offset] of languages) {
    const title='Series 01.'+language+'.sup'
    const entry=subtitles.find(track=>track.title===title)
    assert(entry,JSON.stringify(subtitles))
    assert.match(entry.lang,language==='en'?/^en/i:/^zh/i)
    await by('tracks').click()
    await by('subtitle-'+entry.id).click()
    await until(async()=> (await snapshot()).tracks.some(track=>track.title===title && track.selected))
    await page.keyboard.press('Escape')
    for (const position of [17,23,3,9,17+offset]) {
      stage='pgs-'+language+'-'+position
      await stableLoopPoint(position)
      await until(async()=> (await snapshot()).subtitleVisible===([3,17].includes(position-offset)),3000)
    }
    assert.deepEqual(readFileSync(resolve(sandbox,title)),bitmapSubtitle(offset))
  }
  await by('back').click()
  await by('add').waitFor()
  stage='pgs-language-resume'
  await dropEvent('drop',[episode])
  await by('resume').click()
  await until(async()=> {
    const state=await snapshot()
    return state.subtitleVisible && state.tracks.some(track=>track.title==='Series 01.en.sup' && track.selected)
  })
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  await stableLoopPoint(17)
  await by('tracks').click()
  await by('subtitle-0').click()
  await until(async()=>!(await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected))
  await page.keyboard.press('Escape')
  await by('back').click()
  checks.push('pgs-languages',stage)
  stage='pgs-languages-off'
  await by('add').waitFor()
  await dropEvent('drop',[episode])
  await by('resume').click()
  await until(async()=> (await snapshot()).position>17.3)
  const disabled=await snapshot()
  assert.equal(disabled.tracks.filter(track=>track.kind==='sub').length,2)
  assert(!disabled.tracks.some(track=>track.kind==='sub' && track.selected))
  assert(!disabled.subtitleVisible)
  await by('back').click()
  checks.push(stage)
}

/** 同一文件先按中英顺序封装，再交换轨号；用原生时钟和选轨状态验证 ASS 与副字幕。 */
async function dualSubtitles() {
  subtitleFixture=fileURLToPath(new URL('.local/dual-ass-'+process.pid+'/',root))
  mkdirSync(subtitleFixture,{recursive:true})
  const movie=subtitleFixture+'WaveFlow.mkv'
  const script=[
    '[Script Info]','ScriptType: v4.00+','PlayResX: 1280','PlayResY: 720','',
    '[V4+ Styles]',
    'Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding',
    'Style: Sea,Arial,42,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,-1,0,0,0,100,100,0,0,1,2,1,2,10,10,24,1','',
    '[Events]','Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text',
    'Dialogue: 0,0:00:01.00,0:00:06.00,Sea,,0,0,0,,{\\an8\\pos(640,62)}Early\\N海风',
    'Dialogue: 1,0:00:07.00,0:00:09.00,Sea,,0,0,0,,{\\an7\\pos(560,600)\\p1}m 0 0 l 160 0 160 14 0 14{\\p0}',
    'Dialogue: 1,0:00:16.00,0:00:21.00,Sea,,0,0,0,,{\\fad(80,80)\\i1}Late {\\i0}浪花',''
  ].join('\n')

  /** 只改变内嵌轨道顺序；片源路径和播放版本保持不变。 */
  function remux(reverse) {
    const streams=reverse?['0:s:1','1:s:0']:['1:s:0','0:s:1']
    execFileSync('ffmpeg',['-v','error','-y','-i',fixture+'WaveFlow 01.mkv','-f','ass','-i','pipe:0',
      '-map','0:v','-map','0:a:0','-map',streams[0],'-map',streams[1],'-c','copy',
      '-metadata:s:s:'+(reverse?1:0),'language=zho',movie],{input:script})
  }

  /** 等待起播并确认当前主轨为指定语言，不依赖页面高亮。 */
  async function play() {
    await by('video').first().click()
    await until(async()=> (await snapshot()).position>0.3)
    await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.lang==='zho' && track.selected))
  }

  remux(false)
  await add('local','Dual',subtitleFixture)
  stage='dual-ass-timeline'
  await play()
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  for (const [position,visible] of [[3,true],[8,true],[10,false],[17,true],[9.5,false],[8,true],[4,true]]) {
    await stableLoopPoint(position)
    await until(async()=> (await snapshot()).subtitleVisible===visible)
  }
  checks.push(stage)
  await by('tracks').click()
  stage='dual-ass-filter'
  for (const [format,track] of [['srt',2],['ass',1],['all',1]]) {
    await by('track-format').click()
    await by('track-format-'+format).click()
    await by('subtitle-'+track).waitFor()
    assert.equal(await by('subtitle-'+(3-track)).count(),format==='all'?1:0)
    assert((await snapshot()).tracks.some(entry=>entry.kind==='sub' && entry.id===1 && entry.selected))
  }
  checks.push(stage)
  await by('sub-style').click()
  await by('secondary-sub').click()
  await by('secondary-sub-2').click()
  await until(async()=> (await snapshot()).secondarySubtitle===2)
  await expectNotice(/第二字幕/)
  await by('tracks').click()
  await by('back').click()
  stage='dual-ass-reopen'
  await play()
  assert.equal((await snapshot()).secondarySubtitle,2)
  assert.equal(await by('playback-notice').count(),0)
  await by('back').click()
  checks.push(stage)
  stage='dual-ass-remux'
  remux(true)
  await play()
  assert.equal((await snapshot()).secondarySubtitle,1)
  checks.push(stage)
  await by('tracks').click()
  await by('sub-style').click()
  await by('secondary-sub').click()
  await by('secondary-sub-0').click()
  await until(async()=> (await snapshot()).secondarySubtitle===0)
  await expectNotice(/关闭/)
  await by('tracks').click()
  await by('back').click()
  stage='dual-ass-disable'
  await play()
  assert.equal((await snapshot()).secondarySubtitle,0)
  checks.push(stage)
  stage='dual-file-secondary'
  await dropEvent('drop',[fixture+'en.srt'])
  await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.id===3 && track.selected))
  await by('toggle').click()
  await stableLoopPoint(4)
  await by('tracks').click()
  stage='subtitle-dialogue-sync'
  await by('sub-style').click()
  await by('dialogue').click()
  await by('cue-1').waitFor()
  assert.match(await by('cue-1').innerText(),/WaveFlow 02/)
  await by('align-0').click()
  await until(async()=>Math.abs((await snapshot()).subDelay-3.7)<0.01)
  await by('undo-align').click()
  await until(async()=> (await snapshot()).subDelay===0)
  await by('cue-1').click()
  await until(async()=>Math.abs((await snapshot()).position-16)<0.1)
  assert((await snapshot()).paused)
  await by('cue-0').click()
  await until(async()=>Math.abs((await snapshot()).position-0.3)<0.1)
  checks.push(stage)
  stage='subtitle-two-point'
  const originalText=readFileSync(fixture+'en.srt','utf8')
  await by('syncDrift').click()
  await by('align-0').click()
  await by('dialogue-back').click()
  await by('dialogue').click()
  assert.equal(await by('syncDrift').getAttribute('aria-pressed'),'true')
  await stableLoopPoint(17)
  await by('align-1').click()
  await until(async()=>await by('cue-1').getAttribute('data-start')==='17')
  const adjusted=await snapshot()
  const primary=adjusted.tracks.filter(track=>track.kind==='sub' && track.selected)
  assert.equal(primary.length,1)
  assert.equal(primary[0].id,3)
  assert(primary[0].calibrated)
  assert.equal(adjusted.tracks.filter(track=>track.kind==='sub').length,3)
  assert.equal(adjusted.subDelay,0)
  checks.push(stage)
  stage='subtitle-segment'
  const beforeCut=await by('cue-0').getAttribute('data-start')
  await by('syncCut').click()
  await stableLoopPoint(19)
  await by('align-1').click()
  await until(async()=>await by('cue-1').getAttribute('data-start')==='19')
  assert.equal(await by('cue-0').getAttribute('data-start'),beforeCut)
  await stableLoopPoint(18)
  await until(async()=>!(await snapshot()).subtitleVisible)
  await by('undo-align').click()
  await until(async()=>await by('cue-1').getAttribute('data-start')==='17' && (await snapshot()).subtitleVisible)
  await by('reset-align').click()
  await until(async()=>await by('cue-1').getAttribute('data-start')==='16')
  assert(!(await snapshot()).tracks.some(track=>track.calibrated))
  assert.equal(readFileSync(fixture+'en.srt','utf8'),originalText)
  await by('cue-0').click()
  await until(async()=>Math.abs((await snapshot()).position-0.3)<0.1)
  await by('dialogue-back').click()
  await by('style-back').click()
  checks.push(stage)
  stage='dual-file-secondary'
  await by('subtitle-2').click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.id===2 && track.selected))
  await by('sub-style').click()
  await by('secondary-sub').click()
  await by('secondary-sub-3').click()
  stage='dual-file-track-selected'
  await until(async()=> (await snapshot()).secondarySubtitle===3)
  await by('tracks').click()
  await by('back').click()
  stage='dual-file-reopened'
  await play()
  const restored=await snapshot()
  assert.equal(restored.secondarySubtitle,3)
  assert.equal(restored.tracks.filter(track=>track.kind==='sub' && track.title==='en.srt').length,1)
  stage='dual-file-secondary'
  await by('tracks').click()
  await by('subtitle-3').click()
  await until(async()=> (await snapshot()).secondarySubtitle===0)
  await by('tracks').click()
  await by('back').click()
  await by('video').first().click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.title==='en.srt' && track.selected))
  assert.equal((await snapshot()).secondarySubtitle,0)
  await by('back').click()
  assert.deepEqual(errors,[])
  checks.push(stage)
}

/** 从原生内核读回文字外观；切片保留预设，重置还原本机实际默认值。 */
async function subtitlePresets() {
  await settings('general')
  await by('locale').click()
  await by('locale-en').click()
  await closeSettings()
  await add('local','Subtitles',fixture)
  await by('video').first().click()
  await until(async()=> (await snapshot()).position>0.3)
  const original=(await signal()).subtitleStyle
  assert(original?.every(Boolean),'Native subtitle properties unavailable')
  await by('tracks').click()
  await by('sub-style').click()
  stage='subtitle-live-adjustments'
  await by('sub-scale').waitFor()
  assert.equal(await by('delay-minus').innerText(),'Earlier')
  assert.equal(await by('delay-plus').innerText(),'Later')
  assert(await page.locator('.subtitle-style').evaluate(pane=>pane.scrollWidth<=pane.clientWidth &&
    [...pane.querySelectorAll('button')].every(button=>button.scrollWidth<=button.clientWidth)))
  assert(await by('sub-reset').isDisabled())
  for (const [control,value] of [['sub-scale','1.4'],['sub-position','76']]) {
    await by(control).evaluate((slider,value)=>{
      slider.value=value
      slider.dispatchEvent(new Event('input',{bubbles:true}))
    },value)
  }
  await until(async()=>{
    const state=await snapshot()
    return Math.abs(state.subScale-1.4)<0.01 && state.subPosition===76
  })
  await by('delay-minus').click()
  await until(async()=> (await snapshot()).subDelay===-0.1)
  await by('delay-plus').click()
  await until(async()=> (await snapshot()).subDelay===0)
  await by('delay').fill('0.8')
  await by('delay').press('Tab')
  await until(async()=> (await snapshot()).subDelay===0.8)
  await by('sub-reset').click()
  await until(async()=>{
    const state=await snapshot()
    return state.subPosition===100 && state.subScale===1 && state.subDelay===0 && await by('sub-reset').isDisabled()
  })
  checks.push(stage)
  for (const preset of ['warm','serif','contrast']) {
    stage='subtitle-preset-'+preset
    await by('sub-preset-'+preset).click()
    await until(async()=>await by('sub-preset').getAttribute('data-value')===preset)
    const [color,outline,font,bold]=(await signal()).subtitleStyle
    if (preset==='warm') {
      assert.match(color.toLowerCase(),/ffe2a6/)
    }
    if (preset==='serif') {
      assert.equal(font,'serif')
      assert.equal(color,original[0])
    }
    if (preset==='contrast') {
      assert.equal(bold,'yes')
      assert.equal(Number(outline),3)
      assert.equal(font,original[2])
    }
    checks.push(stage)
  }
  await page.keyboard.press('Escape')
  await page.keyboard.press('Escape')
  await by('back').click()
  await by('video').last().click()
  stage='subtitle-preset-reopen'
  await until(async()=> (await snapshot()).position>0.3)
  assert.equal(Number((await signal()).subtitleStyle[1]),3)
  stage='subtitle-preset-panel'
  await by('tracks').click()
  await by('sub-style').click()
  stage='subtitle-preset-reset'
  await by('sub-reset').click()
  await until(async()=>await by('sub-preset').getAttribute('data-value')==='standard')
  assert.deepEqual((await signal()).subtitleStyle,original)
  assert.equal(await page.evaluate(()=>localStorage.getItem('subPreset')),null)
  stage='subtitle-preset-close'
  await page.keyboard.press('Escape')
  await by('subtitle-tab').waitFor()
  await page.keyboard.press('Escape')
  await by('track-panel').waitFor({state:'detached'})
  await by('back').click()
  checks.push('subtitle-preset-reopen','subtitle-preset-reset')
}

/** 用真实字幕文件装满两个滚动区，验证窄窗、高分屏和固定操作区，不依赖截图。 */
async function subtitleWorkspace() {
  const directory=fileURLToPath(new URL('.local/fixture-subtitles/samples/',root))
  mkdirSync(directory,{recursive:true})
  const files=[]
  for (let index=0;index<32;index++) {
    const path=resolve(directory,'WaveFlow 01.字幕侠.chs.'+(100+index)+'.srt')
    copyFileSync(fixture+'en.srt',path)
    files.push(path)
  }
  await page.evaluate(path=>localStorage.setItem('subtitleDirectory',path),directory)
  await settings('subs')
  assert.equal(await by('subtitle-scope').getAttribute('data-value'),'local')
  assert.equal(await by('auto-subs').count(),0)
  await by('subtitle-scope').click()
  await by('subtitle-scope-online').click()
  await by('auto-subs').waitFor()
  await by('subtitle-scope').click()
  await by('subtitle-scope-local').click()
  await closeSettings()
  stage='layout-open'
  await dropEvent('enter',[fixture+'WaveFlow 01.mkv'])
  await by('drop-hint').waitFor()
  await dropEvent('drop',[fixture+'WaveFlow 01.mkv'])
  await until(async()=>await by('player').getAttribute('data-loaded')==='true' && await by('toggle').isEnabled())
  stage='drop-unsupported'
  await dropEvent('enter',[files[0],fixture+'WaveFlow 01.mkv'])
  assert.equal(await by('playback-notice').count(),0)
  await dropEvent('leave',[])
  stage='drop-shortcut'
  await page.keyboard.press('m')
  await expectNotice(/^静音$/)
  const feedback=await by('playback-notice').elementHandle()
  stage='drop-subtitle'
  await dropEvent('enter',[files[0]])
  await expectNotice(/^松开加载字幕$/)
  assert(await feedback.evaluate(element=>element.isConnected))
  assert.equal(await page.locator('.player header, .player footer').getByText('松开加载字幕').count(),0)
  await dropEvent('leave',[])
  await by('playback-notice').waitFor({state:'detached'})
  stage='drop-video'
  await dropEvent('enter',[fixture+'WaveFlow 01.mkv'])
  await expectNotice(/^松开切换影片$/)
  await dropEvent('leave',[])
  stage='drop-invalid'
  await dropEvent('drop',[resolve(directory,'nonexistent.srt')])
  await expectNotice(/字幕未能加载/)
  assert.equal(await by('track-panel').count(),0)
  stage='drop-notice'
  await page.keyboard.press('m')
  await expectNotice(/取消静音/)
  checks.push(stage)
  stage='layout-attach'
  await page.evaluate(async paths=>{
    for (const path of paths) {
      await window.__TAURI_INTERNALS__.invoke('attach',{path})
    }
  },files.slice(0,15))
  await until(async()=> (await snapshot()).tracks.length===19)
  await by('tracks').click()
  stage='layout-panel'
  await by('subtitle-17').waitFor()
  assert.equal(await by('online').count(),0)
  assert.equal(await by('subtitle-tab').getAttribute('aria-selected'),'true')
  const view=await page.context().newCDPSession(page)
  for (const [width,height] of [[860,580],[2560,1440]]) {
    await view.send('Emulation.setDeviceMetricsOverride',{width,height,deviceScaleFactor:1,mobile:false})
    await by('sub-style').click()
    await by('sub-position').waitFor()
    const styleFits=await page.locator('.subtitle-style').evaluate(pane=>
      pane.scrollWidth<=pane.clientWidth && pane.scrollHeight<=pane.clientHeight &&
      [...pane.querySelectorAll('.sub-slider input')].every(slider=>slider.clientWidth>=120))
    assert(styleFits,'Subtitle adjustments should fit without scrolling at '+width+'×'+height)
    await by('style-back').click()
    await by('subtitle-tab').waitFor()
    const bounds=await by('track-panel').boundingBox()
    for (const selector of ['.track-scroll','.sub-results']) {
      if (selector==='.sub-results') {
        await by('find-subs').click()
        assert.deepEqual(await by('track-panel').boundingBox(),bounds)
        await by('sub-result').first().waitFor()
        assert.equal(await by('sub-result').count(),24)
        assert.match(await by('sub-result').first().innerText(),/字幕侠/)
        await by('sub-language').click()
        await by('sub-language-ja').click()
        await by('no-language').waitFor()
        assert.deepEqual(await by('track-panel').boundingBox(),bounds)
        assert.equal(await by('sub-result').count(),0)
        await by('sub-language').click()
        await by('sub-language-zh').click()
        await by('sub-result').first().waitFor()
      }
      const layout=await page.locator(selector).evaluate(async list=>{
        await Promise.all(list.closest('aside').getAnimations({subtree:true}).map(animation=>animation.finished.catch(()=>{})))
        const panel=list.closest('aside')
        const heading=panel.querySelector('.panel-head')
        const actions=panel.querySelector('.track-actions,.sub-more')
        list.scrollTop=0
        const top=heading.getBoundingClientRect().top
        const bottom=actions.getBoundingClientRect().bottom
        list.scrollTop=list.scrollHeight
        const rect=panel.getBoundingClientRect()
        return {
          scrollable:list.scrollTop>0 && list.clientHeight>=38,
          compact:!list.matches('.track-scroll') || actions.getBoundingClientRect().height<=58 &&
            new Set([...actions.querySelectorAll('button')].map(button=>button.offsetTop)).size===1 &&
            list.clientHeight>=rect.height*0.55 && actions.scrollWidth<=actions.clientWidth,
          pinned:top===heading.getBoundingClientRect().top && bottom===actions.getBoundingClientRect().bottom,
          bounded:rect.height<=440.5 && rect.bottom<=document.querySelector('.player footer').getBoundingClientRect().top && rect.top>=60,
          opaque:getComputedStyle(panel).backgroundColor.startsWith('rgb(')
        }
      })
      assert.deepEqual(layout,{scrollable:true,compact:true,pinned:true,bounded:true,opaque:true})
      if (selector==='.sub-results') {
        assert.deepEqual(await by('track-panel').boundingBox(),bounds)
        await by('back-subs').click()
        await by('subtitle-tab').waitFor()
        assert.deepEqual(await by('track-panel').boundingBox(),bounds)
      }
    }
  }
  await view.send('Emulation.clearDeviceMetricsOverride')
  await view.detach()
  await by('find-subs').click()
  stage='layout-apply'
  await by('sub-result').filter({hasText:'123.srt'}).click()
  await until(async()=> (await snapshot()).tracks.length===20)
  stage='subtitle-context'
  await by('track-panel').waitFor({state:'detached'})
  await by('tracks').click()
  await by('subtitle-18').click({button:'right'})
  stage='subtitle-remove'
  await by('remove-subtitle').click()
  await until(async()=> (await snapshot()).tracks.length===19)
  await by('subtitle-18').waitFor({state:'detached'})
  stage='subtitle-embedded'
  await by('subtitle-1').click({button:'right'})
  assert.equal(await by('remove-subtitle').count(),0)
  await by('subtitle-1').click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.id===1 && track.selected))
  await page.keyboard.press('Escape')
  stage='subtitle-return'
  await page.mouse.move(300,30)
  await by('back').click()
  await settings('subs')
  await by('forget-folder').click()
  assert(!await by('auto-subs').isChecked())
  assert(!await page.evaluate(()=>localStorage.getItem('subtitleDirectory')))
  await closeSettings()
}

/** 记录当前进程工作集，不枚举其他应用。 */
function memoryMb() {
  const output=execFileSync('powershell.exe',['-NoProfile','-Command','(Get-Process -Id '+app.pid+').WorkingSet64'],{encoding:'utf8',windowsHide:true})
  return Math.round(Number(output.trim())/1024/1024)
}

/** 连续观测已知字幕时间窗和音视频时钟，跳过边界附近的采样误差。 */
async function endurance() {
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
async function designReview() {
  mediaServer=await startMediaServer()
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
async function benchShelfRefresh() {
  stage='library-progress'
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
async function libraryBench() {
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
async function measureDistribution(extra,shared) {
  assert([0,5000,10000].includes(shared))
  stage='distribution-'+shared
  mediaServer=await startMediaServer()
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
    stage='pip-remove-other'
    await by('source-menu').click()
    await by('source').filter({hasText:'Large'}).click()
    await page.locator('[data-rail=unwatched]').waitFor()
    await by('source-menu').click()
    await requestSourceRemoval(by('source').filter({hasText:'Large'}))
    await by('confirm-remove').click()
    await until(async()=>await by('source').count()===3)
    await pip.getByTestId('pip-toggle').click({timeout:5000})
    await until(async()=> (await snapshot()).paused,3000)
    stage='pip-remove-owner'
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
async function measureUnified() {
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

/** 使用一万条分页模拟记录验证首屏挂载预算和尾部精确搜索。 */
async function measureLibrary(count,extra) {
  mediaServer=await startMediaServer()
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
    stage='poster-first-screen'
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
  stage='rail-history'
  const requests=mediaServer.fixture.directoryRequests
  const rail=page.locator('[data-rail=unwatched]')
  const shortcuts=page.locator('[data-rail=shortcuts]')
  stage='poster-density'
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
    stage='bounded-poster-rail'
    const firstKey=await rail.locator('.cover-card').first().getAttribute('data-card')
    const mountedInRail=await rail.locator('.tile').count()
    assert(await rail.evaluate(element=>element.scrollWidth<40000))
    stage='bounded-poster-rebase'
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
    stage='bounded-poster-tail'
    await rail.evaluate(element=>{element.scrollLeft=element.scrollWidth})
    await until(async()=> (await rail.locator('.cover-card').last().innerText()).includes('Film 9999'))
    assert.equal(await rail.locator('.tile').count(),mountedInRail)
    assert(await rail.evaluate(element=>element.scrollWidth-element.scrollLeft-element.clientWidth<2))
    const tail=await rail.locator('.cover-card').last().getAttribute('data-card')
    stage='bounded-poster-history'
    await by('tab-movies').click()
    await by('nav-back').click()
    await until(async()=>await rail.locator('.cover-card').last().getAttribute('data-card')===tail)
    assert(await rail.evaluate(element=>element.scrollWidth-element.scrollLeft-element.clientWidth<2))
    stage='bounded-poster-start'
    await rail.evaluate(element=>{element.scrollLeft=0})
    await until(async()=>await rail.locator('.cover-card').first().getAttribute('data-card')===firstKey)
    assert.equal(mediaServer.fixture.directoryRequests,requests)
    checks.push('bounded-poster-rail')
  }
  stage='rail-history'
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
  stage='rail-history-grid'
  await by('nav-back').click()
  await until(async()=>Math.abs(await viewport.evaluate(element=>element.scrollTop)-top)<2)
  stage='rail-history-horizontal'
  await by('nav-back').click()
  await until(async()=>Math.abs(await rail.evaluate(element=>element.scrollLeft)-left)<2)
  assert(Math.abs(await shortcuts.evaluate(element=>element.scrollLeft)-shortcutOffset)<2)
  await settings('general')
  await closeSettings()
  stage='rail-history-forward'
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
  stage='library-search'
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
  stage='filtered-playback-return'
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
  stage='detail-playback-focus'
  assert(await by('detail-play').evaluate(button=>{
    const same=button===window.detailPlaybackButton
    delete window.detailPlaybackButton
    return same
  }))
  await until(async()=>by('detail-play').evaluate(button=>button===document.activeElement),2500)
  stage='filtered-history-focus'
  await page.keyboard.press('Escape')
  assert.equal(await by('search').inputValue(),'Film 9999')
  await until(async()=>by('video').evaluate(button=>button===document.activeElement),2500)
  assert.equal(mediaServer.fixture.directoryRequests,beforePlay)
  checks.push('filtered-playback-return')
  const globalStart=performance.now()
  stage='global-query'
  await by('find-all').click()
  assert.equal(await by('find-term').inputValue(),'Film 9999')
  await by('find-hit').waitFor()
  const globalMs=Math.round(performance.now()-globalStart)
  assert.match(await by('find-hit').innerText(),/Film 9999/)
  assert.equal(await by('find-term').evaluate(input=>input.value.slice(input.selectionStart,input.selectionEnd)),'Film 9999')
  await by('find-term').fill('Film 9998')
  await by('find-term').fill('Film 9997')
  await until(async()=>await by('find-hit').count()===1 && (await by('find-hit').innerText()).includes('Film 9997'))
  stage='global-dismiss'
  await page.keyboard.press('Escape')
  await page.locator('dialog.finder').waitFor({state:'hidden'})
  const {directoryStart,directoryEnd,directoryRequests}=mediaServer.fixture
  stage='unified-benchmark'
  await add('emby','Mirror',mediaServer.url+'/emby')
  await by('video').first().waitFor({timeout:30000})
  if (mediaServer.fixture.pages) {
    stage='directory-page-fallback'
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
    stage='cached-library-tabs'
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
    stage='same-index-replay'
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
    stage='same-index-search'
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
  stage='unified-return'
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
    stage=settled?'settled-source-switch':'cached-source-switch'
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
  stage='remove-mirrors'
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
  stage='global-remove'
  await by('source-menu').click()
  await requestSourceRemoval(by('source'))
  await by('confirm-remove').click()
  await by('source').waitFor({state:'detached'})
}

/** 外端改变进度后，不先打开播放器，分别核对首页、季目录、统一首页和实际起播位置。 */
async function syncLibraryProgress() {
  mediaServer=await startMediaServer()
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
  await page.reload()
  const film=by('continue').filter({hasText:'潮线'})
  const episode=by('continue').filter({hasText:'Alpha'})
  await film.waitFor()
  assert.match(await film.innerText(),/00:21/)
  assert.match(await episode.innerText(),/00:24/)
  const date=seconds=>new Date(Date.now()+seconds*1000).toISOString()
  const progress=(position,seconds)=>({MediaSourceId:'stream-A',Played:false,PlaybackPositionTicks:position*10000000,LastPlayedDate:date(seconds)})
  const entry={Id:'ep2',Name:'Alpha',Type:'Episode',SeriesName:'Show',SeriesId:'show',SeasonId:'season1',ParentIndexNumber:1,IndexNumber:2,RunTimeTicks:300000000}
  stage='shelf-refresh-without-resume-api'
  server.remote=180000000
  server.remoteDate=date(5)
  shelf.episode={...entry,UserData:progress(13,6)}
  await by('source-menu').click()
  await by('refresh').click()
  await until(async()=> (await film.innerText()).includes('00:12') && (await episode.innerText()).includes('00:17'),4500)
  assert.equal(await by('continue').count(),2)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  stage='shelf-focus-backwards'
  const directories=server.directoryRequests
  server.remote=110000000
  server.remoteDate=date(9)
  shelf.unsupported=false
  shelf.items=[{...entry,Id:'ep3',Name:'Horizon',SeasonId:'season2',ParentIndexNumber:2,IndexNumber:1,UserData:progress(7,10)}]
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await until(async()=> (await film.innerText()).includes('00:19'),4500)
  await by('continue').filter({hasText:'Horizon'}).waitFor()
  assert.equal(server.directoryRequests,directories)
  assert.equal(await by('continue').count(),3)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  stage='shelf-season-navigation'
  await by('folder').click()
  await by('season').waitFor()
  assert.equal(await by('season').getAttribute('data-value'),'season:show:season2')
  assert.match(await by('video').filter({hasText:'Horizon'}).innerText(),/00:23/)
  await by('season').click()
  await by('season-season:show:season1').click()
  assert.match(await by('video').filter({hasText:'Alpha'}).innerText(),/00:17/)
  stage='shelf-unseen-episode'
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
  stage='shelf-season-navigation'
  shelf.unsupported=false
  await by('nav-back').click()
  if (await by('season').count()) {
    await by('nav-back').click()
  }
  assert.match(await film.innerText(),/00:19/)
  assert.match(await by('continue').filter({hasText:'Zulu'}).innerText(),/00:21/)
  checks.push(stage)
  stage='shelf-overlapping-focus'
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
  stage='shelf-failed-read'
  server.offline=true
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await until(()=>shelf.failedReads>=4)
  server.offline=false
  assert.match(await film.innerText(),/00:19/)
  assert.match(await horizon.innerText(),/00:16/)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  stage='shelf-unified-finished'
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
  stage='shelf-clock'
  await film.click()
  await until(async()=> (await snapshot()).position>=11)
  assert((await snapshot()).position<13)
  await by('back').click()
  checks.push(stage)
}

/** 模拟本机离线、另一端完播后重看及起播时仅详情不可用，核对原生时钟和本机落盘。 */
async function replayConflict() {
  mediaServer=await startMediaServer()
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
  stage='replay-offline'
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
  stage='replay-finished'
  update(0,1250,true)
  await by('refresh-view').click()
  await finished.waitFor()
  assert.equal(await film.count(),0)
  checks.push(stage)
  stage='replay-backwards'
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
  stage='replay-detail-fallback'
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
  stage='replay-resumed-clock'
  await until(async()=> (await snapshot()).position>10)
  stage='replay-save-on-exit'
  await by('back').click()
  await film.waitFor()
  const saved=(await local())?.position
  assert(saved>=10 && saved<14,'Unexpected saved replay position: '+saved)
  assert.equal(syncWarnings('ResumeUnavailable'),resumeWarnings+1)
  assert.equal(server.reports.length,0)
  checks.push('replay-detail-fallback',stage)
  stage='replay-cross-cut-pause'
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
}

/** 构造多于一轮补查的本机历史，验证深处的旧条目可被轮询和手动刷新重新发现。 */
async function longShelfProgress() {
  mediaServer=await startMediaServer()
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
  stage='shelf-rotation'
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
  stage='shelf-manual-deep'
  history.positions.archive0=12
  history.keys=[]
  await by('refresh-view').click()
  const oldest=by('continue').filter({hasText:'Archive #0 ·'})
  await until(async()=>await oldest.count() && (await oldest.innerText()).includes('00:18'),4000)
  assert.equal(new Set(history.keys).size,45)
  assert.equal(history.keys.length,45)
  assert.equal(server.reports.length,0)
  checks.push(stage)
  stage='shelf-cancel-on-play'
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
async function reopenNetworkStream() {
  mediaServer=await startMediaServer()
  const fixture=mediaServer.fixture
  fixture.remoteDate='2025-01-01T00:00:00Z'
  await add('fn','Interrupted',mediaServer.url+'/')
  for (const mode of ['restore','updated','seek','retry','renew','other-cut','cancel']) {
    const cancel=mode==='cancel'
    if (mode!=='restore') {
      stage='reopened-session-stop'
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
    stage=mode+'-reopen-launch'
    if (mode==='renew') {
      stage='renew-open-detail'
      await by('video').click()
      stage='renew-detail-play'
      await by('detail-play').click()
    } else {
      await by('quick-play').click()
    }
    await until(async()=> (await snapshot()).position>1)
    fixture.delayPlayback=true
    if (mode==='renew') {
      stage='renew-choose-audio'
      await by('tracks').click()
      await by('audio-tab').click()
      await by('audio-2').click()
      await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='audio' && track.id===2 && track.selected))
      await page.keyboard.press('Escape')
      stage='renew-choose-speed'
      await by('speed').click()
      await by('speed-1.25').click()
      await until(async()=> (await snapshot()).speed===1.25)
      stage='renew-attach-file'
      await dropEvent('drop',[fileURLToPath(new URL('.local/fixture/en.srt',root))])
      await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected && track.title==='en.srt'))
      stage='renew-dual-subtitles'
      await by('tracks').click()
      await by('sub-style').click()
      await by('secondary-sub').click()
      await by('secondary-sub-1').click()
      await until(async()=> (await snapshot()).secondarySubtitle===1)
      await by('tracks').click()
    }
    stage=cancel?'cancel-reopen-wait':'restore-reopen-wait'
    await until(()=>fixture.releasePlayback,20000)
    assert(!fixture.reports.some(event=>event.PositionTicks>=290000000))
    if (mode==='seek') {
      stage='reconnect-seek'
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
      stage='reconnect-pause'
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
      stage='cancel-reopen'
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
      stage=mode+'-reopen'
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
        stage='exhausted-retries'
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
      stage='reopened-session-start'
      if (mode==='other-cut') {
        stage='reopened-different-version'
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
      if (mode==='seek') {
        const start=fixture.reports.slice(before).find(event=>event.path==='/Sessions/Playing')
        assert(start.PositionTicks>=149000000 && start.PositionTicks<175000000)
        await until(async()=>{
          const shelf=await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('personal_shelf'))
          return shelf.some(entry=>entry.key==='video:film' && entry.position>=14.9 && entry.position<17.5)
        })
      }
      await until(async()=> (await snapshot()).position>recovered.position+0.5)
      stage=mode+'-reopen'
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
async function networkPlayback() {
  const rounds=Number(process.env.WAVEFLOW_NETWORK_ROUNDS)
  assert(Number.isInteger(rounds) && rounds>=6 && rounds<=1200)
  const file=fileURLToPath(new URL('.local/network-'+process.pid+'.mkv',root))
  const deadline=Number(process.env.WAVEFLOW_STOP_EPOCH??0)*1000
  const timings=[]
  try {
    execFileSync('ffmpeg',['-v','error','-y','-stream_loop','9','-i',fixture+'WaveFlow 01.mkv','-map','0:v','-map','0:a:0','-map','0:s:0','-map_chapters','-1','-c','copy',file])
    mediaServer=await startMediaServer(file)
    const cuts=Number(process.env.WAVEFLOW_NETWORK_CUTS??1)
    assert(Number.isInteger(cuts) && cuts>=1 && cuts<=3)
    const interruption={offset:0,resumed:0,cuts,offsets:[]}
    mediaServer.fixture.interruption=interruption
    await add('http','Network',mediaServer.url+'/network.mkv')
    await by('video').click()
    await until(async()=> (await snapshot()).position>0.5)
    stage='network-resume-paused'
    await by('toggle').click()
    const paused=await until(async()=>{
      const status=await snapshot()
      return status.paused && status.position
    })
    await until(()=>interruption.disconnect)
    assert.equal(interruption.resumed,0)
    if (process.env.WAVEFLOW_LONG_PAUSE==='1') {
      stage='network-long-pause'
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
      stage='network-seek-'+index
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
    mediaServer=undefined
    rmSync(file,{force:true})
  }
}

/** 右键必须只打开菜单；从实际播放时钟、暂停状态和当前设置验证菜单动作。 */
async function verifyContextMenu() {
  const menu=by('player-menu')
  const size=await page.evaluate(()=>({width:innerWidth,height:innerHeight}))
  /** 从右下角呼出，覆盖空间不足时主菜单和子菜单翻转的分支。 */
  const openMenu=async()=>{
    await page.mouse.click(size.width-18,size.height-18,{button:'right'})
    await menu.waitFor()
  }
  const before=await snapshot()
  assert(!before.paused)
  await openMenu()
  await until(async()=> (await snapshot()).position>before.position+0.35,2000)
  assert(!(await snapshot()).paused)
  await by('ctx-speed').hover()
  await by('ctx-menu-speed').waitFor()
  assert(await page.locator('.play-menu').evaluateAll(menus=>menus.length===2 && menus.every(surface=>{
    const rect=surface.getBoundingClientRect()
    return rect.left>=0 && rect.right<=innerWidth && rect.top>=0 && rect.bottom<=innerHeight &&
      getComputedStyle(surface).backgroundColor.startsWith('rgb(') && surface.clientWidth>=150
  })))
  stage='context-speed'
  await by('ctx-speed-1.25').click()
  await until(async()=> (await snapshot()).speed===1.25)
  await menu.waitFor({state:'detached'})
  await openMenu()
  await by('ctx-speed').hover()
  stage='context-restore'
  await by('ctx-menu-speed').waitFor()
  await by('ctx-speed-1').click()
  await until(async()=> (await snapshot()).speed===1)
  await openMenu()
  stage='context-dismiss'
  await page.mouse.click(100,220)
  await menu.waitFor({state:'detached'})
  await sleep(320)
  assert(!(await snapshot()).paused,'Dismissing the menu must not pause')
  await openMenu()
  stage='context-pause'
  await by('ctx-toggle').click()
  await until(async()=> (await snapshot()).paused)
  await openMenu()
  stage='context-subtitle'
  await by('ctx-subtitle').hover()
  await by('ctx-menu-subtitle').waitFor()
  await page.keyboard.press('Escape')
  await menu.waitFor({state:'detached'})
  assert((await snapshot()).paused)
  assert.equal(await by('player').count(),1)
  await openMenu()
  stage='context-audio'
  await by('ctx-audio').hover()
  await by('ctx-menu-audio').waitFor()
  await by('ctx-settings-audio').click()
  await until(async()=>await by('audio-tab').getAttribute('aria-selected')==='true')
  await page.keyboard.press('Escape')
  await by('track-panel').waitFor({state:'detached'})
  await openMenu()
  stage='context-resume'
  await by('ctx-toggle').click()
  await until(async()=> !(await snapshot()).paused)
}

/** 验证多部错层、收拢与键盘操作，直接测量变换矩阵和布局尺寸。 */
async function posterStack() {
  mediaServer=await startMediaServer()
  mediaServer.fixture.stackTest=true
  await add('fn','Fixtures',mediaServer.url+'/')
  const show=by('folder').first()
  const backs=show.locator('.poster-back')
  await show.waitFor()
  await page.emulateMedia({reducedMotion:'no-preference'})
  await page.mouse.move(3,3)
  await until(async()=>await backs.count()===2)
  assert.equal(await by('video').locator('.poster-back').count(),0)
  const height=await show.evaluate(node=>node.offsetHeight)
  const angle=()=>backs.evaluateAll(nodes=>nodes.map(node=>new DOMMatrix(getComputedStyle(node).transform).b))
  const opened=async()=>{
    const values=await angle()
    return values[0]>.06 && values[1]<-.06
  }
  const closed=async()=> (await angle()).every(value=>Math.abs(value)<.001)
  await until(closed)
  await show.hover()
  await until(opened)
  assert.equal(await show.evaluate(node=>node.offsetHeight),height)
  await page.mouse.move(3,3)
  await until(closed)
  await show.focus()
  await until(opened)
  await page.emulateMedia({reducedMotion:'reduce'})
  await until(closed)
  assert.equal(await by('player').count(),0)
  assert.equal(await backs.count(),2)
}

/** 用缺剧名的旧续播记录恢复同季队列，切到第二集后不编辑搜索框，实际下载并核对选轨。 */
async function automaticSubtitles() {
  mediaServer=await startMediaServer()
  mediaServer.fixture.autoSeries='绝命毒师'
  await add('fn','Fixtures',mediaServer.url+'/')
  await by('folder').waitFor()
  await page.evaluate(async()=>{
    const invoke=window.__TAURI_INTERNALS__.invoke
    const [source]=await invoke('sources')
    await invoke('save_title',{remove:false,title:{id:source.id,key:'video:ep1',name:'#01 · Zulu',episode:1,season:'season:show:season1',version:'stream-A',position:8,duration:30,pinned:false}})
  })
  await page.reload()
  await by('continue').first().click()
  await until(async()=> (await snapshot()).loaded)
  await by('contents').click()
  await by('queue-entry').filter({hasText:'Alpha'}).click()
  await until(async()=> (await snapshot()).position>0.2 && (await page.locator('.player header strong').innerText()).includes('Alpha'))
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  await by('tracks').click()
  await by('find-subs').click()
  const query=by('subtitle-query')
  await query.waitFor()
  assert.equal(await query.inputValue(),'绝命毒师')
  assert.match(await by('online-panel').innerText(),/S1 · E2/)
  const hit=page.locator('[data-provider="xunlei"][title*="S01E02"][title*="YYeTs"]').first()
  await hit.waitFor({timeout:20000})
  const name=await hit.getAttribute('title')
  await until(()=>mediaServer.fixture.subtitleTimedOut,9000)
  assert(mediaServer.fixture.subtitleQueries.includes('ep2'))
  checks.push('subtitle-timeout-isolated')
  await hit.click()
  await until(async()=> (await snapshot()).tracks.some(item=>item.kind==='sub' && item.selected && item.title===name),18000)
  checks.push({automatic:true,episode:'S01E02',selected:true})
}

/** 使用无原片内容的纯色长时样片，在用户主动启用后联网匹配，并核验明确关闭优先。 */
async function communityPlayback() {
  subtitleFixture=fileURLToPath(new URL('.local/auto-subs-'+process.pid+'/',root))
  mkdirSync(subtitleFixture,{recursive:true})
  const silentVideo=subtitleFixture+'WaveFlow.mkv'
  execFileSync('ffmpeg',['-v','error','-y','-f','lavfi','-i','color=c=gray:s=320x180:r=2:d=2787','-c:v','libx264','-preset','ultrafast','-g','4',silentVideo])
  mediaServer=await startMediaServer()
  Object.assign(mediaServer.fixture,{silentVideo,autoSeries:'绝命毒师',originalTitle:'Breaking Bad',providerIds:{Imdb:'tt0903747'}})
  await add('fn','Community',mediaServer.url+'/')
  await by('folder').click()
  await settings('subs')
  assert.equal(await by('auto-subs').isChecked(),false)
  await by('auto-subs').check()
  await by('settings-playback').click()
  await by('community-markers').check()
  await closeSettings()
  stage='community-auto-apply'
  await by('video').last().click()
  await until(async()=> (await snapshot()).position>0.1)
  try {
    await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected && /s01e02/i.test(track.title)),17000)
  } catch (error) {
    const status=await snapshot()
    errors.push({matching:await by('player').getAttribute('data-sub-match'),duration:status.duration,tracks:status.tracks.length,enabled:await page.evaluate(()=>localStorage.getItem('autoSubs'))})
    throw error
  }
  assert.equal(await by('online-panel').count(),0)
  checks.push('xunlei-auto-apply')
  stage='community-introdb'
  assert.equal(await page.evaluate(()=>localStorage.getItem('introdb')),'on')
  await until(async()=> (await snapshot()).loaded)
  await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:315}}))
  await until(async()=> (await snapshot()).position>=314.5)
  await by('skip-segment').waitFor({timeout:12000})
  assert.equal(await by('skip-segment').getAttribute('title'),'IntroDB')
  await by('skip-segment').click()
  await until(async()=> (await snapshot()).position>=330.9)
  checks.push('introdb-skip')
  stage='community-manual-off'
  await by('tracks').click()
  await by('subtitle-0').click()
  await until(async()=>!(await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected))
  await page.keyboard.press('Escape')
  await by('back').click()
  await by('video').last().click()
  await until(async()=> (await snapshot()).loaded)
  await sleep(1800)
  assert.equal((await snapshot()).tracks.filter(track=>track.kind==='sub').length,0)
  checks.push('manual-off-priority')
}

/** 以合成片验证公网下载、语言过滤、原生选轨以及退出后的缓存恢复。 */
async function publicSubtitles(provider) {
  const examples=provider==='xunlei'?[
    ['奥本海默','[title*="zmk.pw"][title$=".srt"]','字幕库'],
    ['黑镜 S03E01','[title*="S03E01"][title*="FIX字幕侠"][title$=".ass"]','字幕侠'],
    ['绝命毒师 S01E02','[title*="S01E02"][title*="YYeTs"][title$=".ass"]','人人影视']
  ]:[['tt0816692','','OpenSubtitles']]
  subtitleFixture=fileURLToPath(new URL('.local/public-subs-'+process.pid+'/',root))
  mkdirSync(subtitleFixture,{recursive:true})
  execFileSync('ffmpeg',['-v','error','-y','-f','lavfi','-i','color=c=gray:s=320x180:r=12:d=600','-f','lavfi','-i','anullsrc=d=600','-c:v','libx264','-preset','ultrafast','-g','24','-c:a','aac',subtitleFixture+'WaveFlow.mkv'])
  await add('local','Fixtures',subtitleFixture)
  await by('video').click()
  await until(async()=> (await snapshot()).position>0.2)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  for (const [query,pattern,group,cue] of examples) {
    stage='subtitle-search-'+group
    await by('tracks').click()
    await by('find-subs').click()
    await by('subtitle-query').fill(query)
    await by('search-subs').click()
    const hits=page.locator('[data-provider="'+provider+'"]'+pattern)
    await until(async()=>{
      if (await hits.count()) {
        return true
      }
      if (await page.locator('.sub-more').count()) {
        await page.locator('.sub-more').click()
        return false
      }
      if (await by('online-panel').getAttribute('aria-busy')==='false' && !await hits.count()) {
        throw new Error('Subtitle not found in '+await page.locator('[data-provider="'+provider+'"]').count()+' visible results')
      }
      return false
    },30000)
    assert.equal(await by('sub-language').getAttribute('data-value'),'zh')
    assert(await by('sub-result').evaluateAll(rows=>rows.every(row=>row.dataset.languages.split(' ').includes('zh'))))
    const hit=hits.first()
    const label=await hit.innerText()
    assert(label.includes(group))
    assert(label.includes(provider==='xunlei'?'迅雷字幕':'OpenSubtitles'))
    const name=await hit.getAttribute('title')
    if (provider==='xunlei') {
      const languages=(await hit.getAttribute('data-languages')).split(' ')
      await by('sub-language').click()
      await by('sub-language-en').click()
      await until(async()=>await by('sub-language').getAttribute('data-value')==='en')
      assert(await by('sub-result').evaluateAll(rows=>rows.every(row=>row.dataset.languages.split(' ').includes('en'))))
      assert.equal(await hits.evaluateAll((rows,title)=>rows.some(row=>row.title===title),name),languages.includes('en'))
      await by('sub-language').click()
      await by('sub-language-zh').click()
      await hit.waitFor()
      assert(await hit.evaluate(element=>element.scrollWidth<=element.clientWidth))
    }
    const previous=(await snapshot()).tracks.length
    stage='subtitle-download-'+group
    await hit.click()
    await until(async()=>{
      if (await by('online-panel').getByRole('alert').count()) {
        throw new Error('Subtitle application failed')
      }
      return await by('online-panel').count()===0
    },18000)
    const track=await until(async()=>{
      const state=await snapshot()
      return state.tracks.length===previous+1 && state.tracks.find(item=>item.kind==='sub' && item.selected && item.title===name)
    })
    assert.match(track.codec,/ass|subrip|srt/i)
    stage='subtitle-cue-'+group
    const action=cue===undefined?{type:'nextSubtitle'}:{type:'seek',value:cue}
    await page.evaluate(action=>window.__TAURI_INTERNALS__.invoke('control',{action}),action)
    await until(async()=>{
      const state=await snapshot()
      return state.subtitleVisible && (cue===undefined || Math.abs(state.position-cue)<0.2)
    },4000)
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:0}}))
    await until(async()=> (await snapshot()).position<0.2)
    stage='subtitle-reopen-'+group
    await by('back').click()
    await by('player').waitFor({state:'detached'})
    await by('video').first().click()
    await until(async()=> (await snapshot()).tracks.some(item=>item.kind==='sub' && item.selected && item.title===name))
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    checks.push({provider,group,codec:track.codec,cue,visible:true,restored:true})
  }
}

/** 轻提示独立于底栏，贴近画面右下方且不占用控制条布局。 */
async function checkNextHint() {
  await by('up-next').waitFor()
  const layout=await by('up-next').evaluate(element=>{
    const prompt=element.getBoundingClientRect()
    const bar=document.querySelector('.player footer').getBoundingClientRect()
    return {detached:!element.closest('footer'),right:innerWidth-prompt.right,gap:bar.top-prompt.bottom,height:prompt.height,width:prompt.width}
  })
  assert(layout.detached && layout.right<60 && layout.gap>=0 && layout.height<=40 && layout.width<180,JSON.stringify(layout))
}

/** 在独立回环服务器核对登录、路由、会话恢复和跨季切片，禁止使用个人片库。 */
async function mediaEcosystem() {
  mediaServer=await startMediaServer()
  assert.equal(await by('sidebar').count(),1)
  assert.equal(await by('add').count(),1)
  assert.equal(await page.locator('.opening,.boot').count(),0)
  await by('add').click()
  assert.equal(await page.locator('.protocols button').count(),8)
  await by('kind-smb').click()
  assert.equal(await by('password').count(),0)
  await by('endpoint').fill('smb://nas/')
  await by('save').click()
  await page.locator('.add-source .error').waitFor()
  await by('provider-back').click()
  await page.keyboard.press('Escape')
  await settings('playback')
  assert.equal(await by('community-markers').isChecked(),false)
  await closeSettings()
  for (const kind of ['emby','jellyfin']) {
    stage=kind+'-connect'
    assert(!mediaServer.fixture.movieProgress.has(kind))
    await add(kind,kind,mediaServer.url+'/'+kind)
    await by('video').waitFor()
    assert.equal(await by('folder').count(),1)
    mediaServer.fixture.expired=true
    await page.reload()
    await by('reconnect-alert').click()
    await by('username').fill('demo')
    await by('password').fill('fixture')
    await by('save').click()
    await by('video').click()
    await until(async()=> (await by('synopsis').innerText()).includes('航程'))
    await by('nav-back').click()
    stage=kind+'-play'
    const start=mediaServer.fixture.reports.length
    await by('movie-detail').waitFor({state:'detached'})
    await by('quick-play').click()
    await until(async()=> (await snapshot()).position>0.2)
    stage=kind+'-system-media'
    await until(async()=>await by('player').getAttribute('data-system-media')==='true',3000)
    stage=kind+'-skip'
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    await by('contents').click()
    assert.equal(await by('auto-intro').isChecked(),false)
    await by('auto-intro').check()
    await page.keyboard.press('Escape')
    await by('toggle').click()
    await by('undo-intro').waitFor()
    assert((await snapshot()).position>=10.85)
    await by('undo-intro').click()
    await until(async()=> (await snapshot()).position<2)
    await sleep(550)
    assert((await snapshot()).position<3)
    checks.push(kind+'-intro-undo')
    await by('skip-segment').click()
    await until(async()=> (await snapshot()).position>=10.9)
    stage=kind+'-pause'
    assert.equal(await page.locator('.chapter-mark').count(),2)
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    const before=await until(async()=>{
      const initial=await snapshot()
      await sleep(120)
      const stable=await snapshot()
      return stable.paused && !stable.seeking && initial.position===stable.position && stable.position
    })
    stage=kind+'-preview-hover'
    const seek=await by('seek').boundingBox()
    await by('seek').hover({position:{x:seek.width*0.66,y:10}})
    await page.locator('.seek-track output').waitFor()
    stage=kind+'-preview'
    await until(()=>by('preview-frame').evaluate(image=>image.complete))
    assert.equal(await by('preview-frame').evaluate(image=>image.naturalWidth),256)
    await assertTransportLayout()
    stage=kind+'-preview-sweep'
    const image=await by('preview-frame').elementHandle()
    const first=await image.evaluate(element=>element.src)
    for (const fraction of [0.55,0.4,0.25,0.01,0.35,0.6,0.8,0.99,1]) {
      await page.mouse.move(seek.x+Math.min(seek.width-2,seek.width*fraction),seek.y+12)
      assert(await image.evaluate(element=>element.isConnected && element.naturalWidth>0))
    }
    await until(()=>image.evaluate((element,previous)=>element.complete && element.src!==previous &&
      element.parentElement?.getAttribute('aria-busy')==='false',first))
    await assertTransportLayout()
    assert(await image.evaluate(element=>{
      const picture=element.getBoundingClientRect()
      const bubble=element.closest('output').getBoundingClientRect()
      const caption=element.closest('output').querySelector('.preview-caption').getBoundingClientRect()
      return getComputedStyle(element).objectFit==='contain' && picture.left>bubble.left &&
        picture.right<bubble.right && picture.top>bubble.top && picture.bottom<=caption.top
    }))
    checks.push(kind+'-preview-sweep')
    const after=await snapshot()
    assert(after.paused,'Main player resumed during timeline preview')
    assert.equal(after.position,before)
    checks.push(kind+'-preview-stable')
    stage=kind+'-mini'
    const size=await page.evaluate(()=>[innerWidth,innerHeight])
    const reportOffset=mediaServer.fixture.reports.length
    await by('mini-window').click()
    await by('video').waitFor()
    assert.equal(await by('player').count(),0)
    assert.deepEqual(await page.evaluate(()=>[innerWidth,innerHeight]),size)
    const pip=await until(()=>browser.contexts().flatMap(context=>context.pages()).find(tab=>tab!==page && tab.url().includes('pip')))
    pip.setDefaultTimeout(6000)
    await pip.getByTestId('pip-toggle').waitFor()
    assert(await pip.evaluate(()=>window.__TAURI_INTERNALS__.invoke('plugin:window|is_always_on_top',{label:'pip'})))
    assert(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')))
    await by('video').click()
    await by('movie-detail').waitFor()
    await by('nav-back').click()
    await by('video').waitFor()
    assert(Math.abs((await snapshot()).position-before)<0.04)
    await pip.getByTestId('pip-return').click()
    await until(async()=>await by('player').getAttribute('data-mini')==='false')
    assert.deepEqual(await page.evaluate(()=>[innerWidth,innerHeight]),size)
    assert(Math.abs((await snapshot()).position-before)<0.04)
    assert(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')))
    assert(!mediaServer.fixture.reports.slice(reportOffset).some(report=>report.path.endsWith('Stopped')))
    checks.push(kind+'-mini-restore')
    stage=kind+'-dual-subs'
    await by('tracks').click()
    stage=kind+'-audio-device'
    await by('audio-tab').click()
    assert.equal(await by('audio-device').getAttribute('data-value'),'auto')
    stage=kind+'-night-mode'
    const volume=(await snapshot()).volume
    for (const preset of ['bass','level','headphones','voice']) {
      await by('sound-profile').click()
      await by('sound-profile-'+preset).click()
      await until(async()=> (await signal()).soundProfile===preset)
      if (preset==='headphones') {
        assert.equal((await signal()).speakers,'stereo')
        assert.equal(await by('channels').count(),0)
      }
    }
    await by('channels').waitFor()
    await by('night-mode').click()
    await until(async()=> (await signal()).nightMode && await by('night-mode').isChecked())
    const compressed=await snapshot()
    assert.equal(compressed.volume,volume)
    assert(compressed.paused && Math.abs(compressed.position-before)<0.12)
    checks.push(stage)
    stage=kind+'-sub-tab'
    await by('subtitle-tab').click()
    await by('sub-style').click()
    stage=kind+'-sub-select'
    await by('secondary-sub').click()
    await by('secondary-sub-2').click()
    await until(async()=> (await snapshot()).secondarySubtitle===2)
    stage=kind+'-sub-dismiss'
    await by('secondary-sub').click()
    await by('secondary-sub-0').click()
    await until(async()=> (await snapshot()).secondarySubtitle===0)
    await by('tracks').click()
    await by('track-panel').waitFor({state:'detached'})
    checks.push(kind+'-dual-subs')
    stage=kind+'-contents'
    await by('contents').click()
    await by('auto-intro').uncheck()
    await page.keyboard.press('Escape')
    stage=kind+'-mini-close'
    await by('mini-window').click()
    await by('video').waitFor()
    await pip.getByTestId('pip-toggle').click()
    await until(async()=>!(await snapshot()).paused)
    await pip.getByTestId('pip-toggle').click()
    await until(async()=> (await snapshot()).paused)
    await pip.getByTestId('pip-close').click()
    await until(async()=>!(await snapshot()).loaded)
    await until(()=>mediaServer.fixture.reports.slice(start).some(report=>report.path.endsWith('Stopped') && report.PositionTicks>100000000))
    assert.equal(mediaServer.fixture.reports.slice(start).filter(report=>report.path.endsWith('Stopped')).length,1)
    checks.push(stage)
    assert(mediaServer.fixture.movieProgress.get(kind)?.PlaybackPositionTicks>100000000)
    stage=kind+'-next-season'
    await by('folder').click()
    await by('video').last().click()
    await until(async()=> (await snapshot()).loaded && (await page.locator('.player header strong').innerText()).includes('Alpha'))
    stage=kind+'-night-restore'
    await until(async()=> (await signal()).nightMode && (await snapshot()).position>0.25)
    assert.equal((await signal()).soundProfile,'voice')
    await by('tracks').click()
    await by('audio-tab').click()
    await by('sound-profile').click()
    await by('sound-profile-original').click()
    await until(async()=> (await signal()).soundProfile==='original' && (await signal()).nightMode)
    checks.push(kind+'-sound-profiles')
    await by('night-mode').click()
    await until(async()=>!(await signal()).nightMode && !await by('night-mode').isChecked())
    await page.keyboard.press('Escape')
    checks.push(stage)
    await by('contents').click()
    await by('queue-entry').filter({hasText:'Horizon'}).waitFor()
    await page.keyboard.press('Escape')
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await checkNextHint()
    await by('up-next').getByRole('button').first().click()
    await until(async()=> (await snapshot()).loaded && (await page.locator('.player header strong').innerText()).includes('Horizon'))
    stage=kind+'-pip-replace'
    await until(async()=> (await snapshot()).position>0.5)
    await by('mini-window').click()
    await by('season').waitFor()
    const prior=mediaServer.fixture.reports.length
    await by('video').last().click()
    await until(()=>mediaServer.fixture.reports.slice(prior).some(report=>report.path.endsWith('Stopped')))
    await until(async()=> (await snapshot()).loaded && (await snapshot()).position>0.25)
    assert.equal(await by('player').count(),0)
    await pip.getByTestId('pip-return').click()
    await until(async()=> (await page.locator('.player header strong').innerText()).includes('Alpha'))
    checks.push(stage)
    await by('back').click()
    await by('season').waitFor()
    assert.equal(await by('season').getAttribute('data-value'),'season:show:season1')
    checks.push(kind+'-session-segments-season')
    stage=kind+'-episode-gaps'
    assert.equal(await by('episode-gaps').count(),0)
    await by('season').click()
    await by('season-season:show:season3').click()
    assert.match(await by('episode-gaps').innerText(),/2–3/)
    checks.push(stage)
  }
}

/** 核对本机 24 小时时间、画面中线与左右控件边界，允许读数瞬间恰好跨分钟。 */
async function checkPlayerClock() {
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
async function stableLoopPoint(position) {
  await page.evaluate(value=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value}}),position)
  await until(async()=>{
    const state=await snapshot()
    return state.paused && !state.seeking && Math.abs(state.position-position)<0.08 &&
      Math.abs(Number(await by('seek').inputValue())-position)<0.08
  })
}

/** 用同卷硬链接创建长队列，验证跨页焦点、筛选、移除和撤销不改变播放状态。 */
async function longQueue() {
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
  stage='queue-browse'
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
  stage='queue-undo'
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
  stage='contents-lookup'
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
async function timeBookmarks() {
  const files=['First.mkv','Second.mkv'].map(name=>resolve(sandbox,name))
  for (const file of files) {
    linkSync(fixture+'WaveFlow 01.mkv',file)
  }
  stage='bookmark-write'
  await dropEvent('drop',files)
  await until(async()=> (await snapshot()).position>0.4)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  await stableLoopPoint(17)
  stage='shortcut-playback'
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
  stage='bookmark-write'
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
  stage='bookmark-seek'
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
  stage='bookmark-reopen'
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
async function centeredLoading() {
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
async function playbackTools() {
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
  stage='queue-edit'
  assert.equal(await by('queue-entry').count(),3)
  await by('queue-entry').last().hover()
  await by('queue-up').last().click()
  assert.match(await by('queue-entry').nth(1).innerText(),/S03E09/)
  await by('queue-entry').last().hover()
  await by('queue-remove').last().click()
  assert.equal(await by('queue-entry').count(),2)
  stage='native-loop'
  const narrow=await page.context().newCDPSession(page)
  await narrow.send('Emulation.setDeviceMetricsOverride',{width:860,height:480,deviceScaleFactor:1,mobile:false})
  await by('loop-range').click()
  await until(async()=>await by('loop-range').getAttribute('aria-pressed')==='true')
  const mark=(await snapshot()).position
  await until(async()=> (await snapshot()).position>mark+1.6)
  stage='native-loop-wrap'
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
  stage='native-loop-clear'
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
  stage='native-loop-keyboard'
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
  stage='frame-export'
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
  stage='custom-intro-restore'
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

/** 同名同编号的两台服务独立保存版本和进度，选择来源前不得请求播放信息。 */
async function mergedMovies() {
  mediaServer=await startMediaServer()
  const fixture=mediaServer.fixture
  fixture.movieGroups=true
  const expected=[]
  /** 缓存卡片可早于后台第二页显示。按来源和页偏移验证每轮都只有一次完整读取。 */
  async function expectDirectory(kind) {
    expected.push([kind,'/Users/demo/Views',null],[kind,'/Users/demo/Items',null],[kind,'/Users/demo/Items','1'])
    await until(()=>fixture.directoryRequests>=expected.length,3000)
    assert.deepEqual(fixture.directoryTrace,expected)
  }
  for (const kind of ['emby','jellyfin']) {
    await add(kind,kind,mediaServer.url+'/'+kind)
    await by('video').waitFor()
    await expectDirectory(kind)
  }
  await settings('sources')
  const cards=by('source-group-servers').getByTestId('source-card')
  assert.equal(await cards.count(),2)
  const inactive=cards.filter({has:page.locator('[aria-expanded=false]')}).first()
  const inactiveName=await inactive.locator('strong').innerText()
  await inactive.getByTestId('manage-source').click()
  assert.equal(await by('settings-remove').count(),1)
  await by('settings-remove').click()
  assert((await page.locator('#remove-title').innerText()).endsWith(inactiveName))
  await page.keyboard.press('Escape')
  await closeSettings()
  assert.equal(await by('source-menu').innerText(),'jellyfin')
  const ids=await page.evaluate(async()=>{
    const invoke=window.__TAURI_INTERNALS__.invoke
    const sources=await invoke('sources')
    for (const source of sources) {
      const first=source.kind==='emby'
      await invoke('save_title',{remove:false,title:{id:source.id,key:'video:film',name:'潮线',
        version:first?'stream-A':'stream-B',position:first?6:13,duration:30,pinned:false}})
    }
    return Object.fromEntries(sources.map(source=>[source.kind,source.id]))
  })
  await page.reload()
  await by('video').waitFor()
  const initial=await page.evaluate(()=>localStorage.getItem('lastSource'))
  await expectDirectory('jellyfin')
  const directories=fixture.directoryRequests
  stage='unified-home'
  await by('tab-unified').click()
  await by('video').waitFor()
  assert.match(await by('video').getByTestId('poster-facts').innerText(),/2 个片源/)
  assert.equal(await by('folder').count(),1)
  assert.match(await by('folder').getByTestId('poster-facts').innerText(),/2 个片源/)
  assert.equal(await by('continue').count(),1)
  await by('expand-movies').hover()
  assert(await by('expand-movies').evaluate(button=>{
    const label=document.createRange()
    label.selectNodeContents(button)
    const bounds=button.getBoundingClientRect()
    const text=label.getBoundingClientRect()
    return text.left-bounds.left>=8 && bounds.right-text.right>=8
  }))
  await by('expand-movies').click()
  await by('video').waitFor()
  await by('search').fill('潮线')
  assert.equal(await by('video').count(),1)
  await by('search').fill('')
  assert.equal(fixture.directoryRequests,directories)
  checks.push(stage)
  stage='group-search'
  await page.keyboard.press('Control+k')
  await by('find-term').fill('潮线')
  await by('find-hit').first().waitFor()
  assert.equal(await by('find-hit').count(),1)
  assert.match(await by('find-hit').innerText(),/2 个片源/)
  await by('find-term').press('Enter')
  await by('find-back').waitFor()
  assert.equal(await by('find-hit').count(),2)
  assert.match(await by('find-hit').filter({hasText:'jellyfin'}).innerText(),/Tide Line/)
  assert.match(await by('find-hit').filter({hasText:'emby'}).innerText(),/00:06/)
  assert.match(await by('find-hit').filter({hasText:'jellyfin'}).innerText(),/00:13/)
  await page.keyboard.press('Escape')
  await by('find-back').waitFor({state:'detached'})
  assert.equal(await by('find-term').inputValue(),'潮线')
  assert.equal(await by('find-hit').count(),1)
  await by('find-term').fill('Tide Line')
  await until(async()=>await by('find-hit').count()===1 && (await by('find-hit').innerText()).includes('Tide Line'))
  assert.match(await by('find-hit').innerText(),/2 个片源/)
  checks.push('group-alias')
  checks.push(stage)
  stage='group-split'
  await by('find-hit').click()
  await by('split-film').click()
  await until(async()=>await by('find-hit').count()===2)
  assert.equal(await by('video').count(),2)
  await page.keyboard.press('Escape')
  await page.keyboard.press('Control+k')
  await page.locator('dialog.finder[open]').dispatchEvent('close')
  await by('find-term').fill('潮线')
  await by('merge-film').waitFor()
  assert.equal(await by('find-hit').count(),2)
  await by('merge-film').click()
  await until(async()=>await by('find-hit').count()===1)
  assert.equal(await by('video').count(),1)
  assert.equal(fixture.playbackInfo.length,0)
  assert.equal(fixture.directoryRequests,directories)
  checks.push(stage)
  stage='group-resume'
  await by('find-term').press('Enter')
  await by('find-back').waitFor()
  if (!(await by('find-hit').first().innerText()).includes('jellyfin')) {
    await by('find-term').press('ArrowDown')
  }
  await by('find-term').press('Enter')
  await until(async()=> (await snapshot()).position>=12.9)
  assert((await snapshot()).position<16)
  assert.equal(fixture.playedBy,'jellyfin')
  assert.equal(mediaServer.played.at(-1),'stream-B')
  await by('back').click()
  await by('player').waitFor({state:'detached'})
  assert.equal(await page.evaluate(()=>localStorage.getItem('lastSource')),initial)
  assert.equal(await page.evaluate(id=>window.__TAURI_INTERNALS__.invoke('position',{id,key:'video:film',version:'stream-A'}),ids.emby),6)
  checks.push(stage)
  stage='unified-detail'
  await by('video').click()
  await by('detail-copy').waitFor()
  await by('detail-version').waitFor()
  assert.match(await by('detail-copy').innerText(),/jellyfin/)
  assert.equal(await by('detail-version').getAttribute('data-value'),'stream-B')
  await by('detail-copy').click()
  await by('detail-copy-menu').getByRole('option').filter({hasText:'emby'}).click()
  await until(async()=>await by('detail-version').getAttribute('data-value')==='stream-A')
  assert.match(await by('detail-play').innerText(),/00:06/)
  const cachedSidebar=await by('sidebar').elementHandle()
  assert.equal(await page.locator('.cinema .sections').count(),0)
  await by('detail-play').click()
  await until(async()=> (await snapshot()).position>=5.9)
  assert.equal(await by('sidebar').count(),0)
  assert.equal(await cachedSidebar.evaluate(element=>element.isConnected),false)
  assert((await snapshot()).position<10)
  assert.equal(fixture.playedBy,'emby')
  assert.equal(mediaServer.played.at(-1),'stream-A')
  await by('back').click()
  await by('player').waitFor({state:'detached'})
  await by('sidebar').waitFor()
  assert(await cachedSidebar.evaluate(element=>element===document.querySelector('[data-testid=sidebar]')))
  await cachedSidebar.dispose()
  assert.equal(await page.evaluate(()=>localStorage.getItem('lastSource')),initial)
  assert.match(await by('detail-copy').innerText(),/emby/)
  await by('detail-pin').click()
  await until(async()=>await by('detail-pin').getAttribute('aria-pressed')==='true')
  await by('nav-back').click()
  await by('movie-detail').waitFor({state:'detached'})
  await by('nav-forward').click()
  await by('movie-detail').waitFor()
  assert.match(await by('detail-copy').innerText(),/emby/)
  await by('copy-layout').click()
  await by('nav-back').click()
  await until(async()=>await by('video').count()===2)
  await by('video').filter({hasText:'Tide Line'}).click()
  await by('detail-copy').waitFor()
  assert.equal(await by('detail-pin').getAttribute('aria-pressed'),'true')
  await by('copy-layout').click()
  await by('tab-unified').click()
  await by('favorite').waitFor()
  assert.equal(await by('favorite').count(),1)
  assert.equal(fixture.directoryRequests,directories)
  checks.push(stage)
  stage='unified-legacy-pin'
  await by('favorite').click()
  await by('detail-pin').click()
  await until(async()=>await by('detail-pin').getAttribute('aria-pressed')==='false')
  await page.evaluate(async id=>{
    const invoke=window.__TAURI_INTERNALS__.invoke
    if ((await invoke('personal_shelf')).some(title=>title.pinned)) {
      throw new Error('stale grouped favorite')
    }
    await invoke('save_title',{remove:false,title:{id,key:'video:film',name:'潮线',pinned:true,position:0,duration:0}})
  },ids.emby)
  await page.reload()
  await by('favorite').waitFor()
  assert.equal(await by('tab-unified').getAttribute('aria-current'),'page')
  assert.equal(fixture.directoryRequests,directories)
  await by('tab-home').click()
  await by('video').waitFor()
  await expectDirectory('jellyfin')
  assert.equal(fixture.directoryRequests,directories+3)
  const afterOpen=fixture.directoryRequests
  await by('nav-back').click()
  await by('favorite').waitFor()
  assert.equal(await by('tab-unified').getAttribute('aria-current'),'page')
  assert.equal(fixture.directoryRequests,afterOpen)
  checks.push(stage)
  stage='unified-shows'
  await by('expand-shows').click()
  await by('folder').click()
  await by('show-copy').waitFor()
  assert.match(await by('show-copy').innerText(),/jellyfin/)
  await by('season').click()
  await by('season-menu').getByRole('option').nth(1).click()
  await until(async()=> (await by('season').getAttribute('data-value'))?.endsWith('season2'))
  await by('show-copy').click()
  await by('show-copy-menu').getByRole('option').filter({hasText:'emby'}).click()
  await until(async()=> (await by('show-copy').innerText()).includes('emby'))
  assert.match(await by('season').getAttribute('data-value'),/season2$/)
  await by('video').click()
  await until(async()=> (await snapshot()).position>0.2)
  assert.equal(fixture.playedBy,'emby')
  assert.equal(fixture.streams.at(-1),'/Videos/ep3/stream')
  await by('back').click()
  await by('player').waitFor({state:'detached'})
  await by('nav-back').click()
  await until(async()=> (await by('show-copy').innerText()).includes('jellyfin'))
  await by('show-layout').click()
  await by('tab-unified').click()
  await by('favorite').waitFor()
  assert.equal(await by('folder').count(),2)
  assert.equal(await by('video').count(),1)
  await by('folder').filter({hasText:'Fog Harbour'}).click()
  await by('show-layout').click()
  await by('tab-unified').click()
  await until(async()=>await by('folder').count()===1)
  checks.push(stage)
  stage='group-remove'
  await by('source-menu').click()
  await requestSourceRemoval(by('source').filter({hasText:'emby'}))
  await by('confirm-remove').click()
  await until(async()=>await by('source').count()===1)
  await by('tab-favorites').click()
  await by('favorite').waitFor()
  assert.match(await by('favorite').innerText(),/Tide Line/)
  assert.equal(await by('tab-unified').count(),0)
  await page.keyboard.press('Control+k')
  await by('find-term').fill('Tide Line')
  await by('find-hit').waitFor()
  assert.match(await by('find-hit').innerText(),/jellyfin/)
  assert.equal(await by('merge-film').count(),0)
  checks.push(stage)
}

/** 用显式合集名和类型验证键盘展开、详情推荐、首页布局及重启恢复。 */
async function discovery() {
  mediaServer=await startMediaServer()
  const fixture=mediaServer.fixture
  fixture.design={entries:[
    ['second','后篇',2025,'海港系列',['冒险']],
    ['first','前篇',2020,'海港系列',['剧情']],
    ['third','番外',2026,'海港系列',['冒险']],
    ['other','远山',2017,undefined,['剧情']],
    ['unrelated','雨夜',2021,undefined,['悬疑']]
  ].map(([Id,Name,ProductionYear,CollectionName,Genres])=>({Id,Name,ProductionYear,CollectionName,Genres,Type:'Movie'}))}
  fixture.design.entries.push({Id:'show',Name:'海岸',Type:'Series',ChildCount:2,ProviderIds:{Tmdb:786}})
  Object.assign(fixture.design.entries.find(entry=>entry.Id==='first'),{
    Studios:[{Name:'Harbour Pictures'}],ProductionLocations:['中国'],OfficialRating:'PG',
    MediaSources:[{Id:'master',Size:4200000000,Container:'mkv',Path:'/private/Harbour.mkv',MediaStreams:[
      {Type:'Video',Codec:'hevc',Width:3840,Height:1920,BitDepth:10,VideoRangeType:'HDR10'},
      {Type:'Audio',Language:'eng',Codec:'truehd',SampleRate:48000},
      {Type:'Subtitle',DisplayTitle:'简体中文'}
    ]},{Id:'alternate',Size:500000000,Container:'mp4',Path:'/private/Alternate.mp4'}]
  })
  const actor={Id:'actor1',Name:'林夏',Type:'Actor',Role:'船长'}
  const director={...actor,Type:'Director',Role:''}
  fixture.people={first:[actor,director,{Name:'无编号',Type:'Actor'}],second:[director],third:[{...actor,Id:'other'}],other:[actor]}
  fixture.peopleQueries=[]
  await add('emby','Library',mediaServer.url+'/emby')
  stage='responsive-sidebar'
  const viewport=await page.context().newCDPSession(page)
  await viewport.send('Emulation.setDeviceMetricsOverride',{width:860,height:580,deviceScaleFactor:1,mobile:false})
  await until(async()=>await by('toggle-sidebar').getAttribute('aria-expanded')==='false')
  assert(await by('sidebar').evaluate(side=>side.offsetWidth<80))
  await by('home-layout').click()
  await by('layout-editor').waitFor()
  for (const size of ['compact','large','regular']) {
    const button=by('poster-'+size)
    await button.click()
    assert.equal(await button.getAttribute('aria-pressed'),'true')
    assert.equal(await page.locator('[data-testid=layout-editor] .poster-sizing [aria-pressed=true]').count(),1)
  }
  await page.keyboard.press('Escape')
  await by('layout-editor').waitFor({state:'hidden'})
  await by('toggle-sidebar').click()
  await by('search').waitFor()
  await viewport.send('Emulation.clearDeviceMetricsOverride')
  await viewport.detach()
  checks.push(stage)
  stage='collection-stack'
  const stack=by('film-set')
  await stack.waitFor()
  assert.equal(await stack.locator('.poster-back').count(),2)
  assert.equal(await stack.locator('.poster-back .artwork').count(),2)
  assert.match(await stack.innerText(),/3 部电影/)
  const requests=fixture.directoryRequests
  await stack.focus()
  await page.keyboard.press('Enter')
  await until(async()=>await by('video').count()===3)
  assert.match(await by('video').first().innerText(),/前篇/)
  await by('video').first().click()
  await by('movie-detail').waitFor()
  assert.equal(await by('related-film').count(),3)
  assert.match(await by('related-film').first().innerText(),/后篇/)
  stage='person-works'
  await by('actor-films').waitFor()
  assert.equal(await by('actor-films').count(),1)
  assert.match(await by('studios').innerText(),/Harbour Pictures/)
  assert.match(await by('info-video').innerText(),/HEVC.*HDR10.*10 bit/)
  assert.match(await by('info-audio').innerText(),/TRUEHD.*48 kHz/)
  assert.match(await by('info-subtitle').innerText(),/简体中文/)
  assert.doesNotMatch(await by('media-info').innerText(),/private/)
  await by('detail-version').click()
  await by('detail-version-alternate').click()
  assert.match(await by('media-info').innerText(),/Alternate.mp4/)
  assert.equal(await by('info-audio').count(),0)
  assert.deepEqual(fixture.peopleQueries,[])
  fixture.peopleFailed=true
  await by('actor-films').click()
  await by('retry-person').waitFor()
  fixture.peopleFailed=false
  await by('retry-person').click()
  await by('person-film').waitFor()
  assert.equal(await by('person-film').count(),1)
  assert.match(await by('person-film').innerText(),/远山/)
  await by('person-film').click()
  await until(async()=>await by('movie-detail').locator('h1').innerText()==='远山')
  await by('nav-back').click()
  await by('person-film').waitFor()
  assert.deepEqual(fixture.peopleQueries,['Actor','Actor'])
  await by('close-person').click()
  fixture.holdActor=true
  await by('actor-films').click()
  await until(()=>fixture.releaseActor)
  await by('director-films').click()
  await by('person-film').waitFor()
  assert.match(await by('person-film').innerText(),/后篇/)
  fixture.releaseActor()
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))))
  assert.equal(await by('director-films').getAttribute('aria-pressed'),'true')
  assert.match(await by('person-film').innerText(),/后篇/)
  assert.deepEqual(fixture.peopleQueries,['Actor','Actor','Actor','Director'])
  await by('close-person').click()
  checks.push(stage)
  stage='collection-stack'
  await by('related-film').first().click()
  await until(async()=>await by('movie-detail').locator('h1').innerText()==='后篇')
  await by('nav-back').click()
  await until(async()=>await by('movie-detail').locator('h1').innerText()==='前篇')
  await by('nav-back').click()
  await by('nav-back').click()
  await stack.waitFor()
  assert.equal(fixture.directoryRequests,requests)
  assert.equal(fixture.playbackInfo.length,0)
  checks.push(stage)
  stage='home-customization'
  await by('home-layout').click()
  const list=by('layout-editor').locator('.layout-item')
  const item=by('shelf-filmSets')
  await item.waitFor()
  await by('layout-editor').evaluate(element=>Promise.all(element.getAnimations().map(animation=>animation.finished)))
  const position=await item.boundingBox()
  const previous=await by('shelf-unwatched').boundingBox()
  await page.mouse.move(position.x+20,position.y+position.height/2)
  await page.mouse.down()
  await page.mouse.move(position.x+20,previous.y+previous.height/3,{steps:12})
  await page.mouse.up()
  await until(async()=>await list.nth(2).getAttribute('data-testid')==='shelf-filmSets')
  await by('reset-layout').click()
  await until(async()=>await list.nth(3).getAttribute('data-testid')==='shelf-filmSets')
  await by('toggle-shortcuts').click()
  await by('shelf-filmSets').focus()
  await page.keyboard.press('Space')
  await page.keyboard.press('ArrowUp')
  await page.keyboard.press('Space')
  await page.keyboard.press('Escape')
  await by('layout-editor').waitFor({state:'hidden'})
  const rails=page.locator('.sections [data-rail]')
  assert.equal(await rails.first().getAttribute('data-rail'),'filmSets')
  assert.equal(await by('shortcut-movies').count(),0)
  await page.reload()
  await stack.waitFor()
  assert.equal(await rails.first().getAttribute('data-rail'),'filmSets')
  assert.equal(await by('shortcut-movies').count(),0)
  await by('home-layout').click()
  await by('reset-layout').click()
  await page.keyboard.press('Escape')
  await by('shortcut-movies').waitFor()
  assert.equal(await rails.first().getAttribute('data-rail'),'shortcuts')
  checks.push(stage)
  stage='remote-episode-updates'
  fixture.design.episodes=[{Id:'one',Name:'First',Type:'Episode',IndexNumber:1,ParentIndexNumber:1}]
  await by('tab-shows').click()
  await by('folder').filter({hasText:'海岸'}).click()
  await by('season').waitFor()
  await by('studios').filter({hasText:'Coast Studio'}).waitFor()
  await by('actor-films').waitFor()
  await by('info-video').filter({hasText:'AV1'}).waitFor()
  assert.equal(await by('read-episodes').count(),0)
  fixture.design.episodes.push({Id:'two',Name:'Second',Type:'Episode',IndexNumber:2,ParentIndexNumber:1})
  fixture.episodePages=true
  fixture.failEpisodePage=true
  fixture.design.episodes.reverse()
  await by('refresh-view').click()
  await page.getByRole('alert').waitFor()
  assert.equal(await by('read-episodes').count(),0)
  assert.match(await by('video').innerText(),/First/)
  fixture.failEpisodePage=false
  await by('refresh-view').click()
  await by('new-episode').waitFor()
  assert.equal(await by('video').count(),2)
  assert.match(await by('video').filter({has:by('new-episode')}).innerText(),/Second/)
  checks.push('episode-pages')
  assert.match(await by('read-episodes').innerText(),/更新 1 集/)
  await page.reload()
  await by('tab-shows').click()
  await by('folder').filter({hasText:'更新 1 集'}).click()
  await until(async()=>await by('episode-title').innerText().then(name=>name.includes('Second')))
  await by('read-episodes').click()
  await by('new-episode').waitFor({state:'hidden'})
  await page.reload()
  await by('tab-shows').click()
  await by('folder').filter({hasText:'海岸'}).click()
  await by('season').waitFor()
  assert.equal(await by('read-episodes').count(),0)
  checks.push(stage)
  stage='discovery-disk'
  const beforeDisk=fixture.directoryRequests
  const folder=new URL('.local/discovery-with-shows/',root)
  mkdirSync(folder,{recursive:true})
  for (const name of ['Island','Island II']) {
    copyFileSync(new URL('.local/fixture/WaveFlow%2001.mkv',root),new URL(name+'.mkv',folder))
    writeFileSync(new URL(name+'.nfo',folder),'<movie><title>'+name+'</title><set><name>群岛</name></set></movie>')
  }
  writeFileSync(new URL('Island-poster.png',folder),Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=','base64'))
  const series=new URL('Coast/',folder)
  mkdirSync(series,{recursive:true})
  writeFileSync(new URL('tvshow.nfo',series),'<tvshow><title>Coast</title><uniqueid type="tmdb">786</uniqueid></tvshow>')
  for (const episode of ['S01E01','S01E02','S03E01']) {
    const season=new URL('Season '+episode.slice(1,3)+'/',series)
    mkdirSync(season,{recursive:true})
    writeFileSync(new URL('Coast.'+episode+'.mkv',season),'')
  }
  await add('local','Disk',fileURLToPath(folder))
  await by('mode').click()
  await stack.waitFor()
  assert.match(await stack.innerText(),/群岛/)
  stage='collection-playback-order'
  await stack.click()
  await by('film-order').click()
  await by('film-up').last().focus()
  await page.keyboard.press('Enter')
  stage='film-order-moved'
  assert.equal(await by('video').first().locator('.caption').innerText(),'Island II')
  await page.keyboard.press('Escape')
  stage='film-order-restored'
  await page.reload()
  await stack.click()
  assert.equal(await by('video').first().locator('.caption').innerText(),'Island II')
  stage='film-order-player'
  await by('video').first().hover()
  await by('quick-play').first().click()
  await until(async()=> (await snapshot()).position>0.3)
  await by('contents').click()
  assert.equal(await by('queue-entry').count(),2)
  assert.match(await by('queue-entry').first().innerText(),/Island II/)
  await by('back').click()
  stage='film-order-reset'
  await by('film-order').click()
  await by('release-order').click()
  await page.keyboard.press('Escape')
  assert.equal(await by('video').first().locator('.caption').innerText(),'Island')
  stage='collection-playback-order'
  checks.push(stage)
  stage='custom-artwork'
  const imageWidth=selector=>page.locator(selector).evaluateAll(images=>images[0]?.naturalWidth??0)
  const cover='[data-testid="movie-detail"] .title-stack>.artwork img'
  const background='[data-testid="movie-detail"]>.artwork img'
  const jpeg=execFileSync('ffmpeg',['-v','error','-i',fileURLToPath(new URL('Island.mkv',folder)),'-frames:v','1','-f','image2pipe','-vcodec','mjpeg','pipe:1'])
  writeFileSync(chosenPicture,jpeg,{flag:'wx'})
  try {
    await by('video').first().click()
    await until(async()=>await imageWidth(cover)===1)
    await by('edit-art').click()
    await by('artPoster').click()
    await until(async()=>await imageWidth(cover)>1)
    await by('artBackdrop').click()
    await until(async()=>await imageWidth(background)>1)
    await by('art-close').click()
    await page.reload()
    await stack.click()
    await by('video').first().click()
    await until(async()=>await imageWidth(background)>1)
    await by('edit-art').click()
    await by('reset-artBackdrop').click()
    await until(async()=>await imageWidth(cover)>1)
    await by('art-close').click()
    rmSync(chosenPicture)
    await page.reload()
    await stack.click()
    await by('video').first().click()
    await until(async()=>await imageWidth(cover)===1)
    await by('edit-art').click()
    await by('reset-artPoster').click()
    await by('reset-artPoster').waitFor({state:'hidden'})
    await by('art-close').click()
    await by('nav-back').click()
    assert.deepEqual(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('custom_art_keys')),[])
  } finally {
    rmSync(chosenPicture,{force:true})
  }
  checks.push(stage)
  stage='discovery-disk'
  await by('tab-unified').click()
  await until(async()=>await stack.count()===2)
  assert.equal(await by('folder').count(),1)
  assert.match(await by('folder').getByTestId('poster-facts').innerText(),/2 个片源/)
  await by('folder').filter({hasText:'Coast'}).click()
  assert.match(await by('show-copy').innerText(),/Disk/)
  await by('season').waitFor()
  assert.equal(await by('video').count(),2)
  await by('season').click()
  await by('season-season:.local:03').click()
  await until(async()=>await by('video').count()===1)
  assert.match(await by('video').innerText(),/S03E01/)
  assert.equal(fixture.directoryRequests,beforeDisk)
  checks.push(stage)
  stage='local-episode-updates'
  const added=new URL('Season 03/Coast.S03E02.mkv',series)
  writeFileSync(added,'',{flag:'wx'})
  try {
    await by('refresh-view').click()
    await by('new-episode').waitFor()
    assert.equal(await by('video').count(),2)
    await by('tab-unified').click()
    await by('folder').filter({hasText:'更新 1 集'}).click()
    await until(async()=>await by('episode-title').innerText().then(name=>name.includes('S03E02')))
    await by('read-episodes').click()
    await by('new-episode').waitFor({state:'hidden'})
  } finally {
    rmSync(added)
  }
  checks.push(stage)
}

/** 匹配特别篇只用同剧的明确标题，不让重复标题、缺季或不同集序跳到错误影片。 */
async function specialEditions() {
  mediaServer=await startMediaServer()
  const server=mediaServer.fixture
  server.movieGroups=true
  for (const kind of ['emby','jellyfin']) {
    await add(kind,kind,mediaServer.url+'/'+kind)
    await by('video').waitFor()
  }
  for (const mode of ['absent','duplicate','reordered']) {
    stage='special-'+mode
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
async function automaticLibrary() {
  mediaServer=await startMediaServer()
  const server=mediaServer.fixture
  await page.clock.install()
  const automatic=by('auto-library')
  stage='auto-season-default'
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
  stage='auto-season-new'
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
  stage='auto-dav-consent'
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
  stage='auto-dav-refresh'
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
  stage='auto-local-new'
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
async function automaticSeasonRetry() {
  mediaServer=await startMediaServer()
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
  stage='auto-batch-partial'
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
  stage='auto-batch-retry'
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
async function seasonCheck() {
  mediaServer=await startMediaServer()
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
  stage='batch-switch'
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
  stage='batch-reload-start'
  await by('source-menu').click()
  await by('check-seasons').click()
  await until(()=>batch.active===2)
  stage='batch-reload'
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
  stage='batch-partial'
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
  stage='batch-repeat'
  batch.invalid=null
  await by('source-menu').click()
  await by('check-seasons').click()
  await by('season-status').filter({hasText:'暂无新集'}).waitFor()
  assert.equal(await by('new-episode').count(),0)
  checks.push(stage)
  batch.hold=true
  for (const mode of ['cancel','play']) {
    stage='batch-'+mode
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
  stage='batch-offline'
  fixture.offline=true
  await by('source-menu').click()
  await by('check-seasons').click()
  await by('offline-source').waitFor()
  assert.equal(await by('season-status').count(),0)
  assert.equal(await by('video').count(),3)
  checks.push(stage)
}

/** 弱网首段超时或服务端登录过期，不允许污染当前集，切到下一集时才处理恢复。 */
async function prefetchRecovery() {
  mediaServer=await startMediaServer()
  const server=mediaServer.fixture
  await page.evaluate(()=>{
    localStorage.setItem('preloadOpening','on')
    localStorage.setItem('autoplay','on')
  })
  await add('fn','Shows',mediaServer.url+'/')
  await by('folder').click()
  for (const mode of ['timeout','expired']) {
    stage='prefetch-'+mode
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
    stage='prefetch-'+mode+'-switch'
    await by('up-next').getByRole('button').first().click()
    if (mode==='expired') {
      stage='prefetch-expired-renew'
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
async function benchmarkNext() {
  mediaServer=await startMediaServer()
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
    stage=run+'-start'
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
    stage=run+'-finish'
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await until(async()=> (await snapshot()).ended)
    if (prefetch || opening) {
      await by('up-next').waitFor()
    }
    await sleep(server.nextLatency+(opening?server.nextStreamLatency:0)+180)
    stage=run+'-switch'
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
    stage=run+'-clock'
    await until(async()=> (await snapshot()).position>0.6)
    stage=run+'-stop'
    await by('back').click()
    await until(()=>server.reports.slice(reports).some(event=>event.ItemId==='ep2' && event.path.endsWith('/Stopped')))
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('clear_history'))
    server.remote=0
  }
  checks.push({descriptionDelayMs:server.nextLatency,streamDelayMs:server.nextStreamLatency,coldMs:cold,preparedMs:prepared})
  if (opening) {
    server.holdOpening=true
    for (const mode of ['cancel','immediate']) {
      stage='opening-'+mode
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
    stage='opening-no-validator'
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
    stage='opening-replaced'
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
    stage='opening-replaced-fresh-stream'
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
async function nextSeasonOpening(server) {
  stage='season-start'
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
  stage='season-queue'
  await until(async()=>await by('queue-next').isEnabled())
  if (server.limitedLink) {
    stage='season-limited-audio'
    await followTaiwanAudio()
    await until(async()=> (await snapshot()).position>2)
    assert(server.limitedLink.active.get('/Videos/ep2/stream')>0,'Expected current stream to remain active')
    assert(!server.streams.includes('/Videos/ep3/stream'))
  }
  assert.deepEqual(server.openingRanges,[])
  await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
  stage='season-countdown'
  await by('up-next').waitFor()
  stage='season-prime'
  await until(()=>server.openingRanges.length===1)
  assert.deepEqual(server.openingRanges,[['bytes=0-1048575',undefined]])
  assert(!server.reports.slice(reports).some(event=>event.ItemId==='ep3'))
  stage='season-autoplay'
  if (server.limitedLink) {
    stage='season-limited-first-clock'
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
  stage='season-report'
  await until(()=>server.reports.slice(reports).some(event=>event.ItemId==='ep3' && event.path.endsWith('/Playing')))
  await by('back').click()
  checks.push('opening-next-season')
}

/** 两种剪辑分别使用拖入文件与服务器字幕，切回临时轨道后仍需恢复正确的来源。 */
async function subtitleEditions() {
  mediaServer=await startMediaServer()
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

  stage='cut-local-attach'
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
  stage='cut-remote-attach'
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
  stage='cut-local-reselect'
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
  stage='cut-remote-reselect'
  await switchCut('stream-B')
  await selected('Film.chs.srt')
  assert.equal((await snapshot()).subDelay,0)
  assert.equal((await snapshot()).duration,shorterState.duration)
  await stableLoopPoint(14)
  await until(async()=> (await snapshot()).subtitleVisible)
  await stableLoopPoint(1)
  assert.equal(server.subtitleDownloads,1)
  checks.push(stage)
  stage='cut-restored-track'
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
  stage='cut-explicit-off'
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
  stage='cut-remux'
  subtitleFixture=fileURLToPath(new URL('.local/cut-subs-'+process.pid+'/',root))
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
  stage='cut-missing-cache'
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
  stage='cut-source-with-file-secondary'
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
  stage='cut-manual-priority'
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
  stage='cut-server-secondary'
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
  stage='cut-server-secondary-restore'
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
  stage='cut-server-secondary-cancel'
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
function audioFixtures(missingTaiwan=false) {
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
async function followTaiwanAudio() {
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
async function audioEditions() {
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
  stage='audio-edition-isolation'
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
  stage='audio-cut-match'
  mediaServer=await startMediaServer()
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
  stage='audio-cut-override'
  await by('tracks').click()
  await by('audio-tab').click()
  await by('audio-1').click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.selected && track.title==='陆配普通话'))
  await page.keyboard.press('Escape')
  await cut('stream-A','台配国语 5.1')
  await cut('stream-B','陆配普通话')
  checks.push(stage)
  stage='audio-remux'
  files['stream-A']=files['stream-B']
  await cut('stream-A','台灣國語')
  await by('back').click()
  checks.push(stage)
}

/** 使用隔离双列表原盘，确认切换不串进度、再次打开恢复选择、失效编号回退主片。 */
async function discPlayback() {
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
  stage='disc-library'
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
async function pictureProcessing() {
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
async function decodeMatrix() {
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
      stage='decode-'+codec+'-'+decoder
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
async function displayLevels() {
  for (const [levels,flag,primaries,transfer,matrix] of [
    ['limited','tv','bt709','bt709','bt709'],
    ['full','pc','bt709','bt709','bt709'],
    ['limited','tv','bt2020','smpte2084','bt2020nc'],
    ['limited','tv','bt2020','arib-std-b67','bt2020nc']
  ]) {
    stage='levels-'+flag+'-'+transfer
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
    await by('hdr').click()
    await by('hdr-sdr').click()
    await until(async()=> (await signal()).targetTrc==='srgb')
    assert.equal((await signal()).inputLevels,levels)
    await by('hdr').click()
    await by('hdr-auto').click()
    await until(async()=> (await signal()).targetTrc==='auto')
    await page.keyboard.press('Escape')
    await by('picture-panel').waitFor({state:'detached'})
    await by('back').click()
    await by('player').waitFor({state:'detached'})
  }
}

/** 用独立回环设备核对 SOAP 分页、原片和外挂，不访问局域网设备。 */
async function dlnaLibrary() {
  mediaServer=await startMediaServer()
  const server=mediaServer.fixture
  stage='dlna-connect'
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
  stage='dlna-pagination'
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
  stage='dlna-snapshot'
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
  stage='dlna-play'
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
  stage='dlna-resume'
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
  stage='dlna-remove'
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

/** 真实点击、移动进度、切换音轨与字幕，按引擎状态等待。 */
async function exercise() {
  await verify('launch',launch)
  if (process.env.WAVEFLOW_BUFFER_TEST==='launch') {
    return
  }
  if (process.env.WAVEFLOW_BUFFER_TEST) {
    await verify('buffer',()=>bufferBenchmark({sandbox,by,page,add,checks,until,snapshot,signal,dropEvent}))
    return
  }
  if (process.env.WAVEFLOW_PLAYBACK_PERF==='1') {
    await verify('playback-perf',()=>playbackPerformance({sandbox,by,page,add,checks,until,snapshot}))
    return
  }
  if (process.env.WAVEFLOW_TEST_DISC) {
    await verify('disc',discPlayback)
    return
  }
  if (process.env.WAVEFLOW_DECODE_MATRIX==='1') {
    await verify('decode-matrix',decodeMatrix)
    await verify('interlaced',pictureProcessing)
    return
  }
  if (process.env.WAVEFLOW_COLOR_LEVELS==='1') {
    await verify('color-levels',displayLevels)
    return
  }
  if (process.env.WAVEFLOW_DLNA==='1') {
    await verify('dlna',dlnaLibrary)
    return
  }
  if (process.env.WAVEFLOW_LONG_PLAYBACK==='1') {
    await verify('long-playback',longPlayback)
    return
  }
  if (process.env.WAVEFLOW_SUB_BITMAP==='1') {
    await verify('bitmap-subtitles',bitmapPlayback)
    return
  }
  if (process.env.WAVEFLOW_DUAL_ASS==='1') {
    await verify('dual-subtitles',dualSubtitles)
    return
  }
  if (process.env.WAVEFLOW_STRM==='1') {
    await verify('local-stream-link',localStreamLink)
    return
  }
  if (process.env.WAVEFLOW_SETTINGS==='1') {
    await verify('settings-playback',settingsPlayback)
    return
  }
  if (process.env.WAVEFLOW_SHELF_SYNC==='replay') {
    await verify('shelf-replay',replayConflict)
    return
  }
  if (process.env.WAVEFLOW_SHELF_SYNC==='long') {
    await verify('shelf-deep',longShelfProgress)
    return
  }
  if (process.env.WAVEFLOW_SHELF_SYNC==='1') {
    await verify('shelf-sync',syncLibraryProgress)
    return
  }
  if (process.env.WAVEFLOW_SUB_EDITIONS==='1') {
    await verify('subtitle-editions',subtitleEditions)
    return
  }
  if (process.env.WAVEFLOW_AUTO_LIBRARY==='1') {
    await verify('auto-library',automaticLibrary)
    return
  }
  if (process.env.WAVEFLOW_AUTO_LIBRARY==='batch') {
    await verify('auto-batch',automaticSeasonRetry)
    return
  }
  if (process.env.WAVEFLOW_SEASON_CHECK==='1') {
    await verify('season-check',seasonCheck)
    return
  }
  if (process.env.WAVEFLOW_BENCH_NEXT==='recovery') {
    await verify('prefetch-recovery',prefetchRecovery)
    return
  }
  if (['1','stream','opening','season','limited','fallback'].includes(process.env.WAVEFLOW_BENCH_NEXT)) {
    await verify('next-episode-ms',benchmarkNext)
    return
  }
  if (process.env.WAVEFLOW_AUDIO_EDITIONS==='1') {
    await verify('audio-editions',audioEditions)
    return
  }
  if (process.env.WAVEFLOW_DISCOVERY==='1') {
    await verify('discovery',discovery)
    return
  }
  if (process.env.WAVEFLOW_MOVIE_GROUPS==='special') {
    await verify('special-editions',specialEditions)
    return
  }
  if (process.env.WAVEFLOW_MOVIE_GROUPS==='1') {
    await verify('movie-groups',mergedMovies)
    return
  }
  if (process.env.WAVEFLOW_REOPEN==='1') {
    await verify('reopen-network-stream',reopenNetworkStream)
    return
  }
  if (process.env.WAVEFLOW_BOOKMARKS==='1') {
    await verify('time-bookmarks',timeBookmarks)
    return
  }
  if (process.env.WAVEFLOW_LONG_QUEUE==='1') {
    await verify('long-queue',longQueue)
    return
  }
  if (process.env.WAVEFLOW_TOOLS==='1') {
    const folder=new URL('.local/series-fixture/',root)
    mkdirSync(folder,{recursive:true})
    for (const index of ['S01E01','S01E02','S03E09']) {
      copyFileSync(new URL('.local/fixture/WaveFlow%2001.mkv',root),new URL('WaveFlow.'+index+'.mkv',folder))
    }
    await verify('file-drop-events',playbackTools)
    return
  }
  if (process.env.WAVEFLOW_CONTEXT==='1') {
    return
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
    return
  }
  if (process.env.WAVEFLOW_LOADING==='1') {
    stage='loading'
    mediaServer=await startMediaServer()
    await add('emby','Cinema',mediaServer.url+'/emby')
    await centeredLoading()
    mediaServer.fixture.delayPlayback=false
    mediaServer.fixture.releasePlayback()
    await by('buffering').waitFor({state:'detached'})
    return
  }
  if (process.env.WAVEFLOW_QUALITY==='1') {
    stage='quality-original'
    mediaServer=await startMediaServer(undefined,sandbox)
    const qualityServer=mediaServer.fixture
    const adaptive=process.env.WAVEFLOW_ADAPTIVE==='1'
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
    if (adaptive) {
      qualityServer.limitedLink={files:new Map(),active:new Map(),overlaps:0,delay:750}
    }
    await add('fn','Cinema',mediaServer.url+'/')
    await by('quick-play').click()
    await until(async()=> (await snapshot()).position>0.3)
    if (adaptive) {
      stage='adaptive-original'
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
      await by('picture').click()
      await by('quality').click()
      await by('quality-auto').click()
      await page.keyboard.press('Escape')
      await by('picture-panel').waitFor({state:'detached'})
      stage='adaptive-decode'
      const decoded=await until(async()=>{
        const status=await snapshot()
        return status.loaded && !status.seeking && !status.paused && status.height===360 && status
      },22000)
      assert.equal(qualityServer.selectedBitrate,600000)
      if (dual) {
        assert(decoded.tracks.some(track=>track.selected && track.calibrated && track.title==='zh.srt'))
        assert(decoded.tracks.some(track=>track.id===decoded.secondarySubtitle && track.title==='en.srt'))
        checks.push('adaptive-dual-files')
      }
      assert((await signal()).transcoding)
      assert(decoded.position>=qualityServer.qualityRequest.startTimestamp-0.2)
      await until(async()=> (await snapshot()).position>decoded.position+1)
      assert.equal(qualityServer.created,1)
      await by('picture').click()
      assert.equal(await by('quality').getAttribute('data-value'),'auto')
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
      return
    }
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:12}}))
    await until(async()=>Math.abs(Number(await by('seek').inputValue())-12)<0.15)
    if (dual) {
      stage='quality-dual-files'
      await attachDual()
      await calibrateDual()
      for (const [choice,height] of [['360p:600000',360],['480p:1500000',480],['direct',720]]) {
        stage='quality-dual-'+choice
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
        const roles=status.tracks.filter(track=>track.kind==='sub').map(track=>[track.title,track.id,track.selected])
        assert(status.tracks.some(track=>track.title==='zh.srt' && track.selected),JSON.stringify(roles))
        assert(status.tracks.some(track=>track.title==='zh.srt' && track.selected && track.calibrated),'lost calibration: '+choice)
        assert.equal(status.tracks.filter(track=>track.calibrated).length,1)
        assert.equal(status.subDelay,0)
        assert(status.tracks.some(track=>track.title==='en.srt' && track.id===status.secondarySubtitle),JSON.stringify([roles,status.secondarySubtitle]))
        assert.equal(status.subEnabled,height===360)
        await closePicture()
        checks.push(stage)
      }
      await checkCalibrationHistory()
      await calibrateDual()
      await by('back').click()
      await by('quick-play').click()
      await until(async()=> (await snapshot()).tracks.some(track=>track.title==='zh.srt' && track.selected))
      assert(!(await snapshot()).tracks.some(track=>track.calibrated))
      await by('back').click()
      checks.push('quality-calibration-session-isolated')
      return
    }
    if (qualityServer.compatibleHls) {
      stage='fn-hls-menu'
      assert.equal(qualityServer.masterReads,0)
      await by('picture').click()
      await by('quality').click()
      assert.equal(await by('quality-360p').count(),1)
      assert.equal(await by('quality-480p').count(),1)
      assert.equal(await by('quality-menu').locator('.choice-entry').count(),4)
      assert.equal(qualityServer.masterReads,1)
      assert(!qualityServer.segmentsRead)
      checks.push(stage)
      stage='fn-hls-expired'
      qualityServer.removedRate=900000
      await by('quality-360p').click()
      await by('quality-rejected').waitFor()
      assert.equal((await snapshot()).height,720)
      assert(!qualityServer.segmentsRead)
      qualityServer.removedRate=undefined
      checks.push(stage)
      stage='fn-hls-denied'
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
        stage='fn-hls-'+choice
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
      return
    }
    if (qualityServer.playbackFixture) {
      stage='fn-quality-list'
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
        stage='fn-quality-'+choice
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
      return
    }
    if (qualityServer.hd) {
      const original=await snapshot()
      assert.deepEqual([original.width,original.height],[2560,1440])
      /** 手动切档后核对实际解码尺寸和播放时钟，避免回到片头后等到原位置才通过。 */
      async function switchHd(paused) {
        for (const [choice,width,height] of [['720p:3000000',1280,720],['1080p:6000000',1920,1080],['direct',2560,1440]]) {
          stage=(paused?'quality-hd-':'quality-hd-playing-')+choice
          await by('picture').click()
          await by('quality').click()
          const before=await snapshot()
          assert.equal(before.paused,paused)
          const menu=by('quality-menu')
          assert.equal(await menu.locator('.choice-entry').count(),6)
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
      stage='quality-hd-wrong-encoding'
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
      return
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
      stage=scenario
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
        stage='quality-reload-'+choice
        await until(async()=>await by('toggle').isEnabled() && await by('picture-panel').count()===1 &&
          (choice==='direct'?mediaServer.fixture.stoppedTranscode:mediaServer.fixture.selectedBitrate===Number(choice.split(':')[1])))
        await expectQuality(choice)
        await closePicture()
      }
      stage=scenario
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
    stage='quality-expired-choice'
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
    stage='quality-authorization'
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
    stage='quality-incompatible'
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
    stage='quality-wrong-file'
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
    stage='quality-new-job'
    qualityServer.otherFile=false
    qualityServer.noReset=true
    for (const [choice,height] of [['360p:600000',360],['480p:1500000',480],['direct',720]]) {
      await by('picture').click()
      await by('quality').click()
      if (choice==='480p:1500000') {
        stage='quality-new-job-failed'
        qualityServer.truncated=true
        await selectQuality(choice)
        await by('quality-rejected').waitFor()
        await until(()=>qualityServer.stoppedLinks.length===2)
        assert.deepEqual([...qualityServer.tasks.entries()],[['/quality-preset-2.m3u8',600000]])
        assert.equal((await snapshot()).height,360)
        await expectQuality('360p:600000')
        checks.push(stage)
        stage='quality-new-job'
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
    stage='quality-separate'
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
    stage='quality-auto-paused'
    await by('quality').click()
    await by('quality-auto').click()
    await until(async()=>await by('quality').getAttribute('data-value')==='auto')
    const jobs=qualityServer.created
    await sleep(350)
    assert.equal(qualityServer.created,jobs)
    assert.equal((await snapshot()).height,720)
    await by('quality').click()
    await by('quality-direct').click()
    await until(async()=>await by('quality').getAttribute('data-value')==='direct')
    checks.push(stage)
    stage='quality-exit-during-prepare'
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
    return
  }
  if (process.env.WAVEFLOW_LOCAL_FIRST==='cold') {
    mediaServer=await startMediaServer()
    await verify('cold-home',()=>coldHome({page,by,add,until,server:mediaServer,checks}))
    return
  }
  if (process.env.WAVEFLOW_LOCAL_FIRST==='large') {
    mediaServer=await startMediaServer()
    await verify('large-home',()=>largeHome({by,add,until,server:mediaServer,checks,restartLibrary}))
    return
  }
  if (process.env.WAVEFLOW_LOCAL_FIRST==='1') {
    mediaServer=await startMediaServer()
    await verify('local-first',()=>localFirst({page,by,add,until,server:mediaServer,checks,restartLibrary}))
    return
  }
  if (process.env.WAVEFLOW_OFFLINE==='1') {
    mediaServer=await startMediaServer()
    mediaServer.fixture.brokenShowPoster=true
    await add('fn','Offline',mediaServer.url+'/')
    await by('video').waitFor()
    await until(()=>by('video').locator('img').first().evaluate(image=>image.naturalWidth>0))
    stage='missing-poster-fallback'
    await until(()=>mediaServer.fixture.showPosterFailed)
    await by('folder').locator('.contour').waitFor()
    assert.match(await by('folder').locator('.poster-name').innerText(),/雾港来信/)
    mediaServer.fixture.brokenShowPoster=false
    checks.push(stage)
    stage='offline-snapshot'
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
    return
  }
  if (process.env.WAVEFLOW_NEXT_HINT==='1') {
    mediaServer=await startMediaServer()
    await add('fn','Next',mediaServer.url+'/')
    await by('folder').click()
    await by('hero-play').click()
    await until(async()=> (await snapshot()).position>0.3)
    const bar=page.locator('.player footer')
    const height=await bar.evaluate(element=>element.offsetHeight)
    stage='small-next-hint'
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await checkNextHint()
    assert.equal(await bar.evaluate(element=>element.offsetHeight),height)
    await by('cancel-next').click()
    await by('up-next').waitFor({state:'detached'})
    await sleep(5100)
    assert((await snapshot()).ended)
    assert.equal(await by('autoplay').getAttribute('aria-pressed'),'true')
    checks.push('small-next-hint','cancel-once')
    return
  }
  if (process.env.WAVEFLOW_ECOSYSTEM==='1') {
    await verify('media-ecosystem',mediaEcosystem)
    return
  }
  if (process.env.WAVEFLOW_SUB_PRESETS==='1') {
    await verify('subtitle-presets',subtitlePresets)
    return
  }
  if (subtitleMock) {
    await add('local','Fixtures',fixture)
    await by('video').first().click()
    await until(async()=> (await snapshot()).position>0.2)
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    await verify('subtitle-filtering',()=>verifyFiltering({by,page,until,snapshot,server:subtitleMock,checks}))
    return
  }
  if (process.env.WAVEFLOW_SUB_LAYOUT==='1') {
    await verify('subtitle-workspace',subtitleWorkspace)
    return
  }
  if (process.env.WAVEFLOW_BENCH_SWITCH==='1') {
    await verify('playback-switch-ms',benchmarkSwitch)
    return
  }
  if (process.env.WAVEFLOW_DESIGN==='1') {
    await verify('design-window',designReview)
    return
  }
  if (process.env.WAVEFLOW_STACK==='1') {
    await verify('poster-stack',posterStack)
    return
  }
  if (process.env.WAVEFLOW_COMMUNITY==='1') {
    await verify('community-playback',communityPlayback)
    return
  }
  if (process.env.WAVEFLOW_SUB_AUTO==='1') {
    await verify('automatic-subtitles',automaticSubtitles)
    return
  }
  if (process.env.WAVEFLOW_SUB_SEARCH==='1' || process.env.WAVEFLOW_SUB_XUNLEI==='1') {
    const provider=process.env.WAVEFLOW_SUB_XUNLEI==='1'?'xunlei':'open'
    await verify('public-subtitles',()=>publicSubtitles(provider))
    return
  }
  if (process.env.WAVEFLOW_COMPOSITE==='1') {
    return
  }
  if (process.env.WAVEFLOW_NETWORK_ROUNDS) {
    await verify('network-playback',networkPlayback)
    return
  }
  if (process.env.WAVEFLOW_BENCH_LIBRARY==='1') {
    await verify('library-10000',libraryBench)
    return
  }
  if(process.env.WAVEFLOW_SOAK_SECONDS) {
    await verify('endurance',endurance)
    return
  }
  await verify('i18n',async()=>{
    assert.equal(await by('update-check').count(),0)
    assert.equal(await by('update-ready').count(),0)
    await settings('general')
    await by('locale').click()
    await by('locale-zh-TW').click()
    await page.reload()
    await by('add').waitFor()
    assert.equal(await by('add').getAttribute('aria-label'),'新增媒體來源')
    await settings('general')
    await by('locale').click()
    await by('locale-en').click()
    assert.equal(await by('add').getAttribute('aria-label'),'Add source')
    await by('locale').click()
    await by('locale-zh-CN').click()
    assert.equal(await by('add').getAttribute('aria-label'),'添加媒体源')
    await by('settings-updates').click()
    await by('update-auto').uncheck()
    await by('settings-playback').click()
    await by('default-speed').click()
    await by('default-speed-1.25').click()
    await by('settings-av').click()
    await by('default-device').waitFor()
    await by('settings-subs').click()
    await by('subtitle-folder').waitFor()
    await page.keyboard.press('Escape')
    await by('settings-page').waitFor({state:'detached'})
    await page.reload()
    await settings('updates')
    assert(!await by('update-auto').isChecked())
    await by('update-auto').check()
    await by('settings-playback').click()
    assert.equal(await by('default-speed').getAttribute('data-value'),'1.25')
    await by('default-speed').click()
    await by('default-speed-1').click()
    await closeSettings()
    await preview('welcome')
  })
  await verify('source-navigation',async()=>{
    assert.equal(await by('add').count(),1)
    await by('add').click()
    await preview('providers')
    await by('kind-fn').click()
    await until(()=>by('endpoint').evaluate(input=>input===document.activeElement))
    assert.equal(await by('name').isVisible(),false)
    await preview('connect')
    await by('password').fill('discard-me')
    await page.keyboard.press('Escape')
    await by('kind-fn').waitFor()
    assert(await by('kind-fn').evaluate(button=>button===document.activeElement))
    await by('kind-fn').click()
    assert.equal(await by('password').inputValue(),'')
    await by('provider-back').click()
    await by('kind-dav').click()
    assert.equal(await by('password').count(),0)
    await page.getByRole('switch').click()
    await by('password').waitFor()
    await page.keyboard.press('Escape')
    await by('kind-dav').waitFor()
    await page.keyboard.press('Escape')
    await page.locator('dialog.add-source').waitFor({state:'hidden'})
  })
  await verify('local-directory',async()=>{
    await add('local','Fixtures',fixture)
    await by('video').waitFor()
    await by('mode').click()
    await by('video').waitFor()
    assert.equal(await by('mode').innerText(),'')
    assert.equal(await page.locator('.tools [data-testid=mode]').count(),1)
    await by('mode').hover()
    await page.getByRole('tooltip').waitFor()
    assert.equal(await page.getByRole('tooltip').innerText(),'切换到文件夹视图')
    await by('details').click()
    await by('movie-detail').waitFor()
    await preview('detail')
    await page.keyboard.press('Escape')
    await by('movie-detail').waitFor({state:'hidden'})
    await by('details').click()
    await by('correct-title').click()
    await by('edit-name').fill('Moonrise')
    await by('edit-year').fill('2024')
    await by('save-title').click()
    await until(async()=> (await by('video').innerText()).includes('Moonrise'))
    await by('details').click()
    await by('correct-title').click()
    await by('restore-title').click()
    await until(async()=> (await by('video').innerText()).includes('WaveFlow'))
    checks.push('correct-and-restore')
    await by('search').fill('absent')
    assert.equal(await by('video').count(),0)
    await by('search').clear()
    await by('pin').click()
    await by('favorite').waitFor()
    await by('quick-play').click()
  })
  await verify('native-frame',async()=>{
    const result=await until(async()=>{
      const state=await snapshot()
      if (state.failed || await page.getByRole('alert').count()) {
        throw new Error('Playback failed')
      }
      return state.loaded && state.position>0.5 && state.subtitleVisible && state
    })
    assert.equal(result.width,1280)
    assert.equal(result.renderer,'gpu-next')
    assert.equal(result.tracks.length,4)
    checks.push({decoder:result.decoder,renderer:result.renderer,codec:result.codec,position:result.position})
    await by('stats').click()
    await until(async()=> (await snapshot()).diagnostics)
    assert.equal(await page.locator('.stage dl').count(),0)
    const metrics=await signal()
    assert.equal(metrics.fps,24)
    assert.equal(metrics.sampleRate,48000)
    assert.equal(metrics.audioRate,48000)
    assert(metrics.fileSize>0 && metrics.container && metrics.audioChannels)
    assert(!metrics.network && !metrics.transcoding)
    assert(metrics.audioOutput && metrics.pixelFormat)
    assert.equal((await snapshot()).signal,undefined)
    await until(()=>page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')),3000)
    const sizes=await page.evaluate(()=>[document.body.scrollWidth,window.innerWidth,document.querySelector('.viewport').clientHeight])
    assert.equal(sizes[0],sizes[1])
    assert(sizes[2]>150)
    await by('stats').click()
    await until(async()=> !(await snapshot()).diagnostics)
    await page.keyboard.press('Shift+i')
    await until(async()=> (await snapshot()).diagnostics)
    await page.keyboard.press('Shift+i')
    await until(async()=> !(await snapshot()).diagnostics)
  })
  await verify('player-context-menu',verifyContextMenu)
  await verify('aspect-hdr-and-audio',async()=>{
    await by('picture').hover()
    await page.getByRole('tooltip').waitFor()
    assert.match(await page.getByRole('tooltip').innerText(),/画面设置 · Q/)
    assert.equal(await by('picture').innerText(),'720p')
    await page.keyboard.press('q')
    await by('quality-current').waitFor()
    await expectNotice(/画面设置/)
    assert.match(await by('quality-current').innerText(),/1280 × 720/)
    await by('picture-colors').click()
    assert.equal(await by('reset-picture').count(),0)
    for (const key of ['brightness','contrast','saturation']) {
      await by(key).focus()
      await page.keyboard.press('ArrowRight')
      await until(async()=> (await signal())[key]===1)
    }
    await by('reset-picture').click()
    await until(async()=>{
      const {brightness,contrast,saturation}=await signal()
      return brightness===0 && contrast===0 && saturation===0
    })
    await by('reset-picture').waitFor({state:'detached'})
    await by('color-back').click()
    checks.push('tooltips','picture-colors')
    for (const [mode,ratio,pan] of [['classic',4/3,0],['wide',16/9,0],['cinema',2.39,0],['fill',16/9,1],['fit',16/9,0]]) {
      await by('aspect').click()
      const material=await by('aspect-menu').evaluate(menu=>{
        const style=getComputedStyle(menu)
        const row=getComputedStyle(menu.querySelector('[role="option"]'))
        return {opaque:style.backgroundColor.startsWith('rgb('),radius:style.borderRadius,row:row.display}
      })
      assert.deepEqual(material,{opaque:true,radius:'16px',row:'flex'})
      await by('aspect-'+mode).click()
      await until(async()=>{
        const output=await signal()
        return Math.abs(output.aspect-ratio)<0.005 && output.panscan===pan
      },3000)
    }
    await by('hdr').click()
    await by('hdr-sdr').click()
    await until(async()=> (await signal()).targetTrc==='srgb')
    await by('hdr').click()
    await by('hdr-auto').click()
    await until(async()=> (await signal()).targetTrc==='auto')
    await by('tracks').click()
    await by('audio-tab').click()
    await page.locator('.track-scroll>button[aria-pressed=false]').first().hover()
    await assertSingleHighlight('.track-scroll>button')
    await by('channels').click()
    await by('channels-stereo').click()
    await until(async()=> (await signal()).channelMode==='stereo')
    await by('channels').click()
    await by('channels-auto').click()
    await until(async()=> (await signal()).channelMode==='auto-safe')
    await by('audio-minus').click()
    await until(async()=> Math.abs((await snapshot()).audioDelay+0.1)<0.001)
    await by('audio-plus').click()
    await until(async()=> (await snapshot()).audioDelay===0)
    await page.keyboard.press('Escape')
    await by('track-panel').waitFor({state:'detached'})
  })
  await verify('mute-toggle',async()=>{
    await by('mute').click()
    await until(async()=> (await snapshot()).muted)
    await page.keyboard.press('m')
    await until(async()=> !(await snapshot()).muted)
  })
  await verify('subtitle-panel',async()=>{
    await by('tracks').click()
    await by('find-subs').click()
    await by('subtitle-query').waitFor()
    assert.equal(await by('subtitle-query').evaluate(input=>getComputedStyle(input).userSelect),'text')
    assert.equal(await by('player').evaluate(main=>getComputedStyle(main).userSelect),'none')
    assert.equal(await by('assrt-token').count(),0)
    assert.equal(await page.locator('.player select').count(),0)
    await by('back').waitFor({state:'hidden'})
    await preview('sub-search')
    const geometry=await page.locator('.sub-search').evaluate(form=>{
      const centers=[...form.children].map(child=>{
        const bounds=child.getBoundingClientRect()
        return bounds.top+bounds.height/2
      })
      return {height:form.offsetHeight,spread:Math.max(...centers)-Math.min(...centers)}
    })
    assert(geometry.height<=44 && geometry.spread<2)
    await page.keyboard.press('Escape')
    await by('online-panel').waitFor({state:'hidden'})
    await by('subtitle-tab').waitFor()
    await page.keyboard.press('Escape')
    await by('track-panel').waitFor({state:'detached'})
    await until(()=>page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')))
  })
  await verify('windowed-immersion',async()=>{
    assert.equal(await by('player').getAttribute('data-fullscreen'),'false')
    await checkPlayerClock()
    await by('player').hover({position:{x:220,y:180}})
    await by('toggle').waitFor({state:'hidden',timeout:6000})
    await by('player-clock').waitFor({state:'hidden'})
    await until(async()=> (await snapshot()).subInset===0)
    assert(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')))
    await page.keyboard.press('ArrowDown')
    await expectNotice(/音量/)
    assert.equal(await by('player').getAttribute('data-immersive'),'true')
    assert.equal((await snapshot()).subInset,0)
    await page.keyboard.press('Shift')
    await by('toggle').waitFor()
    assert.equal(await by('player').getAttribute('data-immersive'),'false')
    await until(async()=> (await snapshot()).subInset>0)
  })
  await verify('fullscreen-keyboard',async()=>{
    await by('fullscreen').click()
    await until(async()=>await by('player').getAttribute('data-fullscreen')==='true')
    await checkPlayerClock()
    await by('player').hover({position:{x:220,y:180}})
    await by('toggle').waitFor({state:'hidden',timeout:5500})
    await page.keyboard.press('Escape')
    await until(async()=>await by('player').getAttribute('data-fullscreen')==='false')
    await by('toggle').waitFor()
    await until(()=>page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')))
  })
  await verify('chapter-navigation',async()=>{
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    await preview('playback')
    const track=await by('seek').boundingBox()
    for (const fraction of [0.01,0.5,0.99]) {
      await by('seek').hover({position:{x:track.width*fraction,y:track.height/2}})
      await assertTransportLayout()
    }
    checks.push('chapter-preview-clearance')
    await by('contents').click()
    assert.equal(await by('chapter').count(),3)
    await by('chapter').filter({hasText:'The harbour'}).click()
    await until(async()=>{
      const state=await snapshot()
      return state.paused && !state.seeking && Math.abs(state.position-10)<0.1
    })
  })
  await verify('subtitle-visibility-and-style',async()=>{
    const selected=(await snapshot()).tracks.find(track=>track.kind==='sub' && track.selected)
    assert(selected)
    await page.keyboard.press('v')
    await until(async()=> !(await snapshot()).subEnabled)
    const hidden=await snapshot()
    assert.equal(hidden.subtitleVisible,false)
    assert(hidden.tracks.some(track=>track.kind==='sub' && track.id===selected.id && track.selected))
    stage='subtitle-earlier'
    await page.keyboard.press('z')
    await until(async()=> (await snapshot()).subDelay===-0.1)
    stage='subtitle-later'
    await page.keyboard.press('x')
    await until(async()=> (await snapshot()).subDelay===0)
    stage='subtitle-rapid-delay'
    for (const key of ['z','z','z','x']) {
      await page.keyboard.press(key)
    }
    await until(async()=> (await snapshot()).subDelay===-0.2)
    await page.keyboard.press('x')
    await page.keyboard.press('x')
    await until(async()=> (await snapshot()).subDelay===0)
    stage='subtitle-hidden-choice'
    await page.keyboard.press('s')
    assert.equal(await by('subtitle-visibility').count(),0)
    await until(async()=>await by('subtitle-0').getAttribute('aria-pressed')==='true')
    stage='subtitle-restore'
    await page.keyboard.press('v')
    await until(async()=> (await snapshot()).subtitleVisible)
    await until(async()=>await by('subtitle-'+selected.id).getAttribute('aria-pressed')==='true')
    await by('sub-style').click()
    stage='jump-subtitle-next'
    await by('next-line').click()
    await until(async()=>Math.abs((await snapshot()).position-16)<0.25,3000)
    stage='jump-subtitle-previous'
    await by('previous-line').click()
    await until(async()=>Math.abs((await snapshot()).position-0.3)<0.25,3000)
    stage='subtitle-delay'
    await by('delay-plus').click()
    await until(async()=> (await snapshot()).subDelay===0.1)
    await by('sub-position').press('ArrowLeft')
    await by('sub-scale').press('ArrowRight')
    await until(async()=>{
      const state=await snapshot()
      return state.subPosition===99 && Math.abs(state.subScale-1.1)<0.01
    })
    await by('sub-reset').click()
    await until(async()=>{
      const state=await snapshot()
      return state.subPosition===100 && state.subScale===1 && state.subDelay===0
    })
    await page.keyboard.press('Escape')
    await by('subtitle-tab').waitFor()
    await page.keyboard.press('Escape')
    await by('track-panel').waitFor({state:'detached'})
  })
  await verify('pause-seek-tracks',async()=>{
    const before=(await snapshot()).position
    await page.keyboard.press('Period')
    await until(async()=>{
      const state=await snapshot()
      return state.paused && Math.abs(state.position-before-1/24)<0.01
    })
    await page.keyboard.press('Comma')
    await until(async()=>{
      const state=await snapshot()
      return state.paused && Math.abs(state.position-before)<0.01
    })
    checks.push('frame-step')
    await by('tracks').click()
    await by('track-panel').waitFor()
    const narrow=await page.context().newCDPSession(page)
    stage='narrow-transport-layout'
    await narrow.send('Emulation.setDeviceMetricsOverride',{width:860,height:580,deviceScaleFactor:1,mobile:false})
    assert(await page.evaluate(()=>{
      const panel=document.querySelector('.track-panel')
      const bar=document.querySelector('.player footer')
      return panel.scrollWidth<=panel.clientWidth && bar.scrollWidth<=bar.clientWidth &&
        panel.getBoundingClientRect().bottom<=bar.getBoundingClientRect().top
    }))
    await narrow.send('Emulation.clearDeviceMetricsOverride')
    await narrow.detach()
    stage='pause-seek-tracks'
    await preview('subtitles')
    await until(()=>page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')))
    assert(await page.evaluate(()=>{
      const surface=document.querySelector('.viewport').getBoundingClientRect()
      const panel=document.querySelector('.track-panel').getBoundingClientRect()
      const bar=document.querySelector('.player footer').getBoundingClientRect()
      return surface.width===innerWidth && surface.height===innerHeight && panel.bottom<=bar.top && panel.left>innerWidth/2
    }))
    await by('audio-tab').click()
    await by('audio-2').click()
    stage='select-audio-2'
    await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='audio' && track.id===2 && track.selected))
    await by('subtitle-tab').click()
    await by('subtitle-2').click()
    stage='select-subtitle-2'
    await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.id===2 && track.selected))
    stage='select-speed-1.5'
    await by('speed').click()
    await by('track-panel').waitFor({state:'detached'})
    await by('speed-1.5').click()
    await until(async()=> (await snapshot()).speed===1.5)
    stage='pause-seek-tracks'
    await by('speed-menu').waitFor({state:'detached'})
    const samples=await by('seek').evaluate(async element=>{
      for (const target of ['24','6','14']) {
        element.value=target
        element.dispatchEvent(new Event('input',{bubbles:true}))
        element.dispatchEvent(new Event('change',{bubbles:true}))
      }
      const values=[]
      const start=performance.now()
      while (performance.now()-start<550) {
        await new Promise(requestAnimationFrame)
        values.push(Number(element.value))
      }
      return values
    })
    assert(samples.length>2 && samples.every(value=>Math.abs(value-14)<=0.1))
    checks.push('seek-no-rebound')
    const track=await by('seek').boundingBox()
    const middle=track.y+track.height/2
    await page.mouse.move(track.x+track.width/2,middle)
    await page.mouse.down()
    await page.mouse.move(track.x+track.width*0.8,middle,{steps:8})
    await by('drag-delta').waitFor()
    await assertTransportLayout()
    assert(Number(await by('seek').inputValue())>23)
    assert(Math.abs((await snapshot()).position-14)<0.1)
    await page.keyboard.press('Escape')
    await page.mouse.up()
    await by('drag-delta').waitFor({state:'detached'})
    assert(Math.abs(Number(await by('seek').inputValue())-14)<0.1)
    await page.mouse.down()
    await page.mouse.move(track.x+track.width/2,middle,{steps:6})
    await page.mouse.up()
    await until(async()=>Math.abs((await snapshot()).position-15)<0.1)
    await page.mouse.click(track.x+7+(track.width-14)*14/30,middle)
    await until(async()=>Math.abs((await snapshot()).position-14)<0.1)
    checks.push('pointer-seek-cancel')
    await until(async()=>{
      const state=await snapshot()
      return state.paused && state.speed===1.5 && Math.abs(state.position-14)<0.1 && !state.subtitleVisible &&
        state.tracks.filter(track=>track.selected && track.id===2).length===2
    })
    await until(async()=>await by('player').getAttribute('data-paused')==='true')
    await sleep(350)
  })
  await verify('subtitle-fixture',async()=>{
    const path=fileURLToPath(new URL('.local/fixture/en.srt',root))
    await page.evaluate(path=>window.__TAURI_INTERNALS__.invoke('attach',{path}),path)
    await page.evaluate(path=>window.__TAURI_INTERNALS__.invoke('attach',{path}),path)
    await until(async()=>{
      const state=await snapshot()
      return state.tracks.filter(track=>track.kind==='sub').length===3 && state.tracks.some(track=>track.kind==='sub' && track.id===3 && track.selected)
    })
    await by('back').click()
  })
  await verify('resume',async()=>{
    await by('quick-play').click()
    await by('resume').waitFor()
    const held=await snapshot()
    assert(held.paused && held.position<0.1)
    await by('resume').click()
    await until(async()=>{
      const state=await snapshot()
      return state.position>=14 && !state.paused && state.tracks.filter(track=>track.id===2 && track.selected).length===2
    })
    await by('back').click()
  })
  mediaServer=await startMediaServer()
  for (const [kind,path] of [['dav','/dav/'],['http','/direct.mkv'],['fn','/']]) {
    await verify('source-'+kind,async()=>{
      await add(kind,kind,mediaServer.url+path)
      if (kind==='fn') {
        await by('video').filter({hasText:'潮线'}).waitFor()
        assert(await by('video').evaluate(element=>{
          const [,source,key]=JSON.parse(element.dataset.card)
          return source===localStorage.getItem('lastSource') && key==='video:film'
        }))
        assert.equal(await by('folder').count(),1)
        await by('folder').focus()
        await page.keyboard.press('ArrowRight')
        assert(await by('video').evaluate(element=>element===document.activeElement))
        await page.locator('.cover img').first().waitFor()
        await until(()=>page.locator('.cover img').first().evaluate(image=>image.naturalWidth>0))
        const session=await page.context().newCDPSession(page)
        await session.send('Emulation.setDeviceMetricsOverride',{width:860,height:580,deviceScaleFactor:1,mobile:false})
        assert(await page.evaluate(()=>document.documentElement.scrollWidth<=860 && document.querySelector('.topbar').scrollWidth<=860))
        await session.send('Emulation.clearDeviceMetricsOverride')
        await session.detach()
        await page.locator('.cinema').evaluate(element=>element.scrollTop=0)
        await preview('library')
        const requests=mediaServer.fixture.directoryRequests
        stage='library-navigation'
        const fold=by('sidebar').locator('.fold').first()
        await fold.click()
        assert.equal(await fold.getAttribute('aria-expanded'),'false')
        assert(await by('tab-genres').evaluate(button=>!!button.closest('[inert]')))
        await fold.click()
        await by('tab-genres').click()
        assert.equal(await by('genre').count(),2)
        await by('genre').filter({hasText:'悬疑'}).click()
        assert.equal(await page.locator('.topbar strong').innerText(),'悬疑')
        assert.equal(await by('folder').count(),1)
        assert.equal(await by('video').count(),0)
        await by('nav-back').click()
        assert(await by('genre').filter({hasText:'悬疑'}).evaluate(element=>element===document.activeElement))
        await by('tab-topRated').click()
        assert.equal(await by('video').count(),1)
        await by('tab-catalog').click()
        await by('sort').click()
        await by('sort-rating').click()
        assert.equal(await page.locator('.tile .cover-card').first().getAttribute('data-testid'),'video')
        await by('search').fill('雾港')
        assert.equal(await by('video').count(),0)
        await by('search').clear()
        await by('sort').click()
        await by('sort-title').click()
        await by('tab-home').click()
        await by('shortcut-movies').click()
        checks.push('library-navigation')
        stage='poster-metadata'
        const movie=by('video')
        const beforeDetails=mediaServer.fixture.detailRequests
        assert.match(await movie.locator('.poster-score').innerText(),/8\.7/)
        assert.match(await movie.getByTestId('poster-facts').innerText(),/2026 · 117 分钟 · 剧情/)
        const blurb=movie.getByTestId('poster-preview')
        const originalHeight=await movie.evaluate(element=>element.offsetHeight)
        await movie.hover()
        await until(()=>blurb.evaluate(element=>getComputedStyle(element).opacity==='1'))
        assert.match(await blurb.innerText(),/航程/)
        assert.equal(await movie.evaluate(element=>element.offsetHeight),originalHeight)
        assert.equal(mediaServer.fixture.detailRequests,beforeDetails)
        assert.equal(await by('player').count(),0)
        checks.push('poster-metadata')
        stage='movie-history'
        await movie.click()
        await until(async()=> (await by('synopsis').innerText()).includes('航程'))
        assert.equal(await by('detail-version').getAttribute('data-value'),'stream-A')
        const details=mediaServer.fixture.detailRequests
        await page.keyboard.press('Alt+ArrowLeft')
        await by('movie-detail').waitFor({state:'detached'})
        assert(await by('video').evaluate(element=>element===document.activeElement))
        await by('nav-forward').click()
        await by('movie-detail').waitFor()
        stage='movie-history-details'
        assert.equal(mediaServer.fixture.detailRequests,details)
        await by('nav-back').click()
        await by('nav-back').click()
        await by('folder').waitFor()
        stage='movie-history-directory'
        assert.equal(mediaServer.fixture.directoryRequests,requests)
        checks.push('movie-history')
      }
      await by(kind==='fn'?'quick-play':'video').click()
      await until(async()=>{
        const state=await snapshot()
        return state.loaded && state.position>0.5 && state.width===1280
      })
      if (kind==='dav' || kind==='fn') {
        await by('tracks').click()
        await by('server-subs-0').click()
        await until(async()=>{
          const state=await snapshot()
          return state.subtitleVisible && state.tracks.some(track=>track.kind==='sub' && track.selected && track.id===3)
        })
        await until(async()=> (await by('server-subs-0').getAttribute('aria-pressed'))==='true')
        assert.equal(await by('subtitle-3').count(),0)
        checks.push(kind+'-subtitle')
        stage=kind+'-subtitle-reselect'
        await by('subtitle-0').click()
        await until(async()=>!(await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected))
        await by('server-subs-0').click()
        await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.id===3 && track.selected))
        assert.equal((await snapshot()).tracks.length,5)
        await page.keyboard.press('Escape')
        await by('track-panel').waitFor({state:'detached'})
      }
      if (kind==='fn') {
        stage='fn-versions'
        await by('toggle').click()
        await until(async()=> (await snapshot()).paused)
        const beforeSwitch=(await snapshot()).position
        await by('picture').click()
        await by('versions').click()
        assert.match(await by('versions-stream-B').innerText(),/4\.2 Mbps/)
        await by('versions-stream-B').click()
        await until(async()=>{
          const current=await snapshot()
          return mediaServer.played.at(-1)==='stream-B' && current.paused && Math.abs(current.position-beforeSwitch)<0.2
        })
        stage='fn-version-reopen'
        await by('back').click()
        await by('quick-play').click()
        await by('picture').click()
        await by('versions').waitFor()
        assert.equal(await by('versions').getAttribute('data-value'),'stream-B')
        await until(async()=>mediaServer.played.at(-1)==='stream-B' && (await snapshot()).loaded)
        assert.equal((await snapshot()).tracks.length,4)
        await page.keyboard.press('Escape')
        checks.push('version-reopen')
        stage='server-subtitle-aggregation'
        await by('tracks').click()
        await by('find-subs').click()
        const hits=page.locator('[data-provider="remote"]')
        await until(async()=>await hits.count()===2)
        assert.match(await hits.first().innerText(),/字幕库/)
        assert.match(await hits.last().innerText(),/字幕侠/)
        await by('sub-language').click()
        await by('sub-language-en').click()
        await until(async()=>await hits.count()===1)
        assert.match(await hits.first().innerText(),/English fixture/)
        await by('sub-language').click()
        await by('sub-language-zh').click()
        await until(async()=>await hits.count()===2)
        assert.deepEqual(mediaServer.fixture.subtitleQueries,['chi','eng','chi'])
        await hits.first().click()
        await by('online-panel').waitFor({state:'detached'})
        await until(async()=> (await snapshot()).tracks.some(track=>track.title==='Film.chs.srt' && track.selected))
        assert.equal(mediaServer.fixture.subtitleDownloads,1)
        checks.push('server-subtitle-aggregation')
      }
      await by('back').click()
    })
  }
  await verify('source-recovery',async()=>{
    const initial=await page.evaluate(()=>localStorage.getItem('lastSource'))
    mediaServer.fixture.expired=true
    await page.reload()
    await by('reconnect-alert').click()
    assert.equal(await by('endpoint').count(),0)
    await by('username').fill('demo')
    await by('password').fill('fixture')
    await by('save').click()
    await by('video').waitFor()
    assert.equal(await by('source').count(),4)
    assert.equal(await page.evaluate(()=>localStorage.getItem('lastSource')),initial)
    mediaServer.fixture.unavailable=true
    await by('quick-play').click()
    await by('playback-issue').waitFor()
    assert.equal(await page.locator('.player header [role="alert"]').count(),0)
    await by('toggle').waitFor({state:'hidden'})
    assert.equal((await snapshot()).loaded,false)
    mediaServer.fixture.unavailable=false
    await page.getByRole('button',{name:'重试'}).click()
    await until(async()=> (await snapshot()).loaded)
    await by('back').click()
  })
  await verify('late-playback',async()=>{
    await centeredLoading()
    await by('back').click()
    mediaServer.fixture.delayPlayback=false
    await by('source-menu').click()
    await by('source').first().click()
    await by('quick-play').click()
    await by('resume').waitFor()
    const streams=mediaServer.played.length
    mediaServer.fixture.releasePlayback()
    await sleep(500)
    assert.equal(mediaServer.played.length,streams)
    assert((await snapshot()).paused)
    await by('back').click()
    await by('source-menu').click()
    await by('source').last().click()
  })
  await verify('late-subtitle',async()=>{
    mediaServer.fixture.delaySubtitle=true
    await by('quick-play').click()
    stage='late-subtitle-version'
    await by('picture').click()
    await by('versions').click()
    await by('versions-stream-A').click()
    stage='late-subtitle-open'
    await by('tracks').click()
    await until(()=>mediaServer.fixture.releaseSubtitle)
    stage='late-subtitle-off'
    await by('subtitle-0').click()
    await until(async()=>!(await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected))
    mediaServer.fixture.delaySubtitle=false
    mediaServer.fixture.releaseSubtitle()
    await until(()=>by('server-subs-0').isEnabled())
    await page.keyboard.press('Escape')
    await by('track-panel').waitFor({state:'detached'})
    assert.equal((await snapshot()).tracks.length,4)
    assert(!(await snapshot()).subtitleVisible)
    stage='late-subtitle-return'
    await by('back').click()
    stage='late-subtitle-launch'
    await by('quick-play').click()
    stage='late-subtitle-reopen'
    await until(async()=> (await snapshot()).position>0.8)
    assert(!(await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected))
    await until(()=>mediaServer.fixture.reports.at(-1)?.path==='/Sessions/Playing')
    await by('back').click()
    await until(()=>mediaServer.fixture.reports.at(-1)?.path==='/Sessions/Playing/Stopped')
  })
  await verify('fn-progress',async()=>{
    const fixture=mediaServer.fixture
    assert.equal(await by('report').count(),0)
    fixture.reports.length=0
    fixture.remote=110000000
    await by('video').click()
    await by('detail-version').waitFor()
    await preview('fn-detail')
    await by('detail-play').click()
    await until(()=>fixture.reports.length>0)
    const start=fixture.reports[0]
    stage='fn-start-path'
    assert.equal(start.path,'/Sessions/Playing')
    stage='fn-start-version'
    assert.equal(start.ItemId,'film')
    assert.equal(start.MediaSourceId,'stream-A')
    assert.equal(start.PlaySessionId,'fixture-session')
    assert(start.PositionTicks>=109000000 && start.PositionTicks<140000000)
    await by('toggle').click()
    await until(()=>fixture.reports.some(event=>event.EventName==='Pause' && event.IsPaused))
    await by('seek').evaluate(input=>{
      input.value='18'
      input.dispatchEvent(new Event('input',{bubbles:true}))
      input.dispatchEvent(new Event('change',{bubbles:true}))
    })
    await until(()=>fixture.reports.some(event=>event.EventName==='TimeUpdate' && Math.abs(event.PositionTicks-180000000)<1000000))
    await by('back').click()
    await by('movie-detail').waitFor()
    await until(()=>fixture.reports.at(-1)?.path==='/Sessions/Playing/Stopped')
    assert(Math.abs(fixture.remote-180000000)<1000000)
    stage='automatic-resume'
    stage='fn-other-device'
    const directoryCount=fixture.directoryRequests
    fixture.remote=90000000
    fixture.remoteDate=new Date(Date.now()+3000).toISOString()
    await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
    await until(async()=> (await by('detail-play').innerText()).includes('00:09'))
    assert.equal(fixture.directoryRequests,directoryCount)
    fixture.rejectReport=true
    const rejected=syncWarnings('ReportFailed')
    await by('detail-play').click()
    await expectSilentSync('ReportFailed',rejected)
    const restart=fixture.reports.filter(event=>event.path==='/Sessions/Playing').at(-1)
    assert(restart.PositionTicks>=89000000 && restart.PositionTicks<120000000)
    fixture.remoteDate=undefined
    checks.push('fn-other-device')
    assert.equal(await by('conflict').count(),0)
    assert.equal(await by('resume').count(),0)
    assert(!(await snapshot()).paused)
    const sent=fixture.reports.length
    fixture.rejectReport=false
    fixture.remote=60000000
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    await by('back').click()
    await by('movie-detail').waitFor()
    await sleep(350)
    assert.equal(fixture.remote,60000000)
    assert.equal(fixture.reports.length,sent)
    assert.equal(syncWarnings('ReportFailed'),rejected+1)
    checks.push('stale-progress-blocked')
    stage='paused-conflict'
    fixture.remoteDate=new Date(Date.now()+4000).toISOString()
    await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
    await until(async()=> (await by('detail-play').innerText()).includes('00:06'))
    await by('detail-play').click()
    await until(()=>fixture.reports.length>sent)
    const resumed=fixture.reports[sent]
    assert.equal(resumed.path,'/Sessions/Playing')
    assert(resumed.PositionTicks>=59000000 && resumed.PositionTicks<90000000)
    const reads=fixture.detailRequests
    await by('toggle').click()
    await until(()=>fixture.detailRequests>reads && fixture.reports.at(-1)?.EventName==='Pause')
    fixture.remote=240000000
    fixture.remoteDate=new Date(Date.now()+5000).toISOString()
    const reports=fixture.reports.length
    const conflicts=syncWarnings('RemoteChanged')
    await by('toggle').click()
    await expectSilentSync('RemoteChanged',conflicts)
    await by('back').click()
    await by('movie-detail').waitFor()
    assert.equal(fixture.remote,240000000)
    assert.equal(fixture.reports.length,reports)
    assert.equal(syncWarnings('RemoteChanged'),conflicts+1)
    fixture.remoteDate=undefined
    checks.push('paused-conflict')
    await by('nav-back').click()
    checks.push('automatic-resume-and-fallback')
    fixture.rejectReport=false
    fixture.remote=0
  })
  await verify('seasons-and-autoplay',async()=>{
    await by('folder').click()
    await by('season').waitFor()
    assert.equal(await by('season').getAttribute('data-value'),'season:show:season1')
    assert.match(await by('video').first().innerText(),/Zulu/)
    assert.equal(await by('season-count').innerText(),'共 2 集')
    const beforePreview=mediaServer.fixture.detailRequests
    await by('video').last().hover()
    await until(async()=> (await by('episode-story').innerText())==='Story 2')
    assert.match(await by('feature').locator('.facts').innerText(),/29 分钟/)
    assert.match(await by('feature').locator('.facts').innerText(),/7\.2/)
    assert.equal(await by('video').last().getAttribute('aria-current'),'true')
    assert.equal(mediaServer.fixture.detailRequests,beforePreview)
    await by('video').first().focus()
    assert.equal(await by('episode-story').innerText(),'Story 1')
    await page.keyboard.press('ArrowRight')
    assert.match(await by('episode-title').innerText(),/Alpha/)
    assert.equal(await by('episode-story').innerText(),'Story 2')
    assert.equal(await by('player').count(),0)
    await page.keyboard.press('ArrowLeft')
    checks.push('episode-focus')
    await by('season').click()
    await by('season-season:show:season3').click()
    await until(async()=>await by('video').count()===1)
    assert.match(await by('video').first().innerText(),/Harbor/)
    const requests=mediaServer.fixture.directoryRequests
    await by('nav-back').click()
    assert.equal(await by('season').getAttribute('data-value'),'season:show:season1')
    await page.keyboard.press('Alt+ArrowRight')
    assert.equal(await by('season').getAttribute('data-value'),'season:show:season3')
    assert.equal(mediaServer.fixture.directoryRequests,requests)
    checks.push('season-history')
    await by('season').click()
    await by('season-season:show:season1').click()
    await until(async()=>await by('video').count()===2)
    await by('hero-play').click()
    await by('autoplay').waitFor()
    await until(async()=> (await snapshot()).loaded)
    stage='series-defaults'
    await by('tracks').click()
    await by('audio-tab').click()
    await by('audio-2').click()
    await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='audio' && track.selected && track.lang==='jpn'))
    await by('subtitle-tab').click()
    await by('playback-defaults').click()
    assert.equal(await by('preference-scope').getAttribute('data-value'),'series')
    await by('preferred-audio').click()
    await by('preferred-audio-follow').click()
    await by('preferred-speed').click()
    await by('preferred-speed-1.25').click()
    await by('preferred-sub').click()
    await by('preferred-sub-en').click()
    await by('defaults-back').click()
    await by('subtitle-tab').waitFor()
    await page.keyboard.press('Escape')
    await until(async()=> (await snapshot()).speed===1.25)
    stage='sleep-at-end'
    await by('contents').click()
    await by('sleep').click()
    await by('sleep-end').click()
    await by('contents').click()
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await until(async()=> (await snapshot()).ended)
    await by('contents').click()
    await until(async()=>await by('sleep').getAttribute('data-value')==='off')
    await by('contents').click()
    await sleep(500)
    assert.equal(await by('up-next').count(),0)
    assert.equal(await by('autoplay').getAttribute('aria-pressed'),'true')
    checks.push('sleep-at-end')
    await by('toggle').click()
    await until(async()=>{
      const position=Number(await by('seek').inputValue())
      return position>0.25 && position<3
    })
    stage='series-autoplay'
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await checkNextHint()
    await by('cancel-next').click()
    await by('up-next').waitFor({state:'detached'})
    assert.equal(await by('autoplay').getAttribute('aria-pressed'),'true')
    await by('back').click()
    stage='next-episode-preload'
    const {playbackInfo,streams,reports}=mediaServer.fixture
    const requestsBefore=playbackInfo.length
    const streamsBefore=streams.length
    const reportsBefore=reports.length
    await by('hero-play').click()
    await until(async()=> (await snapshot()).loaded)
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await by('up-next').waitFor()
    await until(()=>playbackInfo.slice(requestsBefore).includes('/Items/ep2/PlaybackInfo'))
    assert(!streams.slice(streamsBefore).includes('/Videos/ep2/stream'))
    assert(!reports.slice(reportsBefore).some(event=>event.ItemId==='ep2'))
    await until(async()=> (await page.locator('.player header strong').innerText()).includes('Alpha'))
    stage='episode-checkpoint'
    await until(async()=>{
      const current=await snapshot()
      return current.loaded && !current.ended && current.position>0.4 && current.position<8
    })
    const inherited=await snapshot()
    assert.equal(playbackInfo.slice(requestsBefore).filter(path=>path==='/Items/ep2/PlaybackInfo').length,1)
    assert(streams.slice(streamsBefore).includes('/Videos/ep2/stream'))
    checks.push('next-episode-preload')
    assert.equal(inherited.speed,1.25)
    assert(inherited.tracks.some(track=>track.kind==='sub' && track.selected && track.lang==='eng'))
    assert(inherited.tracks.some(track=>track.kind==='audio' && track.selected && track.lang==='jpn'))
    checks.push('series-audio-profile')
    checks.push('series-defaults')
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:10}}))
    await until(async()=> (await snapshot()).position>=10)
    await sleep(400)
    await by('back').click()
    await by('nav-back').click()
    await by('folder').waitFor()
  })
  await verify('multi-source-reload',async()=>{
    await page.reload()
    await until(async()=>await by('source').count()===4)
    await by('folder').waitFor()
    await by('source-menu').click()
    await by('source').first().click()
    await by('video').waitFor()
    await by('favorite').waitFor()
  })
  await verify('cross-source-resume',async()=>{
    assert.equal(await by('finished').filter({hasText:'Zulu'}).count(),1)
    assert.equal(await by('continue').filter({hasText:'Zulu'}).count(),0)
    const saved=by('continue').filter({hasText:'Alpha'})
    assert.equal(await saved.count(),1)
    await saved.click()
    stage='cross-source-checkpoint'
    await until(async()=> (await snapshot()).position>=10 && !(await snapshot()).paused)
    assert.equal(await by('resume').count(),0)
    stage='cross-source-previous'
    await until(async()=>await page.getByRole('button',{name:'上一集'}).isEnabled())
    await by('contents').click()
    assert.equal(await by('queue-entry').count(),2)
    await by('queue-entry').filter({hasText:'Zulu'}).click()
    await until(async()=> (await page.locator('.player header strong').innerText()).includes('Zulu'))
    await until(async()=>{
      const current=await snapshot()
      return current.loaded && current.position>0.3 && current.position<8
    })
    await page.reload()
    await by('video').waitFor()
    assert.equal((await snapshot()).loaded,false)
    assert.equal(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')),false)
    stage='remove-checkpoint'
    await saved.waitFor()
    assert.equal(await saved.count(),1)
    await saved.locator('..').locator('.tile-info').click()
    stage='forget-progress'
    await by('forget-progress').click()
    await saved.waitFor({state:'detached'})
    stage='watch-history'
    await settings('general')
    await by('clear-history').click()
    await page.keyboard.press('Escape')
    assert.equal(await by('finished').filter({hasText:'Zulu'}).count(),1)
    await by('clear-history').click()
    await by('confirm-clear-history').click()
    await closeSettings()
    await until(async()=>await by('finished').count()===0 && await by('continue').count()===0)
    assert.equal(await by('favorite').count(),1)
    stage='remove-favorite'
    await by('pin').click()
    await by('favorite').waitFor({state:'detached'})
  })
  await verify('offline-search',async()=>{
    mediaServer.fixture.expired=true
    await page.keyboard.press('Control+k')
    await by('find-term').fill('WaveFlow')
    await by('find-hit').first().waitFor()
    assert.equal(await by('find-hit').count(),1)
    await by('find-term').fill('Zulu')
    await by('find-term').fill('Alpha')
    await until(async()=>await by('find-hit').count()===1 && (await by('find-hit').innerText()).includes('Alpha'))
    mediaServer.fixture.expired=false
    await by('find-term').press('Enter')
    await until(async()=> (await snapshot()).loaded)
    assert.match(await page.locator('.player header strong').innerText(),/Alpha/)
    await by('back').click()
    assert.match(await by('source-menu').innerText(),/Fixtures/)
  })
  await verify('remove',async()=>{
    await by('tab-favorites').hover()
    await assertSingleHighlight('.library-nav nav button,.library-nav nav .group')
    await by('search').fill('WaveFlow')
    await by('source-menu').click()
    const other=by('source').last()
    assert.equal(await other.getAttribute('aria-current'),null)
    const name=await other.getAttribute('title')
    await other.hover()
    await assertSingleHighlight('.source-entry,.source-entry button')
    await requestSourceRemoval(other)
    await page.keyboard.press('Escape')
    assert.equal(await by('source').count(),4)
    await by('source-menu').click()
    await requestSourceRemoval(other)
    await by('confirm-remove').click()
    await until(async()=>await by('source').count()===3)
    assert.equal(await by('source').filter({hasText:name}).count(),0)
    assert.match(await by('source-menu').innerText(),/Fixtures/)
    assert.equal(await by('search').inputValue(),'WaveFlow')
    checks.push('single-highlight','remove-inactive-source')
    for (let count=3;count>0;count--) {
      await by('source-menu').click()
      await requestSourceRemoval(page.locator('.source-entry [aria-current=true]'))
      await by('confirm-remove').click()
      await until(async()=>await by('source').count()===count-1)
    }
    assert.equal((await snapshot()).loaded,false)
  })
  await verify('dav-library',async()=>{
    const remote=mediaServer.fixture
    await add('dav','Archive',mediaServer.url+'/archive/')
    await by('folder').waitFor()
    const initial=remote.davFolders
    await by('mode').click()
    await by('start-scan').waitFor()
    assert.equal(remote.davFolders,initial)
    await page.keyboard.press('Escape')
    await by('folder').waitFor()
    await by('mode').click()
    remote.delayDav=true
    await by('start-scan').click()
    await until(()=>remote.releaseDav)
    assert.match(await by('dav-progress').innerText(),/1.*0/)
    await by('cancel-scan').click()
    remote.delayDav=false
    remote.releaseDav()
    await by('rescan').click()
    await by('start-scan').click()
    await by('episodes').click()
    await by('season').waitFor()
    assert.equal(remote.davVideos,0)
    assert.equal(await by('video').count(),2)
    const before=remote.davFolders
    stage='dav-library-cache'
    await page.reload()
    await by('episodes').waitFor()
    assert.equal(remote.davFolders,before)
    await by('source-menu').click()
    await by('refresh').click()
    await until(()=>remote.davFolders===before+2)
    await by('cancel-scan').waitFor({state:'detached'})
    await by('episodes').click()
    await by('season').click()
    await by('season-season:.local:03').click()
    await until(async()=>await by('video').count()===1)
    stage='dav-library-playback'
    await by('hero-play').click()
    await until(async()=> (await snapshot()).position>0.5)
    assert.match(await page.locator('.player header strong').innerText(),/S03E09/)
    assert(remote.davVideos>0)
    await by('back').click()
    await by('source-menu').click()
    await requestSourceRemoval(by('source'))
    await by('confirm-remove').click()
    await by('source').waitFor({state:'detached'})
  })
  await verify('local-seasons',async()=>{
    const folder=new URL('.local/series-fixture/',root)
    mkdirSync(folder,{recursive:true})
    for (const index of ['S01E01','S01E02','S03E09']) {
      copyFileSync(new URL('.local/fixture/WaveFlow%2001.mkv',root),new URL('WaveFlow.'+index+'.mkv',folder))
    }
    await add('local','Series',fileURLToPath(folder))
    await until(async()=>await by('video').count()===3)
    await by('mode').click()
    await by('episodes').click()
    await by('season').waitFor()
    await by('season').click()
    assert.equal(await by('season-menu').getByRole('option').count(),2)
    stage='season-menu-escape'
    await page.keyboard.press('Escape')
    await by('season-menu').waitFor({state:'detached'})
    await until(()=>by('season').evaluate(element=>document.activeElement===element))
    assert.equal(await by('video').count(),2)
    stage='season-menu-reopen'
    await by('season').click()
    await by('season-season:.local:03').click()
    await until(async()=>await by('video').count()===1)
    await by('hero-play').click()
    await until(async()=> (await snapshot()).position>0.5)
    assert.match(await page.locator('.player header strong').innerText(),/S03E09/)
    await by('autoplay').waitFor()
    await by('back').click()
    await by('nav-back').click()
    await by('nav-back').click()
    await by('episodes').waitFor()
    await by('source-menu').click()
    await requestSourceRemoval(by('source'))
    await by('confirm-remove').click()
    await by('source').waitFor({state:'detached'})
  })
  await verify('file-drop-events',playbackTools)
  await verify('subtitle-workspace',subtitleWorkspace)
  if (process.env.WAVEFLOW_4K==='1') {
    await verify('hevc-10bit',async()=>{
      const key=fileURLToPath(new URL('.local/4k.mkv',root))
      await page.evaluate(async key=>{
        await window.__TAURI_INTERNALS__.invoke('surface',{bounds:{left:10,top:10,width:960,height:540}})
        await window.__TAURI_INTERNALS__.invoke('play',{key,id:null})
      },key)
      const result=await until(async()=>{
        const state=await snapshot()
        return state.loaded && state.position>1 && state
      })
      assert.equal(result.width,3840)
      assert.equal(result.height,2160)
      assert.equal(result.codec,'hevc')
      assert(result.subtitleVisible)
      assert(result.tracks.some(track=>track.kind==='sub' && track.selected))
      assert.match(result.decoder,/d3d11va/)
      const samples=[]
      for(let index=0; index<30; index++){
        await sleep(250)
        samples.push(await snapshot())
      }
      const last=samples.at(-1)
      const deltas=samples.map(sample=>sample.avsync).filter(Number.isFinite).map(Math.abs)
      checks.push({codec:last.codec,decoder:last.decoder,maxAvMs:Math.round(Math.max(...deltas)*1000),dropped:last.dropped,decoderDropped:last.decoderDropped})
      assert(last.position>7)
      assert(deltas.length>10 && Math.max(...deltas)<0.05)
      await page.evaluate(async()=>{
        await window.__TAURI_INTERNALS__.invoke('surface',{bounds:null})
        await window.__TAURI_INTERNALS__.invoke('control',{action:{type:'stop'}})
      })
    })
  }
  assert.deepEqual(errors,[])
}

try {
  await exercise()
  console.log(JSON.stringify({ok:true,checks}))
} catch (error) {
  process.exitCode=1
  if (page && !page.isClosed() && stage.startsWith('bounded-poster-')) {
    errors.push(await page.locator('[data-rail=unwatched]').evaluateAll(rails=>rails.map(rail=>({
      left:rail.scrollLeft,width:rail.clientWidth,total:rail.scrollWidth,count:rail.children.length,
      before:rail.style.getPropertyValue('--rail-before'),after:rail.style.getPropertyValue('--rail-after')
    }))))
  }
  if (stage==='adaptive-decode' && page && !page.isClosed()) {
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
