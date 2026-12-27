export type SourceKind = 'fn' | 'emby' | 'jellyfin' | 'local' | 'dav' | 'http'

/** 原生媒体库共用片库、详情与服务器进度，不影响文件类来源。 */
export function isMediaServer(kind:SourceKind|undefined) {
  return kind==='fn' || kind==='jellyfin' || kind==='emby'
}

export interface Source {
  id:string
  name:string
  kind:SourceKind
  endpoint:string
}
export interface Item {
  artKey?:string
  parts?:number
  name:string
  key:string
  folder:boolean
  detail:string
  feature?:{
    credits?:{name:string,role:string,director:boolean,id:string|null,tag:string|null}[]
    remote?:RemoteProgress
    seriesName?:string
    seasonNumber?:number
    parts?:number
    tags:[string,string]
    overview:string
    genres:string[]
    rating:number|null
    minutes:number|null
    cover:boolean
    backdrop:boolean
  }
}
export interface RemoteProgress {
  position:number
  duration:number
  finished:boolean
  version?:string|null
  updated?:string|null
}
export interface Version {
  id:string
  title:string
  active:boolean
  width?:number|null
  height?:number|null
  bitrate?:number|null
  codec?:string|null
}

/** 使用原始像素尺寸而非按高度推断档位，避免将宽银幕或裁切片源错误分类。 */
export function qualityLabel(source:Version|undefined,snapshot?:Snapshot) {
  const width=source?.width||snapshot?.width
  const height=source?.height||snapshot?.height
  const dimensions=width && height?width+' × '+height:height && height+'p'
  const bitrate=source?.bitrate
  return [dimensions,source?.codec||snapshot?.codec?.toUpperCase(),
    bitrate && bitrate>0?(bitrate/1_000_000).toFixed(1)+' Mbps':''].filter(Boolean).join(' · ')
}
export type Details=[NonNullable<Item['feature']>,Version[]]
export type Card=Item & {saved?:SavedTitle,versions?:Version[],selectedVersion?:string}
export interface SearchHit {
  id:string
  parent:string
  item:Item
  series:string|null
}
export interface Track {
  codec?:string
  channels?:number|null
  id:number
  kind:'audio'|'sub'
  title:string
  lang:string
  selected:boolean
  forced:boolean
}

export type SourceSubtitle=Pick<Track,'title'|'lang'|'forced'>
export interface CachedSubtitle {
  provider?:'open'|'remote'|'xunlei'
  path?:string
  id:number
  index:number
  name:string
}

/** 复用内嵌轨的语言偏好，显式关闭时不自动选择远端字幕。 */
export function preferredSidecar(entries:SourceSubtitle[],saved:string|null,tracks:Track[],language='zh') {
  if (saved==='0' || language==='off' || preferredSubtitle(tracks,language) || tracks.some(track=>track.kind==='sub' && track.id===Number(saved))) {
    return undefined
  }
  return preferredSubtitle(entries.map((entry,index)=>({...entry,kind:'sub',id:index,selected:false})),language)?.id
}
export interface Snapshot {
  syncFailed?:boolean
  signal?:{
    container:string
    fileSize:number|null
    videoBitrate:number|null
    audioBitrate:number|null
    audioChannels:string
    audioRate:number|null
    cacheEnd:number|null
    cacheSeconds:number|null
    cacheIdle:boolean
    network:boolean
    transcoding:boolean
    fps:number|null
    estimatedFps:number|null
    displayHz:number|null
    targetTransfer:string
    targetPrimaries:string
    targetTrc:string
    brightness:number
    contrast:number
    saturation:number
    channelMode:string
    aspect:number|null
    panscan:number|null
    pixelFormat:string
    primaries:string
    transfer:string
    audioOutput:string
    speakers:string
    sampleRate:number|null
    bytesPerSecond:number|null
  }
  loaded:boolean
  failed:boolean
  paused:boolean
  buffering:boolean
  seeking:boolean
  ended:boolean
  position:number
  duration:number
  volume:number
  muted:boolean
  speed:number
  subDelay:number
  audioDelay:number
  diagnostics:boolean
  subScale:number
  subPosition:number
  subInset:number
  subEnabled:boolean
  secondarySubtitle?:number
  tracks:Track[]
  codec:string
  decoder:string
  renderer:string
  width:number
  height:number
  dropped:number
  decoderDropped:number
  avsync:number|null
  cache:number
  subtitleVisible:boolean
  fullscreenRequest:boolean
  cursor:[number,number]|null
}
export interface Selection {
  id:string|null
  key:string
  name:string
  episode?:number
  season?:string
  seriesName?:string
  seasonNumber?:number
  artKey?:string
  tags?:[string,string]
  version?:string
}

