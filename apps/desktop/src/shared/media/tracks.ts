import { type Track, type SourceSubtitle } from './types'

/** 服务器可能重排字幕；仅恢复唯一匹配的名称、语言及强制标记。 */
export function savedSidecar(entries:SourceSubtitle[],saved:string|null) {
  if (!saved) {
    return
  }
  try {
    const wanted=JSON.parse(saved) as SourceSubtitle
    const matches=entries.flatMap((entry,index)=>
      entry.title===wanted.title && entry.lang===wanted.lang && entry.forced===wanted.forced?[index]:[])
    return matches.length===1?matches[0]:undefined
  } catch {
    return
  }
}

/** 复用内嵌轨的语言偏好，显式关闭时不自动选择远端字幕。 */
export function preferredSidecar(entries:SourceSubtitle[],saved:string|null,tracks:Track[],language='zh') {
  if (language==='off' || preferredSubtitle(tracks,language) || savedSubtitle(tracks,saved)!==undefined) {
    return undefined
  }
  return preferredSubtitle(entries.map((entry,index)=>({...entry,kind:'sub',id:index,selected:false})),language)?.id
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

/** 封装常把粤语和简繁字幕都标成 zh，优先读取标题里的明确标记。 */
function chineseVariant(track:SourceSubtitle) {
  const title=track.title
  if (/\bcantonese\b|粤语|粵語|广东话|廣東話/i.test(title)) {
    return 'yue'
  }
  if (/\b(?:simplified|chs|hans)\b|简体|簡體/i.test(title)) {
    return 'zh-Hans'
  }
  if (/\b(?:traditional|cht|hant)\b|繁体|繁體/i.test(title)) {
    return 'zh-Hant'
  }
  const code=track.lang.toLowerCase().replaceAll('_','-')
  if (/^(?:chs|zh-(?:hans|cn|sg))\b/.test(code)) {
    return 'zh-Hans'
  }
  if (/^(?:cht|zht|zh-(?:hant|tw|hk|mo))\b/.test(code)) {
    return 'zh-Hant'
  }
  return undefined
}

/** 将轨道语言和地区标记转换为当前界面的语言名。 */
export function trackLanguage(track:SourceSubtitle,names:Intl.DisplayNames) {
  const variant=chineseVariant(track)
  if (variant && matchesLanguage(track,'zh')) {
    return names.of(variant)??track.title
  }
  if (/^(?:por|pt)(?:[-_]br)?$/i.test(track.lang) && /^(?:brazilian(?: portuguese)?|portuguese \(brazil\))$/i.test(track.title.trim())) {
    return names.of('pt-BR')??track.title
  }
  return languageName(track.lang,names)
}

/** 只替换纯语言标题，带字幕组、版本或评论信息的原名保留。 */
export function trackTitle(track:SourceSubtitle,names:Intl.DisplayNames) {
  const title=track.title.trim()
  const language=trackLanguage(track,names)
  if (!title || title.toLowerCase()===track.lang.toLowerCase()) {
    return language
  }
  const simple=title.replace(/[()（）]/g,' ').replace(/\s+/g,' ').trim()
  if (language && /^(?:cantonese|(?:chinese|mandarin)(?: (?:simplified|traditional))?|(?:simplified|traditional)(?: chinese| mandarin)?|chs|cht|(?:简体|簡體|繁体|繁體)(?:中文)?|粤语|粵語|brazilian(?: portuguese)?|portuguese brazil)$/i.test(simple)) {
    return language
  }
  return title
}

const subtitleFormats:Record<string,string>={subrip:'SRT',srt:'SRT',ass:'ASS',ssa:'SSA',webvtt:'VTT',mov_text:'TX3G'}

/** 优先使用内核或媒体源的格式；搜索结果只认最后一个后缀，不把片名和字幕组当作格式。 */
export function subtitleFormat(name:string,codec?:string) {
  const suffix=name.trim().match(/\.(srt|ass)$/i)?.[1]
  const format=subtitleFormats[(codec || suffix || '').toLowerCase()]
  return format==='SRT' || format==='ASS'?format.toLowerCase():'other'
}

/** 图片字幕按位图缩放，不支持文字字体或描边预设。 */
export function bitmapFormat(codec?:string) {
  switch (codec?.toLowerCase()) {
    case 'hdmv_pgs_subtitle': case 'pgssub': case 'pgs': return 'PGS'
    case 'dvd_subtitle': case 'dvdsub': case 'vobsub': return 'VobSub'
    case 'dvb_subtitle': case 'dvbsub': return 'DVB'
  }
}

/** 同名字幕才补充格式，避免把内核的编解码器字段直接显示在菜单里。 */
export function subtitleRows(tracks:Track[],names:Intl.DisplayNames) {
  const counts=new Map<string,number>()
  const rows=tracks.map(track=>{
    const title=trackTitle(track,names)
    counts.set(title,(counts.get(title)??0)+1)
    return {track,title}
  })
  return rows.map(({track,title})=>{
    const duplicate=title && (counts.get(title)??0)>1
    const format=bitmapFormat(track.codec)??(duplicate?subtitleFormats[track.codec?.toLowerCase()??'']:undefined)
    return {track,title,format}
  })
}

/** 区分正片、评论和无障碍解说，不把同语种的解说轨当作普通配音。 */
function audioRole(title:string) {
  if (/commentar(?:y|ies)|评论|評論|导评|導評|讲评|講評|导演解说|導演解說|コメンタリー/i.test(title)) {
    return 'commentary'
  }
  if (/audio description|descriptive audio|\bdescribed\b|口述影像|无障碍|無障礙|视障|視障/i.test(title)) {
    return 'description'
  }
  return 'main'
}

/** 只记录可跨文件识别的音轨特征，不保存上一集的数字轨号。 */
export function audioProfile(track?:Track) {
  if (!track || track.kind!=='audio') {
    return
  }
  const title=track.title.trim().toLowerCase().replace(/\s+/g,' ').slice(0,160)
  const base=track.lang.trim().toLowerCase().split(/[-_]/)[0]
  let language=languageAliases[base]??base
  if (['zho','chi','cmn','chs','cht'].includes(language)) {
    language='zh'
  }
  if (/粤语|粵語|广东话|廣東話|cantonese/.test(title)) {
    language='yue'
  }
  if (!/^[a-z]{2,3}$/.test(language) || ['und','mul','zxx'].includes(language)) {
    return
  }
  return {language,role:audioRole(title),title,codec:track.codec?.toLowerCase()??'',channels:track.channels??0}
}

/** 只识别明确的配音地区，不用简繁字形、声道数或普通的“国语”猜版本。 */
function dubbing(title:unknown) {
  if (typeof title!=='string') {
    return
  }
  const taiwan=/[台臺](?:配|[湾灣](?:版|配音|国[语語]|國語|普通[话話]))|taiwan(?:ese)? mandarin/i.test(title)
  const mainland=/[陆陸]配|大[陆陸](?:版|配音|国[语語]|國語|普通[话話])|mainland mandarin/i.test(title)
  if (taiwan!==mainland) {
    return taiwan?'tw':'cn'
  }
}

/** 先匹配语种、用途和明确配音版本，再按标题、声道和编码择优；无匹配保留原片默认轨。 */
export function followingAudio(tracks:Track[],stored:string|null) {
  if (!stored) {
    return
  }
  let wanted:ReturnType<typeof audioProfile> & {id?:number}
  try {
    wanted=JSON.parse(stored)
  } catch {
    return
  }
  if (!wanted) {
    return
  }
  let best:Track|undefined
  let bestScore=-1
  const edition=wanted.language==='zh'?dubbing(wanted.title):undefined
  for (const track of tracks) {
    const candidate=audioProfile(track)
    if (!candidate || candidate.language!==wanted.language || candidate.role!==wanted.role) {
      continue
    }
    const variant=edition && dubbing(candidate.title)
    if (variant && variant!==edition) {
      continue
    }
    const score=(variant?16:0)+(candidate.title && candidate.title===wanted.title?8:0)+
      (candidate.channels && candidate.channels===wanted.channels?4:0)+
      (candidate.codec && candidate.codec===wanted.codec?2:0)+Number(track.id===wanted.id)+Number(track.selected)*0.5
    if (score>bestScore) {
      best=track
      bestScore=score
    }
  }
  return best?.id
}

/** 兼容媒体文件常用的两位、三位语言码和标题，未知语种保持原片选择。 */
export function matchesLanguage(track:SourceSubtitle,language:string) {
  const code=track.lang.toLowerCase().split(/[-_]/)[0]
  switch(language) {
    case 'zh':
    case 'zh-Hant':
      return ['zh','zho','chi','cmn','chs','cht','zht','yue'].includes(code) || /简体|簡體|繁体|繁體|中文|中英|chs|cht|国语|國語|普通话|普通話|粤语|粵語|\b(?:chinese|mandarin|cantonese)\b/i.test(track.title)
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
  const script=language==='zh-Hant'?'zh-Hant':'zh-Hans'
  return matches.find(track=>chineseVariant(track)===script)??
    matches.find(track=>/双语|雙語|中英/.test(track.title))??matches[0]
}

/** 记录内嵌字幕的语言、标题和格式，轨号只在相同特征中用于消歧。 */
export function subtitlePreference(track:Track) {
  const code=track.lang.trim().toLowerCase().replaceAll('_','-')
  const language=['chi','zho','cmn'].includes(code)?'zh':languageAliases[code]??code
  const title=track.title.normalize('NFKC').trim().toLowerCase().replace(/\s+/g,' ')
  return {id:track.id,language,title,forced:track.forced,codec:track.codec?.toLowerCase()??''}
}

/** 显式关闭和旧数字记录保持原义；重新封装后不把原编号误用于另一语种或强制字幕。 */
export function savedSubtitle(tracks:Track[],stored:string|null,transcoding=false) {
  if (!stored) {
    return
  }
  if (stored==='0') {
    return 0
  }
  if (!stored.startsWith('{')) {
    return transcoding?undefined:tracks.find(track=>track.kind==='sub' && track.id===Number(stored))?.id
  }
  let wanted:ReturnType<typeof subtitlePreference>
  try {
    wanted=JSON.parse(stored)
  } catch {
    return
  }
  const matches=tracks.filter(track=>track.kind==='sub').map(subtitlePreference).filter(track=>
    track.language===wanted.language && track.title===wanted.title && track.forced===wanted.forced &&
    track.codec===wanted.codec)
  const same=matches.find(track=>track.id===wanted.id)
  if (same) {
    return same.id
  }
  if (matches.length===1 && (wanted.title || wanted.language && wanted.language!=='und')) {
    return matches[0].id
  }
}

/** 副字幕只恢复明确匹配的轨道，不与主字幕重复，也不按首选语言猜测。 */
export function secondaryTrack(tracks:Track[],stored:string|null,primary:number) {
  if (!primary || !stored?.startsWith('{')) {
    return
  }
  const id=savedSubtitle(tracks,stored)
  return id && id!==primary?id:undefined
}

/** 优先恢复用户明确选择的可用轨道，字幕关闭也属于显式选择。 */
export function resolveTrack(tracks:Track[],kind:Track['kind'],stored:string|null,language=kind==='sub'?'zh':'original',profile:string|null=null,previous?:string) {
  if (kind==='sub') {
    return savedSubtitle(tracks,stored)??(language==='off'?0:preferredSubtitle(tracks,language)?.id)
  }
  if (stored?.startsWith('{')) {
    return followingAudio(tracks,stored)
  }
  const selected=tracks.find(track=>track.kind===kind && track.id===Number(stored))
  if (selected) {
    return selected.id
  }
  if (previous) {
    const matched=followingAudio(tracks,previous)
    if (matched!==undefined) {
      return matched
    }
  }
  if (language==='follow') {
    return followingAudio(tracks,profile)
  }
  return tracks.find(track=>track.kind==='audio' && audioRole(track.title)==='main' && matchesLanguage(track,language))?.id
}
