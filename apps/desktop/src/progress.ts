import { checkpoint, selectionFor, type Item, type RemoteProgress, type SavedTitle } from './domain'

/** 只在原片一致且远端更新时替换本地记录；无可靠时间时保留本机断点。 */
export function remoteWins(remote:RemoteProgress,local:SavedTitle|undefined,version?:string,multi=false) {
  if (remote.version?remote.version!==version:multi) {
    return false
  }
  if (!remote.finished && remote.position<5) {
    return false
  }
  if (!local) {
    return true
  }
  return Date.parse(remote.updated??'')>1000*((local.updatedAt??0)+1)
}

/** 将已浏览目录的远端记录合入展示层，不写 SQLite，不把媒体库或剧当作单集。 */
export function mergeShelf(saved:SavedTitle[],id:string,items:Item[],trail:Item[]) {
  const result=saved.slice()
  const indices=new Map<string,number>()
  for (const [index,title] of saved.entries()) {
    if (!title.pinned && title.id===id) {
      indices.set(JSON.stringify([title.key,title.version]),index)
    }
  }
  for (const item of items) {
    const remote=item.feature?.remote
    if (!remote || item.folder || !remote.duration) {
      continue
    }
    const version=remote.version??undefined
    const index=indices.get(JSON.stringify([item.key,version]))
    if (!remoteWins(remote,index===undefined?undefined:saved[index],version)) {
      continue
    }
    const finished=remote.finished || remote.position>=remote.duration*0.96
    const entry={...selectionFor(item,id,trail),id,version,pinned:false,finished,
      position:finished?0:checkpoint(remote.position,remote.duration),duration:remote.duration,
      updatedAt:Math.floor(Date.parse(remote.updated??'')/1000)||0,remoteOnly:true}
    result[index??result.length]=entry
  }
  return result.sort((left,right)=>(right.updatedAt??0)-(left.updatedAt??0))
}
