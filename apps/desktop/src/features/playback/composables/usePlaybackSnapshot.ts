import { shallowReactive, shallowRef } from 'vue'
import type { Snapshot, Track } from '@/shared/media/domain'

export interface PlaybackClockView {
  position:number
  duration:number
}

export interface PlaybackTimelineView extends PlaybackClockView {
  session:number
  cache:number
  recovering:boolean
  dragStart?:number
  scrubbing?:number
  hovering?:number
}

/** IPC 每次重建轨道对象；只有原生字段发生变化时才让选轨菜单重新计算。 */
function sameTracks(previous:Track[],next:Track[]) {
  return previous.length===next.length && previous.every((track,index)=>{
    const other=next[index]
    return track.id===other.id && track.kind===other.kind && track.title===other.title &&
      track.lang===other.lang && track.selected===other.selected && track.forced===other.forced &&
      track.external===other.external && track.calibrated===other.calibrated &&
      track.codec===other.codec && track.channels===other.channels
  })
}

/** 单个播放会话保留浅响应式对象，时钟推进不使与进度无关的计算失效。 */
export function usePlaybackSnapshot() {
  const state=shallowRef<Snapshot>()

  /** 轨道只读，诊断数据按需采样；关闭面板时也清除上一次诊断结果。 */
  function publish(next:Snapshot) {
    const previous=state.value
    if (!previous) {
      state.value=shallowReactive({...next})
      return
    }
    const tracks=sameTracks(previous.tracks,next.tracks)?previous.tracks:next.tracks
    Object.assign(previous,{...next,tracks,audioRevision:next.audioRevision,secondarySubtitle:next.secondarySubtitle,
      sourceFps:next.sourceFps,signal:next.signal,network:next.network,staleOpening:next.staleOpening,syncFailed:next.syncFailed})
  }

  /** 重新打开媒体时解除旧对象与界面的关联。 */
  function reset() {
    state.value=undefined
  }

  return {state,publish,reset}
}
