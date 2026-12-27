import assert from 'node:assert/strict'
import { spawn, execFileSync } from 'node:child_process'
import { copyFileSync, mkdirSync, rmdirSync, rmSync, writeFileSync } from 'node:fs'
import { once } from 'node:events'
import { createServer as createSocket } from 'node:net'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { setTimeout as sleep } from 'node:timers/promises'
import { createServer } from 'vite'
import { chromium } from 'playwright-core'
import { startMediaServer } from './media-server.mjs'
import './fixture.mjs'

const root = new URL('../../../',import.meta.url)
const fixture = fileURLToPath(new URL('.local/fixture/',root))
const exe = resolve(process.env.CARGO_TARGET_DIR ?? fileURLToPath(new URL('target/',root)),'debug/waveflow.exe')
const webPort=Number(process.env.WAVEFLOW_TEST_PORT??1420)
const webOrigin='http://127.0.0.1:'+webPort
const checks = []
const errors = []
let app
let browser
let page
let vite
let mediaServer
let launchCopy
let subtitleFixture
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

/** 在本机选择空闲调试端口，不改全局 WebView2 设置。 */
async function freePort() {
  const socket=createSocket()
  socket.listen(0,'127.0.0.1')
  await once(socket,'listening')
  const port=socket.address().port
  await new Promise(resolve=>socket.close(resolve))
  return port
}

