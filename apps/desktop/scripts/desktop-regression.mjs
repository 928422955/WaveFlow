import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const root=new URL('../../../',import.meta.url)
const env=Object.fromEntries(Object.entries(process.env).filter(([name])=>!name.toUpperCase().startsWith('WAVEFLOW_')))
env.CARGO_TARGET_DIR=fileURLToPath(new URL('target/isolated',root))
env.WAVEFLOW_TEST_PORT='1431'
env.TAURI_CONFIG=JSON.stringify({build:{devUrl:'http://127.0.0.1:'+env.WAVEFLOW_TEST_PORT}})
const suites=[
  ['progress',{WAVEFLOW_SHELF_SYNC:'1'}],
  ['replay',{WAVEFLOW_SHELF_SYNC:'replay'}],
  ['offline',{WAVEFLOW_OFFLINE:'1'}],
  ['specials',{WAVEFLOW_MOVIE_GROUPS:'special'}],
  ['limited',{WAVEFLOW_BENCH_NEXT:'limited'}],
  ['fallback',{WAVEFLOW_BENCH_NEXT:'fallback'}],
  ['presets',{WAVEFLOW_SUB_PRESETS:'1'}],
  ['library',{WAVEFLOW_BENCH_LIBRARY:'1',WAVEFLOW_BENCH_POSTERS:'1',WAVEFLOW_BENCH_PAGES:'1'}],
  ['full',{}]
]

/** 只编译一次；各场景串行独占测试端口，单项断言失败不跳过后续回归。 */
function regression() {
  const build=spawnSync('cargo',['build','--locked','-p','waveflow'],{cwd:root,env,stdio:'inherit'})
  if (build.status!==0) {
    return build.status??1
  }
  const failed=[]
  for (const [name,options] of suites) {
    const run=spawnSync(process.execPath,['scripts/e2e.mjs'],{
      cwd:new URL('apps/desktop/',root),env:{...env,...options},stdio:'inherit'
    })
    if (run.status!==0) {
      failed.push(name)
    }
    if (run.signal || run.error) {
      throw run.error??new Error(name+': '+run.signal)
    }
  }
  if (failed.length) {
    console.error(JSON.stringify({failed}))
    return 1
  }
  return 0
}

process.exitCode=regression()
