import { onActivated, onBeforeUnmount, onMounted, watch } from 'vue'
import { usePipControls } from './usePipControls'
import { isAudioPath } from '@/shared/media/audioFiles'
import { usePlaybackState } from './usePlaybackState'
import { usePlaybackProgress } from './usePlaybackProgress'
import { usePlaybackCommands } from './usePlaybackCommands'
import { useSubtitleTracks } from './useSubtitleTracks'
import { usePlaybackSeek } from './usePlaybackSeek'
import { usePlaybackTools } from './usePlaybackTools'
import { usePlaybackMenu } from './usePlaybackMenu'
import { usePlaybackWindow } from './usePlaybackWindow'
import { usePlaybackQuality } from './usePlaybackQuality'
import { usePlaybackRecovery } from './usePlaybackRecovery'
import { usePlaybackStream } from './usePlaybackStream'
import { usePlaybackShortcuts } from './usePlaybackShortcuts'
import { playbackRequest } from '../services/playback'
import type { PlaybackProps, PlaybackEmit } from '../model/session'

/** 组装播放页依赖，组件卸载时释放监听、观察器与计时器。 */
export function usePlaybackSession(props:PlaybackProps,emit:PlaybackEmit) {
  const model=usePlaybackState(props,emit,{
    wake:(...args)=>wake(...args),action:(...args)=>action(...args),
    advanceIntro:(...args)=>advanceIntro(...args),seek:(...args)=>seek(...args),step
  })
  const {remember,rememberClock}=usePlaybackProgress(model)
  const commands=usePlaybackCommands(model,{
    rememberSubtitle:(...args)=>rememberSubtitle(...args)
  })
  const {submitControl,action,subtitleNotice,adjust,adjustAudio}=commands
  const {jumpLine,applySource,chooseExternal,restoreOnline,discover,chooseSecondary,rememberSubtitle,
    removeSubtitle,chooseSubtitle,toggleSubtitles,adjustDelay,resetSubtitles,attach,attachPath}=useSubtitleTracks(model,{
    submitControl,action,subtitleNotice,adjust
  })
  const {resume,toggle,skipTime,seek}=usePlaybackSeek(model,{
    action
  })
  const {captureFrames,markLoop,saveIntro,clearIntro,advanceIntro}=usePlaybackTools(model,{
    adjust,seek
  })
  const {alignQuickMenu,chooseSpeed,showPanel,setContext,selectContext,contextPanel,surfaceDown,
    closeContents,jumpChapter,jumpBookmark,showColors,resetPicture}=usePlaybackMenu(model,{
    wake:(...args)=>wake(...args),submitControl,action,adjust,applySource,chooseSubtitle,seek
  })
  const {wake,pointerWake,surfaceClick,wheelVolume,syncInset,resize,switchMini,fullscreen}=usePlaybackWindow(model,{
    alignQuickMenu,action,toggle,constrainFrame:commands.framing.constrainFrame
  })
  const {chooseQuality,monitorQuality,switchVersion}=usePlaybackQuality(model,{
    remember,start:(...args)=>start(...args)
  })
  const {reconnect,retryPlayback}=usePlaybackRecovery(model,{
    start:(...args)=>start(...args)
  })
  const {start}=usePlaybackStream(model,commands,{
    wake,monitorQuality,remember,resize,submitControl,action,adjust,restoreOnline,discover,reconnect,seek,
    fullscreen
  })
  const {keydown}=usePlaybackShortcuts(model,{
    showPanel,closeContents,jumpChapter,wake,action,jumpLine,toggleSubtitles,adjustDelay,markLoop,
    retryPlayback,showColors,toggle,skipTime,switchMini,leave,step,fullscreen
  })
  const {
    runtime,changing,mini,state,abortDrag,queue,activeIndex,seekClock,playbackId,controls,viewport,windowApi,
    t,title,failure,ready,miniLabel,shortcuts,panel,loopStart,sleepMode,full,headerVisible,contentsButton,
    timeline,chapters,activeChapter,immersive,secondsLeft,canSeek,bookmarks,beginDrag,endDrag,hoverTime,
    hovering,scrubbing,resumeAt,showPlay,recoveryTimeline,backStep,forwardStep,currentPosition,autoplay,
    toggleAutoplay,resolution,selectedSub,speedButton,pictureButton,queueModel,canBookmark,updateBookmark,
    bookmarked,bookmarksFull,bookmarkFailed,autoIntro,looping,loopEnd,rendition,localIntro,sleepOptions,
    menuOpen,setSleep,capturing,captureNotice,adjustmentFailed,saveIntroButton,speeds,adjustments,colors,
    colorBack,renditions,automaticQuality,versions,version,qualityStatus,aspectOptions,aspect,hdrOptions,sdr,
    transferOptions,sdrTransfer,colorButton,menuOffset,editingColors,quickMenu,audio,selectedAudio,trackLabel,
    soundOptions,soundProfile,nightMode,editingDefaults,deviceOptions,device,channels,channelOptions,outputMode,modeOptions,subtitles,
    displayedSub,subtitleEntries,matching,checkingSource,sourceError,serverSubs,applying,mountedSubs,online,
    styling,bitmapSub,subPreset,scale,subPosition,primarySubtitle,presetOptions,dialogue,secondaryOptions,
    secondaryValue,subtitleItem,subtitleVersion,preferredSub,syncAnchor,notice,editScope,scopeOptions,
    preferenceRows,configure,tab,onlinePanel,systemMedia,matchStatus,playbackPaused,idle,contextOpen,
    contextOptions,waitingForFrame,needsLogin,nextEpisode,countdownMs,cancelNext,undoIntro,skip,skipLabels
  }=model

  const stopDetached=usePipControls(model,{switchMini,toggle,leave})
  onActivated(()=>{void resize()})

  /** 优先释放原生窗口与会话，再恢复片库界面。 */
  async function leave() {
    if (runtime.closing || changing.value) {
      return
    }
    if (mini.value) {
      await switchMini()
      if (mini.value) {
        return
      }
    }
    runtime.closing=true
    ++runtime.generation
    window.clearTimeout(runtime.timer)
    window.clearTimeout(runtime.retryTimer)
    const [,clock,fullscreen]=await Promise.all([
      playbackRequest('surface',{bounds:null}),
      playbackRequest('control',{action:{type:'stop'},generation:playbackId.value||undefined}),
      windowApi.isFullscreen()
    ])
    if (clock) {
      if (state.value) {
        seekClock.value.confirmExit({...clock,paused:state.value.paused,speed:state.value.speed},performance.now())
      }
      rememberClock(clock)
    } else {
      remember()
    }
    if (fullscreen) {
      await windowApi.setFullscreen(false)
    }
    emit('close')
  }

  /** 切换相邻视频，不绕回列表首尾。 */
  function step(offset:number) {
    const item=queue.value[activeIndex.value+offset]
    if (item && activeIndex.value>=0) {
      remember()
      emit('change',item)
    }
  }

  /** 从浏览器原生控件提取数值，不将事件对象传给 Rust。 */
  function value(event:Event) {
    return Number((event.target as HTMLInputElement).value)
  }

  watch(()=>props.item,()=>{
    runtime.introHandled=false
    runtime.lastSeek=-1
    void start()
  })

  onMounted(()=>{
    runtime.observer=new ResizeObserver(resize)
    runtime.observer.observe(viewport.value!)
    runtime.insetObserver=new ResizeObserver(syncInset)
    runtime.insetObserver.observe(controls.value!)
    runtime.insetObserver.observe(viewport.value!)
    window.addEventListener('keydown',keydown)
    window.addEventListener('beforeunload',remember)
    window.addEventListener('blur',abortDrag)
    void start()
  })
  onBeforeUnmount(()=>{
    runtime.closing=true
    runtime.generation++
    window.clearTimeout(runtime.undoTimer)
    window.clearTimeout(runtime.idleTimer)
    window.clearTimeout(runtime.clickTimer)
    runtime.observer?.disconnect()
    runtime.insetObserver?.disconnect()
    window.clearTimeout(runtime.timer)
    window.clearTimeout(runtime.retryTimer)
    window.removeEventListener('keydown',keydown)
    window.removeEventListener('beforeunload',remember)
    window.removeEventListener('blur',abortDrag)
  })

  return {
    screen:{
      framing:commands.framing,
      mini,systemMedia,matchStatus,state,playbackPaused,full,immersive,pointerWake,idle,wake,contextOpen,ready,
      shortcuts,contextOptions,setContext,toggle,fullscreen,action,leave,contextPanel,selectContext,surfaceDown,
      surfaceClick,wheelVolume,waitingForFrame,headerVisible,failure,needsLogin,retryPlayback,secondsLeft,
      nextEpisode,countdownMs,step,cancelNext,undoIntro,seekClock,panel,seek,t,skip,skipLabels,stopDetached,
      attachPath:(path:string)=>isAudioPath(path)?commands.files.change({path}):attachPath(path),
      remember,viewport,notice
    },
    panels:{
      header:{
        t,leave,title,failure,changing,ready,miniLabel,switchMini,mini,shortcuts,panel,loopStart,sleepMode,
        showPanel,full,headerVisible,contentsButton
      },
      volume:{
        timeline,chapters,activeChapter,t,state,shortcuts,action,value
      },
      dock:{
        immersive,secondsLeft,timeline,mini,canSeek,chapters,bookmarks,beginDrag,endDrag,hoverTime,hovering,
        abortDrag,scrubbing,seek,resumeAt,t,resume,queue,activeIndex,showPlay,ready,recoveryTimeline,failure,
        backStep,forwardStep,step,toggle,currentPosition,panel,showPanel,state,autoplay,toggleAutoplay,shortcuts,
        resolution,selectedSub,full,fullscreen,props,controls,speedButton,pictureButton
      },
      queue:{
        queueModel,activeChapter,step,closeContents,jumpChapter,canBookmark,t,shortcuts,updateBookmark,
        bookmarked,bookmarksFull,currentPosition,bookmarkFailed,bookmarks,canSeek,jumpBookmark,autoIntro,ready,
        looping,resumeAt,loopEnd,state,seekClock,loopStart,markLoop,rendition,saveIntro,localIntro,panel,seek,
        clearIntro,sleepOptions,sleepMode,menuOpen,setSleep,capturing,captureFrames,captureNotice,
        adjustmentFailed,saveIntroButton
      },
      speed:{
        state,t,speeds,chooseSpeed
      },
      color:{
        t,showColors,adjustments,colors,resetPicture,submitControl,value,adjustmentFailed,colorBack
      },
      picture:{
        looks:commands.looks,
        framing:commands.framing,
        live:commands.picture,
        renditions,rendition,automaticQuality,versions,version,state,qualityStatus,chooseQuality,switchVersion,
        menuOpen,aspectOptions,aspect,t,adjust,hdrOptions,sdr,transferOptions,sdrTransfer,showColors,
        adjustmentFailed,colorButton
      },
      quick:{
        panel,menuOffset,t,editingColors,quickMenu
      },
      audio:{
        sound:commands.sound,audition:commands.audition,adjustmentFailed,files:commands.files,
        audio,selectedAudio,action,trackLabel,t,soundOptions,soundProfile,menuOpen,adjust,nightMode,
        editingDefaults,deviceOptions,device,channels,channelOptions,outputMode,modeOptions,adjustAudio,state,value
      },
      subtitle:{
        subtitles,displayedSub,chooseSubtitle,t,subtitleEntries,removeSubtitle,matching,checkingSource,
        sourceError,serverSubs,applying,mountedSubs,applySource,trackLabel,online,attach,styling,editingDefaults
      },
      subtitleStyle:{
        t,styling,bitmapSub,subPreset,scale,subPosition,state,primarySubtitle,resetSubtitles,panel,presetOptions,
        adjust,action,value,adjustDelay,selectedSub,jumpLine,dialogue,displayedSub,secondaryOptions,
        secondaryValue,menuOpen,chooseSecondary,applying,sourceError
      },
      track:{
        online,playbackId,state,subtitleItem,currentPosition,subtitleVersion,preferredSub,panel,chooseExternal,
        dialogue,primarySubtitle,selectedSub,syncAnchor,notice,t,seek,adjustDelay,styling,editingDefaults,
        editScope,scopeOptions,preferenceRows,configure,tab,adjustmentFailed,onlinePanel
      }
    }
  }
}
