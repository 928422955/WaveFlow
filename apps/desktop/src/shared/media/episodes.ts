import { type Item, type Selection, type SavedTitle } from './types'
import { naturalOrder } from './files'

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

/** 仅报告同季明确集号之间的空档，不推断首尾缺集，也不展开巨大的数字区间。 */
export function episodeGaps(items:Item[],season:Item) {
  const number=Number(season.detail.replace(/^#/,''))
  if (!Number.isSafeInteger(number) || number<=0 || !season.key.startsWith('season:')) {
    return []
  }
  const episodes=new Set<number>()
  const local=season.key.startsWith('season:.local:')
  for (const item of items) {
    const match=local?/^S(\d+)E(\d+)$/.exec(item.detail):/^#(\d+)$/.exec(item.detail)
    if (!match || item.folder || (local && Number(match[1])!==number) ||
      (item.feature?.seasonNumber!=null && item.feature.seasonNumber!==number)) {
      return []
    }
    const episode=Number(match.at(-1))
    if (!Number.isSafeInteger(episode) || episode<1) {
      return []
    }
    episodes.add(episode)
  }
  const gaps:string[]=[]
  let previous=0
  for (const episode of [...episodes].sort((left,right)=>left-right)) {
    if (previous && episode>previous+1) {
      gaps.push(episode===previous+2?String(previous+1):String(previous+1)+'–'+(episode-1))
    }
    previous=episode
  }
  return gaps
}

/** 分季页按数字集号排序，不把标题字母顺序误当播放顺序。 */
export function episodeOrder(items:Item[]) {
  return [...items].sort((left,right)=>naturalOrder.compare(left.detail,right.detail) || naturalOrder.compare(left.name,right.name))
}

/** 特别篇目录可缺少季号，不把未知季或普通数字标题强行归为第零季。 */
export function isSpecialSeason(item:Item) {
  return /^#?0+$/.test(item.detail) || specialLabel(item.name)
}

/** 仅接受标题开头有明确边界的番外标记，避免把 Space 等普通片名误当 SP。 */
function specialLabel(name:string) {
  const title=name.normalize('NFKC').trim()
  return /^(?:sp|ova|oad|特别篇|特別篇|番外篇?)(?=$|[\s.:#_\-\d])/i.test(title) ||
    /^(?:specials?|extras?)(?=$|[.:#_-]|\s*\d)/i.test(title) ||
    /(?:^|[. _-])(?:s0+e|sp|ova|oad)[. _-]*\d+(?=$|[. :#_-])/i.test(title)
}

/** 只比较明确标题，去除本地集号和扩展名，不用同一编号代替标题。 */
function specialTitle(item:Item) {
  const title=item.name.normalize('NFKC').toLowerCase()
    .replace(/\.(?:mkv|mp4|avi|mov|m4v|ts|webm)$/i,'')
    .replace(/^(?:.*?[. _-])?(?:s0+e|sp|specials?|ova|oad|extras?|特别篇|特別篇|番外篇?)[. #_-]*\d+(?:[.: _-]+|$)/i,'')
    .replace(/[._\s]+/g,' ').trim()
  return /^(?:sp|specials?|ova|oad|extras?|特别篇|特別篇|番外篇?|(?:(?:episode|part|第|#)\s*)?\d+\s*(?:集|话|話)?)$/i.test(title)?'':title
}

/** 本地文件的显式正季编号与服务端季号一样，不能凭同名切到特别篇。 */
function specialCandidate(item:Item) {
  const local=/^S(\d+)E\d+$/i.exec(item.detail)
  return !item.folder && !Number(local?.[1]??0) && (item.feature?.seasonNumber??0)===0
}

/** 特别篇在不同片源的编号可能完全不同；找不到唯一匹配就留在原来源。 */
export function matchSpecial(item:Item,entries:Item[]) {
  const title=specialTitle(item)
  if (!title || !specialCandidate(item)) {
    return
  }
  const candidates=entries.filter(entry=>specialCandidate(entry) && specialTitle(entry)===title)
  return candidates.length===1?candidates[0]:undefined
}

/** 仅明确识别出的同剧单集加入自动连播序列，普通目录仍可手动切换。 */
export function selectionFor(item:Item,id:string,trail:Item[]):Selection {
  const parent=trail.at(-1)
  const series=parent?.matchedSeason || parent?.key.startsWith('season:')?trail.at(-2):parent
  const art=item.feature?.cover || item.feature?.backdrop?item:series
  const base={id,key:item.key,name:item.name,artKey:art?.artKey??art?.key,tags:art?.feature?.tags}
  const local=/^S(\d+)E(\d+)$/.exec(item.detail)
  if (series?.key.startsWith('["show"') && local) {
    return {...base,seriesName:series.name||undefined,season:series.key+':'+local[1],seasonNumber:Number(local[1]),episode:Number(local[2]),
      autoplayBlocked:specialLabel(item.name)||undefined}
  }
  if (parent?.key.startsWith('season:') && /^#\d+$/.test(item.detail)) {
    const seriesName=item.feature?.seriesName||series?.name||undefined
    const name=[seriesName,parent.name===seriesName?'':parent.name,item.detail,item.name===item.detail?'':item.name].filter(Boolean).join(' · ')
    const parentNumber=/^#\d+$/.test(parent.detail)?Number(parent.detail.slice(1)):undefined
    const seasonNumber=isSpecialSeason(parent)?0:item.feature?.seasonNumber??parentNumber
    const blocked=specialLabel(item.name) || parentNumber!==undefined && parentNumber!==seasonNumber
    return {...base,name,seriesName,season:parent.key,seasonNumber,episode:Number(item.detail.slice(1)),autoplayBlocked:blocked||undefined}
  }
  if (!item.folder && !parent?.matchedSeason && !parent?.key.startsWith('season:') && /^(?:19|20)\d{2}$/.test(item.detail)) {
    return {...base,movieYear:item.detail}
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
    const seasonNumber=title.seasonNumber===0?0:selection.seasonNumber??title.seasonNumber
    return {...selection,name,seriesName:selection.seriesName||seriesName||undefined,seasonNumber}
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
  if (current.autoplayBlocked || next.autoplayBlocked || !current.id || !current.season || !current.seasonNumber || !current.episode || current.id!==next.id ||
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
  if (!current?.season || !current.episode || !next || current.id!==next.id || current.autoplayBlocked || next.autoplayBlocked) {
    return undefined
  }
  if (current.seasonNumber===0 || next.seasonNumber===0 ||
      current.season===next.season && current.seasonNumber!==next.seasonNumber) {
    return undefined
  }
  if (current.season===next.season ? next.episode!==current.episode+1 : !nextSeason(current,next)) {
    return undefined
  }
  const ambiguous=queue.some((entry,offset)=>offset!==index && offset!==index+1 && entry.id===current.id &&
    (entry.season===current.season && entry.episode===current.episode ||
     entry.season===next.season && entry.episode===next.episode))
  if (ambiguous) {
    return undefined
  }
  return next
}
