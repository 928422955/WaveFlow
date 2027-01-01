import type { Snapshot } from '@/shared/media/domain'

export type SnapshotReply = {
  revision:number
  baseRevision?:number
} & {[Key in keyof Snapshot]?:Snapshot[Key]|null}

/** 完整响应直接替换；同基准增量只覆盖变化字段，空值移除已消失的可选项。 */
export function mergeSnapshot(previous:Snapshot|undefined,reply:SnapshotReply):Snapshot {
  if (!previous || reply.baseRevision===undefined || reply.baseRevision!==previous.revision) {
    return {...reply} as unknown as Snapshot
  }
  const next:Record<string,unknown>={...previous}
  for (const [key,value] of Object.entries(reply)) {
    if (key==='revision' || key==='baseRevision') {
      continue
    }
    if (value===null && key!=='cursor' && key!=='avsync') {
      delete next[key]
    } else {
      next[key]=value
    }
  }
  next.revision=reply.revision
  return next as unknown as Snapshot
}
