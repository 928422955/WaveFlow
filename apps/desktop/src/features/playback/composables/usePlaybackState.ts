import { computed, reactive, ref, shallowRef } from 'vue'
import { channelChoices, modeChoices, soundProfiles } from '@/shared/media/audioRoute'
import { useI18n } from 'vue-i18n'
import { seekSeconds } from '@/features/settings/model/settings'
import { useMiniWindow } from './useMiniWindow'
import { SeekClock } from '../model/seek'
import { useBookmarks } from './useBookmarks'
import { RecoveryTimeline, StreamRecovery } from '../model/recovery'
import { useAutoAdvance } from './useAutoAdvance'
import { useTimelineDrag } from './useTimelineDrag'
import { usePlaybackQueue } from './usePlaybackQueue'
import { usePlaybackSnapshot } from './usePlaybackSnapshot'
import { usePlaybackPreferences } from './usePlaybackPreferences'
import { usePlaybackDiagnostics } from './usePlaybackDiagnostics'
import { resolutionLabel, type QualityStatus, type Quality } from '../model/quality'
import { readShortcuts } from '@/features/settings/model/shortcuts'
import type PlaybackNotice from '../components/PlaybackNotice.vue'
import type { Version } from '@/shared/media/domain'
import { activeSegment, mergeSegments, type Chapter, type Segment } from '../model/segments'
import { subtitleProfile } from '@/features/subtitles/model/subtitleSearch'
import type OnlineSubtitles from '@/features/subtitles/components/OnlineSubtitles.vue'
import { getCurrentWindow } from '@tauri-apps/api/window'
import { audioProfile, trackTitle, bitmapFormat, subtitleRows, followingEpisode, playbackKey, requestGate, type CachedSubtitle, type SourceSubtitle } from '@/shared/media/domain'
import type { Panel, PicturePage, PlaybackCarry, PlaybackProps, PlaybackEmit, PlaybackCallbacks } from '../model/session'

