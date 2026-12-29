import { clock, type Selection } from './domain'
import type { Chapter } from './segments'

export type QueueEdit={ order:string[], removed:Set<string> }
export type Removal={key:string,index:number}
export const queuePageSize=20

/** 串行写入字幕偏移，连按只保留最新目标；写入前或期间发出的轮询不能回滚操作。 */
export function subtitleTiming(write:(seconds:number)=>Promise<void>) {
  let serial=0
  let pending:number|undefined
  return {
    /** 在发出快照请求前记录序号。 */
    get serial() {
      return serial
    },
    /** 写入完成后的新快照可纠正本机显示，包括命令失败的情况。 */
    read(start:number,actual:number,shown:number) {
      return pending??(start===serial?actual:shown)
    },
    /** 一次只发送一个绝对值，连续按键回到原目标时无需重复写入。 */
    async set(seconds:number) {
      const busy=pending!==undefined
      pending=seconds
      serial++
      if (busy) {
        return
      }
      try {
        while (pending!==undefined) {
          const target:number=pending
          await write(target)
          if (target===pending) {
            break
          }
        }
      } finally {
        pending=undefined
        serial++
      }
    }
  }
}

/** 支持输入全角时间、章节名或缺省标题，保留原章号用于定位。 */
export function chapterMatches(chapters:Chapter[],filter:string,fallback:(number:number)=>string) {
  const query=filter.normalize('NFKC').trim().toLocaleLowerCase()
  return chapters.map((chapter,index)=>({
    index,title:chapter.title||fallback(index+1),time:clock(chapter.time)
  })).filter(entry=>!query || entry.time.includes(query) || entry.title.normalize('NFKC').toLocaleLowerCase().includes(query))
}

/** 只在队列或搜索词变化时重算命中下标，翻页和键盘移动复用结果。 */
export function queueMatches(queue:Selection[],filter:string) {
  const query=filter.trim().toLocaleLowerCase()
  if (!query) {
    return
  }
  const matches:number[]=[]
  for (const [index,entry] of queue.entries()) {
    if (entry.name.toLocaleLowerCase().includes(query)) {
      matches.push(index)
    }
  }
  return matches
}

/** 只为可见页生成行，过滤时保留原队列下标用于播放与移除。 */
export function queuePage(queue:Selection[],matches:number[]|undefined,cursor:number) {
  const count=matches?.length??queue.length
  const start=Math.floor(Math.max(0,Math.min(cursor,count-1))/queuePageSize)*queuePageSize
  const rows=[]
  for (let position=start;position<Math.min(start+queuePageSize,count);position++) {
    const index=matches?.[position]??position
    rows.push({entry:queue[index],index,position})
  }
  return {rows,start,count}
}

/** 按原位置恢复单项，保留其他移除、后续调序与新追加的集数。 */
export function restoreQueue(queue:Selection[],edit:QueueEdit,removal:Removal):QueueEdit {
  const removed=new Set(edit.removed)
  const order=queue.map(queueKey)
  if (removed.delete(removal.key)) {
    order.splice(removal.index,0,removal.key)
  }
  return {order,removed}
}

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
