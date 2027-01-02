import { invoke } from '@tauri-apps/api/core'
import type { Card,Item } from '@/shared/media/domain'

export interface DirectoryPage {
  revision:string
  offset:number
  total:number
  entries:Item[]
  progress?:Item[]
}

interface Filter {
  section?:string
  sort?:string
  term?:string
  exclude?:string[]
}

type FetchPage=(query:Filter & {offset:number;anchor?:string})=>Promise<DirectoryPage|null>
interface Window {
  id:string
  key:string
  revision:string
  total:number
  offset:number
  query:Filter
  locate:(query:Filter,anchor:string)=>Promise<number>
  read:(filter:Filter,offset:number)=>Item[]|Promise<Item[]>
}

const windows=new WeakMap<Item[],Window>()
const liveProgress=new WeakMap<Item[],Item[]>()

/** 仅为分页目录登记游标；普通数组保持原引用，历史页释放后缓存随之释放。 */
export function bindDirectory(id:string,key:string,data:Item[]|DirectoryPage,
  fetch:FetchPage=query=>invoke('directory_page',{id,key,query})) {
  if (Array.isArray(data)) {
    return data
  }
  const {revision,entries,progress}=data
  if (progress?.length) {
    liveProgress.set(entries,progress)
  }
  const cache=new Map<string,Item[]|Promise<Item[]>>()
  /** 只查询目标在当前筛选和排序下的位置，尾后下标表示下架或已不匹配。 */
  async function locate(query:Filter,anchor:string) {
    const page=await fetch({...query,offset:0,anchor})
    if (!page || page.revision!==revision) {
      throw 'cancelled'
    }
    return page.offset<page.total?page.offset:-1
  }
  /** 同一修订最多保留八个附加窗口；迟到结果不得拼入另一版目录。 */
  function read(query:Filter,offset:number):Item[]|Promise<Item[]> {
    if (!offset && !query.term && !query.section && (!query.sort || query.sort==='title')) {
      return entries
    }
    const token=JSON.stringify([offset,query.section,query.term,query.sort,query.exclude])
    const cached=cache.get(token)
    if (cached) {
      cache.delete(token)
      cache.set(token,cached)
      return cached
    }
    const pending=fetch({...query,offset}).then(page=>{
      if (!page || page.revision!==revision || page.offset!==offset) {
        throw 'cancelled'
      }
      if (query.section==='filmSets') {
        page.entries=page.entries.map((cover):Card=>{
          const name=cover.feature!.filmSet!.trim()
          return {...cover,name,folder:true,artKey:cover.key,key:'filmSet:'+name,setName:name,parts:cover.feature?.parts}
        })
      }
      windows.set(page.entries,{id,key,revision,total:page.total,offset,query,read,locate})
      if (cache.get(token)===pending) {
        cache.set(token,page.entries)
      }
      return page.entries
    }).catch(error=>{
      if (cache.get(token)===pending) {
        cache.delete(token)
      }
      throw error
    })
    if (cache.size>=8) {
      cache.delete(cache.keys().next().value!)
    }
    cache.set(token,pending)
    return pending
  }
  windows.set(entries,{id,key,revision,total:data.total,offset:data.offset,query:{},read,locate})
  return entries
}

/** 只取本次联网结果的断点，绝不从 SQLite 的目录快照恢复观看状态。 */
export function takeProgress(entries:Item[]) {
  const values=liveProgress.get(entries)
  liveProgress.delete(entries)
  return values
}

/** 分页上下文以不可变数组为键，不能通过首批相同推断整库相同。 */
export function directoryWindow(items:Item[]) {
  return windows.get(items)
}

export function directorySlice(items:Item[],filter:Filter={},offset=0) {
  const page=windows.get(items)
  if (!page) {
    return items
  }
  const query={...page.query,...filter}
  if ((query.section==='unwatched' || query.section==='catalog') && !query.exclude?.length &&
      !page.offset && !page.query.section && !page.query.term && (!page.query.sort || page.query.sort==='title') &&
      items.some(item=>!item.folder) && items.every(item=>!item.folder || item.key.startsWith('series:'))) {
    delete query.section
  }
  return page.read(query,offset)
}

/** 横排直接定位覆盖目标的页；追加网格复用同一查询已展示的前缀，不因缓存淘汰而重读。 */
export function directoryRange(source:Card[],start:number,end:number,prefix:Card[]=[]):Card[]|Promise<Card[]> {
  if (end<=source.length || !windows.has(source)) {
    return source.slice(start,end)
  }
  const kept=start===0?prefix:[]
  if (kept.length>=end) {
    return kept.slice(0,end)
  }
  const first=start+kept.length
  const pages=[]
  for (let offset=Math.floor(first/128)*128;offset<end;offset+=128) {
    pages.push(offset?directorySlice(source,{},offset):source)
  }
  /** 只拼接本次缺少的区间，首尾页均可能只取其中一段。 */
  function combine(parts:Card[][]) {
    const skip=first%128
    return kept.concat(parts.flat().slice(skip,skip+end-first))
  }
  if (pages.every((part):part is Item[]=>Array.isArray(part))) {
    return combine(pages)
  }
  return Promise.all(pages).then(combine)
}
