import { shallowReactive } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import type { Card } from '@/shared/media/domain'

interface Choice { id:string, key:string, wide:boolean, missing:boolean }
const choices=shallowReactive(new Map<string,Choice>())
let revision=0

/** 系列封面跟随代表作品；整剧使用剧键，不绑定到会随扫描改变的首集。 */
function target(item:Card) {
  return item.setName?item.artKey??item.key:item.key
}

/** 一次读取已选作品列表，不为每张海报单独请求配置。 */
export async function loadArtChoices() {
  const current=++revision
  try {
    const rows=await invoke<[string,string,boolean][]>('custom_art_keys')
    if (current!==revision) {
      return
    }
    choices.clear()
    for (const [id,key,wide] of rows) {
      choices.set(JSON.stringify([id,key,wide]),{id,key,wide,missing:false})
    }
  } catch {
    return
  }
}

/** 图片无效时保留撤销入口，渲染层不再反复请求同一个失效文件。 */
export function artChoice(id:string,item:Card,wide:boolean) {
  return choices.get(JSON.stringify([id,target(item),wide]))
}

/** 图片移动、损坏或无法读取时只回退当前选择，旧请求不能覆盖新图。 */
export function artUnavailable(choice:Choice) {
  const token=JSON.stringify([choice.id,choice.key,choice.wide])
  if (choices.get(token)===choice) {
    choices.set(token,{...choice,missing:true})
  }
}

/** 选择与撤销由系统侧完成，取消不刷新图片。 */
export async function changeArt(id:string,item:Card,wide:boolean,reset:boolean) {
  const key=target(item)
  const token=JSON.stringify([id,key,wide])
  if (!await invoke<boolean>('change_art',{id,key,wide,reset})) {
    return
  }
  revision++
  if (reset) {
    choices.delete(token)
    return
  }
  choices.set(token,{id,key,wide,missing:false})
}

/** 仅清除本机内存状态，数据库由来源移除事务清理。 */
export function forgetArt(id:string) {
  revision++
  for (const [token,choice] of choices) {
    if (choice.id===id) {
      choices.delete(token)
    }
  }
}
