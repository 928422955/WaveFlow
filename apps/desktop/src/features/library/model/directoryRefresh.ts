import type { Item } from '@/shared/media/domain'
import { directoryWindow } from './directoryPages'

/** 同一来源同一路径只保留一个有效请求；手动刷新抢占后旧成功和旧失败均失效。 */
export function directoryReads(read:(id:string,key:string,preview?:(items:Item[])=>void)=>Promise<Item[]>) {
  const running=new Map<string,Promise<Item[]>>()
  return function load(id:string,key:string,manual=false,preview?:(items:Item[])=>void) {
    const token=id+':'+key
    const previous=running.get(token)
    if (previous && !manual) {
      return previous
    }
    const task=read(id,key,preview).finally(()=>{
      if (running.get(token)!==task) {
        throw 'cancelled'
      }
      running.delete(token)
    })
    running.set(token,task)
    return task
  }
}

/** 保留未变化的对象及整批引用，避免后台刷新触发重新排序和海报调度。 */
export function reconcileDirectory(previous:Item[]|undefined,incoming:Item[]) {
  if (!previous || previous===incoming) {
    return incoming
  }
  const page=directoryWindow(incoming)
  const old=directoryWindow(previous)
  if (page || old) {
    return page && page.revision===old?.revision && page.id===old.id && page.key===old.key?previous:incoming
  }
  let same=previous.length===incoming.length
  let lookup:Map<string,Item>|undefined
  const rows=incoming.map((item,index)=>{
    let prior=previous[index]
    if (prior?.key!==item.key) {
      same=false
      lookup??=new Map(previous.map(entry=>[entry.key,entry]))
      prior=lookup.get(item.key)!
    }
    if (prior && prior.name===item.name && prior.folder===item.folder && prior.detail===item.detail &&
        JSON.stringify(prior.feature)===JSON.stringify(item.feature)) {
      return prior
    }
    same=false
    return item
  })
  return same?previous:rows
}