/** 只连接本次进程的 WebView2，页面环境从本地 Vite 加载。 */
async function launch() {
  const port=await freePort()
  vite=await createServer({
    root:process.env.WAVEFLOW_TEST_ROOT??process.cwd(),
    configFile:fileURLToPath(new URL('../vite.config.ts',import.meta.url)),
    cacheDir:fileURLToPath(new URL('.local/vite-'+webPort,root)),
    server:{host:'127.0.0.1',port:webPort,strictPort:true,watch:null,hmr:false},
    logLevel:'error'
  })
  await vite.listen()
  const args=[]
  if (!process.env.WAVEFLOW_BENCH_SWITCH && !process.env.WAVEFLOW_DESIGN && !process.env.WAVEFLOW_BENCH_LIBRARY && !process.env.WAVEFLOW_SOAK_SECONDS && !process.env.WAVEFLOW_NETWORK_ROUNDS) {
    launchCopy=fileURLToPath(new URL('.local/启动测试 '+process.pid+'-'+Date.now()+'.mkv',root))
    copyFileSync(fixture+'WaveFlow 01.mkv',launchCopy)
    args.push(launchCopy,fixture+'en.srt','https://example.invalid/test.mkv',fixture+'WaveFlow 01.mkv')
  }
  app=spawn(exe,args,{windowsHide:true,stdio:'ignore',env:{
    ...process.env,WAVEFLOW_E2E:'1',
    WEBVIEW2_USER_DATA_FOLDER:fileURLToPath(new URL('.local/e2e-webview-'+webPort,root)),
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
  await page.evaluate(()=>localStorage.clear())
  await page.reload()
  await by('add').waitFor()
}

/** 以独立于界面翻译的标记定位交互目标。 */
function by(id) {
  return page.getByTestId(id)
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
  assert.deepEqual(layout,{scrolls:true,fixed:true,below:true,right:true,fits:true})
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

/** 在同一个 WebView 内按帧计时，开片以时钟前进为准，返回需片库可交互。 */
async function benchmarkSwitch() {
  await add('local','Switch',fixture)
  await by('video').first().waitFor()
  const samples=[]
  for (let round=0;round<11;round++) {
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
  }
  const warm=samples.slice(1)
  const percentile=(column,ratio)=>warm.map(row=>row[column]).sort((left,right)=>left-right)[Math.ceil(warm.length*ratio)-1]
  checks.push({first:samples[0],warm,p50:[percentile(0,.5),percentile(1,.5)],p95:[percentile(0,.95),percentile(1,.95)]})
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
  stage='layout-open'
  await dropEvent('enter',[fixture+'WaveFlow 01.mkv'])
  await by('drop-hint').waitFor()
  await dropEvent('drop',[fixture+'WaveFlow 01.mkv'])
  await until(async()=> (await snapshot()).loaded)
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
  await page.locator('.track-tabs .liquid-glass').waitFor()
  const view=await page.context().newCDPSession(page)
  for (const [width,height] of [[860,580],[2560,1440]]) {
    await view.send('Emulation.setDeviceMetricsOverride',{width,height,deviceScaleFactor:1,mobile:false})
    for (const selector of ['.track-scroll','.sub-results']) {
      if (selector==='.sub-results') {
        await by('find-subs').click()
        await by('sub-result').first().waitFor()
        assert.equal(await by('sub-result').count(),24)
        assert.match(await by('sub-result').first().innerText(),/字幕侠/)
        await by('sub-language').click()
        await by('sub-language-ja').click()
        await by('no-language').waitFor()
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
          pinned:top===heading.getBoundingClientRect().top && bottom===actions.getBoundingClientRect().bottom,
          bounded:rect.height<=440.5 && rect.bottom<=document.querySelector('.player footer').getBoundingClientRect().top && rect.top>=60,
          opaque:getComputedStyle(panel).backgroundColor.startsWith('rgb(')
        }
      })
      assert.deepEqual(layout,{scrollable:true,pinned:true,bounded:true,opaque:true})
      if (selector==='.sub-results') {
        await by('back-subs').click()
        await by('subtitle-tab').waitFor()
      }
    }
  }
  await view.send('Emulation.clearDeviceMetricsOverride')
  await view.detach()
  await by('find-subs').click()
  stage='layout-apply'
  await by('sub-result').filter({hasText:'123.srt'}).click()
  await until(async()=> (await snapshot()).tracks.length===20)
  await by('back').click()
  await page.evaluate(()=>localStorage.removeItem('subtitleDirectory'))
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

/** 使用一万条分页模拟记录验证首屏挂载预算和尾部精确搜索。 */
async function libraryBench() {
  mediaServer=await startMediaServer()
  const started=performance.now()
  await add('fn','Large',mediaServer.url+'/')
  await by('video').first().waitFor({timeout:30000})
  const readyMs=Math.round(performance.now()-started)
  const mounted=await by('video').count()
  assert(mounted>0 && mounted<=24)
  const count=await page.locator('.shelf:has([data-rail=unwatched]) h2 small').innerText()
  assert.equal(count.trim(),'10000')
  stage='rail-history'
  const requests=mediaServer.fixture.directoryRequests
  const rail=page.locator('[data-rail=unwatched]')
  const shortcuts=page.locator('[data-rail=shortcuts]')
  await shortcuts.evaluate(element=>element.scrollLeft=element.scrollWidth)
  const shortcutOffset=await shortcuts.evaluate(element=>element.scrollLeft)
  assert(shortcutOffset>0)
  await rail.evaluate(element=>element.scrollLeft=element.clientWidth)
  const left=await rail.evaluate(element=>element.scrollLeft)
  assert(left>0)
  await by('tab-movies').click()
  const viewport=page.locator('.cinema')
  await by('video').nth(24).focus()
  const top=await viewport.evaluate(element=>element.scrollTop)
  assert(top>0)
  await page.keyboard.press('Enter')
  await by('movie-detail').waitFor()
  await by('nav-back').click()
  await until(async()=>Math.abs(await viewport.evaluate(element=>element.scrollTop)-top)<2)
  await by('nav-back').click()
  await until(async()=>Math.abs(await rail.evaluate(element=>element.scrollLeft)-left)<2)
  assert(Math.abs(await shortcuts.evaluate(element=>element.scrollLeft)-shortcutOffset)<2)
  await by('nav-forward').click()
  await until(async()=>Math.abs(await viewport.evaluate(element=>element.scrollTop)-top)<2)
  assert.equal(requests,mediaServer.fixture.directoryRequests)
  await by('tab-home').click()
  assert.equal(await by('nav-forward').count(),0)
  checks.push('two-axis-history')
  const searchMs=await page.evaluate(async()=>{
    const input=document.querySelector('[data-testid=search]')
    const before=performance.now()
    input.value='Film 9999'
    input.dispatchEvent(new Event('input',{bubbles:true}))
    await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))
    return Math.round(performance.now()-before)
  })
  assert.equal(await by('video').count(),1)
  assert.match(await by('video').innerText(),/Film 9999/)
  await by('video').click()
  await by('movie-detail').waitFor()
  await page.keyboard.press('Escape')
  assert.equal(await by('search').inputValue(),'Film 9999')
  const globalStart=performance.now()
  stage='global-query'
  await by('find-all').click()
  assert.equal(await by('find-term').inputValue(),'Film 9999')
  await by('find-hit').waitFor()
  const globalMs=Math.round(performance.now()-globalStart)
  assert.match(await by('find-hit').innerText(),/Film 9999/)
  stage='global-dismiss'
  await page.keyboard.press('Escape')
  await page.locator('dialog.finder').waitFor({state:'hidden'})
  const result={total:10000,mounted,readyMs,searchMs,globalMs}
  checks.push(result)
  writeFileSync(new URL('.local/library-bench.json',root),JSON.stringify(result))
  stage='global-remove'
  await by('source-menu').click()
  await requestSourceRemoval(by('source'))
  await by('confirm-remove').click()
  await by('source').waitFor({state:'detached'})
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
    await add('http','Network',mediaServer.url+'/network.mkv')
    await by('video').click()
    await until(async()=> (await snapshot()).position>0.5)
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
  await by('video').last().click()
  await until(async()=> (await snapshot()).position>0.1)
  assert.equal((await snapshot()).tracks.filter(track=>track.kind==='sub').length,0)
  stage='community-auto-apply'
  await by('tracks').click()
  await by('sub-style').click()
  assert.equal(await by('auto-subs').isChecked(),false)
  await by('auto-subs').check()
  await page.keyboard.press('Escape')
  await page.keyboard.press('Escape')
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
  await page.keyboard.press('Shift')
  await by('contents').click()
  await by('community-markers').check()
  await by('contents').click()
  await by('contents-panel').waitFor({state:'detached'})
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
    ['暗黑 S02E03','[title*="简体中德ASS"][title$="Dark.S02E03.WEBDL.FIX字幕侠.ass"]','字幕侠',85],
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
  assert.equal(await page.locator('.protocols button').count(),6)
  await page.keyboard.press('Escape')
  for (const kind of ['emby','jellyfin']) {
    stage=kind+'-connect'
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
    await by('quick-play').click()
    await until(async()=> (await snapshot()).position>0.2)
    stage=kind+'-system-media'
    await until(async()=>await by('player').getAttribute('data-system-media')==='true',3000)
    stage=kind+'-skip'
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
    await by('mini-window').click()
    await until(()=>page.evaluate(()=>innerWidth<=500 && innerHeight<=300))
    await until(async()=>await by('mini-window').isEnabled())
    assert(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('plugin:window|is_always_on_top',{label:'main'})))
    assert.equal(await by('player').getAttribute('data-mini'),'true')
    await by('seek').hover()
    await assertTransportLayout()
    assert.equal(await by('preview-frame').count(),0)
    await page.keyboard.press('Escape')
    await until(async()=>await by('player').getAttribute('data-mini')==='false')
    assert.deepEqual(await page.evaluate(()=>[innerWidth,innerHeight]),size)
    assert(Math.abs((await snapshot()).position-before)<0.04)
    checks.push(kind+'-mini-restore')
    stage=kind+'-dual-subs'
    await by('tracks').click()
    stage=kind+'-audio-device'
    await by('audio-tab').click()
    assert.equal(await by('audio-device').getAttribute('data-value'),'auto')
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
    assert.equal(await by('community-markers').isChecked(),false)
    await page.keyboard.press('Escape')
    await by('back').click()
    await until(()=>mediaServer.fixture.reports.slice(start).some(report=>report.path.endsWith('Stopped') && report.PositionTicks>100000000))
    stage=kind+'-next-season'
    await by('folder').click()
    await by('video').last().click()
    await until(async()=> (await snapshot()).loaded && (await page.locator('.player header strong').innerText()).includes('Alpha'))
    await by('contents').click()
    await by('queue-entry').filter({hasText:'Horizon'}).waitFor()
    await page.keyboard.press('Escape')
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await checkNextHint()
    await by('up-next').getByRole('button').first().click()
    await until(async()=> (await snapshot()).loaded && (await page.locator('.player header strong').innerText()).includes('Horizon'))
    await by('back').click()
    await by('season').waitFor()
    assert.equal(await by('season').getAttribute('data-value'),'season:show:season1')
    checks.push(kind+'-session-segments-season')
  }
}

