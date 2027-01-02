import { ref, type Ref } from 'vue'
import type { Snapshot } from '@/shared/media/domain'

interface DragContext {
  state:Ref<Snapshot|undefined>
  ready:Ref<boolean>
  canSeek:Ref<boolean>
  scrubbing:Ref<number|undefined>
  timelineDuration:Ref<number>
  currentPosition:Ref<number>
  current:()=>number|undefined
  pause:(paused:boolean)=>Promise<void>
  seek:(target:number,origin?:number)=>Promise<void>
}

/** 拖动预览只更新本地时钟，等待暂停确认后定位；跨会话和重复松手都不恢复旧状态。 */
export function useTimelineDrag(context:DragContext) {
  const {state,ready,canSeek,scrubbing,timelineDuration,currentPosition,seek}=context
  const dragStart=ref<number>()
  let pointer:number|undefined
  let resumeDrag=false
  let dragPause=Promise.resolve()
  const hovering=ref<number>()

  /** 指针经过时显示目标时刻；仅在提交拖动时触发一次原生定位。 */
  function hoverTime(event:PointerEvent) {
    const rect=(event.currentTarget as HTMLElement).getBoundingClientRect()
    hovering.value=Math.min(1,Math.max(0,(event.clientX-rect.left-7)/Math.max(1,rect.width-14)))
    if (pointer===event.pointerId) {
      scrubbing.value=hovering.value*timelineDuration.value
    }
  }

  /** 捕获指针后只移动预览，保留开始位置和原暂停状态。 */
  function beginDrag(event:PointerEvent) {
    if (!canSeek.value || pointer!==undefined || event.button!==0) {
      return
    }
    const input=event.currentTarget as HTMLInputElement
    input.setPointerCapture(event.pointerId)
    pointer=event.pointerId
    dragStart.value=currentPosition.value
    resumeDrag=ready.value && !!state.value?.loaded && !state.value.ended && (!state.value.paused || resumeDrag)
    dragPause=resumeDrag?context.pause(true):Promise.resolve()
    hoverTime(event)
  }

  /** 松手只提交一次，取消时原位恢复；切片或新拖动优先于旧回调。 */
  async function endDrag(event?:PointerEvent) {
    if (pointer===undefined || (event && pointer!==event.pointerId)) {
      return
    }
    if (event) {
      hoverTime(event)
    }
    const revision=context.current()
    const target=scrubbing.value
    const origin=dragStart.value
    const restore=resumeDrag
    const pause=dragPause
    pointer=undefined
    hovering.value=undefined
    dragStart.value=undefined
    if (!event) {
      scrubbing.value=undefined
    }
    await pause
    if (revision===undefined || revision!==context.current() || pause!==dragPause) {
      return
    }
    if (event && target!==undefined) {
      await seek(target,origin)
    }
    if (restore && revision===context.current() && pause===dragPause) {
      resumeDrag=false
      await context.pause(false)
    }
  }

  /** 失焦和系统取消按原位置处理，不把未提交的预览当断点。 */
  function abortDrag() {
    void endDrag()
  }

  /** 新媒体清除指针和预览；断流恢复时仍可保留手动拖动目标。 */
  function resetDrag(retry:boolean) {
    resumeDrag=false
    if (!retry) {
      pointer=undefined
      dragStart.value=undefined
      scrubbing.value=undefined
      hovering.value=undefined
    }
  }

  /** 只有捕获指针期间才拦截右键和快捷键，等待定位不算拖动。 */
  function isDragging() {
    return pointer!==undefined
  }

  return {hovering,dragStart,hoverTime,beginDrag,endDrag,abortDrag,resetDrag,isDragging}
}
