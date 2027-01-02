import { spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { build as buildRenderer } from 'vite'

const root=new URL('../../../',import.meta.url)
const renderCases=['4k-silent','4k-audio','4k-both','sd-base','sd-deband','sd-upscale','sd-both']
const env=Object.fromEntries(Object.entries(process.env).filter(([name])=>!name.toUpperCase().startsWith('WAVEFLOW_')))
env.CARGO_TARGET_DIR=resolve(fileURLToPath(root),process.env.WAVEFLOW_TEST_TARGET_DIR || 'target/isolated')
env.WAVEFLOW_TEST_PORT='1431'
env.WAVEFLOW_TEST_SUBTITLE_PORT='0'
const {app}=JSON.parse(readFileSync(new URL('../src-tauri/tauri.conf.json',import.meta.url),'utf8'))
const windows=app.windows.map(entry=>({...entry,center:false,focus:false,x:-16000,y:-16000}))
env.TAURI_CONFIG=JSON.stringify({build:{devUrl:'http://127.0.0.1:'+env.WAVEFLOW_TEST_PORT},app:{windows}})
const smokeP0=[
  ['dual-ass',{WAVEFLOW_DUAL_ASS:'1'}],
  ['bitmap-subs',{WAVEFLOW_SUB_BITMAP:'1'}],
  ['subtitle-editions',{WAVEFLOW_SUB_EDITIONS:'1'}],
  ['progress',{WAVEFLOW_SHELF_SYNC:'1'}],
  ['spoilers',{WAVEFLOW_SHELF_SYNC:'1',WAVEFLOW_HIDE_SPOILERS:'1'}],
  ['replay',{WAVEFLOW_SHELF_SYNC:'replay'}],
  ['offline',{WAVEFLOW_OFFLINE:'1'}],
  ['local-first',{WAVEFLOW_LOCAL_FIRST:'1'}],
  ['full',{}]
]
const smokeP1=[
  ['long-queue',{WAVEFLOW_LONG_QUEUE:'1'}],
  ['bookmarks',{WAVEFLOW_BOOKMARKS:'1'}],
  ['review-layout',{WAVEFLOW_REVIEW_LAYOUT:'1'}],
  ['settings',{WAVEFLOW_SETTINGS:'1'}],
  ['picture-menu',{WAVEFLOW_MENUS:'1'}],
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
  ['decode-matrix',{WAVEFLOW_DECODE_MATRIX:'1'}],
  ['quality-hd',{WAVEFLOW_QUALITY:'1',WAVEFLOW_QUALITY_HD:'1'}],
  ['fn-hls',{WAVEFLOW_QUALITY:'1',WAVEFLOW_FN_HLS:'1'}],
  ['reopen',{WAVEFLOW_REOPEN:'1'}],
  ['long-pause',{WAVEFLOW_NETWORK_ROUNDS:'6',WAVEFLOW_LONG_PAUSE:'1'}],
  ['network-cuts',{WAVEFLOW_NETWORK_ROUNDS:'12',WAVEFLOW_NETWORK_CUTS:'3'}],
  ['progress-batch',{WAVEFLOW_SHELF_SYNC:'long'}],
  ['subtitle-layout',{WAVEFLOW_SUB_LAYOUT:'1'}],
  ['subtitle-filtering',{WAVEFLOW_SUB_FILTER:'1'}]
]
const p1=[
  ...smokeP1,
  ['alignment',{WAVEFLOW_ALIGN:'1'}],
  ['alignment-stream',{WAVEFLOW_ALIGN:'stream'}],
  ['alignment-drift',{WAVEFLOW_ALIGN:'drift'}],
  ['cinema-tools',{WAVEFLOW_CINEMA_TOOLS:'1'}],
  ['poster-stream',{WAVEFLOW_POSTER_STREAM:'1'}],
  ['large-home',{WAVEFLOW_LOCAL_FIRST:'large'}],
  ['cold-home',{WAVEFLOW_LOCAL_FIRST:'cold'}],
  ['audio-editions',{WAVEFLOW_AUDIO_EDITIONS:'1'}],
  ['ecosystem',{WAVEFLOW_ECOSYSTEM:'1'}],
  ['dlna',{WAVEFLOW_DLNA:'1'}],
  ['limited-quality',{WAVEFLOW_QUALITY:'1',WAVEFLOW_LIMITED_QUALITY:'1'}],
  ['limited-dual',{WAVEFLOW_QUALITY:'1',WAVEFLOW_LIMITED_QUALITY:'1',WAVEFLOW_QUALITY_DUAL:'1'}],
  ['local-strm',{WAVEFLOW_STRM:'1'}],
  ['discovery',{WAVEFLOW_DISCOVERY:'1'}],
  ['movie-groups',{WAVEFLOW_MOVIE_GROUPS:'1'}],
  ['auto-library',{WAVEFLOW_AUTO_LIBRARY:'1'}],
  ['auto-batch',{WAVEFLOW_AUTO_LIBRARY:'batch'}],
  ['seasons',{WAVEFLOW_SEASON_CHECK:'1'}],
  ['season-folders',{WAVEFLOW_SEASON_FOLDERS:'1'}],
  ['detail-focus',{WAVEFLOW_DETAIL_FOCUS:'1'}],
  ['next-opening',{WAVEFLOW_BENCH_NEXT:'opening'}],
  ['next-recovery',{WAVEFLOW_BENCH_NEXT:'recovery'}],
  ['playback-perf',{WAVEFLOW_PLAYBACK_PERF:'1'}],
  ['tools',{WAVEFLOW_TOOLS:'1'}]
]
const fourSources={WAVEFLOW_BENCH_LIBRARY:'1',WAVEFLOW_BENCH_POSTERS:'1',WAVEFLOW_BENCH_SOURCES:'4'}
const batches=new Map([
  ['--performance',[
    ['four-source',fourSources],
    ...[0,5000,10000].map(shared=>['distribution-'+shared,{...fourSources,WAVEFLOW_BENCH_VARIETY:String(shared)}]),
    ['lifecycle',{WAVEFLOW_BENCH_SWITCH:'1',WAVEFLOW_BENCH_LIFECYCLE:'1'}]
  ]],
  ['smoke',[...smokeP0,...smokeP1]],['--p0',p0],['--p1',p1],['--all',[...p0,...p1]]
])
const batch=process.argv[2]??'smoke'
const directory=new URL('.local/regression/',root)
const suites=await selectCases(batch,process.argv.slice(3))
if (!suites) {
  throw new Error('Expected --p0, --p1, --all, --retry, --only, --startup, --render, --compare, --compare-build or --performance')
}
const report=new URL(batch==='--render' && process.argv.length>4?'render-selected.json':batch.replace(/^--/,'')+'.json',directory)
const results={started:new Date().toISOString(),pending:suites.map(([name])=>name),completed:[]}

/** 两侧分别构建到实验目录，保留片库计时点，隔离配置在应用启动前关闭自动更新。 */
async function buildSample(source,experiment,series) {
  const outDir=fileURLToPath(new URL('.local/'+experiment+'/'+series+'/',root))
  await buildRenderer({
    root:source,
    configFile:fileURLToPath(new URL('../vite.config.ts',import.meta.url)),
    resolve:{alias:{'@':resolve(source,'src')}},
    build:{outDir,emptyOutDir:false},
    logLevel:'error',
    plugins:[{
      name:'library-benchmark',
      enforce:'pre',
      /** 只保留两版已有的统一片库计时，不改变 Vue 及其他模块的生产标志。 */
      transform(code,id) {
        if (id.startsWith(source.replaceAll('\\','/')) && id.endsWith('.ts') && code.includes("'waveflow:library'")) {
          return code.replace('if (import.meta.env.DEV)', 'if (true)')
        }
      },
      /** 计时点被裁剪时先中止，避免无效的多轮采样。 */
      generateBundle(_,bundle) {
        if (!Object.values(bundle).some(entry=>entry.type==='chunk' && entry.code.includes('waveflow:library'))) {
          throw new Error('Missing library timing mark in '+series+' build')
        }
      },
      /** 只影响隔离的测试 WebView，不写入正式用户配置。 */
      transformIndexHtml() {
        return [{tag:'script',injectTo:'head-prepend',children:"localStorage.setItem('automaticUpdates','off')"}]
      }
    }]
  })
  return outDir
}

/** 对照组与当前版本共用原生程序和采样驱动，每轮交替顺序，避免把预热差异归因于源码。 */
async function selectCases(mode,args) {
  if (mode==='--distribution-before' && args.length===1) {
    return batches.get('--performance').filter(([name])=>name.startsWith('distribution-')).map(([name,options])=>[
      name,{...options,WAVEFLOW_TEST_ROOT:resolve(args[0]),WAVEFLOW_BENCH_SERIES:'before'}
    ])
  }
  if (mode==='--retry') {
    return retryCases()
  }
  if (mode==='--startup' || mode==='--render') {
    const [rounds='3',...selected]=args
    const profiles=mode==='--startup'
      ?['startup','startup-built','startup-file','startup-drag']
      :['startup-launch','startup-built','startup-audio',...renderCases]
    if (!/^(?:[1-9]|10)$/.test(rounds) || selected.some(name=>mode!=='--render' || !profiles.includes(name))) {
      throw new Error('Expected '+mode+' [1-10]'+(mode==='--render'?' ['+profiles.join(' ')+']':''))
    }
    const scenarios=await selectCases('--only',selected.length?selected:profiles)
    const runs=[]
    for (let round=1;round<=Number(rounds);round++) {
      for (const [name,options] of scenarios) {
        runs.push([name+'-'+round,options])
      }
      scenarios.reverse()
    }
    return runs
  }
  if (mode==='--only') {
    const cases=new Map([...p0,...p1,...batches.get('--performance')])
    cases.set('buffer',{WAVEFLOW_BUFFER_TEST:'1'})
    cases.set('poster-rebase',{...cases.get('library'),WAVEFLOW_POSTER_REBASE:'1'})
    cases.set('timeline-restart',{WAVEFLOW_DUAL_ASS:'1',WAVEFLOW_LOCAL_FIRST:'timeline'})
    cases.set('desktop-instance',{WAVEFLOW_TEST_INSTANCE:String(process.pid)})
    cases.set('startup',{WAVEFLOW_BUFFER_TEST:'startup'})
    const builtPlayer={
      WAVEFLOW_BENCH_BUILT:'1',WAVEFLOW_BENCH_SERIES:'startup',
      WAVEFLOW_TEST_ROOT:fileURLToPath(new URL('../dist/',import.meta.url))
    }
    cases.set('startup-built',{...builtPlayer,WAVEFLOW_BUFFER_TEST:'startup'})
    cases.set('startup-file',{...builtPlayer,WAVEFLOW_BUFFER_TEST:'file'})
    cases.set('startup-drag',{...builtPlayer,WAVEFLOW_BUFFER_TEST:'drag'})
    cases.set('startup-audio',{...builtPlayer,WAVEFLOW_BUFFER_TEST:'audio'})
    cases.set('startup-launch',{...builtPlayer,WAVEFLOW_BUFFER_TEST:'launch'})
    for (const profile of renderCases) {
      cases.set(profile,{...builtPlayer,WAVEFLOW_BUFFER_TEST:profile})
    }
    if (process.env.WAVEFLOW_TEST_DISC) {
      cases.set('disc',{WAVEFLOW_TEST_DISC:resolve(process.env.WAVEFLOW_TEST_DISC)})
    }
    if (!args.length || args.some(name=>!cases.has(name))) {
      throw new Error('Specify known desktop regression names')
    }
    return [...new Set(args)].map(name=>[name,cases.get(name)])
  }
  const built=mode==='--compare-build'
  if (!built && mode!=='--compare') {
    return batches.get(mode)
  }
  const [baseline,rounds='3']=args
  if (!baseline || !/^(?:[1-9]|10)$/.test(rounds)) {
    throw new Error('Expected '+mode+' <baseline desktop directory> [1-10]')
  }
  const previous=resolve(baseline)
  const experiment='comparison-'+Date.now()
  const options={...fourSources,WAVEFLOW_BENCH_RUN:experiment}
  const current=fileURLToPath(new URL('../',import.meta.url))
  const beforeRoot=built?await buildSample(previous,experiment,'before'):previous
  const afterRoot=built?await buildSample(current,experiment,'after'):current
  if (built) {
    options.WAVEFLOW_BENCH_BUILT='1'
  }
  const pairs=[]
  for (let round=1;round<=Number(rounds);round++) {
    const before=['before-'+round,{...options,WAVEFLOW_TEST_ROOT:beforeRoot,WAVEFLOW_BENCH_SERIES:'before'}]
    const after=['after-'+round,{...options,WAVEFLOW_TEST_ROOT:afterRoot,WAVEFLOW_BENCH_SERIES:'after'}]
    pairs.push(...(round%2?[before,after]:[after,before]))
  }
  console.log(JSON.stringify({experiment,rounds:Number(rounds)}))
  return pairs
}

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
function regression(cacheRoot) {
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
    const measure=batch==='--startup' || batch==='--render'
    const cache=cacheRoot?resolve(cacheRoot,name.replace(/-\d+$/,'')):undefined
    const before=cache?cacheFiles(cache):0
    const run=spawnSync(process.execPath,['scripts/e2e.mjs'],{
      cwd:new URL('apps/desktop/',root),env:{...env,...options,WAVEFLOW_TEST_CACHE:cache},
      stdio:measure?['ignore','pipe','inherit']:'inherit',encoding:'utf8'
    })
    const entry={name,ms:Date.now()-start,code:run.status??1}
    if (cache) {
      entry.shaderFiles=[before,cacheFiles(cache)]
      if (entry.shaderFiles[1]===0 || (!name.endsWith('-1') && !before)) {
        console.error('Missing persistent shader cache for '+name)
        entry.code=1
      }
    }
    if (measure && run.stdout) {
      process.stdout.write(run.stdout)
      if (run.status===0) {
        const {checks}=JSON.parse(run.stdout.trim().split('\n').at(-1))
        entry.samples=checks.filter(check=>typeof check==='object')
      }
    }
    if (entry.code!==0) {
      failed.push(name)
    }
    results.pending.shift()
    results.completed.push(entry)
    checkpoint()
    if (run.signal || run.error) {
      throw run.error??new Error(name+': '+run.signal)
    }
  }
  console.log(JSON.stringify({batch,total:suites.length,failed}))
  return failed.length?1:0
}

function cacheFiles(cache) {
  mkdirSync(cache,{recursive:true})
  return readdirSync(cache,{recursive:true,withFileTypes:true}).filter(file=>file.isFile()).length
}

let cacheRoot
try {
  if (batch==='--render') {
    mkdirSync(env.CARGO_TARGET_DIR,{recursive:true})
    cacheRoot=mkdtempSync(resolve(env.CARGO_TARGET_DIR,'render-cache-'))
  }
  process.exitCode=regression(cacheRoot)
} finally {
  if (cacheRoot && dirname(cacheRoot)===env.CARGO_TARGET_DIR) {
    rmSync(cacheRoot,{recursive:true,force:true,maxRetries:2})
  }
}
