import { invoke } from '@tauri-apps/api/core'
import { playbackKey, type Details, type SavedTitle, type Selection } from './domain'
import { remoteWins } from './progress'

let pending=Promise.resolve()

/** 串行写入断点，避免暂停、退出和连播的最后一笔记录被旧请求覆盖。 */
export function saveTitle(title:SavedTitle,remove=false) {
  const write=pending.then(()=>invoke<void>('save_title',{title,remove}))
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

/** 新版记录来自 SQLite；旧版断点和单独打开的本机文件从原键回退。 */
export async function readPosition(item:Selection,version?:string,multi=false):Promise<{position:number,unavailable?:boolean}> {
  const legacy=Number(localStorage.getItem(playbackKey('position',item.id,item.key,version)))
  if (!item.id) {
    return {position:legacy}
  }
  await pending
  if (version && item.key.startsWith('video:')) {
    const request=invoke<Details>('item_details',{id:item.id,key:item.key}).catch(()=>undefined)
    const [local,details]=await Promise.all([
      invoke<SavedTitle|null>('saved_progress',{id:item.id,key:item.key,version}).catch(()=>null),
      Promise.race([request,new Promise<undefined>(resolve=>window.setTimeout(()=>resolve(undefined),1200))])
    ])
    const remote=details?.[0].remote
    const unavailable=!!remote && multi && !remote.version
    if (remote && remoteWins(remote,local??undefined,version,multi)) {
      return {position:remote.finished?0:remote.position,unavailable}
    }
    return {position:local?.position??legacy,unavailable}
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
