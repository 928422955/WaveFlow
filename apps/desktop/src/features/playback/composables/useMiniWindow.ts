import { ref } from 'vue'
import { LogicalSize, PhysicalPosition, type PhysicalSize } from '@tauri-apps/api/dpi'
import { currentMonitor, getCurrentWindow } from '@tauri-apps/api/window'
import { playbackRequest } from '../services/playback'

interface Placement {
  position:PhysicalPosition
  size:PhysicalSize
  maximized:boolean
  pinned:boolean
}

/** 复用同一原生视频窗口，切换小窗不会重建播放器、重新解码或重置进度。 */
export function useMiniWindow() {
  const desktop=getCurrentWindow()
  const mini=ref(false)
  const detached=ref(false)
  const changing=ref(false)
  let placement:Placement|undefined

  /** 先恢复尺寸约束和原窗口坐标，再恢复最大化状态。 */
  async function restore() {
    if (!placement) {
      return
    }
    const saved=placement
    await desktop.setAlwaysOnTop(saved.pinned)
    await desktop.setMinSize(new LogicalSize(860,580))
    await desktop.setPosition(saved.position)
    await desktop.setSize(saved.size)
    if (saved.maximized && !await desktop.isMaximized()) {
      await desktop.toggleMaximize()
    }
    mini.value=false
    placement=undefined
  }

  /** 按窗口所在屏幕的工作区定位，保留任务栏和高 DPI 的实际边距。 */
  async function enter() {
    const monitor=await currentMonitor()
    const maximized=await desktop.isMaximized()
    if (maximized) {
      await desktop.toggleMaximize()
    }
    placement={maximized,position:await desktop.outerPosition(),size:await desktop.innerSize(),pinned:await desktop.isAlwaysOnTop()}
    mini.value=true
    await desktop.setMinSize(new LogicalSize(340,192))
    await desktop.setSize(new LogicalSize(480,270))
    if (monitor) {
      const {size,position}=monitor.workArea
      const margin=Math.round(20*monitor.scaleFactor)
      const actual=await desktop.outerSize()
      await desktop.setPosition(new PhysicalPosition(position.x+size.width-actual.width-margin,position.y+size.height-actual.height-margin))
    }
    await desktop.setAlwaysOnTop(true)
  }

  /** 忽略连点，失败后回退到原有窗口，不能把资料库留在置顶状态。 */
  async function toggleMini() {
    if (changing.value) {
      return
    }
    changing.value=true
    try {
      if (mini.value) {
        if (detached.value) {
          await playbackRequest('picture_in_picture',{enabled:false})
          mini.value=false
          detached.value=false
          return
        }
        await restore()
        return
      }
      try {
        await playbackRequest('picture_in_picture',{enabled:true})
        mini.value=true
        detached.value=true
      } catch {
        await enter()
      }
    } catch {
      await restore()
      throw new Error('miniWindow')
    } finally {
      changing.value=false
    }
  }

  return {mini,detached,changing,toggleMini}
}