export interface SavedTitle extends Selection {
  remoteOnly?:boolean
  id:string
  position:number
  duration:number
  pinned:boolean
  finished?:boolean
  updatedAt?:number
}

export const videoExtensions=['mkv','mp4','mov','avi','webm','m4v','ts','m2ts','flv','wmv','mts','mpg','mpeg']
export const subtitleExtensions=['srt','ass','ssa','vtt','sup','idx']

/** 文件选择器与拖放共用临时播放队列，不把单个视频的父目录添加为来源。 */
export function fileQueue(paths:string[]):Selection[] {
  const files=[...new Set(paths)]
  if (!files.length || files.some(path=>!videoExtensions.includes(path.split('.').pop()?.toLowerCase()??''))) {
    return []
  }
  return files.map(key=>({key,id:null,name:key.split(/[\\/]/).at(-1)??key}))
}

/** 沿用普通文件原来的存储键；服务器不同版本不共用进度或字幕选择。 */
export function playbackKey(field:string,id:string|null,key:string,version?:string) {
  if (version) {
    return JSON.stringify([field,id,key,version])
  }
  return JSON.stringify([field,id,key])
}

export interface Indexed {
  corrected?:boolean
  title:string
  year:number|null
  season:number|null
  episode:number|null
  item:Item
}

/** 只按同名同年电影或同名剧集合并；播放仍使用各文件原始键。 */
export function groupMedia(entries:Indexed[]) {
  const groups=new Map<string,Item[]>()
  const first=new Map<string,Indexed>()
  for (const entry of entries) {
    const series=entry.season!==null || entry.episode!==null
    const key=JSON.stringify([series?'show':'movie',entry.title.toLocaleLowerCase(),series?null:entry.year])
    const versions=groups.get(key)??[]
    versions.push(entry.item)
    groups.set(key,versions)
    if (!first.has(key)) {
      first.set(key,entry)
    }
  }
  const listing:Item[]=[]
  for (const [key,entry] of first) {
    const series=entry.season!==null || entry.episode!==null
    const versions=groups.get(key)!
    if (!series && versions.length===1) {
      listing.push({...entry.item,name:entry.title})
      continue
    }
    const representative=versions.find(item=>item.feature?.cover || item.feature?.backdrop)??entry.item
    listing.push({key,name:entry.title,parts:versions.length,artKey:representative.key,feature:representative.feature,folder:true,detail:[!series && entry.year,versions.length+' ×'].filter(Boolean).join(' · ')})
  }
  return {listing,groups}
}

/** 显示整秒时间，未知时长与非法数字统一归零。 */
export function clock(value:number) {
  const seconds = Number.isFinite(value) ? Math.floor(Math.max(0,value)) : 0
  const parts = [Math.floor(seconds / 60) % 60,seconds % 60]
  if (seconds >= 3600) {
    parts.unshift(Math.floor(seconds / 3600))
  }
  return parts.map(part=>String(part).padStart(2,'0')).join(':')
}

/** 进度按来源与文件独立存储；片头误触和看完的影片不再续播。 */
export function checkpoint(position:number,duration:number) {
  if (!Number.isFinite(position) || !Number.isFinite(duration) || position<5 || duration<=0 || position>=duration*0.96) {
    return 0
  }
  return Math.floor(position)
}

/** 忽略输入、选项及带组合键的操作，避免播放快捷键抢走表单输入。 */
export function allowsShortcut(tag:string,modified:boolean) {
  return !modified && !['INPUT','SELECT','TEXTAREA','BUTTON'].includes(tag)
}

const languageAliases:Record<string,string>={
  eng:'en',bul:'bg',fre:'fr',fra:'fr',ger:'de',deu:'de',ita:'it',rum:'ro',ron:'ro',
  spa:'es',tur:'tr',jpn:'ja',kor:'ko',dut:'nl',por:'pt',cze:'cs',gre:'el',per:'fa'
}

/** 将常见封装和字幕服务的语言标记转成本地名称，不把未知字符串当作语言标签传入 Intl。 */
export function languageName(code:string,names:Intl.DisplayNames) {
  const key=code.toLowerCase().trim().replaceAll('_','-')
  switch (key) {
    case 'und': case '': return ''
    case 'zho': case 'chi': case 'chs': return names.of('zh-Hans')??'简体中文'
    case 'zht': case 'cht': return names.of('zh-Hant')??'繁體中文'
    case 'zhe': return [names.of('zh'),names.of('en')].join(' / ')
  }
  if (!/^[a-z]{2,3}(-[a-z]{4})?(-[a-z]{2}|-\d{3})?$/.test(key)) {
    return code
  }
  const [base,...area]=key.split('-')
  return names.of([languageAliases[base]??base,...area].join('-'))??code
}

