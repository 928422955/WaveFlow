import { invoke } from '@tauri-apps/api/core'
import { ref } from 'vue'
import type { SubtitleHit } from '../model/subtitleSearch'

/** 每轮手动搜索独立持有请求标识，原生只接收关键词和会话信息，不接收文件地址。 */
export function useXunleiSearch(generation:number,publish:(title:string,entries:SubtitleHit[])=>void) {
  const request=ref<string>()
  let title=''
  let version=0

  /** 先让本地回调失效，再通知原生释放仍在等待的请求。 */
  function cancel() {
    const current=request.value
    request.value=undefined
    if (current) {
      void invoke('cancel_subtitle_search',{generation,request:current}).catch(()=>{})
    }
  }

  /** 预检与用户预览可交错完成，旧快照不能恢复已排除的文件。 */
  function update(current:string,sequence:number,entries:SubtitleHit[]) {
    if (current!==request.value || sequence<version) {
      return
    }
    version=sequence
    publish(title,entries.map(entry=>({...entry,provider:'xunlei'})))
  }

  /** 仅首批结果要求检查；正文校验后只读取原生会话中的最新候选。 */
  async function refresh(inspect=false) {
    const current=request.value
    if (!current) {
      return
    }
    const [sequence,entries]=await invoke<[number,SubtitleHit[]]>('checked_subtitles',{generation,request:current,inspect})
    update(current,sequence,entries)
  }

  /** 先发布不需检查的结果，所有项均待检时仍等待本轮结束。 */
  async function search(query:string,episode?:[number,number]) {
    cancel()
    const current=crypto.randomUUID()
    request.value=current
    version=0
    const [matched,entries,pending]=await invoke<[string,SubtitleHit[],boolean]>('public_subtitles',{
      generation,provider:'xunlei',query,episode,request:current
    })
    if (current!==request.value) {
      return
    }
    title=matched
    update(current,0,entries)
    if (pending) {
      await refresh(true)
    }
  }

  return {request,search,refresh,cancel}
}
