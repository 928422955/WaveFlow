import { type Item, type Selection, type Indexed } from './types'

export const naturalOrder=new Intl.Collator(undefined,{numeric:true,sensitivity:'base'})
export const videoExtensions=['mkv','mp4','mov','avi','webm','m4v','ts','m2ts','flv','wmv','mts','mpg','mpeg','iso','bdmv','mpls']
export const subtitleExtensions=['srt','ass','ssa','vtt','sup','idx']

/** 原盘只接收标准索引与五位编号的播放列表，实际路径由原生端复核。 */
function fileName(path:string) {
  const parts=path.split(/[\\/]/)
  const name=parts.at(-1)??''
  const extension=name.split('.').pop()?.toLowerCase()??''
  switch (extension) {
    case 'bdmv':
      return /^index\.bdmv$/i.test(name) && parts.at(-2)?.toLowerCase()==='bdmv'?parts.at(-3):undefined
    case 'mpls':
      return /^\d{5}\.mpls$/i.test(name) && parts.at(-2)?.toLowerCase()==='playlist' && parts.at(-3)?.toLowerCase()==='bdmv'?parts.at(-4):undefined
    default:
      return videoExtensions.includes(extension)?name:undefined
  }
}

/** 文件选择器与拖放共用临时播放队列，不把单个视频的父目录添加为来源。 */
export function fileQueue(paths:string[]):Selection[] {
  const entries:Selection[]=[]
  for (const key of new Set(paths)) {
    const name=fileName(key)
    if (!name) {
      return []
    }
    entries.push({key,id:null,name})
  }
  return entries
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

/** 避免文件列表把第十集排在第二集前面，目录始终靠前。 */
export function visibleItems(items:Item[],search:string,order=naturalOrder) {
  const keyword=search.trim().toLocaleLowerCase()
  const matches=keyword?items.filter(item=>item.name.toLocaleLowerCase().includes(keyword)):items.slice()
  return matches.sort((left,right)=>Number(right.folder)-Number(left.folder) || order.compare(left.name,right.name))
}
