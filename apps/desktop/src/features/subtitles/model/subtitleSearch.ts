import { seriesTitle, type CachedSubtitle, type Selection } from '@/shared/media/domain'

export interface SubtitleHit {
  vote?:-1|1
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

const editions=[
  ['director',/director['’]?s?[. _-]+cut\b|导演剪辑版|導演剪輯版/i],
  ['extended',/\bextended(?:[. _-]+(?:cut|edition|version))?\b|加长版|加長版/i],
  ['theatrical',/\btheatrical(?:[. _-]+(?:cut|edition|version))?\b|院线版|院線版|剧场版|劇場版/i],
  ['uncut',/\buncut\b|未删减版|未刪減版/i]
] as const

const technicalTag=/(?:^|[. _\[(])(?:480p|720p|1080[pi]|2160p|4320p|blu[. _-]?ray|web[. _-]?(?:dl|rip)|[hx][. _-]?26[45]|hevc|remux)(?=[. _\])\-]|$)/i

/** 仅在存在明确编码或发行标签时清理电影文件名，避免误删数字片名和续集编号。 */
function movieTerm(filename:string) {
  const boundary=filename.search(technicalTag)
  if (boundary<=0) {
    return filename
  }
  let title=filename.slice(0,boundary).replace(/[._]+/g,' ').trim()
  for (const [,pattern] of editions) {
    const match=pattern.exec(title)
    if (match && match.index>0 && match.index+match[0].length===title.length) {
      title=title.slice(0,match.index).trim()
    }
  }
  return title.replace(/\s+[(\[]?(?:19\d{2}|20\d{2})[)\]]?$/,'').trim()||filename
}

/** 仅比较片名后带分隔符的年份，以最后一个为准，不把开头的数字当作发行年。 */
function releaseYear(text:string) {
  const head=text.split(technicalTag,1)[0]
  const matches=[...head.matchAll(/[. _(\[]((?:19|20)\d{2})(?=$|[. _)\]])/g)]
  return matches.at(-1)?.[1]
}

/** 仅在本机比较剪辑、发行介质、发布组和明确标注的帧率，不把声道或播放器倍速当作 FPS。 */
export function subtitleProfile(text:string,sourceFps?:number|null) {
  const name=text.normalize('NFKC').toLowerCase().replaceAll('_',' ')
  const edition=editions.find(([,pattern])=>pattern.test(name))?.[0]
  const medium=/\bblu[. -]?ray\b|\bb[rd]rip\b/.test(name)?'disc':/\bweb[. -]?(?:dl|rip)\b/.test(name)?'web':undefined
  const group=medium?name.match(/-(?!(?:ray|rip)\b)([a-z][a-z0-9]{2,14})(?=(?:[. ](?:chs|cht|eng|zh|en))?(?:\.(?:mkv|mp4|strm|srt|ass|ssa|vtt))?(?:\s|$))/)?.[1]:undefined
  const fps=sourceFps??Number(name.match(/(?:^|[. \[(])(\d{2,3}(?:\.\d{1,3})?)\s*(?:fps\b|帧|幀)/)?.[1])
  return {edition,medium,group,year:releaseYear(name),fps:fps>=10 && fps<=120?fps:undefined}
}

export type SubtitleProfile=ReturnType<typeof subtitleProfile>

/** 只有明确冲突才阻止自动挂载。发布组和介质不同只影响优先级，不能单独作为排除依据。 */
function profileMatch(hit:SubtitleHit,profile?:SubtitleProfile) {
  if (!profile) {
    return 0
  }
  const other=subtitleProfile(hit.name+' '+hit.release)
  if ((profile.edition && other.edition && profile.edition!==other.edition) ||
    (profile.year && other.year && profile.year!==other.year) ||
    (profile.fps && other.fps && Math.abs(profile.fps-other.fps)>0.01)) {
    return -1
  }
  return (other.edition && profile.edition===other.edition?8:0)+(other.fps && profile.fps?4:0)+
    (other.group && profile.group===other.group?2:0)+(other.medium && profile.medium===other.medium?1:0)
}

function mediaFilename(item:Selection) {
  return item.name.normalize('NFKC').split(/[\\/]/).at(-1)!.replace(/\.(mkv|mp4|strm|avi|mov|m4v|webm|ts|m2ts|flv|wmv|mts|mpg|mpeg)$/i,'').trim()
}

/** 优先使用结构化剧名，旧记录与独立文件仅解析展示名和文件名，不外发路径或裸集号。 */
export function subtitleIdentity(item:Selection) {
  const filename=mediaFilename(item)
  const tag=episodeTags(filename)[0]
  const number=item.episode??tag?.[1]
  const season=item.seasonNumber??tag?.[0]??Number(filename.match(/(?:Season\s*|第\s*)(\d+)\s*(?:季|·|$)/i)?.[1]??1)
  const episode=number===undefined?undefined:[season,number] as [number,number]
  const prefix=tag?filename.split(episodePattern,1)[0].replace(/[._]+/g,' ').trim():''
  const series=episode?seriesTitle({...item,name:filename}):''
  const fallback=tag || episode && /^#\s*\d+/.test(filename)?'':movieTerm(filename)
  const query=series||prefix||fallback
  return {query:/^(?:#\s*\d+|S\d+E\d+|第\s*\d+\s*集)$/i.test(query)?'':query,episode}
}

export function xunleiQuery(item:Selection,identity=subtitleIdentity(item)) {
  const {query,episode}=identity
  if (!query || episode || item.season || item.seriesName) {
    return query
  }
  const year=item.movieYear??releaseYear(mediaFilename(item))
  if (!year || !/^(?:19|20)\d{2}$/.test(year) || query===year || releaseYear(query)===year) {
    return query
  }
  return query+' '+year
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

export function matchesSubtitleLanguage(codes:string[],language:string) {
  switch (language) {
    case 'all': return true
    case 'untagged': return !codes.length
    case 'bilingual': return codes.includes('en') && (codes.includes('zh') || codes.includes('zh-Hant'))
    default: return codes.includes(language)
  }
}

/** 先认明确的简繁和双语标记；不能用片名里的汉字推断字幕语言。 */
export function subtitleLanguages(language:string,name:string) {
  const code=language.trim().toLowerCase().replaceAll('_','-')
  const tags=code+' '+name.toLowerCase()
  const markers=code.split(/[\s,，、/+&|]+/)
  const labels=code+' '+name.split(/[. _\[\]()\-]+/).filter(tag=>/^(日文|日语|日語|英文|英语|英語|韩文|韓文|韩语|韓語|中文)$/.test(tag)).join(' ')
  const codes=new Set<string>()
  const simplified=/\bsimplified\b/.test(code) || /简体|簡體|简中|簡中|(?:^|[^a-z])(?:chs|zh-cn|zh-hans|zh-sg|sc)(?![a-z])/.test(tags)
  const traditional=/\btraditional\b/.test(code) || /繁体|繁體|繁中|(?:^|[^a-z])(?:cht|zht|zh-tw|zh-hant|zh-hk|tc)(?![a-z])/.test(tags)
  const bilingual=/中英|英中|简英|簡英|繁英|(?:^|[^a-z])(?:zhe|chseng|chteng)(?![a-z])/.test(tags)
  if (simplified || markers.includes('简') || markers.includes('簡') || /简英|簡英|chseng/.test(tags)) {
    codes.add('zh')
  }
  if (traditional || markers.includes('繁') || /繁英|chteng/.test(tags)) {
    codes.add('zh-Hant')
  }
  if (!codes.size && (bilingual || /\bchinese\b/.test(code) || /中文|汉语|漢語/.test(labels) || /(?:^|[^a-z])(?:chi|zh|zho|cmn)(?![a-z])/.test(tags))) {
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
export function durationBand(hit:SubtitleHit,seconds:number) {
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

const chineseNumber=/[一二三四五六七八九]?十[一二三四五六七八九]?|[零一二三四五六七八九]/.source
const episodePattern=new RegExp([
  /S(\d{1,3})[. _-]*EP?[. _-]*(\d{1,4})(?!\d)/.source,
  String.raw`第\s*(\d{1,3}|${chineseNumber})\s*季\s*第?\s*(\d{1,4}|${chineseNumber})\s*集`,
  /(?:^|[. _-])(\d{1,2})x(\d{1,3})(?!\d)/.source
].join('|'),'gi')

/** 仅转换已匹配的中文季集数字，保留电影片名中的汉字和数字。 */
function episodeNumber(value:string) {
  if (/^\d+$/.test(value)) {
    return Number(value)
  }
  const digits='零一二三四五六七八九'
  const [tens,units]=value.split('十')
  if (units===undefined) {
    return digits.indexOf(tens)
  }
  return (tens?digits.indexOf(tens):1)*10+(units?digits.indexOf(units):0)
}

/** 多个独立季集标记和单个标记后的范围都不自动匹配，避免误判 -1080p 等画质标签。 */
export function combinedEpisodes(name:string,tags=[...name.matchAll(episodePattern)]) {
  if (tags.length!==1) {
    return tags.length>1
  }
  const [tag]=tags
  const tail=name.slice(tag.index+tag[0].length)
  return /^(?:[. _]*EP?\d|\s*[-~–—&+、,至到]\s*(?:EP?|第|x)?\s*(?:\d{1,4}(?!\d|[pi]\b)|[零一二三四五六七八九十]+集))/i.test(tail)
}

/** 将手输季集与片名拆开，避免不同搜索源再次拼接季集。 */
export function subtitleTerm(term:string) {
  return term.normalize('NFKC').replace(episodePattern,' ').replace(/[._\s-]+$/,'').trim() || term
}

/** 识别完整季集标记，不把分辨率或 5.1 声道当作集数。 */
export function episodeTags(text:string):[number,number][] {
  const tags=text.normalize('NFKC').matchAll(episodePattern)
  return Array.from(tags,tag=>[episodeNumber(tag[1]??tag[3]??tag[5]),episodeNumber(tag[2]??tag[4]??tag[6])])
}

/** 仅过滤明确错集的结果；无标记的字幕仍可手选，手写季集优先。 */
export function matchesEpisode(name:string,episode?:[number,number]) {
  if (!episode) {
    return true
  }
  const tags=episodeTags(name)
  return !tags.length || tags.some(([season,index])=>season===episode[0] && index===episode[1])
}

export type SubtitleRank=(candidate:SubtitleHit & {codes:string[];fit:number})=>number

/** 按语种、版本与格式合并，文件夹中的同名文件按完整路径区分。 */
export function aggregateSubtitles(hits:SubtitleHit[],seconds=0,episode?:[number,number],profile?:SubtitleProfile,prefer?:SubtitleRank) {
  const unique=new Map<string,SubtitleHit & {codes:string[];rank:number;fit:number}>()
  for (const hit of hits) {
    if (!matchesEpisode(hit.name,episode) || !matchesEpisode(hit.release,episode)) {
      continue
    }
    const declared=hit.provider==='xunlei'?subtitleLanguages(hit.language,''):[]
    const codes=declared.length?declared:subtitleLanguages(hit.language,hit.name)
    const fit=profileMatch(hit,profile)
    const rank=subtitleRank(hit,seconds)+(fit<0?100:0)
    const filename=hit.name.normalize('NFKC').trim().toLowerCase().replace(/^\[zmk\.pw\]\s*/,'').replace(/[._\s]+/g,' ')
    const key=hit.path??JSON.stringify([codes,filename,hit.release.trim().toLowerCase()])
    const existing=unique.get(key)
    const distance=Math.abs((hit.durationMs??Infinity)-seconds*1000)
    const previous=Math.abs((existing?.durationMs??Infinity)-seconds*1000)
    if (!existing || existing.rank>rank || (seconds>0 && existing.rank===rank && distance<previous)) {
      unique.set(key,{...hit,codes,rank,fit})
    }
  }
  const items=[...unique.values()]
  const scores=new Map(prefer?items.map(item=>[item,prefer(item)] as const):[])
  return items.sort((left,right)=>(right.vote??0)-(left.vote??0) ||
    (scores.get(right)??0)-(scores.get(left)??0) || left.rank-right.rank || right.fit-left.fit)
}

/** 只忽略片名中的分隔符和大小写，不丢弃数字与季集。 */
function normalizeTitle(value:string) {
  return value.normalize('NFKC').toLowerCase().replace(/[^\p{L}\p{N}]/gu,'')
}

/** 自动挂载比手动搜索更保守：核验片名、集号、语言与时长，不拿模糊结果试播。 */
export function autoSubtitleCandidate(hits:SubtitleHit[],item:Selection,language:string,seconds:number,alias?:string,profile=subtitleProfile(item.name),prefer?:SubtitleRank) {
  const {query,episode}=subtitleIdentity(item)
  const title=normalizeTitle(alias??query)
  if (title.length<2 || seconds<60 || !Number.isFinite(seconds) || language==='off') {
    return
  }
  if (episode && combinedEpisodes(item.name.normalize('NFKC').split(/[\\/]/).at(-1)!)) {
    return
  }
  const candidates=aggregateSubtitles(hits,seconds,episode,profile).filter(hit=>{
    if (hit.vote===-1 || hit.fit<0 || hit.provider!=='xunlei' || !hit.codes.includes(language) || durationBand(hit,seconds)!==0) {
      return false
    }
    const name=hit.name.normalize('NFKC')
    const tags=[...name.matchAll(episodePattern)]
    if (episode && (!tags.length || combinedEpisodes(name,tags))) {
      return false
    }
    if (!episode && (tags.length || episodeTags(hit.release).length)) {
      return false
    }
    const prefix=name.slice(0,tags[0]?.index).replace(/^\[zmk\.pw\]\s*/i,'')
    const stem=normalizeTitle(prefix.replace(/\.(srt|ass|ssa|vtt)$/i,''))
    if (!stem.startsWith(title)) {
      return false
    }
    const suffix=stem.slice(title.length)
    const sameEdition=profile.edition && editions.some(([name,pattern])=>{
      const marker=pattern.exec(hit.name)?.[0]
      return name===profile.edition && !!marker && suffix.startsWith(normalizeTitle(marker))
    })
    return !suffix || sameEdition || /^(?:19\d{2}|20\d{2}|720p|1080p|2160p|4k|blu(?:ray)?|web(?:dl|rip)|uhd|remux|chs|cht|eng|简体|繁体|中英)/i.test(suffix)
  })
  return candidates.sort((left,right)=>(right.vote??0)-(left.vote??0) || right.fit-left.fit ||
    (prefer?.(right)??0)-(prefer?.(left)??0) ||
    Math.abs(left.durationMs!-seconds*1000)-Math.abs(right.durationMs!-seconds*1000))[0]
}
