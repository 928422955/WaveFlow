import { spawnSync } from 'node:child_process'
import { mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root=new URL('../../../',import.meta.url)
const env=Object.fromEntries(Object.entries(process.env).filter(([name])=>!name.toUpperCase().startsWith('WAVEFLOW_')))
env.CARGO_TARGET_DIR=resolve(fileURLToPath(root),process.env.WAVEFLOW_TEST_TARGET_DIR || 'target/isolated')
env.WAVEFLOW_TEST_PORT='1431'
env.TAURI_CONFIG=JSON.stringify({build:{devUrl:'http://127.0.0.1:'+env.WAVEFLOW_TEST_PORT}})
const smokeP0=[
  ['dual-ass',{WAVEFLOW_DUAL_ASS:'1'}],
  ['bitmap-subs',{WAVEFLOW_SUB_BITMAP:'1'}],
  ['subtitle-editions',{WAVEFLOW_SUB_EDITIONS:'1'}],
  ['progress',{WAVEFLOW_SHELF_SYNC:'1'}],
  ['replay',{WAVEFLOW_SHELF_SYNC:'replay'}],
  ['offline',{WAVEFLOW_OFFLINE:'1'}],
  ['full',{}]
]
const smokeP1=[
  ['long-queue',{WAVEFLOW_LONG_QUEUE:'1'}],
  ['bookmarks',{WAVEFLOW_BOOKMARKS:'1'}],
  ['settings',{WAVEFLOW_SETTINGS:'1'}],
  ['specials',{WAVEFLOW_MOVIE_GROUPS:'special'}],
  ['limited',{WAVEFLOW_BENCH_NEXT:'limited'}],
  ['fallback',{WAVEFLOW_BENCH_NEXT:'fallback'}],
  ['presets',{WAVEFLOW_SUB_PRESETS:'1'}],
  ['library',{WAVEFLOW_BENCH_LIBRARY:'1',WAVEFLOW_BENCH_POSTERS:'1',WAVEFLOW_BENCH_PAGES:'1'}]
]
const p0=[
  ...smokeP0,
  ['long-playback',{WAVEFLOW_LONG_PLAYBACK:'1'}],
  ['quality',{WAVEFLOW_QUALITY:'1'}],
  ['quality-dual',{WAVEFLOW_QUALITY:'1',WAVEFLOW_QUALITY_DUAL:'1'}],
  ['loading',{WAVEFLOW_LOADING:'1'}],
  ['color-levels',{WAVEFLOW_COLOR_LEVELS:'1'}],
  ['quality-hd',{WAVEFLOW_QUALITY:'1',WAVEFLOW_QUALITY_HD:'1'}],
  ['fn-hls',{WAVEFLOW_QUALITY:'1',WAVEFLOW_FN_HLS:'1'}],
  ['reopen',{WAVEFLOW_REOPEN:'1'}],
  ['long-pause',{WAVEFLOW_NETWORK_ROUNDS:'6',WAVEFLOW_LONG_PAUSE:'1'}],
  ['network-cuts',{WAVEFLOW_NETWORK_ROUNDS:'12',WAVEFLOW_NETWORK_CUTS:'3'}],
  ['progress-batch',{WAVEFLOW_SHELF_SYNC:'long'}],
  ['subtitle-layout',{WAVEFLOW_SUB_LAYOUT:'1'}]
]
const p1=[
  ...smokeP1,
  ['audio-editions',{WAVEFLOW_AUDIO_EDITIONS:'1'}],
  ['ecosystem',{WAVEFLOW_ECOSYSTEM:'1'}],
  ['dlna',{WAVEFLOW_DLNA:'1'}],
  ['adaptive-quality',{WAVEFLOW_QUALITY:'1',WAVEFLOW_ADAPTIVE:'1'}],
  ['adaptive-dual',{WAVEFLOW_QUALITY:'1',WAVEFLOW_ADAPTIVE:'1',WAVEFLOW_QUALITY_DUAL:'1'}],
  ['local-strm',{WAVEFLOW_STRM:'1'}],
  ['discovery',{WAVEFLOW_DISCOVERY:'1'}],
  ['movie-groups',{WAVEFLOW_MOVIE_GROUPS:'1'}],
  ['auto-library',{WAVEFLOW_AUTO_LIBRARY:'1'}],
  ['auto-batch',{WAVEFLOW_AUTO_LIBRARY:'batch'}],
  ['seasons',{WAVEFLOW_SEASON_CHECK:'1'}],
  ['next-opening',{WAVEFLOW_BENCH_NEXT:'opening'}],
  ['next-recovery',{WAVEFLOW_BENCH_NEXT:'recovery'}],
  ['tools',{WAVEFLOW_TOOLS:'1'}]
]
const batches=new Map([
  ['smoke',[...smokeP0,...smokeP1]],['--p0',p0],['--p1',p1],['--all',[...p0,...p1]]
])
const batch=process.argv[2]??'smoke'
const directory=new URL('.local/regression/',root)
const suites=batch==='--retry'?retryCases():batches.get(batch)
if (!suites) {
  throw new Error('Expected --p0, --p1, --all or --retry')
}
const report=new URL(batch.replace(/^--/,'')+'.json',directory)
const results={started:new Date().toISOString(),pending:suites.map(([name])=>name),completed:[]}

/** 只复测上次整批中未通过、未运行及新加入的本地场景，保留原报告。 */
function retryCases() {
  const prior=JSON.parse(readFileSync(new URL('all.json',directory),'utf8'))
  const passed=new Set(prior.completed.filter(item=>item.code===0).map(item=>item.name))
  return batches.get('--all').filter(([name])=>!passed.has(name))
}

/** 每项落盘只记录名称、耗时和退出状态，不采集媒体数据或进程环境。 */
function checkpoint() {
  const temp=new URL(report.href+'.tmp')
  writeFileSync(temp,JSON.stringify(results,null,2)+'\n')
  renameSync(temp,report)
}

/** 只编译一次；各场景串行独占测试端口，单项断言失败不跳过后续回归。 */
function regression() {
  mkdirSync(directory,{recursive:true})
  checkpoint()
  if (!suites.length) {
    console.log(JSON.stringify({batch,total:0,failed:[]}))
    return 0
  }
  const build=spawnSync('cargo',['build','--locked','-p','waveflow'],{cwd:root,env,stdio:'inherit'})
  results.build=build.status??1
  checkpoint()
  if (build.status!==0) {
    return build.status??1
  }
  const failed=[]
  for (const [name,options] of suites) {
    const start=Date.now()
    console.log(JSON.stringify({batch,name}))
    const run=spawnSync(process.execPath,['scripts/e2e.mjs'],{
      cwd:new URL('apps/desktop/',root),env:{...env,...options},stdio:'inherit'
    })
    if (run.status!==0) {
      failed.push(name)
    }
    results.pending.shift()
    results.completed.push({name,ms:Date.now()-start,code:run.status??1})
    checkpoint()
    if (run.signal || run.error) {
      throw run.error??new Error(name+': '+run.signal)
    }
  }
  console.log(JSON.stringify({batch,total:suites.length,failed}))
  return failed.length?1:0
}

process.exitCode=regression()
