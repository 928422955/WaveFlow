import { shallowReactive } from 'vue'
import type { Indexed, Item } from '@/shared/media/domain'

interface Episodes {
  seen:number[]
  unread:number[]
  directory?:string
}
type SeasonTarget=Pick<Item,'key'|'detail'>
type Library=Map<string,Map<number,Episodes>>

/** 不把特别篇、未识别的季集号或小数纳入提醒。 */
function positive(value:unknown):value is number {
  return typeof value==='number' && Number.isSafeInteger(value) && value>0
}

/** 从当前完整快照计算未读；保留已见集号，避免文件恢复后重复提醒。 */
function compare(previous:Episodes|undefined,current:Set<number>,baseline:boolean):Episodes {
  const seen=new Set(previous?.seen)
  const pending=new Set(previous?.unread)
  const unread:number[]=[]
  for (const episode of current) {
    if (!baseline && (!seen.has(episode) || pending.has(episode))) {
      unread.push(episode)
    }
    seen.add(episode)
  }
  return {seen:[...seen],unread:unread.sort((left,right)=>left-right)}
}

/** 只接受本机保存的有效季集记录，损坏的数据重新建立基线。 */
function restore(raw:string|null):Library {
  const library:Library=new Map()
  if (!raw) {
    return library
  }
  for (const [show,season,seen,unread,directory] of JSON.parse(raw)) {
    if (typeof show!=='string' || !positive(season) || !Array.isArray(seen) || !Array.isArray(unread)) {
      continue
    }
    const seasons=library.get(show)??new Map<number,Episodes>()
    const valid=new Set(seen.filter(positive))
    const match=typeof directory==='string' && /^season:([^:]+):[^:]+$/.exec(directory)
    const key=match && show==='series:'+match[1]?directory:undefined
    seasons.set(season,{seen:[...valid],unread:[...new Set(unread.filter(value=>valid.has(value)))],directory:key})
    library.set(show,seasons)
  }
  return library
}

/** 每个来源按需读取一次，通知与播放断点、已看状态相互独立。 */
export function useEpisodeUpdates(storage:Pick<Storage,'getItem'|'setItem'>) {
  const cache=shallowReactive(new Map<string,Library>())
  /** 来源移除时由通用偏好清理逻辑按第二项回收。 */
  function key(id:string) {
    return JSON.stringify(['episodeUpdates',id])
  }

  /** 读取失败只影响本次基线，不干扰目录访问。 */
  function load(id:string):Library {
    const existing=cache.get(id)
    if (existing) {
      return existing
    }
    let data:Library
    try {
      data=restore(storage.getItem(key(id)))
    } catch {
      data=new Map()
    }
    cache.set(id,data)
    return data
  }

  /** 存储空间不足时仍保留当前会话的提醒。 */
  function save(id:string,data:Library) {
    cache.set(id,data)
    try {
      const rows=Array.from(data,([show,seasons])=>Array.from(seasons,([season,state])=>
        state.directory?[show,season,state.seen,state.unread,state.directory]:[show,season,state.seen,state.unread])).flat()
      storage.setItem(key(id),JSON.stringify(rows))
    } catch {
      return
    }
  }

  /** 本地与 WebDAV 按全剧建立基线；只有完整扫描才能确认增删。 */
  function scan(id:string,entries:Indexed[],skipped:number) {
    if (skipped!==0) {
      return
    }
    const snapshot=new Map<string,Map<number,Set<number>>>()
    for (const {title,season,episode} of entries) {
      if (!positive(season) || !positive(episode) || !title.trim()) {
        continue
      }
      const show=JSON.stringify(['show',title.toLocaleLowerCase(),null])
      const seasons=snapshot.get(show)??new Map<number,Set<number>>()
      const episodes=seasons.get(season)??new Set<number>()
      episodes.add(episode)
      seasons.set(season,episodes)
      snapshot.set(show,seasons)
    }
    const previous=load(id)
    const data:Library=new Map()
    for (const show of new Set([...previous.keys(),...snapshot.keys()])) {
      const before=previous.get(show)
      const now=snapshot.get(show)
      const seasons=new Map<number,Episodes>()
      for (const season of new Set([...before?.keys()??[],...now?.keys()??[]])) {
        seasons.set(season,compare(before?.get(season),now?.get(season)??new Set(),!before))
      }
      data.set(show,seasons)
    }
    save(id,data)
  }

  /** 仅检查曾完整打开的季，不用季号、观看历史或片名推测服务器目录键。 */
  function targets(id:string) {
    const result:SeasonTarget[]=[]
    for (const seasons of load(id).values()) {
      for (const [number,state] of seasons) {
        if (state.directory) {
          result.push({key:state.directory,detail:'#'+number})
        }
      }
    }
    return result
  }

  /** 媒体服务器只返回当前季，返回本次新增数量，未确认季集时不改变记录。 */
  function visit(id:string,item:SeasonTarget,entries:Item[]) {
    const match=/^season:([^:]+):[^:]+$/.exec(item.key)
    const season=/^#?\d+$/.test(item.detail)?Number(item.detail.replace(/^#/,'')):entries[0]?.feature?.seasonNumber
    if (!match || !positive(season)) {
      return
    }
    const episodes=new Set<number>()
    for (const entry of entries) {
      const number=Number(/^#(\d+)$/.exec(entry.detail)?.[1])
      if (entry.folder || !positive(number) || (entry.feature?.seasonNumber??season)!==season) {
        return
      }
      episodes.add(number)
    }
    const show='series:'+match[1]
    const library=load(id)
    const before=library.get(show)?.get(season)
    const next=compare(before,episodes,!before)
    const added=before?next.seen.length-before.seen.length:0
    if (before?.directory===item.key && !added && next.unread.length===before.unread.length) {
      return 0
    }
    const data=new Map(library)
    const seasons=new Map(data.get(show))
    seasons.set(season,{...next,directory:item.key})
    data.set(show,seasons)
    save(id,data)
    return added
  }

  /** 读取指定季尚未确认的集号。 */
  function pending(id:string,show:string,season:number) {
    return load(id).get(show)?.get(season)?.unread??[]
  }

  /** 海报汇总同一来源的所有季，不按文件版本累加。 */
  function count(id:string,show:string) {
    let total=0
    for (const state of load(id).get(show)?.values()??[]) {
      total+=state.unread.length
    }
    return total
  }

  /** 合并海报只统计不同季集，不合并各片源的已读记录。 */
  function total(copies:{id:string,item:{key:string}}[]) {
    const unique=new Set<string>()
    for (const {id,item} of copies) {
      for (const [season,state] of load(id).get(item.key)??[]) {
        for (const episode of state.unread) {
          unique.add(season+':'+episode)
        }
      }
    }
    return unique.size
  }

  /** 无续播记录时定位到最早有更新的季，不跨源拼接剧集。 */
  function firstSeason(id:string,show:string) {
    let first:number|undefined
    for (const [season,state] of load(id).get(show)??[]) {
      if (state.unread.length && (first===undefined || season<first)) {
        first=season
      }
    }
    return first
  }

  /** 仅清除指定季的提醒，不修改观看记录。 */
  function read(id:string,show:string,season:number) {
    const data=new Map(load(id))
    const seasons=new Map(data.get(show))
    const state=seasons.get(season)
    if (state?.unread.length) {
      seasons.set(season,{...state,unread:[]})
      data.set(show,seasons)
      save(id,data)
    }
  }

  return {scan,visit,targets,pending,count,total,firstSeason,read,forget:(id:string)=>cache.delete(id)}
}
