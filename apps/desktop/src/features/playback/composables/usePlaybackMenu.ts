import { nextTick, watch } from 'vue'
import type { PlaybackState } from './usePlaybackState'
import type { Panel, PicturePage, PlaybackCallbacks } from '../model/session'

/** 管理快捷菜单、面板焦点和右键指令。 */
export function usePlaybackMenu(model:PlaybackState,
  callbacks:Pick<PlaybackCallbacks,'wake'|'submitControl'|'action'|'adjust'|'applySource'|'chooseSubtitle'|'seek'>) {
  const {wake,submitControl,action,adjust,applySource,chooseSubtitle,seek}=callbacks
  const {
    runtime,t,panel,speedButton,pictureButton,quickMenu,menuOffset,chapters,queueFilter,revealCurrent,
    contentsButton,online,playbackId,contextOpen,tab,styling,dialogue,editingDefaults,picturePage,
    canSeek,bookmarks,isDragging,displayedSub,selectedAudio,changeSpeed,adjustments,
    colors,adjustmentFailed,detailed,resetDiagnostics,contextOptions
  }=model

  /** 将快捷菜单对准触发按钮，窄窗口下保留播放器边距。 */
  function alignQuickMenu() {
    const menu=quickMenu.value
    const trigger=panel.value==='speed'?speedButton.value:pictureButton.value
    if (!menu || !trigger) {
      return
    }
    const bounds=trigger.getBoundingClientRect()
    menuOffset.value=Math.max(0,innerWidth-bounds.left-(bounds.width+menu.offsetWidth)/2)
  }

  /** 选择倍速后收起当前菜单，不保留之前打开的面板。 */
  function chooseSpeed(rate:string) {
    panel.value=undefined
    speedButton.value?.focus({preventScroll:true})
    changeSpeed(Number(rate))
  }

  /** 侧栏只占一份宽度，切换面板时不叠加多个独立窗口。 */
  function showPanel(name:Panel) {
    online.value=false
    detailed.value=name==='stats'
    adjustmentFailed.value=false
    queueFilter.value=''
    dialogue.value=false
    styling.value=false
    editingDefaults.value=false
    picturePage.value=undefined
    tab.value='subtitle'
    panel.value=panel.value===name?undefined:name
    wake()
  }

  /** 菜单与设置面板互斥；开菜单不暂停，也不执行上一次延迟的单击。 */
  function setContext(open:boolean) {
    window.clearTimeout(runtime.clickTimer)
    if (open && (isDragging() || runtime.closing)) {
      return
    }
    contextOpen.value=open
    if (open) {
      panel.value=undefined
    }
    wake()
  }

  /** 在设置面板和右键菜单之间共享音轨、字幕、比例和速度的实际更改逻辑。 */
  function selectContext(group:keyof typeof contextOptions.value,value:string) {
    switch (group) {
      case 'speed': changeSpeed(Number(value)); break
      case 'picture': void adjust('aspect',value); break
      case 'audio': void action('audio',Number(value),true); break
      case 'subtitle': {
        if (value.startsWith('source:')) {
          void applySource(Number(value.slice(7)))
          return
        }
        chooseSubtitle(Number(value))
        break
      }
    }
  }

  /** 从快捷菜单直接进入对应页，避免先显示错误的选项卡。 */
  function contextPanel(name:'picture'|'audio'|'subtitle'|'contents'|'stats') {
    if (name==='audio' || name==='subtitle') {
      showPanel('tracks')
      tab.value=name
      return
    }
    showPanel(name)
  }

  /** 点击画面关闭菜单时，本次按下和抬起只负责收起菜单。 */
  function surfaceDown(event:PointerEvent) {
    if (event.button===0) {
      runtime.dismissOnly=contextOpen.value
    }
  }

  /** 从目录退出时恢复工具栏焦点，不让键盘导航落到页面开头。 */
  function closeContents() {
    const restore=panel.value==='contents'
    panel.value=undefined
    if (restore) {
      contentsButton.value?.focus({preventScroll:true})
    }
  }

  /** 章节定位复用正常定位逻辑，暂停时选章不会强行恢复播放。 */
  function jumpChapter(index:number) {
    const chapter=chapters.value[index]
    if (chapter) {
      closeContents()
      void seek(chapter.time,chapter.title||t('chapter',{number:index+1}),'point')
    }
  }

  /** 与章节共用定位路径，跳转后收起目录并保留暂停状态。 */
  function jumpBookmark(time:number) {
    if (!canSeek.value || !bookmarks.value.includes(time)) {
      return
    }
    closeContents()
    void seek(time,undefined,'point')
  }

  async function showPicturePage(page?:PicturePage) {
    const previous=picturePage.value
    picturePage.value=page
    await nextTick()
    const selector=page?'.panel-head button':'[data-picture-page="'+previous+'"]'
    quickMenu.value?.querySelector<HTMLButtonElement>(selector)?.focus({preventScroll:true})
  }

  /** 只还原色彩，不改动片源、画面比例或 HDR 偏好。 */
  function resetPicture() {
    for (const key of adjustments) {
      if (colors.value[key]) {
        void submitControl(key,0)
      }
    }
  }

  watch(panel,current=>{
    if (current==='contents') {
      revealCurrent()
    }
    if (current==='speed' || current==='picture') {
      alignQuickMenu()
    }
    if (current==='speed') {
      quickMenu.value?.querySelector<HTMLElement>('[role=listbox]')?.focus({preventScroll:true})
    }
  },{flush:'post'})

  watch(panel,(current,previous)=>{
    resetDiagnostics()
    if (current!=='tracks') {
      online.value=false
      editingDefaults.value=false
    }
    if (previous==='stats' && playbackId.value) {
      void adjust('diagnostics',[])
    }
  })
  watch([panel,tab,styling,online,displayedSub,selectedAudio],()=>{
    if (panel.value==='tracks' && !online.value && !styling.value && !editingDefaults.value) {
      revealSelection()
    }
  },{flush:'post'})

  /** 等二级菜单退出完毕再定位，避免把背景页面和未挂载的选项一起滚动。 */
  function revealSelection() {
    document.querySelector('.track-scroll [aria-pressed="true"]')?.scrollIntoView({block:'nearest'})
  }

  return {
    alignQuickMenu,chooseSpeed,showPanel,setContext,selectContext,contextPanel,surfaceDown,closeContents,
    jumpChapter,jumpBookmark,showPicturePage,resetPicture
  }
}