/** 为单个播放页创建响应式状态和非响应式会话计数器，不在跨页仓库保存播放时钟。 */
export function usePlaybackState(props:PlaybackProps,emit:PlaybackEmit,
  callbacks:Pick<PlaybackCallbacks,'wake'|'action'|'advanceIntro'|'seek'|'step'>) {
  const {wake,action,advanceIntro,seek,step}=callbacks

  const runtime={
    introHandled:false,
    lastSeek:-1,
    undoTimer:undefined as number|undefined,
    dismissOnly:false,
    reportSeek:false,
    outputChoice:0,
    recovery:new StreamRecovery(),
    recoveryVersion:undefined as string|undefined,
    generation:0,
    timer:undefined as number|undefined,
    retryTimer:undefined as number|undefined,
    pollNow:()=>{},
    observer:undefined as ResizeObserver|undefined,
    insetObserver:undefined as ResizeObserver|undefined,
    lastInset:-1,
    closing:false,
    nextSave:0,
    lastPosition:0,
    lastFinished:false,
    seekQueue:Promise.resolve(),
    idleTimer:undefined as number|undefined,
    keyboardNavigation:false,
    clickTimer:undefined as number|undefined,
    lastCursor:''
  }
  const {t,te,locale}=useI18n()
  const viewport=ref<HTMLElement>()
  const controls=ref<HTMLElement>()
  const {state,publish,reset:resetSnapshot}=usePlaybackSnapshot()
  const failure=ref('')
  const panel=ref<Panel>()
  const speedButton=ref<HTMLButtonElement>()
  const pictureButton=ref<HTMLButtonElement>()
  const quickMenu=ref<HTMLElement>()
  const menuOffset=ref(0)
  const chapters=shallowRef<Chapter[]>([])
  const markers=shallowRef<Segment[]>([])
  const community=ref(localStorage.getItem('introdb')==='on')
  const autoIntro=ref(localStorage.getItem('autoIntro')==='on')
  const backStep=seekSeconds(localStorage.getItem('backStep'))
  const shortcuts=readShortcuts(localStorage.getItem('shortcuts'))
  const notice=ref<InstanceType<typeof PlaybackNotice>>()
  const forwardStep=seekSeconds(localStorage.getItem('forwardStep'))
  const undoIntro=ref<number>()
  const autoSubs=ref(localStorage.getItem('autoSubs')==='on')
  const matching=ref(false)
  const matchStatus=ref('idle')
  const skipLabels={intro:'skipIntro',recap:'skipRecap',outro:'skipOutro'}
  const localIntro=ref<Segment>()
  const segments=computed(()=>mergeSegments(localIntro.value,markers.value,chapters.value))
  const skip=computed(()=>{
    if (!ready.value || !state.value?.loaded || state.value.seeking || state.value.ended || panel.value || contextOpen.value || resumeAt.value || scrubbing.value!==undefined || seekClock.value.target!==undefined) {
      return
    }
    return activeSegment(segments.value,currentPosition.value,state.value.duration)
  })
  const queueModel=usePlaybackQueue(props,chapters)
  const {queue,activeIndex,hasQueue,queueFilter,queueSearch,focusQueue,revealCurrent}=queueModel
  const contentsButton=ref<HTMLButtonElement>()
  const online=ref(false)
  const mountedSubs=ref<Record<number,number>>({})
  const externalSubs=new Map<number,CachedSubtitle>()
  const matchGate=requestGate()
  const visibleSubs=computed(()=>{
    const mounted=new Set(Object.values(mountedSubs.value))
    return subtitles.value.filter(track=>!mounted.has(track.id))
  })
  const names=computed(()=>new Intl.DisplayNames([locale.value],{type:'language'}))
  const subtitleEntries=computed(()=>subtitleRows(visibleSubs.value,names.value))
  const serverSubs=ref<SourceSubtitle[]>([])
  const checkingSource=ref(true)
  const applying=ref(false)
  const sourceError=ref(false)
  const playbackId=ref(0)
  const systemMedia=ref(false)
  const syncEnabled=computed(()=>!!props.item.id && props.item.key.startsWith('video:'))
  const needsLogin=computed(()=>syncEnabled.value && ['error.auth','error.credentials'].includes(failure.value))
  const syncBlocked=ref(false)
  const menuOpen=ref(false)
  const contextOpen=ref(false)
  const nearTop=ref(false)
  const tab=ref('subtitle')
  const styling=ref(false)
  const dialogue=ref(false)
  const syncAnchor=ref<{start:number;offset:number}>()
  const onlinePanel=ref<InstanceType<typeof OnlineSubtitles>>()
  const editingDefaults=ref(false)
  const picturePage=ref<PicturePage>()
  const loopStart=ref<number>()
  const loopEnd=ref<number>()
  const saveIntroButton=ref<HTMLButtonElement>()
  const looping=ref(false)
  const capturing=ref(false)
  const captureNotice=ref('')
  const title=computed(()=>{
    const name=queueModel.displayName(props.item)
    if (name!==props.item.name) {
      return name
    }
    const parts=props.item.name.split(' · ')
    if (!props.item.episode || parts.length<3) {
      return props.item.name
    }
    return [parts[0],parts.length>3 && parts[1]!==parts[0]?parts[1]:'',t('episodeNo',{number:props.item.episode}),parts.at(-1)].filter(Boolean).join(' · ')
  })
  const versions=ref<Version[]>([])
  const version=computed(()=>versions.value.find(entry=>entry.active)?.id)
  const mediaFps=ref<number|null>()
  const subtitleVersion=computed(()=>{
    const name=props.item.name.split(/[\\/]/).at(-1)??''
    const cut=versions.value.find(entry=>entry.active)?.title??''
    return subtitleProfile(name+' '+cut,mediaFps.value)
  })
  const full=ref(false)
  const {mini,detached,changing,toggleMini}=useMiniWindow()
  const miniLabel=computed(()=>t(mini.value?'exitMini':'miniWindow'))
  const idle=ref(false)
  const resumeAt=ref(0)
  const scrubbing=ref<number>()
  const scale=ref(Number(localStorage.getItem('scale')??1))
  const subPosition=ref(Number(localStorage.getItem('subPosition')??100))
  const textPresets=['standard','warm','serif','contrast']
  if (localStorage.getItem('captionStyle') || localStorage.getItem('subPreset')==='custom') {
    textPresets.push('custom')
  }
  const subPreset=ref(textPresets.find(name=>name===localStorage.getItem('subPreset'))??'standard')
  const presetOptions=computed(()=>textPresets.map(value=>({value,label:t(value==='custom'?'eq_custom':'subPresets.'+value)})))
  const subtitleItem=computed(()=>{
    const queued=queue.value[activeIndex.value]
    const same=queued?.id===props.item.id && queued?.key===props.item.key?queued:undefined
    return {...props.item,seriesName:same?.seriesName||props.item.seriesName,seasonNumber:same?.seasonNumber??props.item.seasonNumber,
      season:same?.season??props.item.season,episode:same?.episode??props.item.episode,
      autoplayBlocked:props.item.autoplayBlocked || same?.autoplayBlocked}
  })
  const nextEpisode=computed(()=>followingEpisode(queue.value,activeIndex.value))
  const seekClock=ref(new SeekClock())
  const recoveryTimeline=ref<RecoveryTimeline>()
  const playbackPaused=computed(()=>recoveryTimeline.value?.paused??state.value?.paused)
  const showPlay=computed(()=>playbackPaused.value || !recoveryTimeline.value && state.value?.ended)
  const switching=shallowRef<PlaybackCarry & {duration:number}>()
  const timelineDuration=computed(()=>recoveryTimeline.value?.duration??switching.value?.duration??state.value?.duration??0)
  const canSeek=computed(()=>!!recoveryTimeline.value || ready.value && !!state.value?.loaded)
  const currentPosition=computed(()=>scrubbing.value??recoveryTimeline.value?.position??seekClock.value.target??
    switching.value?.position??(resumeAt.value||state.value?.position||0))
  const {times:bookmarks,names:bookmarkNames,rename:renameBookmark,present:bookmarked,full:bookmarksFull,failed:bookmarkFailed,update:updateBookmark}=
    useBookmarks(computed(()=>progressKey('bookmarks')),timelineDuration,currentPosition,localStorage)
  const activeChapter=computed(()=>{
    const next=chapters.value.findIndex(chapter=>chapter.time>currentPosition.value+0.05)
    return (next<0?chapters.value.length:next)-1
  })
  const bufferedSeconds=computed(()=>{
    const stable=!recoveryTimeline.value && seekClock.value.target===undefined && scrubbing.value===undefined && !resumeAt.value
    return stable?state.value?.cache??0:0
  })
  const ready=ref(false)
  const {hovering,dragStart,hoverTime,beginDrag,endDrag,abortDrag,resetDrag,isDragging}=useTimelineDrag({
    state,ready,canSeek,scrubbing,timelineDuration,currentPosition,seek:(target,from)=>seek(target,undefined,'timeline',from),
    current:()=>runtime.closing || failure.value?undefined:runtime.generation,pause:paused=>action('pause',paused)
  })
  const canHide=computed(()=>{
    const snap=state.value
    return ready.value && !!snap?.loaded && !snap.paused && !snap.buffering && !snap.ended && !snap.seeking
      && !menuOpen.value && !contextOpen.value && (!panel.value || panel.value==='stats') && !failure.value && !resumeAt.value && !secondsLeft.value
      && scrubbing.value===undefined && seekClock.value.target===undefined && hovering.value===undefined
  })
  const immersive=computed(()=>idle.value && (canHide.value || secondsLeft.value>0))
  const headerVisible=computed(()=>!immersive.value && (panel.value!=='tracks' && panel.value!=='picture' && !online.value || nearTop.value || !!failure.value))
  const timeline=reactive({
    position:currentPosition,duration:timelineDuration,cache:bufferedSeconds,dragStart,scrubbing,hovering,
    session:playbackId,recovering:computed(()=>!!recoveryTimeline.value)
  })
  const audio=computed(()=>state.value?.tracks.filter(track=>track.kind==='audio')??[])
  const subtitles=computed(()=>state.value?.tracks.filter(track=>track.kind==='sub')??[])
  const primarySubtitle=computed(()=>subtitles.value.find(track=>track.selected))
  const selectedSub=computed(()=>primarySubtitle.value?.id??0)
  const bitmapSub=computed(()=>bitmapFormat(primarySubtitle.value?.codec))
  const displayedSub=computed(()=>state.value?.subEnabled?selectedSub.value:0)
  const selectedAudio=computed(()=>audio.value.find(track=>track.selected)?.id)
  const device=ref('auto')
  const outputs=ref<[string,string][]>([])
  const deviceOptions=computed(()=>[{value:'auto',label:t('defaultDevice')},...outputs.value.map(([value,label])=>({value,label:label||value}))])
  const secondaryOptions=computed(()=>[
    {value:'0',label:t('off')},
    ...visibleSubs.value.filter(track=>track.id!==selectedSub.value).map(track=>({value:String(track.id),label:trackLabel(track,t('subtitle')+' '+track.id)})),
    ...serverSubs.value.flatMap((track,index)=>mountedSubs.value[index]===selectedSub.value?[]:[{
      value:'source-'+index,label:trackLabel(track,t('subtitle')+' '+(index+1))
    }])
  ])
  const secondaryValue=computed(()=>{
    const id=state.value?.secondarySubtitle||0
    const source=Object.entries(mountedSubs.value).find(([,track])=>track===id)
    return source?'source-'+source[0]:String(id)
  })
  const currentAudioProfile=computed(()=>rendition.value?undefined:audioProfile(audio.value.find(track=>track.selected && !track.external)))
  const {
    editScope,scopeOptions,preferenceRows,configure,resetScope,changeSpeed,speeds,
    profileKey,preferredAudio,preferredSub,hasFileAudio,preferredSpeed
  }=usePlaybackPreferences(props,version,currentAudioProfile,rate=>action('speed',rate))
  const aspect=ref('fit')
  const aspectOptions=computed(()=>[
    {value:'fit',label:t('fitPicture')},{value:'fill',label:t('fillPicture')},
    {value:'wide',label:'16:9'},{value:'classic',label:'4:3'},{value:'cinema',label:'2.39:1'}
  ])
  const sdr=ref(localStorage.getItem('sdr')==='true')
  const sdrTransfer=ref<'auto'|'off'>(localStorage.getItem('sdrTransfer')==='off'?'off':'auto')
  const adjustments=['brightness','contrast','saturation'] as const
  const colors=ref({brightness:0,contrast:0,saturation:0})
  const channels=ref('auto')
  const stereo=computed(()=>channels.value==='stereo')
  const nightMode=ref(false)
  const outputMode=ref('shared')
  const soundProfile=ref('original')
  const processing=ref(false)
  const modeOptions=computed(()=>processing.value?[]:modeChoices(t))
  const soundOptions=computed(()=>soundProfiles.map(value=>({value,label:t('sound_'+value)})))
  const hdrOptions=computed(()=>[{value:'auto',label:t('followDisplay')},{value:'sdr',label:t('mapSdr')}])
  const transferOptions=computed(()=>[{value:'auto',label:t('transferAuto')},{value:'off',label:t('transferDirect')}])
  const channelOptions=computed(()=>channelChoices(t))
  const adjustmentFailed=ref(false)
  const {detailed,diagnosticsDue,resetDiagnostics,diagnosticRows}=usePlaybackDiagnostics(names,()=>seekClock.value.serial)
  const contextOptions=computed(()=>{
    const sidecar=Object.entries(mountedSubs.value).find(([,id])=>id===displayedSub.value)
    return {
      speed:{current:String(state.value?.speed??1),choices:speeds},
      picture:{current:aspect.value,choices:aspectOptions.value},
      audio:{
        current:String(selectedAudio.value??''),
        choices:audio.value.map(track=>({value:String(track.id),label:trackLabel(track,t('audio')+' '+track.id)}))
      },
      subtitle:{
        current:sidecar?'source:'+sidecar[0]:String(displayedSub.value),
        choices:[
          {value:'0',label:t('off')},
          ...visibleSubs.value.map(track=>({value:String(track.id),label:trackLabel(track,t('subtitle')+' '+track.id)})),
          ...serverSubs.value.map((track,index)=>({value:'source:'+index,label:trackLabel(track,t('subtitle')+' '+(index+1)),disabled:applying.value}))
        ]
      }
    }
  })
  const renditions=ref<Quality[]>([])
  const rendition=ref<Quality>()
  const qualityStatus=ref<QualityStatus>('idle')

  /** 区分原生接口不兼容、授权拒绝和本次档位不可用，不要求用户重复登录。 */
  function qualityFailure(error:unknown) {
    switch (error) {
      case 'qualityIncompatible': return 'incompatible'
      case 'qualityAuthorization': return 'denied'
      default: return 'unavailable'
    }
  }
  const resolution=computed(()=>resolutionLabel(state.value)||t('quality'))

  const windowApi=getCurrentWindow()

  const {autoplay,sleepMode,sleepOptions,secondsLeft,countdownMs,setSleep,advance,toggleAutoplay,cancelNext,resetAdvance,allowNext}=
    useAutoAdvance({playbackId,nextEpisode,loopEnd,ready,wake,step,advanceIntro,
      blocked:()=>!!panel.value || contextOpen.value || !!failure.value,transcoding:()=>!!rendition.value,
      closing:()=>runtime.closing,pause:()=>action('pause',true)})
  const canBookmark=computed(()=>ready.value && !resumeAt.value && timelineDuration.value>0 &&
    !state.value?.ended && !bookmarked.value && !bookmarksFull.value)
  const waitingForFrame=computed(()=>!failure.value && !resumeAt.value && scrubbing.value===undefined &&
    (!ready.value || !!state.value?.buffering && !state.value.ended))

  /** 隔离不同服务器及目录下的同名文件。 */
  function progressKey(field='position') {
    return playbackKey(field,props.item.id,props.item.key,version.value)
  }

  /** 省去无语义的重复语言码，保留同语种的版本、字幕组及强制轨标题。 */
  function trackLabel(track:SourceSubtitle,fallback:string) {
    return trackTitle(track,names.value)||fallback
  }

  return {
    props,emit,runtime,t,te,viewport,controls,state,publish,resetSnapshot,failure,panel,speedButton,
    pictureButton,quickMenu,menuOffset,chapters,markers,community,autoIntro,backStep,shortcuts,notice,
    forwardStep,undoIntro,autoSubs,matching,matchStatus,skipLabels,localIntro,skip,queueModel,queue,
    activeIndex,hasQueue,queueFilter,queueSearch,focusQueue,revealCurrent,contentsButton,online,mountedSubs,
    externalSubs,matchGate,subtitleEntries,serverSubs,checkingSource,applying,sourceError,playbackId,
    systemMedia,syncEnabled,needsLogin,syncBlocked,menuOpen,contextOpen,nearTop,tab,styling,dialogue,
    syncAnchor,onlinePanel,editingDefaults,picturePage,loopStart,loopEnd,
    saveIntroButton,looping,capturing,captureNotice,title,versions,version,mediaFps,subtitleVersion,full,mini,
    changing,toggleMini,detached,miniLabel,idle,resumeAt,scrubbing,scale,subPosition,subPreset,presetOptions,
    subtitleItem,nextEpisode,seekClock,recoveryTimeline,switching,playbackPaused,showPlay,timelineDuration,canSeek,
    currentPosition,bookmarks,bookmarkNames,renameBookmark,bookmarked,bookmarksFull,bookmarkFailed,updateBookmark,activeChapter,ready,
    hovering,hoverTime,beginDrag,endDrag,abortDrag,resetDrag,isDragging,canHide,immersive,headerVisible,
    timeline,audio,subtitles,primarySubtitle,selectedSub,bitmapSub,displayedSub,selectedAudio,device,outputs,
    deviceOptions,secondaryOptions,secondaryValue,currentAudioProfile,editScope,scopeOptions,preferenceRows,
    configure,resetScope,changeSpeed,speeds,profileKey,preferredAudio,preferredSub,hasFileAudio,
    preferredSpeed,aspect,aspectOptions,sdr,sdrTransfer,adjustments,colors,stereo,channels,nightMode,soundProfile,outputMode,modeOptions,
    soundOptions,hdrOptions,transferOptions,channelOptions,adjustmentFailed,detailed,diagnosticsDue,
    resetDiagnostics,diagnosticRows,contextOptions,renditions,rendition,qualityStatus,
    qualityFailure,resolution,windowApi,autoplay,sleepMode,sleepOptions,secondsLeft,countdownMs,setSleep,
    advance,toggleAutoplay,cancelNext,resetAdvance,allowNext,canBookmark,waitingForFrame,progressKey,
    trackLabel,processing
  }
}

export type PlaybackState=ReturnType<typeof usePlaybackState>
