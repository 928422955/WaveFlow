import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { once } from 'node:events'
import { createReadStream, existsSync, mkdirSync, mkdtempSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { chromium } from 'playwright-core'
import { testPair } from './package.mjs'

/** 仅在回环地址分配端口，浏览器调试参数只传给本次隔离安装。 */
async function listen(server,port=0) {
  server.listen(port,'127.0.0.1')
  await once(server,'listening')
  return server.address().port
}

/** 在限定时间内等待真实窗口或安装状态，不把请求返回当作安装成功。 */
async function until(label,read,timeout=45000) {
  const end=Date.now()+timeout
  while (Date.now()<end) {
    const result=await read()
    if (result) {
      return result
    }
    await sleep(300)
  }
  throw new Error('Timeout: '+label)
}

/** 仅查询隔离应用的进程和文件版本，不操作用户播放器。 */
function installedStatus(exe) {
  const result=execFileSync(process.env.GITHUB_ACTIONS?'pwsh.exe':'powershell.exe',['-NoProfile','-NonInteractive','-Command',
    '$file=Get-Item -LiteralPath $env:WF_EXE -ErrorAction SilentlyContinue; $process=Get-Process -Name ([IO.Path]::GetFileNameWithoutExtension($env:WF_EXE)) -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $env:WF_EXE } | Select-Object -First 1; @{version=$file.VersionInfo.ProductVersion;pid=$process.Id}|ConvertTo-Json -Compress'
  ],{windowsHide:true,encoding:'utf8',env:{...process.env,WF_EXE:exe}})
  return JSON.parse(result)
}

/** 使用真实安装包、签名和 WebView2 走完整升级流程，测试数据及密钥不出临时目录。 */
async function exercise() {
  const folder=mkdtempSync(join(tmpdir(),'wf-updater-'))
  const slug='WFTest'+randomBytes(5).toString('hex')
  const installed=join(process.env.LOCALAPPDATA,slug)
  const exe=join(installed,slug+'.exe')
  const identifier='dev.waveflow.'+slug.toLowerCase()
  const profiles=[process.env.APPDATA,process.env.LOCALAPPDATA].map(base=>join(base,identifier))
  assert(!existsSync(installed) && profiles.every(path=>!existsSync(path)))
  const library=join(folder,'library')
  mkdirSync(library)
  let target
  let manifest
  let downloads=0
  let checks=0
  let corrupt=true
  let browser
  let child
  let didInstall=false
  const server=createServer((request,response)=>{
    if (request.url==='/latest.json' && manifest) {
      checks++
      response.writeHead(200,{'Content-Type':'application/json','Cache-Control':'no-store'}).end(JSON.stringify(manifest))
      return
    }
    if (request.url==='/package.exe' && target) {
      downloads++
      if (corrupt) {
        response.end('invalid package')
        return
      }
      response.writeHead(200,{'Content-Length':statSync(target.exe).size})
      createReadStream(target.exe).pipe(response)
      return
    }
    response.writeHead(404).end()
  })
  const port=await listen(server)
  const socket=createServer()
  const debug=await listen(socket)
  socket.close()
  const address='http://127.0.0.1:'+debug
  const connect=async()=>{
    await until('WebView2',()=>fetch(address+'/json/version').then(response=>response.ok).catch(()=>false))
    browser=await chromium.connectOverCDP(address)
    const page=await until('library',()=>browser.contexts().flatMap(context=>context.pages()).find(tab=>tab.url().startsWith('http://tauri.localhost') || tab.url().startsWith('https://tauri.localhost')))
    await page.getByTestId('settings').waitFor()
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('plugin:window|set_position',{label:'main',value:{Physical:{x:-16000,y:-16000}}}))
    return page
  }
  const start=async()=>{
    child=spawn(exe,[],{windowsHide:true,stdio:'ignore'})
    return connect()
  }
  const stop=async page=>{
    await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('plugin:window|close',{label:'main'})).catch(()=>{})
    await until('closed',()=>!installedStatus(exe).pid)
    await browser.close().catch(()=>{})
    await sleep(700)
  }
  try {
    const [old,newer]=testPair(folder,port,slug,debug)
    target=newer
    manifest={version:newer.version,notes:'Test update',platforms:{'windows-x86_64':{url:'http://127.0.0.1:'+port+'/package.exe',signature:newer.signature}}}
    execFileSync(old.exe,['/S','/NS'],{windowsHide:true,timeout:120000})
    didInstall=true
    assert.equal(installedStatus(exe).version,old.version)
    assert.equal(statSync(join(installed,'libmpv-2.dll')).size,statSync(new URL('../../../.local/libmpv-2.dll',import.meta.url)).size)
    let page=await start()
    const by=name=>page.getByTestId(name)
    /** 手动入口只在设置中，打开页面本身不检查。 */
    async function openUpdates() {
      assert.equal(await by('update-check').count(),0)
      await by('settings').click()
      await by('settings-updates').click()
      await by('update-check').waitFor()
    }
    await openUpdates()
    assert.equal(checks,0)
    await by('update-check').click()
    await until('bad signature blocked',async()=>await by('update-result').getAttribute('data-state',{timeout:10000})==='signature')
    assert.equal(await by('update-ready').count(),0)
    await page.keyboard.press('Escape')
    corrupt=false
    await page.evaluate(async endpoint=>{
      await window.__TAURI_INTERNALS__.invoke('add_source',{input:{name:'Test library',kind:'local',endpoint,username:'',password:''}})
      localStorage.removeItem('lastUpdateScan')
      localStorage.setItem('upgradeProbe','preserved')
    },library)
    await page.reload()
    await by('source-menu').waitFor()
    await by('update-ready').waitFor({timeout:60000})
    assert(!await by('update-dialog').isVisible())
    assert.equal(downloads,2)
    assert.equal(installedStatus(exe).version,old.version)
    await stop(page)
    page=await start()
    await by('update-ready').waitFor()
    assert.equal(downloads,2)
    assert.equal(checks,2)
    await by('update-ready').click()
    await by('update-later').click()
    assert.equal(installedStatus(exe).version,old.version)
    await openUpdates()
    await by('update-check').click()
    await until('manual refresh with cache',async()=>checks===3 && await by('update-check').isEnabled())
    assert.equal(downloads,2)
    await page.keyboard.press('Escape')
    const cached=join(process.env.LOCALAPPDATA,identifier,'updates','pending.bin')
    assert.equal(statSync(cached).size,statSync(target.exe).size)
    writeFileSync(cached,'damaged before recheck')
    await openUpdates()
    await by('update-check').click()
    await until('repair invalid cache',async()=>downloads===3 && await by('update-check').isEnabled())
    assert.equal(statSync(cached).size,statSync(target.exe).size)
    await page.keyboard.press('Escape')
    writeFileSync(cached,'damaged after download')
    await by('update-ready').click()
    await by('update-confirm').click()
    await by('update-error').waitFor()
    assert.equal(await by('update-error').getAttribute('data-state'),'signature')
    assert(!existsSync(cached))
    assert.equal(installedStatus(exe).version,old.version)
    await by('update-later').click()
    await openUpdates()
    await by('update-check').click()
    await by('settings-install').waitFor()
    await page.keyboard.press('Escape')
    assert.equal(downloads,4)
    const previous=child.pid
    await by('update-ready').click()
    await by('update-confirm').click({noWaitAfter:true}).catch(error=>{
      if (!page.isClosed()) {
        throw error
      }
    })
    const status=await until('new version automatically restarted',()=>{
      const state=installedStatus(exe)
      return state.version===newer.version && state.pid && state.pid!==previous && state
    },90000)
    await browser.close().catch(()=>{})
    page=await connect()
    assert.equal(installedStatus(exe).pid,status.pid)
    await by('source-menu').waitFor()
    assert.equal(await page.evaluate(()=>localStorage.getItem('upgradeProbe')),'preserved')
    await openUpdates()
    await by('update-check').click()
    await by('update-result').waitFor()
    assert.equal(await by('update-result').getAttribute('data-state'),'latest')
    assert.equal(downloads,4)
    assert.equal(checks,6)
    assert.equal(await by('update-ready').count(),0)
    await stop(page)
    console.log(JSON.stringify({from:old.version,to:newer.version,checks,downloads,invalidBlocked:true,autoDownload:true,cached:true,tamperBlocked:true,restarted:true,profilePreserved:true,manualCheck:true}))
  } finally {
    server.close()
    await browser?.close().catch(()=>{})
    if (didInstall) {
      const status=installedStatus(exe)
      if (status.pid) {
        process.kill(status.pid)
        await sleep(1000)
      }
      const uninstaller=join(installed,'uninstall.exe')
      if (existsSync(uninstaller)) {
        execFileSync(uninstaller,['/S'],{windowsHide:true,timeout:60000})
      }
    }
    for (const path of [...profiles,folder]) {
      rmSync(path,{force:true,recursive:true,maxRetries:5,retryDelay:500})
    }
  }
}

await exercise()