/** 识别只有地区名称的常见葡语轨道，其余自定义标题保留原样。 */
export function trackLanguage(track:SourceSubtitle,names:Intl.DisplayNames) {
  if (/^(?:por|pt)(?:[-_]br)?$/i.test(track.lang) && /^(?:brazilian(?: portuguese)?|portuguese \(brazil\))$/i.test(track.title.trim())) {
    return names.of('pt-BR')??track.title
  }
  return languageName(track.lang,names)
}

/** 兼容媒体文件常用的两位、三位语言码和标题，未知语种保持原片选择。 */
function matchesLanguage(track:Track,language:string) {
  const code=track.lang.toLowerCase().split(/[-_]/)[0]
  switch(language) {
    case 'zh':
    case 'zh-Hant':
      return ['zh','zho','chi','cmn','chs','cht'].includes(code) || /简体|簡體|繁体|繁體|中文|中英|chs|cht|国语|國語|普通话|普通話/i.test(track.title)
    case 'en': return ['en','eng'].includes(code) || /english|英文|英语|英語/i.test(track.title)
    case 'ja': return ['ja','jpn'].includes(code) || /japanese|日本語|日语|日語/i.test(track.title)
    case 'ko': return ['ko','kor'].includes(code) || /korean|한국어|韩语|韓語/i.test(track.title)
    default: return false
  }
}

/** 自动优选完整字幕，强制、标牌和仅歌词轨保留给手动选择。 */
export function preferredSubtitle(tracks:Track[],language='zh') {
  const candidates = tracks.filter(track=>track.kind==='sub' && !track.forced &&
    !/forced|signs|标牌|招牌|仅歌词|僅歌詞|强制|強制/i.test(track.title))
  const matches=candidates.filter(track=>matchesLanguage(track,language))
  if (!language.startsWith('zh')) {
    return matches[0]
  }
  const script=language==='zh-Hant'?/hant|繁体|繁體|cht|zh-tw|zh-hk/i:/hans|简体|簡體|chs|zh-cn/i
  return matches.find(track=>script.test(track.lang+' '+track.title))??
    matches.find(track=>/双语|雙語|中英/.test(track.title))??matches[0]
}

/** 优先恢复用户明确选择的可用轨道，字幕关闭也属于显式选择。 */
export function resolveTrack(tracks:Track[],kind:Track['kind'],stored:string|null,language=kind==='sub'?'zh':'original') {
  if (kind==='sub' && stored==='0') {
    return 0
  }
  const selected=tracks.find(track=>track.kind===kind && track.id===Number(stored))
  if (selected) {
    return selected.id
  }
  if (kind==='audio') {
    return tracks.find(track=>track.kind==='audio' && matchesLanguage(track,language))?.id
  }
  return language==='off'?0:preferredSubtitle(tracks,language)?.id
}

const naturalOrder=new Intl.Collator(undefined,{numeric:true,sensitivity:'base'})

/** 只展示实际识别到的本地季号；未标季的文件保留在独立分组。 */
export function localSeasons(entries:Item[]) {
  const groups=new Map<string,Item[]>()
  for (const item of entries) {
    const number=/^S(\d+)(?:E\d+)?$/.exec(item.detail)?.[1]
    const key='season:.local:'+(number??'other')
    const members=groups.get(key)??[]
    members.push(item)
    groups.set(key,members)
  }
  const options=Array.from(groups.keys(),key=>{
    const number=key.slice('season:.local:'.length)
    return {key,name:number==='other'?'':String(Number(number)),detail:number,folder:true}
  }).sort((left,right)=>naturalOrder.compare(left.detail,right.detail))
  const first=options.find(item=>Number(item.detail)>0)??options[0]
  return {groups,options,first}
}

/** 分季页按数字集号排序，不把标题字母顺序误当播放顺序。 */
export function episodeOrder(items:Item[]) {
  return [...items].sort((left,right)=>naturalOrder.compare(left.detail,right.detail) || naturalOrder.compare(left.name,right.name))
}

