import { appendFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'

/** 按同一来源数、图片模式与切源模式分别记录，不让不同实验混算。 */
function samplesFile(root,series,mode) {
  return new URL('library-'+series+'-'+mode+'.jsonl',root)
}

/** 只读取本次实验的数值记录，不采集媒体名称、请求或本地路径。 */
function samples(file) {
  if (!existsSync(file)) {
    return []
  }
  return readFileSync(file,'utf8').trim().split(/\r?\n/).filter(Boolean).map(line=>JSON.parse(line))
}

/** 样本较少时仍使用最近秩分位数，同时保留样本数。 */
function distribution(values) {
  const sorted=values.filter(Number.isFinite).sort((left,right)=>left-right)
  if (!sorted.length) {
    return null
  }
  return {
    count:sorted.length,
    p50:sorted[Math.ceil(sorted.length*0.50)-1],
    p95:sorted[Math.ceil(sorted.length*0.95)-1]
  }
}

/** 分开汇总启动和切源；一次启动包含多次切源，不能混用样本数。 */
function summary(rows) {
  const metrics=['cardsMs','imageMs','firstPosterMs','visiblePostersMs','frameWaitMs','posterFrameMs','cachedMs','mounted','switchMs','longestFrameMs']
  return Object.fromEntries(metrics.map(key=>[key,distribution(rows.flatMap(row=>row[key]))]))
}

/** 仅显式开启基线对比时追加结果；缺少任一批次时不生成改善百分比。 */
export function recordLibrarySample(root,result) {
  const series=process.env.WAVEFLOW_BENCH_SERIES
  if (series!=='before' && series!=='after') {
    return
  }
  const {sources,total,mounted,cardsMs,cachedMs,posterStats,phases}=result
  const run=process.env.WAVEFLOW_BENCH_RUN
  const directory=new URL(run && /^comparison-\d+$/.test(run)?'.local/'+run+'/':'.local/',root)
  mkdirSync(directory,{recursive:true})
  const menu=phases?.menu==='settled'?'settled':'immediate'
  const pages=process.env.WAVEFLOW_BENCH_PAGES==='1'?'pages':'direct'
  const mode=[sources,total,posterStats?'posters':'plain',pages,menu].join('-')
    +(process.env.WAVEFLOW_BENCH_BUILT==='1'?'-built':'')
  const row={
    mounted,cardsMs,cachedMs,imageMs:posterStats?.imageMs,firstPosterMs:posterStats?.firstMs,visiblePostersMs:posterStats?.visibleMs,
    frameWaitMs:posterStats?.frameWaitMs,posterFrameMs:posterStats?.longestFrameMs,
    switchMs:phases?.sourceMs??[],longestFrameMs:phases?.sourcePhases?.map(sample=>sample.longestFrame)??[]
  }
  appendFileSync(samplesFile(directory,series,mode),JSON.stringify(row)+'\n')
  const before=summary(samples(samplesFile(directory,'before',mode)))
  const after=summary(samples(samplesFile(directory,'after',mode)))
  const p95ChangePercent={}
  for (const [key,previous] of Object.entries(before)) {
    const current=after[key]
    if (previous?.p95 && current) {
      p95ChangePercent[key]=Math.round((current.p95/previous.p95-1)*1000)/10
    }
  }
  writeFileSync(new URL('library-comparison-'+mode+'.json',directory),
    JSON.stringify({mode,before,after,p95ChangePercent},null,2))
}
