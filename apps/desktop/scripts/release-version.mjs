import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { appendFileSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

const stableTag=/^v(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})$/

/** 与 Android 的版本编码保持一致，拒绝前导零、预发布标记及越界分段。 */
function versionCode(tag) {
  const parts=stableTag.exec(tag)
  assert(parts,'Expected a stable vX.Y.Z tag with components in 0..999')
  return Number(parts[1])*1000000+Number(parts[2])*1000+Number(parts[3])
}

/** CI 只从上一正式版升级；本地离线测试从已有标签中选最近的低版本。 */
export function upgradeBaseline(version,previousTag) {
  const current=versionCode('v'+version)
  if (previousTag!==undefined) {
    assert(versionCode(previousTag)<current,'Release tag must be newer than the latest stable release')
    return previousTag.slice(1)
  }
  const tags=execFileSync('git',['tag','--list','v*','--sort=-version:refname'],{encoding:'utf8'})
  const prior=tags.split(/\r?\n/).find(tag=>stableTag.test(tag) && versionCode(tag)<current)
  assert(prior,'No previous stable version found for upgrade test')
  return prior.slice(1)
}

/** 只改构建目录内的两个工作区包及 Tauri 版本，不重新解析或升级第三方依赖。 */
export function stampVersion(root,tag) {
  versionCode(tag)
  const version=tag.slice(1)
  const files=['apps/desktop/src-tauri/Cargo.toml','crates/waveflow-core/Cargo.toml','Cargo.lock']
  for (const file of files) {
    const path=join(root,file)
    const source=readFileSync(path,'utf8')
    const packages=/^(name = "waveflow(?:-core)?"\r?\nversion = )"[^"]+"/gm
    assert.equal(source.match(packages)?.length,file==='Cargo.lock'?2:1,'Unexpected workspace entries in '+file)
    writeFileSync(path,source.replace(packages,'$1"'+version+'"'))
  }
  const config=join(root,'apps/desktop/src-tauri/tauri.conf.json')
  const tauri=JSON.parse(readFileSync(config,'utf8'))
  tauri.version=version
  writeFileSync(config,JSON.stringify(tauri,null,2)+'\n')
}

/** 优先采用版本日志，其次使用标签说明；轻量标签没有独立说明时采用提交标题。 */
export function releaseNotes(changelog,version) {
  versionCode('v'+version)
  const notes=changelog.split(/^## /m).find(section=>section.split(/\s/,1)[0]===version)
    ?.split('\n').slice(1).join('\n').trim()
  if (notes) {
    return notes
  }
  const subject=execFileSync('git',['for-each-ref','--format=%(contents:subject)','refs/tags/v'+version],{encoding:'utf8'}).trim()
  return subject || execFileSync('git',['log','-1','--format=%s'],{encoding:'utf8'}).trim()
}

if (import.meta.main) {
  assert.equal(process.env.GITHUB_REF_TYPE,'tag')
  const tag=process.env.GITHUB_REF_NAME
  versionCode(tag)
  const previous=execFileSync('gh',['release','view','--json','tagName','--jq','.tagName'],{encoding:'utf8'}).trim()
  upgradeBaseline(tag.slice(1),previous)
  stampVersion(process.cwd(),tag)
  appendFileSync(process.env.GITHUB_ENV,'WAVEFLOW_PREVIOUS_TAG='+previous+'\n')
  console.log('Upgrade: '+previous+' → '+tag)
}
