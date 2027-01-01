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
import { startMediaServer } from '../media-server.mjs'
import { bufferBenchmark, makeBenchmarkFilm } from '../buffer-benchmark.mjs'
import { playbackPerformance } from '../playback-perf.mjs'
import { localFirst, largeHome, coldHome } from '../local-first.mjs'
import { subtitleServer, verifyFiltering } from '../subtitle-filtering.mjs'
import { recordLibrarySample } from '../library-metrics.mjs'
import '../fixture.mjs'

export { assert, spawn, execFileSync, copyFileSync, linkSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync, rmSync, writeFileSync, rm, once, createSocket, basename, dirname, resolve, fileURLToPath, sleep, createServer, serveBuild, chromium, startMediaServer, bufferBenchmark, makeBenchmarkFilm, playbackPerformance, localFirst, largeHome, coldHome, subtitleServer, verifyFiltering, recordLibrarySample }

export const root = new URL('../../../../',import.meta.url)
export const fixture = fileURLToPath(new URL('.local/fixture/',root))
export const testRoot=realpathSync(fileURLToPath(new URL('.local/',root)))
export const sandbox=mkdtempSync(resolve(testRoot,'desktop-session-'))
export const exe = resolve(process.env.CARGO_TARGET_DIR ?? fileURLToPath(new URL('target/',root)),'debug/waveflow.exe')
export const webPort=Number(process.env.WAVEFLOW_TEST_PORT??1420)
export const webOrigin='http://127.0.0.1:'+webPort
export const checks = []
export const errors = []
export const chosenPicture=fileURLToPath(new URL('.local/discovery-art-'+process.pid+'-'+Date.now()+'.jpg',root))
export let app
export let browser
export let page
export let vite
export let mediaServer
export let launchCopy
export let subtitleFixture
export let subtitleMock
export let stage='setup'
/** 限制轮询时间，失败只报告阶段名称，不输出用户媒体路径或凭据。 */
export async function until(read, timeout=15000) {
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
export function syncWarnings(reason) {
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
export async function expectSilentSync(reason,before) {
  await until(()=>syncWarnings(reason)>before)
  assert.equal(syncWarnings(reason),before+1)
  assert.equal(await by('sync-failed').count(),0)
  assert(!(await snapshot()).paused)
}

/** 在本机选择空闲调试端口，不改全局 WebView2 设置。 */
export async function freePort() {
  const socket=createSocket()
  socket.listen(0,'127.0.0.1')
  await once(socket,'listening')
  const port=socket.address().port
  await new Promise(resolve=>socket.close(resolve))
  return port
}

/** 分包采样直接服务本次构建的静态文件，不开启 HMR 或重编译模块。 */
export async function startRenderer() {
  const source=process.env.WAVEFLOW_TEST_ROOT??process.cwd()
  const server={host:'127.0.0.1',port:webPort,strictPort:true}
  if (process.env.WAVEFLOW_BENCH_BUILT==='1') {
    assert(process.env.WAVEFLOW_TEST_ROOT && process.env.WAVEFLOW_BENCH_SERIES)
    return serveBuild({configFile:false,root:source,build:{outDir:source},preview:server,logLevel:'error'})
  }
  const dev=await createServer({
    root:source,
    resolve:{alias:{'@':resolve(source,'src')}},
    configFile:fileURLToPath(new URL('../../vite.config.ts',import.meta.url)),
    cacheDir:fileURLToPath(new URL('.local/vite-'+webPort,root)),
    server:{...server,watch:null,hmr:false},
    logLevel:'error'
  })
  await dev.listen()
  return dev
}

/** 只连接本次进程的 WebView2，页面环境从本地 Vite 加载。 */
export async function launch(restart=false) {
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
      const { verifyContextMenu } = await import('./ecosystem.mjs')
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
export async function restartLibrary() {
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
export function by(id) {
  return page.getByTestId(id)
}

/** 核对实际提示文本、左上角边界和点击穿透，不依赖截图或固定窗口尺寸。 */
export async function expectNotice(pattern) {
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
export async function settings(section) {
  await by('sidebar').waitFor({state:'attached'})
  assert.equal(await by('sidebar').getByTestId('settings').count(),1)
  assert.equal(await page.locator('.topbar [data-testid=settings]').count(),0)
  await by('settings').click()
  await by('settings-'+section).click()
  await until(async()=>await by('settings-'+section).getAttribute('aria-current')==='page')
}

/** 等过渡结束再操作片库，避免误点仍在退出的页面。 */
export async function closeSettings() {
  await by('settings-close').click()
  await by('settings-page').waitFor({state:'detached'})
}

/** 故意压低浮层高度，验证滚动条只占用正文右侧，标题和操作按钮固定不动。 */
export async function verifyPanelScroll(panel,selector) {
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
export async function assertSingleHighlight(selector) {
  const count=await page.locator(selector).evaluateAll(elements=>elements.filter(element=>
    element.getClientRects().length && getComputedStyle(element).backgroundColor!=='rgba(0, 0, 0, 0)'
  ).length)
  assert.equal(count,1,selector)
}

/** 移除入口只在指定行上操作，悬停期间不能切换当前源。 */
export async function requestSourceRemoval(source) {
  const current=await by('source-menu').innerText()
  await source.hover()
  const row=source.locator('..')
  await row.getByTestId('remove').click()
  await by('confirm-remove').waitFor()
  assert.equal(await by('source-menu').innerText(),current)
  assert((await page.locator('#remove-title').innerText()).endsWith(await source.getAttribute('title')))
}

/** 检查悬停和拖动时的真实边界，文字与缩略图均不能压住控制栏。 */
export async function assertTransportLayout() {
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
export async function dropEvent(type,paths) {
  await page.evaluate(({type,paths})=>window.__TAURI_INTERNALS__.invoke('plugin:event|emit_to',{
    target:{kind:'Webview',label:'main'},event:'tauri://drag-'+type,payload:{paths,position:{x:40,y:40}}
  }),{type,paths})
}

/** 只取本次测试程序的原生合成窗口，不捕获桌面或其他应用。 */
export function captureWindow(output) {
  const handle=execFileSync('powershell.exe',['-NoProfile','-Command','(Get-Process -Id '+app.pid+').MainWindowHandle.ToInt64()'],{encoding:'utf8',windowsHide:true}).trim()
  assert(/^[1-9][0-9]*$/.test(handle))
  return execFileSync('ffmpeg',['-v','error','-y','-filter_complex','gfxcapture=hwnd='+handle+':capture_cursor=0,hwdownload,format=bgra','-frames:v','1',...output],{windowsHide:true,timeout:7000})
}

/** 只对已知的彩条片验证合成，采样颜色而非保存桌面，防止正常解码却被不透明窗口挡住。 */
export async function verifyComposite() {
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
export async function preview(name) {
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
export async function snapshot() {
  return page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('snapshot'))
}

/** 按需读取实际音频、画面及色彩管线，不在常规快照追加采集成本。 */
export async function signal() {
  return page.evaluate(async()=> (await window.__TAURI_INTERNALS__.invoke('snapshot',{details:true})).signal)
}

/** 当前阶段通过后才追加机器可读的结果。 */
export async function verify(name,run) {
  stage=name
  await run()
  checks.push(name)
}

/** 选择来源类型并提交本地测试配置。 */
export async function add(kind,name,endpoint) {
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
export async function playbackResources(session,round) {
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
export function verifyPlaybackResources(samples) {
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
export async function benchmarkSwitch() {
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

export function setStage(value) {
  stage = value
}

export function setMediaServer(value) {
  mediaServer = value
}

export function setSubtitleFixture(value) {
  subtitleFixture = value
}
