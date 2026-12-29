import { copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { expect, it } from 'vitest'
import { releaseNotes, stampVersion, upgradeBaseline } from './release-version.mjs'

const project=fileURLToPath(new URL('../../../',import.meta.url))

it('按数值比较正式标签，拒绝回退、重复、前导零和越界版本',()=>{
  expect(upgradeBaseline('0.10.0','v0.9.9')).toBe('0.9.9')
  expect(upgradeBaseline('1.0.0','v0.999.999')).toBe('0.999.999')
  for (const version of ['0.4.0','0.3.9','0.05.0','0.4.1000','0.5.0-beta','1.2']) {
    expect(()=>upgradeBaseline(version,'v0.4.0')).toThrow()
  }
})

it('只修改构建副本中的桌面版本和两个工作区包，不改变其他锁定依赖',()=>{
  const root=mkdtempSync(join(tmpdir(),'waveflow-version-'))
  try {
    const config='apps/desktop/src-tauri/tauri.conf.json'
    const manifests=['apps/desktop/src-tauri/Cargo.toml','crates/waveflow-core/Cargo.toml']
    for (const file of [...manifests,config,'Cargo.lock']) {
      mkdirSync(dirname(join(root,file)),{recursive:true})
      copyFileSync(join(project,file),join(root,file))
    }
    const original=readFileSync(join(root,'Cargo.lock'),'utf8').split('\n')
    expect(()=>stampVersion(root,'4.10.2')).toThrow()
    stampVersion(root,'v4.10.2')
    expect(JSON.parse(readFileSync(join(root,config),'utf8')).version).toBe('4.10.2')
    for (const file of manifests) {
      expect(readFileSync(join(root,file),'utf8')).toMatch(/^version = "4\.10\.2"$/m)
    }
    const stamped=readFileSync(join(root,'Cargo.lock'),'utf8')
    const changes=stamped.split('\n').filter((line,index)=>line!==original[index])
    expect(changes.map(line=>line.trim())).toEqual(['version = "4.10.2"','version = "4.10.2"'])
  } finally {
    rmSync(root,{recursive:true,force:true})
  }
})

it('更新说明按精确版本选择，缺少章节时仍能使用 Git 说明',()=>{
  const log='## 0.4.10 · B\n\nSecond\n\n## 0.4.1 · A\n\nFirst\n'
  expect(releaseNotes(log,'0.4.1')).toBe('First')
  expect(releaseNotes(log,'0.4.10')).toBe('Second')
  expect(releaseNotes(log,'1.0.1')).toBeTruthy()
})
