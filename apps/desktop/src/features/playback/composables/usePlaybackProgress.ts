import { saveTitle } from '@/shared/media/history'
import { checkpoint } from '@/shared/media/domain'
import type { PlaybackState } from './usePlaybackState'
import type { PlaybackClock } from '../model/session'

/** 仅在播放位置稳定时写入当前版本的断点。 */
export function usePlaybackProgress(model:PlaybackState) {
  const {
    runtime,props,emit,state,version,resumeAt,scrubbing,seekClock,ready,progressKey
  }=model

  /** 普通轮询和窗口关闭只保存稳定快照，不以未知时长覆盖上次进度。 */
  function remember() {
    const snap=state.value
    if (!snap?.loaded || snap.failed || snap.seeking || snap.buffering || snap.duration<=0) {
      return
    }
    rememberClock(snap)
  }

  /** 本机与服务器共用退出瞬间的播放位置，拖动和定位未确认时继续保留旧断点。 */
  function rememberClock(snap:PlaybackClock) {
    if (!ready.value || resumeAt.value || seekClock.value.target!==undefined || scrubbing.value!==undefined) {
      return
    }
    const finished=snap.ended || snap.position>=snap.duration*0.96
    const position=finished?0:checkpoint(snap.position,snap.duration)
    if (runtime.lastPosition===position && runtime.lastFinished===finished) {
      return
    }
    runtime.lastPosition=position
    runtime.lastFinished=finished
    const item=props.item
    const key=progressKey()
    if (item.id) {
      const revision=runtime.generation
      void saveTitle({...item,id:item.id,version:version.value,position,duration:snap.duration,pinned:false,finished},!position && !finished)
        .then(()=>localStorage.removeItem(key))
        .catch(()=>{
          localStorage.setItem(key,String(position))
          if (revision===runtime.generation) {
            runtime.lastPosition=-1
          }
          emit('storageError')
        })
      return
    }
    if (position) {
      localStorage.setItem(progressKey(),String(position))
      return
    }
    localStorage.removeItem(progressKey())
  }

  return {
    remember,rememberClock
  }
}
