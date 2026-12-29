import { shallowRef, watch, type ComputedRef } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import type { Details } from './domain'

/** 只补全停留中的剧或集，快速掠过不发请求，换源和离页后丢弃迟到的结果。 */
export function useEpisodeDetails(source:ComputedRef<string>,key:ComputedRef<string>,delay:number) {
  const result=shallowRef<Details>()
  const recent=new Map<string,Details>()
  watch([source,key],([id,item],_,cleanup)=>{
    const identity=JSON.stringify([id,item])
    result.value=recent.get(identity)
    if (!id || !item || result.value) {
      return
    }
    let active=true
    const timer=window.setTimeout(async()=>{
      try {
        const details=await invoke<Details>('item_details',{id,key:item})
        if (active) {
          result.value=details
          recent.set(identity,details)
          if (recent.size>12) {
            recent.delete(recent.keys().next().value!)
          }
        }
      } catch {
        return
      }
    },delay)
    cleanup(()=>{
      active=false
      window.clearTimeout(timer)
    })
  },{immediate:true})
  return result
}
