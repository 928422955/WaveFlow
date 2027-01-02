import { onBeforeUnmount, watch } from 'vue'
import { Channel } from '@tauri-apps/api/core'
import { playbackCommand } from '@/features/settings/model/shortcuts'
import { Bookmark, Captions, SlidersHorizontal, ChartNoAxesColumn, ListVideo } from 'lucide-vue-next'
import { allowsShortcut, clock } from '@/shared/media/domain'
import type { PlaybackState } from './usePlaybackState'
import { playbackRequest } from '../services/playback'
import type { PlaybackCallbacks } from '../model/session'

/** 处理当前播放器快捷键与系统媒体键，文本输入保留原生行为。 */
export function usePlaybackShortcuts(model:PlaybackState,
  callbacks:Pick<PlaybackCallbacks,'showPanel'|'closeContents'|'jumpChapter'|'wake'|'action'|'jumpLine'|'toggleSubtitles'|'adjustDelay'|'markLoop'|'retryPlayback'|'showPicturePage'|'toggle'|'skipTime'|'switchMini'|'leave'|'step'|'fullscreen'|'seek'>) {
  const {showPanel,closeContents,jumpChapter,wake,action,jumpLine,toggleSubtitles,adjustDelay,markLoop,
    retryPlayback,showPicturePage,toggle,skipTime,switchMini,leave,step,fullscreen}=callbacks
  const {
    runtime,emit,t,state,failure,panel,speedButton,pictureButton,shortcuts,notice,queue,activeIndex,hasQueue,
    queueSearch,focusQueue,online,playbackId,systemMedia,needsLogin,menuOpen,contextOpen,styling,dialogue,
    onlinePanel,editingDefaults,picturePage,title,mini,resumeAt,recoveryTimeline,currentPosition,bookmarked,
    bookmarkFailed,updateBookmark,activeChapter,ready,abortDrag,isDragging,immersive,selectedSub,changeSpeed,
    detailed,resetDiagnostics,windowApi,secondsLeft,cancelNext,canBookmark
  }=model

  /** 面板快捷键按切换后的实际状态提示，不影响鼠标打开面板。 */
  function shortcutPanel(name:'tracks'|'picture'|'stats'|'contents') {
    const icons={tracks:Captions,picture:SlidersHorizontal,stats:ChartNoAxesColumn,contents:ListVideo}
    const labels={tracks:'trackSettings',picture:'picturePanel',stats:'stats',contents:'contents'}
    notice.value?.show(icons[name],t(labels[name]),panel.value===name?'':t('notice.closed'))
  }

  /** 快捷键仅在播放器生效，输入控件保留原有键盘交互。 */
  async function keydown(event:KeyboardEvent) {
    if (model.detached.value || event.isComposing || document.querySelector('dialog[open]')) {
      return
    }
    if (isDragging()) {
      if (event.key==='Escape') {
        event.preventDefault()
        abortDrag()
      }
      return
    }
    if (event.defaultPrevented || contextOpen.value || menuOpen.value || (event.target as HTMLElement)?.closest('.choice-list,.play-menu')) {
      return
    }
    if (event.key==='Tab' || event.key==='Escape') {
      runtime.keyboardNavigation=event.key==='Tab'
    }
    const command=playbackCommand(shortcuts,event.code)
    const quiet=command && ['ArrowUp','ArrowDown','mute','settings.toggleSubs','earlierSub','laterSub','BracketLeft','BracketRight'].includes(command)
    if (!immersive.value || !quiet) {
      wake()
    }
    if (panel.value==='contents' && event.ctrlKey && event.code==='KeyF' && queueSearch.value) {
      event.preventDefault()
      queueSearch.value.focus()
      queueSearch.value.select()
      return
    }
    if (event.key==='Escape') {
      if (panel.value==='contents') {
        event.preventDefault()
        closeContents()
        return
      }
      if (panel.value==='picture' && picturePage.value) {
        void showPicturePage()
        return
      }
      if (panel.value==='speed' || panel.value==='picture') {
        const trigger=panel.value==='speed'?speedButton.value:pictureButton.value
        panel.value=undefined
        trigger?.focus({preventScroll:true})
        return
      }
      if (panel.value==='tracks' && online.value) {
        if (onlinePanel.value) {
          void onlinePanel.value.back()
          return
        }
        online.value=false
        return
      }
      if (panel.value==='tracks' && dialogue.value) {
        dialogue.value=false
        return
      }
      if (panel.value==='tracks' && (styling.value || editingDefaults.value)) {
        styling.value=false
        editingDefaults.value=false
        return
      }
      if (panel.value) {
        panel.value=undefined
        return
      }
      if (secondsLeft.value) {
        cancelNext()
        return
      }
      if (mini.value) {
        await switchMini()
        return
      }
      if (await windowApi.isFullscreen()) {
        await fullscreen()
        return
      }
      await leave()
      return
    }
    if (failure.value) {
      if (event.code==='Space' && (event.target as HTMLElement)?.tagName!=='BUTTON') {
        event.preventDefault()
        if (needsLogin.value) {
          emit('renew')
          return
        }
        retryPlayback()
      }
      return
    }
    const tag=(event.target as HTMLElement)?.tagName
    const shortcutTarget=tag==='BUTTON' && event.code!=='Space'?'BODY':tag
    const origin=model.seekClock.value.origin
    if (origin!==undefined && !failure.value && !recoveryTimeline.value && event.ctrlKey && event.code==='KeyZ' &&
      allowsShortcut(shortcutTarget,event.altKey || event.metaKey || event.shiftKey)) {
      event.preventDefault()
      await callbacks.seek(origin)
      return
    }
    if (recoveryTimeline.value && allowsShortcut(shortcutTarget,false) && !event.ctrlKey && !event.altKey && !event.metaKey &&
        (event.code==='Space' || event.code==='ArrowLeft' || event.code==='ArrowRight')) {
      event.preventDefault()
      if (event.code==='Space') {
        if (!event.repeat) {
          void toggle()
        }
        return
      }
      skipTime(event.code==='ArrowRight')
      return
    }
    if (event.ctrlKey && !event.altKey && !event.metaKey && !event.shiftKey && allowsShortcut(shortcutTarget,false) && selectedSub.value &&
        (event.code==='ArrowLeft' || event.code==='ArrowRight')) {
      event.preventDefault()
      void jumpLine(event.code==='ArrowRight')
      return
    }
    if (!allowsShortcut(shortcutTarget,event.ctrlKey||event.altKey||event.metaKey) || !state.value?.loaded) {
      return
    }
    if (event.repeat && command && ['Space','mute','fullscreen','miniWindow','trackSettings','picturePanel','stats','settings.toggleSubs'].includes(command)) {
      event.preventDefault()
      return
    }
    switch(command) {
      case 'Space': void toggle(); break
      case 'ArrowLeft': skipTime(false); break
      case 'ArrowRight': skipTime(true); break
      case 'ArrowUp': void action('volume',Math.min(100,state.value.volume+5)); break
      case 'ArrowDown': void action('volume',Math.max(0,state.value.volume-5)); break
      case 'miniWindow': void switchMini(); break
      case 'contents': {
        if (!event.repeat && !mini.value) {
          if (panel.value==='contents') {
            closeContents()
            shortcutPanel('contents')
            break
          }
          showPanel('contents')
          shortcutPanel('contents')
          if (hasQueue.value) {
            void focusQueue(activeIndex.value)
          }
        }
        break
      }
      case 'addBookmark': {
        if (!event.repeat && canBookmark.value) {
          updateBookmark()
          if (bookmarked.value && !bookmarkFailed.value) {
            notice.value?.show(Bookmark,t('bookmarked'),clock(currentPosition.value))
          }
          if (bookmarkFailed.value && !panel.value && !mini.value) {
            showPanel('contents')
          }
        }
        break
      }
      case 'settings.loop': {
        if (!event.repeat) {
          void markLoop()
        }
        break
      }
      case 'fullscreen': void fullscreen(); break
      case 'mute': void action('mute',!state.value.muted); break
      case 'earlierSub': adjustDelay(state.value.subDelay-0.1); break
      case 'laterSub': adjustDelay(state.value.subDelay+0.1); break
      case 'settings.toggleSubs': toggleSubtitles(); break
      case 'trackSettings': showPanel('tracks'); shortcutPanel('tracks'); break
      case 'picturePanel': showPanel('picture'); shortcutPanel('picture'); break
      case 'stats': {
        if (panel.value==='stats' && detailed.value!==event.shiftKey) {
          detailed.value=event.shiftKey
          resetDiagnostics()
          shortcutPanel('stats')
          break
        }
        showPanel('stats')
        detailed.value=event.shiftKey
        shortcutPanel('stats')
        break
      }
      case 'Period': void action('frameForward'); break
      case 'Comma': void action('frameBack'); break
      case 'PageDown': jumpChapter(activeChapter.value+1); break
      case 'PageUp': jumpChapter(Math.max(0,activeChapter.value-1)); break
      case 'BracketLeft': changeSpeed(Math.max(0.5,state.value.speed-0.25)); break
      case 'BracketRight': changeSpeed(Math.min(2,state.value.speed+0.25)); break
      default: return
    }
    event.preventDefault()
  }

  /** 通过当前播放代次的通道接收系统媒体键，不将其他程序的快捷键拦截到播放器内。 */
  function mediaButton(command:string) {
    if (runtime.closing || !ready.value || !state.value) {
      return
    }
    switch (command) {
      case 'play':
        if (state.value.paused || state.value.ended || resumeAt.value) {
          void toggle()
        }
        break
      case 'pause': void action('pause',true); break
      case 'previous': step(-1); break
      case 'next': step(1); break
      case 'stop': void leave(); break
    }
  }

  const listener=windowApi.listen('desktop-toggle',()=>{
    if (!runtime.closing && ready.value && state.value && !model.changing.value) {
      void toggle()
    }
  })
  onBeforeUnmount(()=>{
    void listener.then(dispose=>dispose()).catch(()=>{})
  })

  watch([playbackId,ready,()=>!!state.value?.paused || !!state.value?.ended,activeIndex,()=>queue.value.length],([session,loaded,paused,index,count])=>{
    if (!session || !loaded) {
      systemMedia.value=false
      return
    }
    const events=new Channel<string>()
    events.onmessage=command=>{
      if (session===playbackId.value) {
        mediaButton(command)
      }
    }
    void playbackRequest('system_media',{generation:session,title:title.value,paused,previous:index>0,next:index>=0 && index+1<count,events})
      .then(()=>{
        if (session===playbackId.value) {
          systemMedia.value=true
        }
      })
      .catch(()=>{
        if (session===playbackId.value) {
          systemMedia.value=false
        }
      })
  })

  return {
    keydown
  }
}
