import type { Selection } from './domain'

export type QueueEdit={ order:string[], removed:Set<string> }

/** 各媒体服务器的内部文件编号可能相同，队列按来源隔离。 */
export function queueKey(entry:Selection) {
  return JSON.stringify([entry.id,entry.key])
}

/** 队列操作只作用于当前播放会话，不修改来源的文件或片库排序。 */
export function editQueue(queue:Selection[],removed:Set<string>|undefined,index:number,offset:-1|0|1,current:number):QueueEdit|undefined {
  if (!queue[index] || !queue[index+offset] || index===current && !offset) {
    return
  }
  const order=queue.map(queueKey)
  const [key]=order.splice(index,1)
  const excluded=new Set(removed)
  if (offset) {
    order.splice(index+offset,0,key)
  } else {
    excluded.add(key)
  }
  return {order,removed:excluded}
}

/** 已调整的条目沿用手动顺序，下一季新加入的条目排在最后。 */
export function orderedQueue(queue:Selection[],edit?:QueueEdit) {
  if (!edit) {
    return queue
  }
  const entries=new Map(queue.map(entry=>[queueKey(entry),entry]))
  const result:Selection[]=[]
  for (const key of edit.order) {
    const entry=entries.get(key)
    if (entry) {
      result.push(entry)
      entries.delete(key)
    }
  }
  for (const entry of entries.values()) {
    if (!edit.removed.has(queueKey(entry))) {
      result.push(entry)
    }
  }
  return result
}

/** 定时按实际经过的时间计算，不依赖帧率；片尾模式不把拖动当作结束。 */
export function sleepElapsed(mode:string,deadline:number,now:number,ended:boolean) {
  switch (mode) {
    case 'off': return false
    case 'end': return ended
    default: return deadline>0 && now>=deadline
  }
}
