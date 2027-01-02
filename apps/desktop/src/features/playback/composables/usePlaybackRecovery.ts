import { RecoveryTimeline, StreamRecovery } from '../model/recovery'
import type { PlaybackState } from './usePlaybackState'
import { playbackRequest } from '../services/playback'
import type { PlaybackCallbacks } from '../model/session'

/** 网络中断时保留原时间轴，限制重试次数并支持手动恢复。 */
export function usePlaybackRecovery(model:PlaybackState,
  callbacks:Pick<PlaybackCallbacks,'start'>) {
  const {start}=callbacks
  const {
    runtime,failure,playbackId,syncEnabled,version,seekClock,recoveryTimeline,timelineDuration,ready,state
  }=model

  /** 网络流丢失时保留有效断点；切片、退出及手动操作均使旧定时器失效。 */
  function reconnect(revision:number) {
    const target=seekClock.value.target
    const point=runtime.recovery.point??(target===undefined?undefined:{position:target,paused:!!state.value?.paused})
    if (!point || revision!==runtime.generation || runtime.closing || runtime.retryTimer!==undefined) {
      return
    }
    window.clearTimeout(runtime.timer)
    runtime.recovery.point=point
    runtime.timer=undefined
    runtime.recoveryVersion=version.value??runtime.recoveryVersion
    if (!recoveryTimeline.value) {
      recoveryTimeline.value=new RecoveryTimeline(timelineDuration.value,seekClock.value.target??point.position,Date.now(),point.paused)
      if (syncEnabled.value && playbackId.value) {
        void playbackRequest('retire_progress',{generation:playbackId.value}).catch(()=>{})
      }
    }
    ready.value=false
    const delay=runtime.recovery.next()
    if (delay===undefined) {
      failure.value='error.network'
      return
    }
    runtime.retryTimer=window.setTimeout(()=>{
      runtime.retryTimer=undefined
      if (revision===runtime.generation && !runtime.closing) {
        void start(runtime.recoveryVersion,point,undefined,true)
      }
    },delay)
  }

  /** 手动重试仍使用中断位置，首次开片失败则重新解析媒体。 */
  function retryPlayback() {
    if (runtime.closing || !failure.value) {
      return
    }
    const point=recoveryTimeline.value?runtime.recovery.point:undefined
    const requested=recoveryTimeline.value?runtime.recoveryVersion:undefined
    runtime.recovery=new StreamRecovery()
    runtime.recovery.point=point
    void start(requested,point,undefined,!!point)
  }

  return {
    reconnect,retryPlayback
  }
}
