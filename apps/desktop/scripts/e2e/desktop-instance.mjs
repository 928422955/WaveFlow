import { assert, app, by, checks, exe, execFileSync, fixture, page, resolve, sandbox, snapshot, until } from './runtime.mjs'

export async function verifyInstance() {
  const clip='实测 视频 1.mp4'
  const original=resolve(process.env.WINDIR,'SystemApps','Microsoft.Windows.CloudExperienceHost_cw5n1h2txyewy','media','oobe-intro.mp4')
  execFileSync('ffmpeg',['-v','error','-i',original,'-map','0:v:0','-c:v','copy','-an',resolve(sandbox,clip)],{windowsHide:true})
  const options={
    cwd:sandbox,windowsHide:true,timeout:12000,
    env:{...process.env,WAVEFLOW_E2E:'1',TMP:sandbox,TEMP:sandbox,WEBVIEW2_USER_DATA_FOLDER:resolve(sandbox,'secondary')}
  }
  await page.evaluate(()=>localStorage.setItem('mute','true'))
  await by('settings').click()
  await by('settings-page').waitFor()
  execFileSync(exe,[clip,clip,resolve(fixture,'en.srt'),resolve(fixture,'WaveFlow 01.mkv')],options)
  await by('settings-page').waitFor({state:'detached'})
  await by('player').waitFor()
  const video=await until(async()=>{
    const state=await snapshot()
    return state.loaded && state.frameReady && state.position>0.2 && state
  })
  assert.equal(app.exitCode,null)
  assert.deepEqual([video.width,video.height],[4500,3000])
  await by('contents').click()
  assert.equal(await by('queue-entry').count(),2)
  assert.deepEqual(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('startup_files')),[])
  checks.push({width:video.width,height:video.height,decoder:video.decoder,renderer:video.renderer})
  execFileSync(exe,[resolve(fixture,'WaveFlow 01.mkv')],options)
  await until(async()=>{
    const state=await snapshot()
    return state.loaded && state.frameReady && state.width>0 && state.width!==video.width && state.position>0
  })
  assert.equal(app.exitCode,null)
  await by('back').click()
  await by('add').waitFor()
}
