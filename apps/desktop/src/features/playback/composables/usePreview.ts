import { invoke } from '@tauri-apps/api/core'
import { computed, onScopeDispose, ref, watch, type Ref } from 'vue'

/** 片尾的时间码可能已超出最后一帧，预览只取有效的整秒，不影响实际定位。 */
export function previewSecond(time:number|undefined,duration:number) {
  if (time===undefined || !(duration>0)) {
    return
  }
  return Math.floor(Math.max(0,Math.min(time,duration-0.25)))
}

/** 悬停期间串行取帧，下一张解码完成前保留画面；移出、切片或卸载后不再展示旧帧。 */
export function usePreview(session:Ref<number>,time:Ref<number|undefined>) {
  const frame=ref('')
  const pending=ref(false)
  const cache=new Map<number,string>()
  const target=computed(()=>session.value?time.value:undefined)
  let timer:ReturnType<typeof setTimeout>|undefined
  let busy=false
  let revision=0
  let hoverId=0
  let nextAt=0
  let failures=0
  let failedAt:number|undefined

  /** 取消尚未发出的取帧，不干扰正在解码的任务。 */
  function cancelTimer() {
    clearTimeout(timer)
    timer=undefined
  }

  /** 清空小容量帧缓存，未返回的旧帧不能再进入新会话。 */
  function reset() {
    revision++
    cancelTimer()
    busy=false
    frame.value=''
    pending.value=false
    nextAt=0
    failures=0
    failedAt=undefined
    for (const url of cache.values()) {
      URL.revokeObjectURL(url)
    }
    cache.clear()
  }

  /** 先在屏幕外解码完整图片，避免替换地址时出现空白或损坏的半帧。 */
  async function fetchFrame() {
    timer=undefined
    const position=target.value
    if (position===undefined || busy || cache.has(position)) {
      return
    }
    const current=revision
    const hover=hoverId
    busy=true
    nextAt=performance.now()+100
    let url=''
    try {
      const bytes=await invoke<ArrayBuffer>('preview_frame',{generation:session.value,position})
      if (revision!==current) {
        return
      }
      url=URL.createObjectURL(new Blob([bytes],{type:'image/jpeg'}))
      const image=new Image()
      image.src=url
      await image.decode()
      if (revision!==current) {
        URL.revokeObjectURL(url)
        return
      }
      failures=0
      failedAt=undefined
      if (cache.size>=32) {
        const oldest=cache.keys().next().value!
        URL.revokeObjectURL(cache.get(oldest)!)
        cache.delete(oldest)
      }
      cache.set(position,url)
      if (hover===hoverId && target.value!==undefined && !cache.has(target.value)) {
        frame.value=url
      }
    } catch (error) {
      if (error==='deferred' && revision===current) {
        nextAt=performance.now()+900
        return
      }
      if (url) {
        URL.revokeObjectURL(url)
      }
      if (revision===current) {
        failures++
        nextAt=performance.now()+(failures===1?350:2000)
        if (failures>=2) {
          failedAt=position
        }
      }
    } finally {
      if (current===revision) {
        busy=false
        schedule()
      }
    }
  }

  /** 仅首次进入等待悬停意图；移动时按固定节奏读取最新目标，不能因持续移动而饿死。 */
  function schedule() {
    const position=target.value
    const cached=position===undefined?undefined:cache.get(position)
    if (position===undefined || cached || failedAt===position) {
      cancelTimer()
      pending.value=false
      frame.value=cached??''
      if (position===undefined) {
        hoverId++
        failedAt=undefined
        failures=0
      }
      return
    }
    pending.value=true
    if (!busy && timer===undefined) {
      const delay=Math.max(nextAt-performance.now(),cache.size || failures?0:110)
      timer=setTimeout(fetchFrame,delay)
    }
  }

  watch(session,reset,{flush:'sync'})
  watch([session,target],schedule,{immediate:true})
  onScopeDispose(reset)
  return {frame,pending}
}
