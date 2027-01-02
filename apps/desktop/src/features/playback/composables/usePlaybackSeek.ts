import { Pause, Play, RotateCcw, RotateCw } from 'lucide-vue-next'
import { watch } from 'vue'
import { clock } from '@/shared/media/domain'
import type { PlaybackState } from './usePlaybackState'
import type { PlaybackCallbacks } from '../model/session'

/** 合并定位与暂停操作，等待原生时钟确认。 */
export function usePlaybackSeek(model:PlaybackState,
  callbacks:Pick<PlaybackCallbacks,'action'>) {
  const {action}=callbacks
  const {
    runtime,t,state,failure,backStep,notice,forwardStep,undoIntro,resumeAt,scrubbing,seekClock,
    recoveryTimeline,currentPosition,ready,resetAdvance,allowNext
  }=model

  /** 从指定时间继续，暂停状态下也能在结束后重新播放。 */
  async function resume(position:number) {
    const revision=runtime.generation
    await seek(position)
    if (revision!==runtime.generation) {
      return
    }
    await action('pause',false)
  }

  /** 重连时只记住暂停意图；正常播放时优先处理续播和片尾重播。 */
  async function toggle() {
    if (recoveryTimeline.value && !failure.value) {
      recoveryTimeline.value.paused=!recoveryTimeline.value.paused
      showPause(recoveryTimeline.value.paused)
      return
    }
    if (!ready.value || !state.value?.loaded) {
      return
    }
    const revision=runtime.generation
    if (resumeAt.value || state.value.ended) {
      allowNext()
      await resume(resumeAt.value)
    } else {
      await action('pause',!state.value.paused)
    }
    if (revision===runtime.generation && !failure.value && !runtime.closing && state.value) {
      showPause(state.value.paused)
    }
  }

  /** 只提示主动暂停或恢复，不提示拖动进度条引起的临时暂停。 */
  function showPause(paused:boolean) {
    notice.value?.show(paused?Pause:Play,t(paused?'pause':'playing'))
  }

  /** 快捷键连按使用最新目标时间，显示裁剪后的实际落点。 */
  function skipTime(forward:boolean) {
    void seek(currentPosition.value+(forward?forwardStep:-backStep),t(forward?'settings.forwardStep':'settings.backStep'))
  }

  watch(()=>seekClock.value.origin,(origin,_,cleanup)=>{
    if (origin!==undefined) {
      notice.value?.clear()
      const timer=window.setTimeout(()=>{seekClock.value.origin=undefined},5000)
      cleanup(()=>window.clearTimeout(timer))
    }
  },{flush:'sync'})

  async function seek(position:number,label?:string,kind?:'timeline'|'point',from?:number) {
    const icon=position<currentPosition.value?RotateCcw:RotateCw
    if (recoveryTimeline.value) {
      recoveryTimeline.value.seek(position,Date.now())
      scrubbing.value=undefined
      if (label) {
        notice.value?.show(icon,label,clock(recoveryTimeline.value.position))
      }
      return
    }
    if (!ready.value || !state.value?.loaded) {
      return
    }
    resetAdvance(false)
    resumeAt.value=0
    const target=Math.min(state.value.duration,Math.max(0,position))
    runtime.lastSeek=target
    undoIntro.value=undefined
    window.clearTimeout(runtime.undoTimer)
    const serial=seekClock.value.begin(target,from??seekClock.value.target??state.value.position,kind)
    scrubbing.value=undefined
    runtime.seekQueue=runtime.seekQueue.then(async()=>{
      if (serial!==seekClock.value.serial || runtime.closing) {
        return
      }
      await action('seek',target)
      if (serial!==seekClock.value.serial || runtime.closing) {
        return
      }
      if (failure.value) {
        seekClock.value.reset()
        return
      }
      seekClock.value.sent(serial,performance.now())
      if (label && !kind) {
        notice.value?.show(icon,label,clock(target))
      }
      runtime.nextSave=0
    })
    await runtime.seekQueue
  }

  return {
    resume,toggle,skipTime,seek
  }
}
