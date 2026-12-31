import { computed, shallowRef, type Ref } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { visibleItems, type Card, type SavedTitle, type SearchHit, type Source } from '@/shared/media/domain'
import { favoriteFor, fileKey, groupMovies, isSeparated, movieProgress, recommendCopy, type MovieGroup } from '../model/movieGroups'
import { saveFavorites } from '@/shared/media/history'

export interface MovieWork extends MovieGroup {
  recommended:SearchHit
  pinned:boolean
}

export type MovieLookup=Pick<ReadonlyMap<string,MovieWork>,'get'>

interface ShelfSignals {
  priorities:Map<string,number>
  pinned:Set<number>
  ranked:Set<number>
}

interface LibrarySnapshot {
  positions:Map<string,number>
  blocked:Set<string>
  disks:Set<string>
  selected?:string
  signals:ShelfSignals
  view:ReturnType<typeof libraryView>
}

/** 单源页面只解析可见作品；统一页首次读取时才补全同一快照里的其他作品。 */
function libraryView(files:Map<string,number>,cache:MovieWork[],resolve:(index:number)=>MovieWork) {
  return {
    cache,
    /** 同一作品的不同文件必须指向同一实例，供收藏和合集去重。 */
    get(key:string) {
      const index=files.get(key)
      if (index===undefined) {
        return
      }
      return cache[index]??=resolve(index)
    },
    /** 对外返回前补齐所有空位，不让稀疏数组进入海报排序。 */
    all() {
      for (let index=0;index<cache.length;index++) {
        cache[index]??=resolve(index)
      }
      return cache
    }
  }
}

/** 文件位置只由目录决定，收藏或推荐变化不重建全库的文件键。 */
function filePositions(groups:MovieGroup[]) {
  const positions=new Map<string,number>()
  for (const [index,group] of groups.entries()) {
    for (const hit of group.copies) {
      positions.set(fileKey(hit.id,hit.item.key),index)
    }
  }
  return positions
}

/** 仅保留影响推荐的有效断点时间。单文件的进度条仍从完整记录读取。 */
function shelfSignals(catalog:MovieGroup[],files:Map<string,number>,saved:SavedTitle[],
  records:Map<string,SavedTitle>,shows:Map<string,SavedTitle>):ShelfSignals {
  const priorities=new Map<string,number>()
  const ranked=new Set<number>()
  const pinned=new Set<number>()
  for (const title of saved) {
    if (title.pinned) {
      const index=files.get(fileKey(title.id,title.key))
      if (index!==undefined) {
        pinned.add(index)
      }
    }
  }
  for (const [entries,series] of [[records,false],[shows,true]] as const) {
    for (const [key,title] of entries) {
      const index=files.get(key)
      if (index===undefined || title.finished || catalog[index].copies.length===1 ||
          catalog[index].copies[0].item.folder!==series) {
        continue
      }
      priorities.set(key,title.updatedAt??0)
      ranked.add(index)
    }
  }
  return {priorities,ranked,pinned}
}

/** 同一目录双向比较稀疏记录，删除断点、完播和取消收藏也要触发重算。 */
function changedWorks(files:Map<string,number>,prior:ShelfSignals,current:ShelfSignals) {
  const changed=new Set<number>()
  for (const [left,right] of [[prior,current],[current,prior]]) {
    for (const index of left.pinned) {
      if (!right.pinned.has(index)) {
        changed.add(index)
      }
    }
    for (const [key,priority] of left.priorities) {
      if (right.priorities.get(key)!==priority) {
        const index=files.get(key)
        if (index!==undefined) {
          changed.add(index)
        }
      }
    }
  }
  return changed
}

type LibraryRow=SearchHit|[string,string,(SearchHit['item']|number)[]]

