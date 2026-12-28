import { computed, shallowRef, type Ref } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { visibleItems, type Card, type SavedTitle, type SearchHit, type Source } from './domain'
import { favoriteFor, fileKey, groupMovies, isSeparated, movieProgress, recommendCopy, type MovieGroup } from './movieGroups'
import { saveFavorites } from './history'

export interface MovieWork extends MovieGroup {
  recommended:SearchHit
  pinned:boolean
}

/** 本地整剧使用智能片库相同的分组键，封面仍从代表文件读取。 */
export function libraryGroups(hits:SearchHit[]) {
  return groupMovies(hits.map(hit=>{
    if (!hit.series) {
      return hit
    }
    const key=JSON.stringify(['show',hit.series.toLocaleLowerCase(),null])
    return {...hit,item:{...hit.item,key,artKey:hit.item.key,folder:true,detail:''}}
  }),true)
}

/** 整剧推荐仅参考最近的有效单集记录，播放和收藏仍按原集号与来源处理。 */
export function showProgress(progress:Map<string,SavedTitle>) {
  const shows=new Map<string,SavedTitle>()
  for (const entry of progress.values()) {
    if (!entry.season || entry.finished) {
      continue
    }
    const parent=entry.season.slice(0,entry.season.lastIndexOf(':'))
    const show=parent.startsWith('season:')?'series:'+parent.slice(7):parent
    const key=fileKey(entry.id,show)
    const previous=shows.get(key)
    if (!previous || (previous.updatedAt??0)<(entry.updatedAt??0)) {
      shows.set(key,entry)
    }
  }
  return shows
}

/** 已有的单文件收藏也按作品展示，未匹配记录和各版本的观看历史原样保留。 */
export function displayShelf(saved:SavedTitle[],works:Map<string,MovieWork>) {
  const shown=new Set<MovieWork>()
  const entries:SavedTitle[]=[]
  for (const title of saved) {
    const work=title.pinned?works.get(fileKey(title.id,title.key)):undefined
    if (!work || work.copies.length===1) {
      entries.push(title)
      continue
    }
    if (!shown.has(work)) {
      shown.add(work)
      entries.push(favoriteFor(work.recommended))
    }
  }
  return entries
}

/** 先匹配各语言别名再选海报。拆分后只匹配各自的标题，不更改推荐文件。 */
export function moviePosters(works:MovieWork[],search:string):Card[] {
  const term=search.trim().toLocaleLowerCase()
  const cards:Card[]=[]
  for (const work of works) {
    const matches=term?work.copies.filter(copy=>copy.item.name.toLocaleLowerCase().includes(term)):work.copies
    if (!matches.length) {
      continue
    }
    for (const hit of isSeparated(work)?matches:[work.recommended]) {
      cards.push({...hit.item,sourceId:hit.id})
    }
  }
  return visibleItems(cards,'')
}

/** 按本机索引构建跨源映射。目录变更后按需重读，导航和切换片源不重复查询。 */
export function useMovieLibrary(sources:Ref<Source[]>,active:Ref<Source|undefined>,saved:Ref<SavedTitle[]>,
  offline:Ref<Set<string>>,expired:Ref<Set<string>>) {
  const groups=shallowRef<MovieGroup[]>([])
  const progress=computed(()=>movieProgress(saved.value))
  const unavailable=computed(()=>new Set([...offline.value,...expired.value]))
  const works=computed(()=>{
    const local=new Set(sources.value.filter(source=>source.kind==='local').map(source=>source.id))
    const shows=showProgress(progress.value)
    const pins=new Set(saved.value.filter(title=>title.pinned).map(title=>fileKey(title.id,title.key)))
    return groups.value.map(group=>({
      ...group,
      pinned:pins.size>0 && group.copies.some(hit=>pins.has(fileKey(hit.id,hit.item.key))),
      recommended:recommendCopy(group,group.copies[0].item.folder?shows:progress.value,unavailable.value,local,active.value?.id)
    }))
  })
  const byFile=computed(()=>{
    const index=new Map<string,MovieWork>()
    for (const work of works.value) {
      for (const copy of work.copies) {
        index.set(fileKey(copy.id,copy.item.key),work)
      }
    }
    return index
  })
  const shelf=computed(()=>displayShelf(saved.value,byFile.value))
  let request:Promise<void>|undefined

  /** 清除请求引用，旧响应即使晚到也不能复活已移除的文件。 */
  function invalidate(clear=false) {
    request=undefined
    if (clear) {
      groups.value=[]
    }
  }

  /** 并发打开详情和首页共享同一查询，失败后允许重试。 */
  async function load():Promise<void> {
    if (sources.value.length<2) {
      return
    }
    if (!request) {
      const start=performance.now()
      const current=invoke<ArrayBuffer>('movie_library').then(bytes=>{
        if (request===current) {
          const [hits,waitMs,indexMs]=JSON.parse(new TextDecoder().decode(bytes)) as [SearchHit[],number,number]
          const received=performance.now()
          groups.value=libraryGroups(hits)
          if (import.meta.env.DEV) {
            const end=performance.now()
            performance.clearMarks('waveflow:library')
            performance.mark('waveflow:library',{detail:{
              waitMs,indexMs,ipcMs:Math.round(received-start)-waitMs-indexMs,
              groupMs:Math.round(end-received),end
            }})
          }
        }
      }).catch(error=>{
        if (request===current) {
          invalidate(true)
          throw error
        }
      })
      request=current
    }
    const pending=request
    await pending
    if (pending!==request) {
      await load()
    }
  }

  /** 只给旧收藏缺失的其他来源补记录，删除原来源后仍可播放；不搬运断点。 */
  async function preserveFavorites(id:string) {
    if (sources.value.length<2 || !saved.value.some(entry=>entry.id===id && entry.pinned)) {
      return
    }
    await load()
    const pins=new Set(saved.value.filter(entry=>entry.pinned).map(entry=>fileKey(entry.id,entry.key)))
    const additions:SavedTitle[]=[]
    for (const work of works.value) {
      if (!work.copies.some(hit=>hit.id===id && pins.has(fileKey(id,hit.item.key)))) {
        continue
      }
      for (const copy of work.copies) {
        if (copy.id!==id && !pins.has(fileKey(copy.id,copy.item.key))) {
          additions.push(favoriteFor(copy))
        }
      }
    }
    if (additions.length) {
      await saveFavorites(additions)
    }
  }

  return {works,byFile,shelf,progress,unavailable,load,invalidate,preserveFavorites}
}
