import { invoke } from '@tauri-apps/api/core'
import { playbackKey, type Details, type SavedTitle, type Selection } from './domain'
import { playbackPosition } from './progress'

let pending=Promise.resolve()

/** 串行写入断点，避免暂停、退出和连播的最后一笔记录被旧请求覆盖。 */
export function saveTitle(title:SavedTitle,remove=false) {
  const write=pending.then(()=>invoke<void>('save_title',{title:{...title,updatedAt:0},remove}))
  pending=write.catch(()=>{})
  return write
}

/** 作品收藏与单文件写入顺序一致，批量提交失败时不保留部分结果。 */
export function saveFavorites(titles:SavedTitle[],remove=false) {
  const write=pending.then(()=>invoke<void>('save_favorites',{titles:titles.map(title=>({...title,updatedAt:0})),remove}))
  pending=write.catch(()=>{})
  return write
}

/** 返回片库时等最后一笔进度落盘，保留每个版本的独立断点。 */
export async function personalShelf() {
  await pending
  return invoke<SavedTitle[]>('personal_shelf')
}

/** 清除已添加来源的进度与完播记录，保留独立文件断点和音轨偏好。 */
export async function clearHistory() {
  await pending
  await invoke('clear_history')
  for (const key of Object.keys(localStorage)) {
    if (key.startsWith('["position","')) {
      localStorage.removeItem(key)
    }
  }
}

/** 首次开片时可并行查询；重连须等新地址可用后再取进度，避免漏掉断网期间的更新。 */
export async function resumeDetails(item:Selection) {
  await pending
  return invoke<Details>('item_details',{id:item.id,key:item.key}).catch(()=>undefined)
}

/** 新版记录来自 SQLite；旧版断点和单独打开的本机文件从原键回退。 */
export async function readPosition(item:Selection,version?:string,multi=false,account?:SavedTitle[],recovering=false,prepared?:ReturnType<typeof resumeDetails>):Promise<{position:number,unavailable?:boolean,remoteUpdated?:number}> {
  const legacy=Number(localStorage.getItem(playbackKey('position',item.id,item.key,version)))
  if (!item.id) {
    return {position:legacy}
  }
  await pending
  if (version && item.key.startsWith('video:')) {
    const request=prepared??resumeDetails(item)
    const [local,details]=await Promise.all([
      invoke<SavedTitle|null>('saved_progress',{id:item.id,key:item.key,version}).catch(()=>null),
      Promise.race([request,new Promise<undefined>(resolve=>window.setTimeout(()=>resolve(undefined),1200))])
    ])
    const remote=details?.[0].remote
    const changedCut=recovering && !!remote?.version && remote.version!==version
    const unavailable=!details || changedCut || multi && !!remote && !remote.version
    const cached=account?.find(entry=>entry.id===item.id && entry.key===item.key && !entry.pinned && entry.version===version)
    const selected=playbackPosition(local??undefined,cached,remote,version,multi,legacy)
    return {...selected,unavailable:unavailable || !!selected.unavailable}
  }
  const saved=await invoke<number|null>('position',{id:item.id,key:item.key,version}).catch(()=>null)
  return {position:saved??legacy}
}

/** 清理被移除来源的旧进度、版本与轨道选择，不遍历任何影片目录。 */
export function forgetSource(id:string) {
  localStorage.removeItem('report:'+id)
  for (const key of Object.keys(localStorage)) {
    if (!key.startsWith('["')) {
      continue
    }
    try {
      if (JSON.parse(key)[1]===id) {
        localStorage.removeItem(key)
      }
    } catch {
      continue
    }
  }
}