/** 仅明确识别出的同剧单集加入自动连播序列，普通目录仍可手动切换。 */
export function selectionFor(item:Item,id:string,trail:Item[]):Selection {
  const parent=trail.at(-1)
  const series=parent?.key.startsWith('season:')?trail.at(-2):parent
  const art=item.feature?.cover || item.feature?.backdrop?item:series
  const base={id,key:item.key,name:item.name,artKey:art?.artKey??art?.key,tags:art?.feature?.tags}
  const local=/^S(\d+)E(\d+)$/.exec(item.detail)
  if (series?.key.startsWith('["show"') && local) {
    return {...base,seriesName:series.name||undefined,season:series.key+':'+local[1],seasonNumber:Number(local[1]),episode:Number(local[2])}
  }
  if (parent?.key.startsWith('season:') && /^#\d+$/.test(item.detail)) {
    const seriesName=item.feature?.seriesName||series?.name||undefined
    const name=[seriesName,parent.name===seriesName?'':parent.name,item.detail,item.name===item.detail?'':item.name].filter(Boolean).join(' · ')
    const seasonNumber=item.feature?.seasonNumber??(/^#\d+$/.test(parent.detail)?Number(parent.detail.slice(1)):undefined)
    return {...base,name,seriesName,season:parent.key,seasonNumber,episode:Number(item.detail.slice(1))}
  }
  return base
}

/** 兼容旧版续播展示名；集号、季号和单集名都不能代替剧名。 */
export function seriesTitle(item:Selection) {
  if (item.seriesName?.trim()) {
    return item.seriesName.trim()
  }
  const [first,...rest]=item.name.split(' · ')
  if (!rest.length || /^(?:#\s*\d+|S\d+E\d+|Season\s*\d+|第\s*\d+\s*[季集])$/i.test(first.trim())) {
    return ''
  }
  return first.trim()
}

/** 用原记录补足季目录缺少的上下文；真实单集元数据优先，不串入当前浏览的剧。 */
export function restoredEpisodes(title:Selection,entries:Item[]) {
  if (!title.season || !title.id) {
    return []
  }
  const season=title.season
  const remote=season.startsWith('season:')
  const key=remote?season:season.slice(0,season.lastIndexOf(':'))
  const parent={key,name:'',detail:'',folder:true,artKey:title.artKey}
  const seriesName=seriesTitle(title)
  return episodeOrder(entries).filter(item=>!item.folder).map(item=>{
    const selection=selectionFor(item,title.id!,[parent])
    const name=remote && !selection.seriesName && seriesName?seriesName+' · '+selection.name:selection.name
    return {...selection,name,seriesName:selection.seriesName||seriesName||undefined,seasonNumber:selection.seasonNumber??title.seasonNumber}
  }).filter(item=>item.season===season)
}

/** 仅恢复封面定位信息，不保存媒体地址、简介或整条播放队列。 */
export function savedCover(entry:SavedTitle,source:string):Item {
  const tags=entry.tags
  return {key:entry.key,artKey:entry.artKey,name:entry.name,folder:false,detail:source,
    feature:tags?{tags,cover:!!tags[0],backdrop:!!tags[1],overview:'',genres:[],rating:null,minutes:null}:undefined}
}

/** 只接受同一来源、同一部剧的下一正季第一集，不能从特别篇自动转场。 */
export function nextSeason(current:Selection,next:Selection) {
  if (!current.id || !current.season || !current.seasonNumber || !current.episode || current.id!==next.id ||
    next.seasonNumber!==current.seasonNumber+1 || next.episode!==1 || !next.season || next.season===current.season) {
    return false
  }
  const series=current.season.slice(0,current.season.lastIndexOf(':'))
  return (series.startsWith('season:') || series.startsWith('["show"')) && series===next.season.slice(0,next.season.lastIndexOf(':'))
}

/** 缺集、重复版本或未识别的剧集不自动连播。 */
export function followingEpisode(queue:Selection[],index:number) {
  const current=queue[index]
  const next=queue[index+1]
  if (!current?.season || !current.episode || !next || current.id!==next.id) {
    return undefined
  }
  if (current.season===next.season ? next.episode!==current.episode+1 : !nextSeason(current,next)) {
    return undefined
  }
  const previous=queue[index-1]
  const after=queue[index+2]
  if ((previous?.season===current.season && previous.episode===current.episode) ||
      (after && after.season===next.season && after.episode===next.episode)) {
    return undefined
  }
  return next
}

/** 避免文件列表把第十集排在第二集前面，目录始终靠前。 */
export function visibleItems(items:Item[],search:string) {
  const keyword=search.trim().toLocaleLowerCase()
  return items.filter(item=>item.name.toLocaleLowerCase().includes(keyword))
    .sort((left,right)=>Number(right.folder)-Number(left.folder) || naturalOrder.compare(left.name,right.name))
}

/** 只有最后一次浏览请求可以覆盖当前列表，允许离线来源延迟返回。 */
export function requestGate() {
  let revision = 0
  return () => {
    const current = ++revision
    return () => revision === current
  }
}
