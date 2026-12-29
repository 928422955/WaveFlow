import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { copyFileSync, existsSync, mkdirSync, readdirSync, readFileSync, renameSync, unlinkSync, writeFileSync } from 'node:fs'
import { basename, dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { releaseNotes, upgradeBaseline } from './release-version.mjs'

const desktop=fileURLToPath(new URL('..',import.meta.url))
const root=fileURLToPath(new URL('../../../',import.meta.url))
const config=JSON.parse(readFileSync(join(desktop,'src-tauri/tauri.conf.json'),'utf8'))
const cli=join(desktop,'node_modules/@tauri-apps/cli/tauri.js')
const production=process.argv[2]==='release'
const output=join(root,'.local','release')
const options={cwd:desktop,windowsHide:true,stdio:'inherit'}
const bundle=join(process.env.CARGO_TARGET_DIR??join(root,'target'),'release','bundle','nsis')

/** 使用相同的生产打包命令；测试版仅覆盖名称、标识、版本与独立回环更新配置。 */
export function buildInstaller(folder,overrides={},signingKey=process.env.TAURI_SIGNING_PRIVATE_KEY) {
  if (!signingKey?.trim()) {
    throw new Error('Missing updater signing key')
  }
  mkdirSync(folder,{recursive:true})
  const version=overrides.version??config.version
  const name=overrides.productName??config.productName
  const args=[cli,'build','--ci','--bundles','nsis']
  if (Object.keys(overrides).length) {
    const file=join(folder,'test-config.json')
    writeFileSync(file,JSON.stringify(overrides))
    args.push('--config',file)
  }
  execFileSync(process.execPath,[...args,'--','--locked'],{
    ...options,env:{...process.env,TAURI_SIGNING_PRIVATE_KEY:signingKey.trim()}
  })
  const filename=name+'_'+version+'_x64-setup.exe'
  const source=join(bundle,filename)
  const exe=join(folder,filename)
  copyFileSync(source,exe)
  copyFileSync(source+'.sig',exe+'.sig')
  const signature=readFileSync(exe+'.sig','utf8').trim()
  assert(Buffer.from(signature,'base64').toString().split('\n').some(line=>line.startsWith('trusted comment:') && line.trim().endsWith('\tversion:'+version)))
  return {exe,filename,signature,version}
}

/** 测试密钥生命周期限于临时目录；测试包不信任正式密钥，也不访问正式发布源。 */
export function testPair(folder,port,slug,debugPort) {
  const key=join(folder,'test.key')
  execFileSync(process.execPath,[cli,'signer','generate','--ci','-w',key],{...options,stdio:'ignore'})
  const pubkey=readFileSync(key+'.pub','utf8').trim()
  const secret=readFileSync(key,'utf8').trim()
  const origin='http://127.0.0.1:'+port
  const additionalBrowserArgs='--remote-debugging-address=127.0.0.1 --remote-debugging-port='+debugPort+' --disable-background-timer-throttling'
  const build=version=>buildInstaller(join(folder,version),{
    productName:slug,mainBinaryName:slug,identifier:'dev.waveflow.'+slug.toLowerCase(),version,
    app:{windows:config.app.windows.map(window=>({...window,additionalBrowserArgs}))},
    plugins:{updater:{pubkey,endpoints:[origin+'/latest.json'],dangerousInsecureTransportProtocol:true}}
  },secret)
  const previous=upgradeBaseline(config.version,process.env.WAVEFLOW_PREVIOUS_TAG)
  return [build(previous),build(config.version)]
}

/** 正式构建只信任仓库配置和精确版本标签，清单与校验值来自同一份安装包。 */
function release() {
  const tag='v'+config.version
  assert.equal(process.env.GITHUB_REF_NAME??tag,tag)
  assert.equal(config.plugins.updater.requireSignedVersion,true)
  assert.equal(config.plugins.updater.dangerousInsecureTransportProtocol,undefined)
  assert(config.app.windows.every(window=>!window.additionalBrowserArgs?.includes('remote-debugging')))
  assert.equal(config.plugins.updater.endpoints.length,1)
  assert.equal(config.plugins.updater.endpoints[0],'https://github.com/928422955/WaveFlow/releases/latest/download/latest.json')
  const {filename,signature,version,exe}=buildInstaller(output)
  const notes=releaseNotes(readFileSync(join(root,'CHANGELOG.md'),'utf8'),version)
  assert(notes,'Missing release notes for '+tag)
  const url='https://github.com/928422955/WaveFlow/releases/download/'+tag+'/'+filename
  const manifest={version,notes,pub_date:new Date().toISOString(),platforms:{'windows-x86_64':{url,signature}}}
  writeFileSync(join(output,'latest.json'),JSON.stringify(manifest,null,2)+'\n')
  writeFileSync(join(output,'notes.md'),notes+'\n')
  const digest=createHash('sha256').update(readFileSync(exe)).digest('hex')
  writeFileSync(join(output,'SHA256SUMS'),digest+'  '+filename+'\n')
}

/** 仅清理本工具留下的旧映像；多版同时运行时分别保留仍被占用的文件。 */
function reserveBackup(target) {
  const prefix=basename(target)+'.previous'
  const folder=dirname(target)
  for (const entry of readdirSync(folder,{withFileTypes:true})) {
    if (!entry.isFile() || !entry.name.startsWith(prefix) || !/^(?:\.\d+)?$/.test(entry.name.slice(prefix.length))) {
      continue
    }
    try {
      unlinkSync(join(folder,entry.name))
    } catch (error) {
      if (!['EPERM','EACCES','EBUSY'].includes(error.code)) {
        throw error
      }
    }
  }
  let previous=target+'.previous'
  let number=0
  while (existsSync(previous)) {
    previous=target+'.previous.'+(++number)
  }
  return previous
}

/** 校验后再替换试用文件。正在播放时只改名保留旧映像，下次打包再清理。 */
function replacePreview(source,target) {
  const previous=reserveBackup(target)
  const bytes=readFileSync(source)
  const installed=existsSync(target)
  if (installed && bytes.equals(readFileSync(target))) {
    return
  }
  const staged=target+'.new'
  copyFileSync(source,staged)
  assert(bytes.equals(readFileSync(staged)),'Incomplete preview copy')
  try {
    renameSync(staged,target)
    return
  } catch (error) {
    if (!installed || !['EPERM','EACCES','EBUSY'].includes(error.code)) {
      throw error
    }
  }
  renameSync(target,previous)
  try {
    renameSync(staged,target)
  } catch (error) {
    renameSync(previous,target)
    throw error
  }
}

/** 本地试用版复用同一入口，不依赖发行签名，不改已安装客户端。 */
function preview() {
  const folder=join(root,'.local','preview')
  const library='libmpv-2.dll'
  execFileSync(process.execPath,[cli,'build','--ci','--no-bundle','--','--locked'],options)
  mkdirSync(folder,{recursive:true})
  replacePreview(join(root,'.local',library),join(folder,library))
  const exe=join(folder,'WaveFlow.exe')
  replacePreview(join(process.env.CARGO_TARGET_DIR??join(root,'target'),'release','waveflow.exe'),exe)
  console.log(exe)
}

if (process.argv[2]==='preview') {
  preview()
}
if (production) {
  release()
}
