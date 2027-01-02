import { shallowRef } from 'vue'
import { checkpoint, selectionFor, type SavedTitle, type SearchHit } from '@/shared/media/domain'

export interface MovieGroup {
  identities:string[]
  copies:SearchHit[]
}

/** 电影与整剧分开归组；文件夹、季和单集不能凭相同编号合并。 */
function identities(hit:SearchHit,includeShows:boolean) {
  const show=includeShows && hit.item.folder && (hit.item.key.startsWith('series:') || hit.item.key.startsWith('["show"'))
  const ids=show?hit.item.feature?.showIds:hit.item.feature?.movieIds
  if (!ids || !show && (hit.item.folder || hit.series) || hit.parent.startsWith('season:')) {
    return []
  }
  const prefix=show?'tv-':''
  const keys:string[]=[]
  if (ids.imdb && /^tt\d{7,8}$/.test(ids.imdb) && !/^tt0+$/.test(ids.imdb)) {
    keys.push(prefix+'imdb:'+ids.imdb)
  }
  if (ids.tmdb && Number.isSafeInteger(ids.tmdb) && ids.tmdb>0) {
    keys.push(prefix+'tmdb:'+ids.tmdb)
  }
  return keys
}

/** 两种编号只通过同时带两者的影片关联；整组有冲突时全部保留独立条目，不受来源顺序影响。 */
export function groupMovies(hits:SearchHit[],includeShows=false):MovieGroup[] {
  const links=new Map<string,number[]>()
  const keys=hits.map(hit=>identities(hit,includeShows))
  if (keys.every(ids=>ids.length<=1)) {
    const result:MovieGroup[]=[]
    const single=new Map<string,MovieGroup>()
    for (const [index,ids] of keys.entries()) {
      const existing=ids.length?single.get(ids[0]):undefined
      if (existing) {
        existing.copies.push(hits[index])
        continue
      }
      const group={identities:ids,copies:[hits[index]]}
      result.push(group)
      if (ids.length) {
        single.set(ids[0],group)
      }
    }
    return result
  }
  for (const [index,ids] of keys.entries()) {
    for (const id of ids) {
      const members=links.get(id)??[]
      members.push(index)
      links.set(id,members)
    }
  }
  const groups=new Map<number,MovieGroup>()
  const visited=new Set<number>()
  for (const index of hits.keys()) {
    if (visited.has(index)) {
      continue
    }
    const members=[index]
    visited.add(index)
    const all=new Set<string>()
    for (const current of members) {
      for (const id of keys[current]) {
        if (all.has(id)) {
          continue
        }
        all.add(id)
        for (const linked of links.get(id)??[]) {
          if (!visited.has(linked)) {
            visited.add(linked)
            members.push(linked)
          }
        }
      }
    }
    const namespaces=new Set([...all].map(id=>id.split(':')[0]))
    if (namespaces.size!==all.size) {
      for (const member of members) {
        groups.set(member,{identities:[],copies:[hits[member]]})
      }
      continue
    }
    members.sort((left,right)=>left-right)
    groups.set(index,{identities:[...all],copies:members.map(member=>hits[member])})
  }
  return [...groups.entries()].sort(([left],[right])=>left-right).map(([,group])=>group)
}

/** 拆分偏好只记录公开编号，不写来源地址、目录名或播放记录。 */
function groupPreference(id:string) {
  return 'separateMovie:'+id
}

const separated=shallowRef<Set<string>>()

/** 首次归组只读取一次持久化偏好，避免大库每张海报都同步访问存储。 */
function separatedKeys() {
  separated.value??=new Set(Object.keys(localStorage).filter(key=>key.startsWith('separateMovie:') && localStorage.getItem(key)==='1'))
  return separated.value
}

/** 首页与全库搜索共享同一拆分状态，单文件无需访问偏好存储。 */
export function isSeparated(group:MovieGroup) {
  if (group.copies.length<2) {
    return false
  }
  const keys=separatedKeys()
  return keys.size>0 && group.identities.some(id=>keys.has(groupPreference(id)))
}

/** 拆分只改变海报展示，不改变收藏范围和文件断点。 */
export function separateMovie(group:MovieGroup,split:boolean) {
  const next=new Set(separatedKeys())
  for (const id of group.identities) {
    const key=groupPreference(id)
    if (split) {
      localStorage.setItem(key,'1')
      next.add(key)
    } else {
      localStorage.removeItem(key)
      next.delete(key)
    }
  }
  separated.value=next
}

/** 索引键仅在展示层使用，播放和图片请求始终使用原始来源与文件键。 */
export function fileKey(id:string,key:string) {
  return JSON.stringify([id,key])
}

/** 只把有效的未完成记录用于推荐，同一文件优先最近的播放版本。 */
export function movieProgress(saved:SavedTitle[]) {
  const progress=new Map<string,SavedTitle>()
  for (const entry of saved) {
    if (entry.pinned || !entry.finished && !checkpoint(entry.position,entry.duration)) {
      continue
    }
    const key=fileKey(entry.id,entry.key)
    const previous=progress.get(key)
    if (!previous || previous.finished && !entry.finished ||
      !!previous.finished===!!entry.finished && (entry.updatedAt??0)>(previous.updatedAt??0)) {
      progress.set(key,entry)
    }
  }
  return progress
}

/** 不探测服务器。已知不可用的来源排后，其余优先最近断点、本地文件和当前来源。 */
export function recommendCopy(group:MovieGroup,progress:Map<string,SavedTitle>,unavailable:Set<string>,local:Set<string>,active?:string) {
  if (group.copies.length===1) {
    return group.copies[0]
  }
  if (!progress.size && !unavailable.size && !local.size) {
    return group.copies.find(copy=>copy.id===active)??group.copies[0]
  }
  const rank=(hit:SearchHit)=>{
    const record=progress.size?progress.get(fileKey(hit.id,hit.item.key)):undefined
    return [Number(!unavailable.has(hit.id)),record && !record.finished?1+(record.updatedAt??0):0,
      Number(local.has(hit.id)),Number(active===hit.id)]
  }
  return group.copies.reduce((best,copy)=>{
    const previous=rank(best)
    for (const [index,score] of rank(copy).entries()) {
      if (score!==previous[index]) {
        return score>previous[index]?copy:best
      }
    }
    return best
  })
}

/** 每个文件保留自己的封面与播放定位，收藏不携带版本和进度。 */
export function favoriteFor(hit:SearchHit):SavedTitle {
  return {...selectionFor(hit.item,hit.id,[]),id:hit.id,pinned:true,position:0,duration:0}
}
