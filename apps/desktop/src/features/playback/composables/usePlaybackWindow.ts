import { watch } from 'vue'
import { CircleAlert, PictureInPicture2, Maximize, Minimize } from 'lucide-vue-next'
import type { PlaybackState } from './usePlaybackState'
import { playbackRequest } from '../services/playback'
import type { PlaybackCallbacks } from '../model/session'

/** 同步原生画面、窗口与沉浸状态，避免尺寸变化干扰播放。 */
export function usePlaybackWindow(model:PlaybackState,
  callbacks:Pick<PlaybackCallbacks,'alignQuickMenu'|'action'|'toggle'>) {
  const {alignQuickMenu,action,toggle}=callbacks
  const {
    runtime,t,viewport,controls,state,panel,notice,contextOpen,nearTop,full,mini,changing,toggleMini,idle,
    ready,canHide,immersive,resetDiagnostics,windowApi,secondsLeft
  }=model

  /** 窗口与全屏共用静止计时；键盘焦点、编辑和原生鼠标移动优先于收起。 */
  function wake() {
    idle.value=false
    window.clearTimeout(runtime.idleTimer)
    if (!canHide.value || runtime.closing) {
      return
    }
    runtime.idleTimer=window.setTimeout(()=>{
      if (runtime.keyboardNavigation && document.activeElement?.matches('.player :focus-visible')) {
        return
      }
      idle.value=true
    },full.value?2600:3200)
  }

  /** 鼠标重新接管后不让上一次 Tab 焦点阻止自动收起。 */
  function pointerWake(event?:PointerEvent) {
    if (event) {
      nearTop.value=event.clientY<72
      if (event.type==='pointerdown' && (panel.value==='picture' || panel.value==='speed') &&
        event.target instanceof Element && !event.target.closest('.quick-menu,.quick-trigger,.viewport,.choice-list')) {
        panel.value=undefined
      }
    }
    runtime.keyboardNavigation=false
    wake()
  }

  /** 单击收起侧栏或暂停；双击独立切换全屏，不额外切换暂停状态。 */
  function surfaceClick(event:MouseEvent) {
    window.clearTimeout(runtime.clickTimer)
    if (runtime.dismissOnly || contextOpen.value || event.button!==0) {
      runtime.dismissOnly=false
      return
    }
    if (event.detail===2) {
      void fullscreen()
      return
    }
    if (panel.value) {
      panel.value=undefined
      return
    }
    runtime.clickTimer=window.setTimeout(()=>void toggle(),260)
  }

  /** 鼠标滚轮只在视频区域控制音量，滚动侧栏不影响声音。 */
  function wheelVolume(event:WheelEvent) {
    if (!state.value || !event.deltaY || event.ctrlKey) {
      return
    }
    pointerWake()
    void action('volume',Math.min(100,Math.max(0,state.value.volume-5*Math.sign(event.deltaY))))
  }

  /** 用 mpv 的 720 单位坐标给浮层留出空间，不改用户的字幕位置或时间偏移。 */
  function syncInset() {
    const bar=controls.value
    const height=viewport.value?.clientHeight
    if (!bar || !height || !ready.value || runtime.closing) {
      return
    }
    const inset=immersive.value?0:Math.ceil(720*(height-bar.offsetTop)/height)
    if (runtime.lastInset!==inset) {
      runtime.lastInset=inset
      void action('subInset',inset)
    }
  }

  /** 仅在窗口尺寸变化时同步原生画面，开关工具栏不会缩放视频。 */
  async function resize() {
    if (!viewport.value || runtime.closing) {
      return
    }
    resetDiagnostics()
    alignQuickMenu()
    const rect=viewport.value.getBoundingClientRect()
    const px=(value:number)=>Math.round(value*window.devicePixelRatio)
    await playbackRequest('surface',{bounds:{left:px(rect.left),top:px(rect.top),width:px(rect.width),height:px(rect.height)}})
  }

  /** 切换时先收起面板和全屏，保留原播放会话。 */
  async function switchMini() {
    if (changing.value || runtime.closing) {
      return
    }
    panel.value=undefined
    if (full.value) {
      await fullscreen()
    }
    try {
      await toggleMini()
      notice.value?.show(PictureInPicture2,t(mini.value?'miniWindow':'exitMini'))
      wake()
    } catch {
      notice.value?.show(CircleAlert,t('adjustError'))
    }
  }

  /** 使用当前 Tauri 窗口切换全屏，布局变化由观察器同步。 */
  async function fullscreen() {
    if (mini.value) {
      await switchMini()
      return
    }
    const next=!await windowApi.isFullscreen()
    await windowApi.setFullscreen(next)
    full.value=next
    notice.value?.show(next?Maximize:Minimize,t(next?'fullscreen':'exitFull'))
    wake()
  }

  watch(canHide,()=>{
    if (!secondsLeft.value) {
      wake()
    }
  })
  watch([ready,immersive],syncInset,{flush:'post'})

  return {
    wake,pointerWake,surfaceClick,wheelVolume,syncInset,resize,switchMini,fullscreen
  }
}