/** 按原顺序还原共享目录；本地整剧沿用智能片库分组键和代表文件封面。 */
export function libraryGroups(rows:LibraryRow[]) {
  const hits:SearchHit[]=[]
  const dictionary:SearchHit['item'][]=[]
  for (const hit of rows) {
    if (Array.isArray(hit)) {
      const [id,parent,items]=hit
      for (const entry of items) {
        const item=typeof entry==='number'?dictionary[entry]:entry
        if (!item) {
          throw new Error('Invalid library reference')
        }
        if (typeof entry!=='number') {
          dictionary.push(item)
        }
        hits.push({id,parent,item,series:null})
      }
      continue
    }
    if (!hit.series) {
      hits.push(hit)
      continue
    }
    const key=JSON.stringify(['show',hit.series.toLocaleLowerCase(),null])
    hits.push({...hit,item:{...hit.item,key,artKey:hit.item.key,folder:true,detail:''}})
  }
  return groupMovies(hits,true)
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
export function displayShelf(saved:SavedTitle[],works:MovieLookup) {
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

/** 在重计算之间让出一次绘制机会，最小化后没有动画帧时仍可完成索引。 */
function yieldLibraryFrame() {
  return new Promise<void>(resolve=>{
    const timeout=setTimeout(resolve,80)
    requestAnimationFrame(()=>{
      clearTimeout(timeout)
      setTimeout(resolve,0)
    })
  })
}

/** 按本机索引构建跨源映射。目录变更后按需重读，导航和切换片源不重复查询。 */
export function useMovieLibrary(sources:Ref<Source[]>,active:Ref<Source|undefined>,saved:Ref<SavedTitle[]>,
  offline:Ref<Set<string>>,expired:Ref<Set<string>>) {
  const index=shallowRef({groups:[] as MovieGroup[],positions:new Map<string,number>()})
  const groups=computed(()=>index.value.groups)
  const positions=computed(()=>index.value.positions)
  const progress=computed(()=>movieProgress(saved.value))
  const episodes=computed(()=>showProgress(progress.value))
  const signals=computed(()=>shelfSignals(groups.value,positions.value,saved.value,progress.value,episodes.value))
  const unavailable=computed(()=>new Set([...offline.value,...expired.value]))
  const local=computed(()=>new Set(sources.value.filter(source=>source.kind==='local').map(source=>source.id)))
  const snapshot=computed<LibrarySnapshot>(previous=>{
    const catalog=groups.value
    const files=positions.value
    const records=progress.value
    const shows=episodes.value
    const current=signals.value
    const blocked=unavailable.value
    const disks=local.value
    const selected=active.value?.id
    const empty=new Map<string,SavedTitle>()
    /** 捕获当前目录和推荐依据，旧视图延迟查找时不读取新来源的状态。 */
    function resolve(index:number):MovieWork {
      const group=catalog[index]
      const history=group.copies[0].item.folder?shows:records
      const recommended=recommendCopy(group,current.ranked.has(index)?history:empty,blocked,disks,selected)
      return {...group,pinned:current.pinned.has(index),recommended}
    }
    const state={positions:files,blocked,disks,selected,signals:current}
    if (!previous || previous.positions!==files || previous.selected!==selected) {
      return {...state,view:libraryView(files,new Array<MovieWork>(catalog.length),resolve)}
    }
    const rerank=previous.blocked!==blocked || previous.disks!==disks
    const priorWorks=previous.view.cache
    let next=rerank?priorWorks.slice():priorWorks
    for (const index of rerank?catalog.keys():changedWorks(files,previous.signals,current)) {
      const prior=priorWorks[index]
      if (rerank && !prior) {
        continue
      }
      const updated=resolve(index)
      if (prior && prior.pinned===updated.pinned && prior.recommended===updated.recommended) {
        continue
      }
      if (next===priorWorks) {
        next=priorWorks.slice()
      }
      next[index]=updated
    }
    return {...state,view:next===priorWorks?previous.view:libraryView(files,next,resolve)}
  })
  const view=computed(()=>snapshot.value.view)
  const works=computed(()=>view.value.all())
  const byFile=computed<MovieLookup>(()=>view.value)
  const shelf=computed(()=>displayShelf(saved.value,byFile.value))
  let request:Promise<void>|undefined

  /** 清除请求引用，旧响应即使晚到也不能复活已移除的文件。 */
  function invalidate(clear=false) {
    request=undefined
    if (clear) {
      index.value={groups:[],positions:new Map()}
    }
  }

  /** 并发打开详情和首页共享同一查询，失败后允许重试。 */
  async function load():Promise<void> {
    if (sources.value.length<2) {
      return
    }
    if (!request) {
      const start=performance.now()
      const current=invoke<ArrayBuffer>('movie_library',{shared:true}).then(async bytes=>{
        if (request===current) {
          const received=performance.now()
          const [hits,waitMs,indexMs]=JSON.parse(new TextDecoder().decode(bytes)) as [LibraryRow[],number,number]
          const parsed=performance.now()
          const large=bytes.byteLength>=2*1024*1024 && typeof requestAnimationFrame==='function'
          if (large && parsed-received>=10) {
            await yieldLibraryFrame()
            if (request!==current) {
              return
            }
          }
          const grouping=performance.now()
          const grouped=libraryGroups(hits)
          const groupedAt=performance.now()
          if (large && groupedAt-received>=12) {
            await yieldLibraryFrame()
            if (request!==current) {
              return
            }
          }
          const mapping=performance.now()
          const files=filePositions(grouped)
          const mappedAt=performance.now()
          if (large) {
            await yieldLibraryFrame()
            if (request!==current) {
              return
            }
          }
          index.value={groups:grouped,positions:files}
          if (import.meta.env.DEV) {
            const end=performance.now()
            performance.clearMarks('waveflow:library')
            performance.mark('waveflow:library',{detail:{
              waitMs,indexMs,ipcMs:Math.round(received-start)-waitMs-indexMs,decodeMs:Math.round(parsed-received),
              bytes:bytes.byteLength,groupMs:Math.round(groupedAt-grouping),mapMs:Math.round(mappedAt-mapping),end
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
