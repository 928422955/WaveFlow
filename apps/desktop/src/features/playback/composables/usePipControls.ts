import { onBeforeUnmount, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { emitTo } from '@tauri-apps/api/event'
import type { PlaybackState } from './usePlaybackState'

interface PipActions {
  switchMini:()=>Promise<void>
  toggle:()=>Promise<void>
  leave:()=>Promise<void>
}

/** 把独立窗口的操作转发到原会话；离开小窗立即移除监听，不额外轮询播放器。 */
export function usePipControls(model:PlaybackState,actions:PipActions) {
  const {detached,showPlay,windowApi,emit,failure}=model
  const {locale}=useI18n()
  let stopping=false

  /** 关闭小窗或移除正在播放的源时，保持当前片库页面，不闪回全屏播放器。 */
  async function stopDetached() {
    if (stopping || !detached.value) {
      return
    }
    stopping=true
    try {
      await actions.leave()
    } finally {
      stopping=false
    }
  }

  /** 只向小窗同步控件所需的状态。 */
  function publish() {
    if (detached.value) {
      void emitTo('pip','pip-state',{paused:!!showPlay.value,locale:locale.value})
    }
  }

  watch([showPlay,locale],publish)
  watch(failure,message=>{
    if (message && detached.value) {
      void actions.switchMini()
    }
  })
  watch(detached,(enabled,_,cleanup)=>{
    if (!stopping) {
      emit('detach',enabled)
    }
    if (!enabled) {
      return
    }
    const listener=windowApi.listen<string>('pip-command',({payload})=>{
      if (!detached.value || stopping || model.changing.value) {
        return
      }
      switch (payload) {
        case 'ready': publish(); break
        case 'toggle': void actions.toggle(); break
        case 'return': void actions.switchMini(); break
        case 'close': void stopDetached(); break
      }
    })
    cleanup(()=>{void listener.then(dispose=>dispose())})
    publish()
  })
  onBeforeUnmount(()=>{
    if (detached.value) {
      void model.toggleMini()
    }
  })
  return stopDetached
}
