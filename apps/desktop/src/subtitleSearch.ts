import { seriesTitle, type CachedSubtitle, type Selection } from './domain'

export interface SubtitleHit {
  id:number
  name:string
  release:string
  language:string
  provider?:CachedSubtitle['provider']
  durationMs?:number
  service?:string
  path?:string
}

const serverCodes:Record<string,string>={zh:'chi','zh-Hant':'chi',en:'eng',ja:'jpn',ko:'kor'}
const aliases:Record<string,string>={eng:'en',jpn:'ja',kor:'ko',fre:'fr',fra:'fr',ger:'de',deu:'de',spa:'es',ita:'it',rum:'ro',ron:'ro',por:'pt',rus:'ru'}
const providerPatterns=[[/字幕库|字幕庫|zimuku|zmk\.pw/i,'字幕库'],[/字幕侠|字幕俠|zimuxia/i,'字幕侠'],[/人人影视|人人影視|yyets|rrys/i,'人人影视']] as const

/** 优先使用结构化剧名，旧记录与独立文件仅解析展示名和文件名，不外发路径或裸集号。 */
export function subtitleIdentity(item:Selection) {
  const filename=item.name.split(/[\\/]/).at(-1)!.replace(/\.(mkv|mp4|avi|mov|m4v|webm|ts|m2ts|flv|wmv|mts|mpg|mpeg)$/i,'').trim()
  const tag=/(?:^|[. _-])S(\d{1,3})[. _-]*E(\d{1,4})(?!\d)/i.exec(filename)
  const number=item.episode??(tag?Number(tag[2]):undefined)
  const season=item.seasonNumber??Number(tag?.[1]??filename.match(/(?:Season\s*|第\s*)(\d+)\s*(?:季|·|$)/i)?.[1]??1)
  const episode=number===undefined?undefined:[season,number] as [number,number]
  const prefix=tag?filename.slice(0,tag.index).replace(/[._]+/g,' ').trim():''
  const series=episode?seriesTitle({...item,name:filename}):''
  const fallback=episode && /^#\s*\d+/.test(filename)?'':filename
  const query=series||prefix||fallback
  return {query:/^(?:#\s*\d+|S\d+E\d+|第\s*\d+\s*集)$/i.test(query)?'':query,episode}
}

/** 无明确字幕偏好或已关闭自动字幕时，手动搜索跟随界面语言。 */
export function searchLanguage(preference:string|null,locale:string) {
  if (preference && Object.hasOwn(serverCodes,preference)) {
    return preference
  }
  switch (locale) {
    case 'zh-CN': return 'zh'
    case 'zh-TW': return 'zh-Hant'
    default: return 'en'
  }
}

/** 兼容接口需要三字母语言码；全部语言仅展开已查到的内容，不批量请求服务器。 */
export function serverLanguage(language:string) {
  return Object.hasOwn(serverCodes,language)?serverCodes[language]:undefined
}

/** 先认明确的简繁和双语标记；不能用片名里的汉字推断字幕语言。 */
export function subtitleLanguages(language:string,name:string) {
  const code=language.trim().toLowerCase().replaceAll('_','-')
  const tags=code+' '+name.toLowerCase()
  const markers=code.split(/[\s,，、/+&|]+/)
  const labels=code+' '+name.split(/[. _\[\]()\-]+/).filter(tag=>/^(日文|日语|日語|英文|英语|英語|韩文|韓文|韩语|韓語|中文)$/.test(tag)).join(' ')
  const codes=new Set<string>()
  const simplified=/简体|簡體|简中|簡中|(?:^|[^a-z])(?:chs|zh-cn|zh-hans|zh-sg|sc)(?![a-z])/.test(tags)
  const traditional=/繁体|繁體|繁中|(?:^|[^a-z])(?:cht|zht|zh-tw|zh-hant|zh-hk|tc)(?![a-z])/.test(tags)
  const bilingual=/中英|英中|简英|簡英|繁英|(?:^|[^a-z])(?:zhe|chseng|chteng)(?![a-z])/.test(tags)
  if (simplified || markers.includes('简') || markers.includes('簡') || /简英|簡英|chseng/.test(tags)) {
    codes.add('zh')
  }
  if (traditional || markers.includes('繁') || /繁英|chteng/.test(tags)) {
    codes.add('zh-Hant')
  }
  if (!codes.size && (bilingual || /中文|汉语|漢語/.test(labels) || /(?:^|[^a-z])(?:chi|zh|zho|cmn)(?![a-z])/.test(tags))) {
    codes.add('zh')
    if (code!=='zho') {
      codes.add('zh-Hant')
    }
  }
  if (bilingual || /英语|英語|英文/.test(labels) || markers.includes('英') || /(?:^|[^a-z])(?:en|eng|english)(?![a-z])/.test(tags)) {
    codes.add('en')
  }
  if (/日语|日語|日文/.test(labels) || markers.includes('日') || /(?:^|[^a-z])(?:ja|jpn|japanese)(?![a-z])/.test(tags)) {
    codes.add('ja')
  }
  if (/韩语|韓語|韩文|韓文/.test(labels) || markers.includes('韩') || /(?:^|[^a-z])(?:ko|kor|korean)(?![a-z])/.test(tags)) {
    codes.add('ko')
  }
  if (!codes.size && /^[a-z]{2,3}(-[a-z]{2,4})?$/.test(code) && code!=='und') {
    const base=code.split('-')[0]
    codes.add(aliases[base]??base)
  }
  return [...codes]
}

/** 服务器提供商优先；文件发布组仅用于候选说明，不能伪装为直连网站。 */
export function subtitleGroup(text:string) {
  return providerPatterns.find(([pattern])=>pattern.test(text))?.[1]
}

/** 压缩分发站前缀和文件名分隔符，保留季集、分辨率与版本；文件路径和选轨名称不变。 */
export function subtitleDisplay(hit:SubtitleHit) {
  const suffix=hit.name.match(/\.(srt|ass|ssa|vtt)$/i)
  if (!suffix || hit.provider!=='xunlei') {
    return {title:hit.name,format:''}
  }
  const stem=hit.name.slice(0,-suffix[0].length)
  const title=stem.replace(/^\[zmk\.pw\]\s*/i,'')
    .replace(/^【[简簡繁体體中文英双雙语語]+(?:ASS|SSA|SRT)?】\s*/i,'')
    .replace(/\.(?:srt|ass|ssa|vtt)$/i,'')
    .replace(/\b\d\.\d\b|[._]+/g,part=>/^\d/.test(part)?part:' ')
    .replace(/\s+/g,' ').trim()
  return {title:title||stem,format:suffix[1].toUpperCase()}
}

/** 最后一句可能早于片尾，容许片尾留白；时长缺失保留原顺序，不直接排除不同剪辑。 */
function durationBand(hit:SubtitleHit,seconds:number) {
  if (!hit.durationMs || !Number.isFinite(seconds) || seconds<=0) {
    return 1
  }
  const gap=Math.abs(hit.durationMs/1000-seconds)
  if (gap<=Math.min(120,seconds*0.03)) {
    return 0
  }
  return gap>seconds*0.1?2:1
}

/** 优先片库来源，迅雷内先比较时长档位，再按文件中的发布标记排序。 */
function subtitleRank(hit:SubtitleHit,seconds:number) {
  switch (hit.provider) {
    case 'remote': {
      const domestic=providerPatterns.findIndex(([pattern])=>pattern.test(hit.service??''))
      return domestic<0?3:domestic
    }
    case 'xunlei': return 4+durationBand(hit,seconds)*2+(subtitleGroup(hit.name)?0:1)
    case 'open': return 11
    default: return 10
  }
}

/** 按语种和版本名合并，迅雷明确标注的语言优先于片名中的英语等字样。 */
export function aggregateSubtitles(hits:SubtitleHit[],seconds=0) {
  const unique=new Map<string,SubtitleHit & {codes:string[];rank:number}>()
  for (const hit of hits) {
    const declared=hit.provider==='xunlei'?subtitleLanguages(hit.language,''):[]
    const codes=declared.length?declared:subtitleLanguages(hit.language,hit.name)
    const rank=subtitleRank(hit,seconds)
    const key=hit.path??[codes.join(','),hit.name.trim().toLowerCase()].join('|')
    const existing=unique.get(key)
    if (!existing || existing.rank>rank) {
      unique.set(key,{...hit,codes,rank})
    }
  }
  return [...unique.values()].sort((left,right)=>left.rank-right.rank)
}

/** 只忽略片名中的分隔符和大小写，不丢弃数字与季集。 */
function normalizeTitle(value:string) {
  return value.normalize('NFKC').toLowerCase().replace(/[^\p{L}\p{N}]/gu,'')
}

/** 自动挂载比手动搜索更保守：核验片名、集号、语言与时长，不拿模糊结果试播。 */
export function autoSubtitleCandidate(hits:SubtitleHit[],item:Selection,language:string,seconds:number,alias?:string) {
  const {query,episode}=subtitleIdentity(item)
  const title=normalizeTitle(alias??query)
  if (title.length<2 || seconds<60 || !Number.isFinite(seconds) || language==='off') {
    return
  }
  const candidates=aggregateSubtitles(hits,seconds).filter(hit=>{
    if (hit.provider!=='xunlei' || !hit.codes.includes(language) || durationBand(hit,seconds)!==0) {
      return false
    }
    const tags=[...hit.name.matchAll(/S(\d{1,3})[. _-]*E(\d{1,4})(?!\d)/gi)]
    if (episode && (tags.length!==1 || Number(tags[0][1])!==episode[0] || Number(tags[0][2])!==episode[1])) {
      return false
    }
    if (!episode && tags.length) {
      return false
    }
    const prefix=hit.name.slice(0,tags[0]?.index??hit.name.length).replace(/^\[zmk\.pw\]\s*/i,'')
    const stem=normalizeTitle(prefix.replace(/\.(srt|ass|ssa|vtt)$/i,''))
    if (!stem.startsWith(title)) {
      return false
    }
    const suffix=stem.slice(title.length)
    return !suffix || /^(?:19\d{2}|20\d{2}|720p|1080p|2160p|4k|blu(?:ray)?|web(?:dl|rip)|uhd|remux|chs|cht|eng|简体|繁体|中英)/i.test(suffix)
  })
  return candidates.sort((left,right)=>Math.abs(left.durationMs!-seconds*1000)-Math.abs(right.durationMs!-seconds*1000))[0]
}