/** 真实点击、移动进度、切换音轨与字幕，按引擎状态等待。 */
async function exercise() {
  await verify('launch',launch)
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
  if (process.env.WAVEFLOW_QUALITY==='1') {
    stage='quality-original'
    mediaServer=await startMediaServer()
    await add('fn','Cinema',mediaServer.url+'/')
    await by('quick-play').click()
    await until(async()=> (await snapshot()).position>0.3)
    await by('toggle').click()
    await until(async()=> (await snapshot()).paused)
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:12}}))
    await until(async()=>Math.abs(Number(await by('seek').inputValue())-12)<0.15)
    for (const [choice,height] of [['360p:600000',360],['360p:900000',360],['direct',720]]) {
      stage='quality-'+choice
      await by('picture').click()
      await by('quality').click()
      await by('quality-'+choice).click()
      if (choice==='360p:900000') {
        await by('quality-rejected').waitFor()
        assert.equal(mediaServer.fixture.selectedBitrate,900000)
        assert.equal(await by('quality').getAttribute('data-value'),'360p:600000')
        assert(!mediaServer.fixture.stoppedTranscode)
        await page.keyboard.press('Escape')
        await by('picture-panel').waitFor({state:'detached'})
      } else {
        stage='quality-reload-'+choice
        await until(async()=>await by('toggle').isEnabled() && await by('picture-panel').count()===0 &&
          (choice==='direct'?mediaServer.fixture.stoppedTranscode:mediaServer.fixture.selectedBitrate===Number(choice.split(':')[1])))
      }
      stage='quality-'+choice
      await until(async()=>{
        const state=await snapshot()
        return state.loaded && state.paused && !state.seeking && state.height===height && Math.abs(state.position-12)<0.25
      })
      if (choice==='360p:600000') {
        const details=await signal()
        assert(details.network && details.transcoding)
        await by('toggle').click()
        await until(()=>mediaServer.fixture.reports.some(report=>report.PlayMethod==='Transcode'))
        await by('toggle').click()
        await until(async()=> (await snapshot()).paused)
        await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:12}}))
        await until(async()=>Math.abs(Number(await by('seek').inputValue())-12)<0.15)
      }
      checks.push(stage)
    }
    stage='quality-authorization'
    mediaServer.fixture.qualityDenied=true
    await by('picture').click()
    await by('quality-denied').waitFor()
    assert.equal(await by('quality').count(),0)
    assert.equal((await snapshot()).height,720)
    await page.keyboard.press('Escape')
    await by('back').click()
    assert(mediaServer.fixture.stoppedTranscode)
    checks.push(stage)
    return
  }
  if (process.env.WAVEFLOW_OFFLINE==='1') {
    mediaServer=await startMediaServer()
    await add('fn','Offline',mediaServer.url+'/')
    await by('video').waitFor()
    await until(()=>by('video').locator('img').first().evaluate(image=>image.naturalWidth>0))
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
    await by('locale').click()
    await by('locale-zh-TW').click()
    await page.reload()
    await by('add').waitFor()
    assert.equal(await by('add').getAttribute('aria-label'),'新增媒體來源')
    await by('locale').click()
    await by('locale-en').click()
    assert.equal(await by('add').getAttribute('aria-label'),'Add source')
    await by('locale').click()
    await by('locale-zh-CN').click()
    assert.equal(await by('add').getAttribute('aria-label'),'添加媒体源')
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
    await by('player').hover({position:{x:220,y:180}})
    await by('toggle').waitFor({state:'hidden',timeout:6000})
    await until(async()=> (await snapshot()).subInset===0)
    assert(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('surface_visible')))
    await page.keyboard.press('Shift')
    await by('toggle').waitFor()
    assert.equal(await by('player').getAttribute('data-immersive'),'false')
    await until(async()=> (await snapshot()).subInset>0)
  })
  await verify('fullscreen-keyboard',async()=>{
    await by('fullscreen').click()
    await until(async()=>await by('player').getAttribute('data-fullscreen')==='true')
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
    await page.keyboard.press('z')
    await until(async()=> (await snapshot()).subDelay===-0.1)
    await page.keyboard.press('x')
    await until(async()=> (await snapshot()).subDelay===0)
    await page.keyboard.press('s')
    assert.equal(await by('subtitle-visibility').count(),0)
    await until(async()=>await by('subtitle-0').getAttribute('aria-pressed')==='true')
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
        await by('video').waitFor()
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
        assert.equal(mediaServer.fixture.detailRequests,details)
        await by('nav-back').click()
        await by('nav-back').click()
        await by('folder').waitFor()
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
    mediaServer.fixture.delayPlayback=true
    await by('quick-play').click()
    await until(()=>mediaServer.fixture.releasePlayback)
    await by('buffering').waitFor()
    assert(await by('buffering').evaluate(element=>{
      const bounds=element.getBoundingClientRect()
      return Math.abs(bounds.left+bounds.width/2-innerWidth/2)<1 && Math.abs(bounds.top+bounds.height/2-innerHeight/2)<1 &&
        getComputedStyle(element).pointerEvents==='none' && !document.querySelector('.player header')?.textContent.includes('正在缓冲')
    }))
    checks.push('centered-loading')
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
    await by('detail-play').click()
    await by('sync-failed').waitFor()
    const restart=fixture.reports.filter(event=>event.path==='/Sessions/Playing').at(-1)
    assert(restart.PositionTicks>=89000000 && restart.PositionTicks<120000000)
    fixture.remoteDate=undefined
    checks.push('fn-other-device')
    assert.equal(await by('conflict').count(),0)
    assert.equal(await by('resume').count(),0)
    assert(!(await snapshot()).paused)
    await by('back').click()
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
    assert.match(await by('feature').locator('.credits').innerText(),/7\.2/)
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
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await checkNextHint()
    await by('cancel-next').click()
    await by('up-next').waitFor({state:'detached'})
    assert.equal(await by('autoplay').getAttribute('aria-pressed'),'true')
    await by('back').click()
    await by('hero-play').click()
    await until(async()=> (await snapshot()).loaded)
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:29.3}}))
    await by('up-next').waitFor()
    await until(async()=> (await page.locator('.player header strong').innerText()).includes('Alpha'))
    stage='episode-checkpoint'
    await until(async()=>{
      const current=await snapshot()
      return current.loaded && !current.ended && current.position>0.4 && current.position<8
    })
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('control',{action:{type:'seek',value:10}}))
    await until(async()=> (await snapshot()).position>=10)
    await sleep(400)
    await by('back').click()
    await by('up').click()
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
    await by('source-menu').click()
    await by('clear-history').click()
    await page.keyboard.press('Escape')
    assert.equal(await by('finished').filter({hasText:'Zulu'}).count(),1)
    await by('source-menu').click()
    await by('clear-history').click()
    await by('confirm-clear-history').click()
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
    await by('up').click()
    await by('episodes').waitFor()
    await by('source-menu').click()
    await requestSourceRemoval(by('source'))
    await by('confirm-remove').click()
    await by('source').waitFor({state:'detached'})
  })
  await verify('file-drop-events',async()=>{
    const files=['S01E01','S03E09'].map(episode=>fileURLToPath(new URL('.local/series-fixture/WaveFlow.'+episode+'.mkv',root)))
    await dropEvent('enter',files)
    await by('drop-hint').waitFor()
    await dropEvent('drop',files)
    await until(async()=> (await snapshot()).position>0.5)
    await dropEvent('drop',[fileURLToPath(new URL('.local/fixture/en.srt',root))])
    await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.id===3 && track.selected))
    await by('contents').click()
    assert.equal(await by('queue-entry').count(),2)
    await by('queue-entry').last().click()
    await until(async()=> (await page.locator('.player header strong').innerText()).includes('S03E09'))
    await until(async()=>{
      const state=await snapshot()
      return state.loaded && state.tracks.length===4
    })
    await by('back').click()
    assert.equal(await by('source').count(),0)
  })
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
  if (page && !page.isClosed() && (stage==='pause-seek-tracks' || stage.startsWith('select-'))) {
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
  console.error(JSON.stringify({ok:false,stage,checks,errors,assertion,reason:error.message.split('\n')[0]}))
} finally {
  mediaServer?.close()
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
}
