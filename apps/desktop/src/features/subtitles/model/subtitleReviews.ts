import { invoke } from '@tauri-apps/api/core'
import type { SubtitleHit } from './subtitleSearch'

const storageKey='subtitleReviews'
type Vote=-1|1
type Review=[string,string,Vote]

/** 远端候选的会话编号每次不同，按服务、文件名和发布信息记住评价。 */
function releaseKey(item:SubtitleHit) {
  return JSON.stringify([item.provider,item.service,item.name,item.release,item.language])
}

/** 损坏的记录不参与排序，最多保存最近两百次评价。 */
function readReviews():Review[] {
  try {
    const rows:unknown=JSON.parse(localStorage.getItem(storageKey)??'[]')
    if (Array.isArray(rows)) {
      return rows.filter(row=>Array.isArray(row) && row.length===3 && typeof row[0]==='string' &&
        typeof row[1]==='string' && (row[2]===1 || row[2]===-1)).slice(-200) as Review[]
    }
  } catch {
    return []
  }
  return []
}

/** 仅在需要读取或写入评价时计算本地文件指纹，失败时保持原来的搜索顺序。 */
export async function reviewScope(generation:number) {
  return invoke<string>('subtitle_review_key',{generation}).catch(()=>'')
}

/** 从当前剪辑的评价补充排序信号，不改变原候选对象、语言或季集筛选。 */
export function reviewed(hits:SubtitleHit[],scope:string) {
  if (!scope) {
    return hits
  }
  const votes=new Map(readReviews().filter(row=>row[0]===scope).map(row=>[row[1],row[2]]))
  return hits.map(item=>({...item,vote:votes.get(releaseKey(item))}))
}

/** 再点相同评价时撤销，存储失败不影响加载字幕。 */
export function rateSubtitle(scope:string,item:SubtitleHit,vote:Vote) {
  const key=releaseKey(item)
  const rows=readReviews().filter(row=>row[0]!==scope || row[1]!==key)
  const next=item.vote===vote?undefined:vote
  if (next) {
    rows.push([scope,key,next])
  }
  try {
    localStorage.setItem(storageKey,JSON.stringify(rows.slice(-200)))
    return next
  } catch {
    return item.vote
  }
}
