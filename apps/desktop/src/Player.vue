<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { Channel, invoke } from '@tauri-apps/api/core'
import { open } from '@tauri-apps/plugin-dialog'
import { readPosition, saveTitle } from './history'
import { availableOutput, bufferLimit, backgroundFailure, seekSeconds, subtitleDirectory } from './settings'
import { useMiniWindow } from './miniWindow'
import { previewSecond, usePreview } from './preview'
import { SeekClock } from './seek'
import { useBookmarks } from './bookmarks'
import { RecoveryTimeline, StreamRecovery } from './recovery'
import { chapterMatches, editQueue, orderedQueue, queueKey, queueMatches, queuePage, queuePageSize, restoreQueue, sleepElapsed, subtitleTiming, type QueueEdit, type Removal } from './playbackTools'
import { preferenceKey, preferenceScopes, readPreference, type Preference, type Scope } from './preferences'
import { bufferRate, byteSize, streamRate, type BufferSample } from './playbackStats'
import { QualityMonitor, profileId, qualityGroups, qualityName, qualityRate, type Quality } from './autoQuality'
import { playbackCommand, readShortcuts } from './shortcuts'
import { ContextMenuContent, ContextMenuItem, ContextMenuPortal, ContextMenuRoot, ContextMenuTrigger, ListboxContent, ListboxItem, ListboxRoot, TabsRoot, TabsList, TabsTrigger, TabsIndicator, TabsContent } from 'reka-ui'
import ChoiceMenu from './ChoiceMenu.vue'
import PlayerContextMenu from './PlayerContextMenu.vue'
import PlaybackLoading from './PlaybackLoading.vue'
import PlaybackNotice from './PlaybackNotice.vue'
import WindowButtons from './WindowButtons.vue'
import type { Version } from './domain'
import { activeSegment, canSkipIntro, customIntro, mergeSegments, type Chapter, type Segment } from './segments'
import { autoSubtitleCandidate, searchLanguage, subtitleIdentity, subtitleProfile, type SubtitleHit } from './subtitleSearch'
import OnlineSubtitles from './OnlineSubtitles.vue'
import SubtitleTranscript from './SubtitleTranscript.vue'
import { reviewed, reviewScope } from './subtitleReviews'
import { getCurrentWindow } from '@tauri-apps/api/window'
import { Bookmark, BookmarkPlus, LocateFixed, Camera, ChevronUp, ChevronDown, Minus, Repeat, Timer, CloudOff, CircleAlert, RefreshCw, PictureInPicture2, ArrowUpLeft, ArrowLeft, ArrowRight, Settings, Captions, CaptionsOff, Check, ChevronRight, SlidersHorizontal, ChartNoAxesColumn, FilePlus2, History, ListVideo, Maximize, Minimize, Pause, Play, Repeat2, RotateCcw, RotateCw, Search, SkipBack, SkipForward, Trash2, Volume2, VolumeX, X, Gauge, MonitorPlay } from 'lucide-vue-next'
import { audioProfile, preferredSubtitle, allowsShortcut, checkpoint, clock, trackTitle, bitmapFormat, subtitleRows, trackLanguage, qualityLabel, followingEpisode, playbackKey, preferredSidecar, savedSidecar, requestGate, resolveTrack, secondaryTrack, subtitleExtensions, subtitlePreference, savedSubtitle, type CachedSubtitle, type SavedTitle, type Selection, type Snapshot, type SourceSubtitle } from './domain'

const props=defineProps<{item:Selection,queue:Selection[],account:SavedTitle[],dragging?:'video'|'subtitle',intent?:'resume'|'restart'}>()
const emit=defineEmits<{close:[],change:[item:Selection],storageError:[],renew:[]}>()
const {t,te,locale}=useI18n()
const viewport=ref<HTMLElement>()
const controls=ref<HTMLElement>()
const state=ref<Snapshot>()
const failure=ref('')
const networkFailure=computed(()=>['error.network','error.server'].includes(failure.value))
type Panel='picture'|'speed'|'stats'|'tracks'|'contents'
const panel=ref<Panel>()
const speedButton=ref<HTMLButtonElement>()
const pictureButton=ref<HTMLButtonElement>()
const quickMenu=ref<HTMLElement>()
const menuOffset=ref(0)
const chapters=ref<Chapter[]>([])
const markers=ref<Segment[]>([])
const community=ref(localStorage.getItem('introdb')==='on')
const autoIntro=ref(localStorage.getItem('autoIntro')==='on')
const backStep=seekSeconds(localStorage.getItem('backStep'))
const shortcuts=readShortcuts(localStorage.getItem('shortcuts'))
const notice=ref<InstanceType<typeof PlaybackNotice>>()
const forwardStep=seekSeconds(localStorage.getItem('forwardStep'))
const undoIntro=ref<number>()
let introHandled=false
let lastSeek=-1
let undoTimer:number|undefined
const autoSubs=ref(localStorage.getItem('autoSubs')==='on')
const matching=ref(false)
const matchStatus=ref('idle')
const skipLabels={intro:'skipIntro',recap:'skipRecap',outro:'skipOutro'}
const localIntro=ref<Segment>()
const segments=computed(()=>mergeSegments(localIntro.value,markers.value,chapters.value))
const chapterTicks=computed(()=>{
  const duration=state.value?.duration??0
  return chapters.value.filter(chapter=>chapter.time>0 && chapter.time<duration).slice(0,200).map(chapter=>100*chapter.time/duration+'%')
})
const skip=computed(()=>{
  if (!ready.value || !state.value?.loaded || state.value.seeking || state.value.ended || panel.value || contextOpen.value || resumeAt.value || scrubbing.value!==undefined || seekClock.value.target!==undefined) {
    return
  }
  return activeSegment(segments.value,currentPosition.value,state.value.duration)
})
const queueFilter=ref('')
const contentsButton=ref<HTMLButtonElement>()
const queueSearch=ref<HTMLInputElement>()
const undoButton=ref<HTMLButtonElement>()
const queueList=ref<HTMLElement>()
const queueCursor=ref(0)
const removals=ref<Removal[]>([])
const online=ref(false)
const detailed=ref(false)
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
let dismissOnly=false
const nearTop=ref(false)
const tab=ref('subtitle')
const styling=ref(false)
const dialogue=ref(false)
const syncAnchor=ref<{start:number;offset:number}>()
const onlinePanel=ref<InstanceType<typeof OnlineSubtitles>>()
const editingDefaults=ref(false)
const editingColors=ref(false)
const colorButton=ref<HTMLButtonElement>()
const colorBack=ref<HTMLButtonElement>()
const queueEdit=ref<QueueEdit>()
const queue=computed(()=>orderedQueue(props.queue,queueEdit.value))
const loopStart=ref<number>()
const loopEnd=ref<number>()
const saveIntroButton=ref<HTMLButtonElement>()
const looping=ref(false)
const capturing=ref(false)
const captureNotice=ref('')
const sleepMode=ref('off')
let sleepDeadline=0
const sleepOptions=computed(()=>[
  {value:'off',label:t('off')},
  ...[15,30,60,90].map(minutes=>({value:String(minutes),label:t('minutes',{n:minutes})})),
  {value:'end',label:t('stopAtEnd')}
])
const title=computed(()=>{
  const parts=props.item.name.split(' · ')
  if (!props.item.episode || parts.length<3) {
    return props.item.name
  }
  return [parts[0],parts.length>3 && parts[1]!==parts[0]?parts[1]:'',t('episodeNo',{number:props.item.episode}),parts.at(-1)].filter(Boolean).join(' · ')
})
let reportSeek=false
const versions=ref<Version[]>([])
const version=computed(()=>versions.value.find(entry=>entry.active)?.id)
const mediaFps=ref<number|null>()
const subtitleVersion=computed(()=>{
  const name=props.item.name.split(/[\\/]/).at(-1)??''
  const cut=versions.value.find(entry=>entry.active)?.title??''
  return subtitleProfile(name+' '+cut,mediaFps.value)
})
const full=ref(false)
const {mini,changing,toggleMini}=useMiniWindow()
const miniLabel=computed(()=>t(mini.value?'exitMini':'miniWindow'))
const idle=ref(false)
const resumeAt=ref(0)
const scrubbing=ref<number>()
const dragStart=ref<number>()
let pointer:number|undefined
let resumeDrag=false
let dragPause=Promise.resolve()
const scale=ref(Number(localStorage.getItem('scale')??1))
const subPosition=ref(Number(localStorage.getItem('subPosition')??100))
const textPresets=['standard','warm','serif','contrast']
const subPreset=ref(textPresets.find(name=>name===localStorage.getItem('subPreset'))??'standard')
const presetOptions=computed(()=>textPresets.map(value=>({value,label:t('subPresets.'+value)})))
const activeIndex=computed(()=>queue.value.findIndex(entry=>entry.id===props.item.id && entry.key===props.item.key))
const subtitleItem=computed(()=>{
  const queued=queue.value[activeIndex.value]
  return {...props.item,seriesName:queued?.seriesName||props.item.seriesName,seasonNumber:queued?.seasonNumber??props.item.seasonNumber}
})
const nextEpisode=computed(()=>followingEpisode(queue.value,activeIndex.value))
const autoplay=ref(localStorage.getItem('autoplay')!=='off')
const preloadOpening=ref(localStorage.getItem('preloadOpening')==='on')
const countdownMs=5000
const secondsLeft=ref(0)
let advanceAt=0
const seekClock=ref(new SeekClock())
const recoveryTimeline=ref<RecoveryTimeline>()
const playbackPaused=computed(()=>recoveryTimeline.value?.paused??state.value?.paused)
const showPlay=computed(()=>playbackPaused.value || !recoveryTimeline.value && state.value?.ended)
const timelineDuration=computed(()=>recoveryTimeline.value?.duration??state.value?.duration??0)
const canSeek=computed(()=>!!recoveryTimeline.value || ready.value && !!state.value?.loaded)
const currentPosition=computed(()=>scrubbing.value??recoveryTimeline.value?.position??seekClock.value.target??(resumeAt.value||state.value?.position||0))
const {times:bookmarks,present:bookmarked,full:bookmarksFull,failed:bookmarkFailed,update:updateBookmark}=
  useBookmarks(computed(()=>progressKey('bookmarks')),timelineDuration,currentPosition,localStorage)
const activeChapter=computed(()=>{
  const next=chapters.value.findIndex(chapter=>chapter.time>currentPosition.value+0.05)
  return (next<0?chapters.value.length:next)-1
})
const matches=computed(()=>queueMatches(queue.value,queueFilter.value))
const page=computed(()=>queuePage(queue.value,matches.value,queueCursor.value))
const hasQueue=computed(()=>activeIndex.value>=0 && queue.value.length>1)
const chapterRows=computed(()=>chapterMatches(chapters.value,queueFilter.value,number=>t('chapter',{number})))
const elapsed=computed(()=>Math.min(100,100*currentPosition.value/(timelineDuration.value||1))+'%')
const buffered=computed(()=>{
  const stable=!recoveryTimeline.value && seekClock.value.target===undefined && scrubbing.value===undefined && !resumeAt.value
  const cache=stable?state.value?.cache??0:0
  return Math.min(100,100*(currentPosition.value+cache)/(timelineDuration.value||1))+'%'
})
const hovering=ref<number>()
const canHide=computed(()=>{
  const snap=state.value
  return ready.value && !!snap?.loaded && !snap.paused && !snap.buffering && !snap.ended && !snap.seeking
    && !menuOpen.value && !contextOpen.value && (!panel.value || panel.value==='stats') && !failure.value && !resumeAt.value && !secondsLeft.value
    && scrubbing.value===undefined && seekClock.value.target===undefined && hovering.value===undefined
})
const immersive=computed(()=>idle.value && (canHide.value || secondsLeft.value>0))
const headerVisible=computed(()=>!immersive.value && (panel.value!=='tracks' && panel.value!=='picture' && !online.value || nearTop.value || !!failure.value))
const previewTime=computed(()=>scrubbing.value??(hovering.value===undefined?undefined:hovering.value*timelineDuration.value))
const previewTarget=computed(()=>mini.value || recoveryTimeline.value?undefined:previewSecond(previewTime.value,timelineDuration.value))
const {frame:previewFrame,pending:previewPending}=usePreview(playbackId,previewTarget)
const previewDelta=computed(()=>{
  if (dragStart.value===undefined || scrubbing.value===undefined) {
    return ''
  }
  const delta=scrubbing.value-dragStart.value
  return (delta<0?'−':'+')+clock(Math.abs(delta))
})
const previewChapter=computed(()=>{
  const position=previewTime.value
  if (position===undefined) {
    return ''
  }
  const next=chapters.value.findIndex(chapter=>chapter.time>position)
  return chapters.value[(next===-1?chapters.value.length:next)-1]?.title??''
})
let skipNext=false
let prefetchedKey:string|undefined
const audio=computed(()=>state.value?.tracks.filter(track=>track.kind==='audio')??[])
const subtitles=computed(()=>state.value?.tracks.filter(track=>track.kind==='sub')??[])
const primarySubtitle=computed(()=>subtitles.value.find(track=>track.selected))
const selectedSub=computed(()=>primarySubtitle.value?.id??0)
const bitmapSub=computed(()=>bitmapFormat(primarySubtitle.value?.codec))
const displayedSub=computed(()=>state.value?.subEnabled?selectedSub.value:0)
const selectedAudio=computed(()=>audio.value.find(track=>track.selected)?.id)
const device=ref('auto')
let outputChoice=0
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
const scopes=computed(()=>preferenceScopes(props.item,version.value))
const editScope=ref<Scope>('global')
const scopeNames={global:'scopeGlobal',source:'scopeSource',series:'scopeSeries',file:'scopeFile'}
const scopeOptions=computed(()=>[...scopes.value.keys()].map(value=>({value,label:t(scopeNames[value])})))
const preferenceRevision=ref(0)
const preferredAudio=computed(()=>effective('preferredAudio'))
const preferredSub=computed(()=>effective('preferredSub'))
const languages=computed(()=>Object.entries({en:'english',ja:'japanese',ko:'korean'}).map(([value,key])=>({value,label:t(key)})))
const profileKey=computed(()=>scopes.value.has('series')?preferenceKey(scopes.value,'series','audioProfile'):undefined)
const currentAudioProfile=computed(()=>rendition.value?undefined:audioProfile(audio.value.find(track=>track.selected)))
const audioOptions=computed(()=>{
  const options=[{value:'original',label:t('original')},{value:'zh',label:t('chinese')},...languages.value]
  if (editScope.value==='series' && (currentAudioProfile.value || configured('preferredAudio')==='follow')) {
    options.unshift({value:'follow',label:t('followAudio')})
  }
  return options
})
const subOptions=computed(()=>[{value:'zh',label:'简体中文'},{value:'zh-Hant',label:'繁體中文'},...languages.value,{value:'off',label:t('off')}])
const aspect=ref('fit')
const aspectOptions=computed(()=>[
  {value:'fit',label:t('fitPicture')},{value:'fill',label:t('fillPicture')},
  {value:'wide',label:'16:9'},{value:'classic',label:'4:3'},{value:'cinema',label:'2.39:1'}
])
const sdr=ref(localStorage.getItem('sdr')==='true')
const sdrTransfer=ref<'auto'|'off'>(localStorage.getItem('sdrTransfer')==='off'?'off':'auto')
const adjustments=['brightness','contrast','saturation'] as const
type Adjustment=typeof adjustments[number]
const colors=ref({brightness:0,contrast:0,saturation:0})
const stereo=ref(localStorage.getItem('stereo')==='true')
const nightMode=ref(localStorage.getItem('nightMode')==='true')
const profiles=['original','voice','bass','level']
const soundProfile=ref(profiles.find(name=>name===localStorage.getItem('soundProfile'))??'original')
const soundOptions=computed(()=>profiles.map(value=>({value,label:t('sound_'+value)})))
const hdrOptions=computed(()=>[{value:'auto',label:t('followDisplay')},{value:'sdr',label:t('mapSdr')}])
const transferOptions=computed(()=>[{value:'auto',label:t('transferAuto')},{value:'off',label:t('transferDirect')}])
const channelOptions=computed(()=>[{value:'auto',label:t('followSystem')},{value:'stereo',label:t('stereo')}])
const adjustmentFailed=ref(false)
let lastDiagnostic=0
let lastBuffer:BufferSample|undefined
const speeds=[0.5,0.75,1,1.25,1.5,1.75,2].map(rate=>({value:String(rate),label:rate+'×'}))
const preferenceRows=computed(()=>[
  {field:'preferredAudio',label:t('preferredAudio'),choices:audioOptions.value,test:'preferred-audio'},
  {field:'preferredSub',label:t('preferredSub'),choices:subOptions.value,test:'preferred-sub'},
  {field:'speed',label:t('defaultSpeed'),choices:speeds,test:'preferred-speed'}
] as const)

/** 读取当前文件的有效语言或倍速；从旧版全局偏好平滑迁移。 */
function effective(field:Preference) {
  void preferenceRevision.value
  const saved=readPreference(localStorage,scopes.value,field)
  if (saved) {
    return saved
  }
  switch (field) {
    case 'preferredAudio': return 'original'
    case 'preferredSub': return searchLanguage(null,locale.value)
    case 'speed': return '1'
  }
}

/** 设置页显示当前层的值，不把来自其他层的偏好复制到当前层。 */
function configured(field:Preference) {
  void preferenceRevision.value
  const scope=editScope.value
  if (!scopes.value.has(scope)) {
    return 'inherit'
  }
  const value=localStorage.getItem(preferenceKey(scopes.value,scope,field))
  if (value || scope!=='global') {
    return value??'inherit'
  }
  return field==='preferredSub'?searchLanguage(null,locale.value):field==='speed'?'1':'original'
}

/** 清除覆盖时恢复上级配置；设置默认语言不打断手动选择的当前轨道。 */
function configure(field:Preference,value:string,scope=editScope.value) {
  const key=preferenceKey(scopes.value,scope,field)
  if (field==='preferredAudio' && scope==='series' && profileKey.value) {
    if (value!=='follow') {
      localStorage.removeItem(profileKey.value)
    }
    if (value==='follow' && currentAudioProfile.value) {
      localStorage.setItem(profileKey.value,JSON.stringify(currentAudioProfile.value))
    }
  }
  if (value==='inherit') {
    localStorage.removeItem(key)
  } else {
    localStorage.setItem(key,value)
  }
  preferenceRevision.value++
  if (field==='speed') {
    void action('speed',Number(effective(field)))
  }
}

/** 快速倍速菜单默认只影响本剧，有单文件设置时优先修改该文件。 */
function changeSpeed(rate:number) {
  const stored=[...scopes.value.keys()].reverse().find(scope=>localStorage.getItem(preferenceKey(scopes.value,scope,'speed'))!==null)
  const scope=stored==='file'?'file':scopes.value.has('series')?'series':stored??'global'
  configure('speed',String(rate),scope)
}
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
const automaticQuality=ref(false)
let qualityMonitor=new QualityMonitor()
let nextQualitySample=0
const renditions=ref<Quality[]>([])
const rendition=ref<Quality>()
const qualityStatus=ref<'idle'|'loading'|'ready'|'unavailable'|'denied'|'incompatible'|'switching'|'rejected'>('idle')

/** 区分原生接口不兼容、授权拒绝和本次档位不可用，不要求用户重复登录。 */
function qualityFailure(error:unknown) {
  switch (error) {
    case 'qualityIncompatible': return 'incompatible'
    case 'qualityAuthorization': return 'denied'
    default: return 'unavailable'
  }
}
const qualityChoices=computed(()=>{
  const current=rendition.value
  return current && !renditions.value.some(entry=>profileId(entry)===profileId(current))
    ?[current,...renditions.value]:renditions.value
})
const qualityGroupsList=computed(()=>qualityGroups(qualityChoices.value))
const activeQualityGroup=computed(()=>{
  const current=rendition.value
  if (!current) {
    return undefined
  }
  const id=profileId(current)
  return qualityGroupsList.value.find(group=>group.entries.some(entry=>profileId(entry)===id))
})
const resolutionValue=computed(()=>{
  if (automaticQuality.value) {
    return 'auto'
  }
  if (!rendition.value) {
    return 'direct'
  }
  return activeQualityGroup.value?.label??'direct'
})
const bitrateValue=computed(()=>{
  if (automaticQuality.value) {
    return 'auto'
  }
  return rendition.value?String(rendition.value.bitrate):'direct'
})
const originalQuality=computed(()=>{
  const original=versions.value.find(entry=>entry.active)
  const rate=original?.bitrate
  return [resolutionLabel(original),rate && rate>0?Number((rate/1000000).toFixed(1))+' Mbps':''].filter(Boolean).join(' · ')
})
/** 分辨率选择器只列原画、聚合后的分辨率档和自动，码率折叠到独立选择器。 */
const resolutionOptions=computed(()=>{
  const options=[{value:'direct',label:t('directQuality'),detail:originalQuality.value}]
  for (const group of qualityGroupsList.value) {
    options.push({value:group.label,label:group.label,detail:''})
  }
  options.push({value:'auto',label:t('autoQuality'),detail:''})
  return options
})
/** 码率选择器跟随当前分辨率；原画与自动模式仅展示不可切换的状态。 */
const bitrateOptions=computed(()=>{
  if (automaticQuality.value) {
    return [{value:'auto',label:t('autoQuality'),detail:''}]
  }
  if (!rendition.value) {
    const original=versions.value.find(entry=>entry.active)
    const rate=original?.bitrate
    const label=rate && rate>0?Number((rate/1000000).toFixed(1))+' Mbps':t('directQuality')
    return [{value:'direct',label,detail:''}]
  }
  const group=activeQualityGroup.value
  if (!group) {
    return [{value:String(rendition.value.bitrate),label:qualityRate(rendition.value,qualityChoices.value),detail:''}]
  }
  return group.entries.map(entry=>({value:String(entry.bitrate),label:qualityRate(entry,qualityChoices.value),detail:''}))
})
const currentQuality=computed(()=>{
  if (rendition.value) {
    return [qualityLabel(undefined,state.value),qualityRate(rendition.value,qualityChoices.value)].filter(Boolean).join(' · ')
  }
  return qualityLabel(versions.value.find(entry=>entry.active),state.value)
})
const resolution=computed(()=>resolutionLabel(state.value)||t('quality'))

/** 原画和控制栏共用分辨率规则，宽银幕裁边的 4K 仍按长边识别。 */
function resolutionLabel(source?:Pick<Version,'width'|'height'>) {
  const {width,height}=source??{}
  if (!height || !width) {
    return ''
  }
  const pixels=Math.max(width,height)
  if (pixels>=7680) {
    return '8K'
  }
  if (pixels>=3840) {
    return '4K'
  }
  return Math.min(width,height)+'p'
}

const versionOptions=computed(()=>versions.value.map(entry=>{
  const quality=qualityLabel(entry)
  return {value:entry.id,label:quality?quality+'  ·  '+entry.title.replace(/ · \d+p$/,''):entry.title}
}))
let switching:{position:number;paused:boolean;audio?:string;qualityId?:string;subHidden?:boolean;picture?:boolean}|undefined
let recovery=new StreamRecovery()
let recoveryVersion:string|undefined
const windowApi=getCurrentWindow()
let generation=0
let timer:number|undefined
let observer:ResizeObserver|undefined
let insetObserver:ResizeObserver|undefined
let lastInset=-1
let closing=false
let timing=playbackTiming()
const ready=ref(false)
const canBookmark=computed(()=>ready.value && !resumeAt.value && timelineDuration.value>0 &&
  !state.value?.ended && !bookmarked.value && !bookmarksFull.value)
const waitingForFrame=computed(()=>!failure.value && !resumeAt.value && scrubbing.value===undefined &&
  (!ready.value || !!state.value?.buffering && !state.value.ended))
let nextSave=0
let lastPosition=0
let lastFinished=false
let seekQueue=Promise.resolve()
let idleTimer:number|undefined
let keyboardNavigation=false
let clickTimer:number|undefined
let lastCursor=''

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
  editingColors.value=false
  tab.value='subtitle'
  panel.value=panel.value===name?undefined:name
  wake()
}

/** 菜单与设置面板互斥；开菜单不暂停，也不执行上一次延迟的单击。 */
function setContext(open:boolean) {
  window.clearTimeout(clickTimer)
  if (open && (pointer!==undefined || closing)) {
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
    dismissOnly=contextOpen.value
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
    void seek(chapter.time,chapter.title||t('chapter',{number:index+1}))
  }
}

/** 与章节共用定位路径，跳转后收起目录并保留暂停状态。 */
function jumpBookmark(time:number) {
  if (!canSeek.value || !bookmarks.value.includes(time)) {
    return
  }
  closeContents()
  void seek(time)
}

/** 窗口与全屏共用静止计时；键盘焦点、编辑和原生鼠标移动优先于收起。 */
function wake() {
  idle.value=false
  window.clearTimeout(idleTimer)
  if (!canHide.value || closing) {
    return
  }
  idleTimer=window.setTimeout(()=>{
    if (keyboardNavigation && document.activeElement?.matches('.player :focus-visible')) {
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
  keyboardNavigation=false
  wake()
}

/** 单击收起侧栏或暂停；双击独立切换全屏，不额外切换暂停状态。 */
function surfaceClick(event:MouseEvent) {
  window.clearTimeout(clickTimer)
  if (dismissOnly || contextOpen.value || event.button!==0) {
    dismissOnly=false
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
  clickTimer=window.setTimeout(()=>void toggle(),260)
}

/** 鼠标滚轮只在视频区域控制音量，滚动侧栏不影响声音。 */
function wheelVolume(event:WheelEvent) {
  if (!state.value || !event.deltaY || event.ctrlKey) {
    return
  }
  pointerWake()
  void action('volume',Math.min(100,Math.max(0,state.value.volume-5*Math.sign(event.deltaY))))
}

/** 隔离不同服务器及目录下的同名文件。 */
function progressKey(field='position') {
  return playbackKey(field,props.item.id,props.item.key,version.value)
}

/** 原画起播，按本次播放显式启用；手选任意档位即停止自动调整。 */
function chooseQuality(id:string) {
  if (qualityStatus.value==='switching') {
    return
  }
  automaticQuality.value=id==='auto'
  qualityMonitor=new QualityMonitor()
  if (automaticQuality.value || id===(rendition.value?profileId(rendition.value):'direct')) {
    notice.value?.show(MonitorPlay,t('quality'),automaticQuality.value?t('autoQuality'):rendition.value?qualityName(rendition.value):t('directQuality'))
    return
  }
  void switchQuality(id)
}

/** 切换分辨率时优先沿用同码率档，没有对应档位就取该分辨率的最高码率。 */
function chooseResolution(value:string) {
  if (value==='direct' || value==='auto') {
    chooseQuality(value)
    return
  }
  const group=qualityGroupsList.value.find(entry=>entry.label===value)
  if (!group) {
    return
  }
  const current=rendition.value
  const target=current?group.entries.find(entry=>entry.bitrate===current.bitrate)??group.entries[0]:group.entries[0]
  if (target) {
    chooseQuality(profileId(target))
  }
}

/** 只在当前分辨率组内切换码率档位。 */
function chooseBitrate(value:string) {
  const target=activeQualityGroup.value?.entries.find(entry=>String(entry.bitrate)===value)
  if (target) {
    chooseQuality(profileId(target))
  }
}

/** 只自动重开能按文件标识恢复的外挂轨，避免把临时轨号带到另一条流。 */
function resumableSubtitles(snap:Snapshot) {
  if (snap.tracks.some(track=>track.calibrated)) {
    return false
  }
  for (const [id,field] of [[selectedSub.value,'assrt'],[snap.secondarySubtitle,'secondaryFile']] as const) {
    if (!id) {
      continue
    }
    const file=externalSubs.get(id)
    if (file && localStorage.getItem(progressKey(field))===JSON.stringify(file)) {
      continue
    }
    if (field==='secondaryFile' || file || Object.values(mountedSubs.value).includes(id) || primarySubtitle.value?.external) {
      return false
    }
  }
  return true
}

/** 轨道切换、拖动与暂停期间不主动重开，自动调整不改变用户保存的原画偏好。 */
function monitorQuality(snap:Snapshot,now:number) {
  const signal=snap.signal
  if (!signal || !automaticQuality.value || now<nextQualitySample || !ready.value || snap.seeking ||
    snap.paused || snap.ended || snap.position<3 || snap.duration-snap.position<10 ||
    applying.value || matching.value || !resumableSubtitles(snap) ||
    qualityStatus.value==='switching' || panel.value || scrubbing.value!==undefined || seekClock.value.target!==undefined) {
    return
  }
  const currentRate=rendition.value?.bitrate || versions.value.find(entry=>entry.active)?.bitrate ||
    (signal.videoBitrate??0)+(signal.audioBitrate??0)
  const target=qualityMonitor.next(now,renditions.value,{
    currentRate,transcoding:!!rendition.value,cache:snap.cache,buffering:snap.buffering,speed:snap.speed,decoderDropped:snap.decoderDropped,
    bytesPerSecond:signal.bytesPerSecond??0,edge:Math.min(snap.width,snap.height),
    display:Math.round(Math.min(screen.width,screen.height)*window.devicePixelRatio)
  })
  if (target) {
    void switchQuality(profileId(target))
  }
}

/** 先协商再切换，失败时不重开原片；成功后按最新播放时钟恢复。 */
async function switchQuality(id:string) {
  const choice=renditions.value.find(entry=>profileId(entry)===id)
  if (qualityStatus.value==='switching' || !ready.value || !state.value?.loaded || state.value.seeking ||
    seekClock.value.target!==undefined || scrubbing.value!==undefined || (!choice && id!=='direct') ||
    id===(rendition.value?profileId(rendition.value):'direct')) {
    return
  }
  if (choice) {
    const session=playbackId.value
    qualityStatus.value='switching'
    try {
      await invoke('prepare_quality',{generation:session,quality:choice,stereo:stereo.value,sdr:sdr.value})
    } catch (error) {
      if (session===playbackId.value && !closing) {
        automaticQuality.value=false
        if (error==='qualityRollback' && state.value) {
          void start(version.value,{position:currentPosition.value,paused:state.value.paused,qualityId:id,subHidden:!state.value.subEnabled,picture:panel.value==='picture'})
          return
        }
        if (error==='qualityAuthorization' || error==='qualityUnavailable' || error==='qualityIncompatible') {
          renditions.value=[]
          qualityStatus.value=qualityFailure(error)
          return
        }
        qualityStatus.value='rejected'
      }
      return
    }
    if (session!==playbackId.value || closing || !state.value) {
      return
    }
  }
  remember()
  void start(version.value,{position:currentPosition.value,paused:state.value.paused,qualityId:id,subHidden:!state.value.subEnabled,picture:panel.value==='picture'},choice)
}

/** 切换剪辑时仅传递已手选的配音特征，不复制数字轨号到其他剪辑。 */
function switchVersion(id:string) {
  if (id===version.value || !state.value?.loaded || !ready.value) {
    return
  }
  remember()
  const profile=localStorage.getItem(progressKey('audio'))?currentAudioProfile.value:undefined
  void start(id,{position:currentPosition.value,paused:state.value.paused,audio:profile?JSON.stringify(profile):undefined})
}

type PlaybackClock=Pick<Snapshot,'position'|'duration'|'ended'>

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
  if (lastPosition===position && lastFinished===finished) {
    return
  }
  lastPosition=position
  lastFinished=finished
  const item=props.item
  const key=progressKey()
  if (item.id) {
    const revision=generation
    void saveTitle({...item,id:item.id,version:version.value,position,duration:snap.duration,pinned:false,finished},!position && !finished)
      .then(()=>localStorage.removeItem(key))
      .catch(()=>{
        localStorage.setItem(key,String(position))
        if (revision===generation) {
          lastPosition=-1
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

/** 用 mpv 的 720 单位坐标给浮层留出空间，不改用户的字幕位置或时间偏移。 */
function syncInset() {
  const bar=controls.value
  const height=viewport.value?.clientHeight
  if (!bar || !height || !ready.value || closing) {
    return
  }
  const inset=immersive.value?0:Math.ceil(720*(height-bar.offsetTop)/height)
  if (lastInset!==inset) {
    lastInset=inset
    void action('subInset',inset)
  }
}

/** 仅在窗口尺寸变化时同步原生画面，开关工具栏不会缩放视频。 */
async function resize() {
  if (!viewport.value || closing) {
    return
  }
  lastDiagnostic=-Infinity
  alignQuickMenu()
  const rect=viewport.value.getBoundingClientRect()
  const px=(value:number)=>Math.round(value*window.devicePixelRatio)
  await invoke('surface',{bounds:{left:px(rect.left),top:px(rect.top),width:px(rect.width),height:px(rect.height)}})
}

/** 发送强类型控制动作；用户选项持久化与引擎状态分开。 */
async function action(type:string,value?:number|boolean,rememberChoice=false) {
  const key=progressKey(type)
  const revision=generation
  try {
    await invoke('control',{action:{type,value},generation:playbackId.value,restore:type==='subtitle' && !rememberChoice})
    if (revision!==generation) {
      return
    }
    const fileSelection=type==='subtitle' && typeof value==='number' && (!value || externalSubs.has(value))
    if (rememberChoice && (!rendition.value || fileSelection || type!=='audio' && type!=='subtitle')) {
      if (type==='subtitle' && typeof value==='number') {
        rememberSubtitle(value)
      } else {
        const profile=type==='audio'?audioProfile(audio.value.find(track=>track.id===value)):undefined
        localStorage.setItem(key,profile?JSON.stringify({...profile,id:value}):String(value))
        if (profile && profileKey.value && preferredAudio.value==='follow') {
          localStorage.setItem(profileKey.value,JSON.stringify(profile))
        }
      }
    }
    if (state.value && typeof value==='boolean') {
      if (type==='mute') {
        state.value.muted=value
      }
      if (type==='pause') {
        state.value.paused=value
        if (recovery.point) {
          recovery.point.paused=value
        }
      }
      if (type==='subEnabled') {
        state.value.subEnabled=value
      }
    }
    if (state.value && typeof value==='number' && (type==='volume' || type==='speed')) {
      state.value[type]=value
    }
    if (['volume','scale','subPosition','mute'].includes(type)) {
      localStorage.setItem(type,String(value))
    }
    if (ready.value && !closing && (rememberChoice || !['subtitle','audio','delay'].includes(type))) {
      announceControl(type,value)
    }
  } catch (error) {
    if (revision===generation && error!=='cancelled') {
      failure.value='error.playback'
    }
  }
}

/** 省去无语义的重复语言码，保留同语种的版本、字幕组及强制轨标题。 */
function trackLabel(track:SourceSubtitle,fallback:string) {
  return trackTitle(track,names.value)||fallback
}

/** 轨道号只在没有可读名称时使用，关闭副字幕不误报为关闭全部字幕。 */
function subtitleNotice(id:number,secondary=false) {
  const track=subtitles.value.find(entry=>entry.id===id)
  const label=externalSubs.get(id)?.name || (track && trackLabel(track,String(id))) || String(id)
  notice.value?.show(id?Captions:CaptionsOff,t(secondary?'secondSub':'subtitle'),id?label:t('off'))
}

/** 只在用户操作成功后提示；启动时的偏好恢复和内部暂停不经过这里。 */
function announceControl(type:string,value?:number|boolean) {
  const feedback=notice.value
  switch (type) {
    case 'volume': feedback?.show(Volume2,t('volume'),value+'%'); break
    case 'mute': feedback?.show(value?VolumeX:Volume2,t(value?'mute':'unmute')); break
    case 'speed': feedback?.show(Gauge,t('speed'),value+'×'); break
    case 'audio': {
      const track=audio.value.find(entry=>entry.id===value)
      if (track) {
        feedback?.show(Volume2,t('audio'),trackLabel(track,String(track.id)))
      }
      break
    }
    case 'subtitle': subtitleNotice(Number(value)); break
    case 'subEnabled': feedback?.show(value?Captions:CaptionsOff,t(value?'notice.shown':'notice.hidden')); break
    case 'delay': {
      const offset=Number(value)
      feedback?.show(Captions,t('notice.delay'),(offset>0?'+':'')+offset.toFixed(1)+' s')
      break
    }
    case 'frameForward': feedback?.show(SkipForward,t('notice.nextFrame')); break
    case 'frameBack': feedback?.show(SkipBack,t('notice.backFrame')); break
  }
}

/** 不将未报告的色阶猜成全范围，保留播放器实际反馈。 */
function colorRange(levels?:string) {
  switch (levels) {
    case 'full': return t('rangeFull')
    case 'limited': return t('rangeLimited')
    default: return ''
  }
}

/** 只在查看信息时格式化原生 OSD；分开显示源帧率、解码估计值和显示器刷新率。 */
function diagnosticRows(snap:Snapshot,signal:NonNullable<Snapshot['signal']>) {
  const rows:[string,string][]=[]
  const sample={time:lastDiagnostic,end:snap.seeking?null:signal.cacheEnd,serial:seekClock.value.serial}
  const rate=bufferRate(lastBuffer,sample)
  lastBuffer=sample
  const audioTrack=snap.tracks.find(track=>track.kind==='audio' && track.selected)
  const speedLabel=signal.network?'fetchRate':'readRate'
  const speed=signal.bytesPerSecond===null?'':byteSize(signal.bytesPerSecond)+'/s'
  const buffered=signal.cacheSeconds===null?'':signal.cacheSeconds.toFixed(1)+' s'
  const fill=rate===undefined?'':rate.toFixed(1)+'×'
  if (!detailed.value) {
    const frameRate=signal.fps?Number(signal.fps.toFixed(3))+' fps':''
    const transfer=signal.transfer.toLowerCase()
    const range=['pq','hlg'].includes(transfer)?'HDR '+transfer.toUpperCase():''
    const primary=[snap.width+' × '+snap.height,frameRate,snap.codec.toUpperCase(),range].filter(Boolean).join('  ·  ')
    const sound=[audioTrack?.codec?.toUpperCase(),signal.speakers,signal.sampleRate && signal.sampleRate/1000+' kHz'].filter(Boolean).join('  ·  ')
    const timing=[snap.decoder==='no'?t('soft'):snap.decoder,t('frameLoss')+' '+(snap.decoderDropped+snap.dropped),
      snap.avsync===null?'':'A/V '+Math.round(snap.avsync*1000)+' ms'].filter(Boolean).join('  ·  ')
    const transferLine=signal.network?[speed && t(speedLabel)+' '+speed,buffered && t('buffer')+' '+buffered,fill].filter(Boolean).join('  ·  '):''
    return [primary,sound,timing,transferLine].filter(Boolean).map((line):[string,string]=>['',line])
  }
  /** 略去无有效数据的诊断行，避免占用画面。 */
  const add=(key:string,...fields:(string|number|null|undefined)[])=>{
    const value=fields.filter(Boolean).join(' · ')
    if (value) {
      rows.push([t(key),value])
    }
  }
  rows.push([t('stats'),''])
  add('playMode',t(signal.transcoding?'transcoding':'directQuality'),signal.container.toUpperCase(),signal.fileSize && byteSize(signal.fileSize))
  add(speedLabel,speed)
  if (signal.network || signal.cacheEnd!==null) {
    add('bufferSpeed',fill)
    add('buffer',buffered,signal.cacheEnd!==null && signal.cacheEnd>=0?clock(signal.cacheEnd):'')
  }
  rows.push([t('video'),''])
  add('resolution',snap.width+' × '+snap.height,snap.codec.toUpperCase())
  add('bitrate',streamRate(signal.videoBitrate))
  add('rate',signal.fps && Number(signal.fps.toFixed(3))+' fps',signal.displayHz && signal.displayHz.toFixed(2)+' Hz')
  add('fpsEstimate',signal.estimatedFps && signal.estimatedFps.toFixed(2)+' fps')
  add('signal',signal.primaries,signal.transfer,signal.pixelFormat,colorRange(signal.inputLevels))
  add('targetColor',signal.targetPrimaries,signal.sdrShader?'sRGB':signal.targetTransfer,colorRange(signal.outputLevels))
  add('decode',snap.decoder==='no'?t('soft'):snap.decoder,snap.renderer)
  add('frameLoss',snap.decoderDropped+' / '+snap.dropped)
  if (audioTrack) {
    rows.push([t('audio'),''])
    add('audioInput',audioTrack.codec?.toUpperCase(),signal.audioChannels,signal.audioRate && signal.audioRate/1000+' kHz')
    add('bitrate',streamRate(signal.audioBitrate))
    add('output',signal.audioOutput,signal.speakers,signal.sampleRate && signal.sampleRate/1000+' kHz',signal.nightMode?t('nightMode'):'')
    add('sync',snap.avsync===null?'—':Math.round(snap.avsync*1000)+' ms')
  }
  for (const track of snap.tracks.filter(entry=>entry.kind==='sub' && entry.selected)) {
    add('subtitle',track.codec,trackLanguage(track,names.value))
  }
  return rows
}

/** 非必要的画面、声道和 OSD 操作失败时保留播放，不进入开片失败页。 */
async function adjust(type:Adjustment|'audioDevice'|'secondarySubtitle'|'subPreset'|'aspect'|'sdr'|'sdrTransfer'|'stereo'|'nightMode'|'soundProfile'|'audioDelay'|'diagnostics'|'previousSubtitle'|'nextSubtitle'|'loopRange',value?:string|boolean|number|[string,string][]|[number,number]|null) {
  const revision=generation
  if (!playbackId.value || closing) {
    return false
  }
  try {
    const payload=type==='diagnostics'?{height:viewport.value?.clientHeight??720,rows:value}:value
    if (type==='audioDevice') {
      outputChoice++
    }
    await invoke('control',{action:{type,value:payload},generation:playbackId.value})
    if (revision!==generation) {
      return false
    }
    adjustmentFailed.value=false
    switch (type) {
      case 'brightness':
      case 'contrast':
      case 'saturation':
        colors.value[type]=Number(value)
        localStorage.setItem(type,String(value))
        break
      case 'audioDevice':
        device.value=String(value)
        localStorage.setItem(type,device.value)
        break
      case 'subPreset':
        subPreset.value=String(value)
        if (value==='standard') {
          localStorage.removeItem(type)
          break
        }
        localStorage.setItem(type,String(value))
        break
      case 'aspect': aspect.value=String(value); break
      case 'audioDelay': localStorage.setItem(progressKey(type),String(value)); break
      case 'stereo': stereo.value=Boolean(value); localStorage.setItem(type,String(value)); break
      case 'nightMode': nightMode.value=Boolean(value); localStorage.setItem(type,String(value)); break
      case 'soundProfile':
        soundProfile.value=String(value)
        localStorage.setItem(type,soundProfile.value)
        break
      case 'sdr': sdr.value=Boolean(value); localStorage.setItem(type,String(value)); break
      case 'sdrTransfer': sdrTransfer.value=value==='off'?'off':'auto'; localStorage.setItem(type,sdrTransfer.value); break
    }
    return true
  } catch {
    if (revision===generation) {
      if (type==='diagnostics') {
        if (panel.value==='stats') {
          panel.value=undefined
          notice.value?.show(CircleAlert,t('adjustError'))
        }
        return false
      }
      adjustmentFailed.value=true
    }
    return false
  }
}

/** 单片音频偏移与字幕偏移独立，限制在内核支持的十秒内。 */
function adjustAudio(seconds:number) {
  if (!state.value || !Number.isFinite(seconds)) {
    return
  }
  const offset=Math.max(-10,Math.min(10,Math.round(seconds*10)/10))
  state.value.audioDelay=offset
  void adjust('audioDelay',offset)
}

/** 按当前字幕事件跳转而不改延迟，拖动和断点确认期间不抢占时钟。 */
async function jumpLine(next:boolean) {
  if (!selectedSub.value || resumeAt.value || scrubbing.value!==undefined || seekClock.value.target!==undefined) {
    return
  }
  if (await adjust(next?'nextSubtitle':'previousSubtitle')) {
    reportSeek=true
    nextSave=0
    notice.value?.show(Captions,t(next?'nextLine':'previousLine'))
  }
}

/** 先尝试来源自带字幕，失败只影响字幕面板，不阻止播放或在线搜索。 */
async function applySource(index:number,automatic=false,secondary=false) {
  if (!automatic) {
    cancelMatch()
  }
  const revision=generation
  applying.value=true
  sourceError.value=false
  try {
    const trackId=await invoke<number>('source_subtitle_apply',{index,automatic,secondary,generation:playbackId.value})
    if (revision===generation) {
      mountedSubs.value[index]=trackId
      const entry=serverSubs.value[index]
      if (!automatic && entry) {
        notice.value?.show(Captions,t(secondary?'secondSub':'subtitle'),trackLabel(entry,String(index+1)))
      }
      if (secondary) {
        if (!automatic) {
          clearSecondary()
          localStorage.setItem(progressKey('secondarySidecar'),JSON.stringify(serverSubs.value[index]))
        }
        return trackId
      }
      if (!automatic) {
        if (trackId===state.value?.secondarySubtitle) {
          clearSecondary()
        }
        localStorage.removeItem(progressKey('assrt'))
        localStorage.removeItem(progressKey('subtitle'))
        localStorage.setItem(progressKey('sidecar'),JSON.stringify(serverSubs.value[index]))
      }
      return trackId
    }
  } catch (error) {
    if (revision===generation && error!=='cancelled') {
      sourceError.value=true
    }
  } finally {
    if (revision===generation) {
      applying.value=false
    }
  }
}

/** 用户加载本地或在线字幕时只显示文件名，自动匹配不触发提示。 */
function chooseExternal(choice:CachedSubtitle,track:number) {
  rememberExternal(choice,track)
  notice.value?.show(Captions,t('subtitle'),choice.name)
}

/** 外挂字幕按当前文件版本记录本地路径或缓存标识，不保存下载链接或令牌。 */
function rememberExternal(choice:CachedSubtitle,track:number) {
  if (track===state.value?.secondarySubtitle || localStorage.getItem(progressKey('secondaryFile'))===JSON.stringify(choice)) {
    clearSecondary()
  }
  externalSubs.set(track,choice)
  localStorage.removeItem(progressKey('sidecar'))
  localStorage.removeItem(progressKey('subtitle'))
  localStorage.setItem(progressKey('assrt'),JSON.stringify(choice))
}

/** 只从本机恢复主副轨缓存，缺失时清除对应记录而不触发重新下载。 */
async function restoreOnline(revision:number,field='assrt') {
  const key=progressKey(field)
  const raw=localStorage.getItem(key)
  if (!raw) {
    return
  }
  try {
    const choice=JSON.parse(raw) as CachedSubtitle
    const {id,index,name,provider,path}=choice
    const track=path
      ?await invoke<number>('attach',{path,generation:playbackId.value,restore:true})
      :(await invoke<[number,number]>('subtitle_apply',{id,index,name,provider,cachedOnly:true,generation:playbackId.value}))[1]
    if (revision!==generation) {
      return
    }
    externalSubs.set(track,choice)
    return track
  } catch (error) {
    if (revision===generation && error!=='cancelled' && localStorage.getItem(key)===raw) {
      if (error!=='playback') {
        localStorage.removeItem(key)
      }
    }
  }
}

/** 只有获得明确授权、无可用优先轨道及手选记录时才向迅雷提交片名。 */
async function matchSubtitle(revision:number,snap:Snapshot) {
  const item=subtitleItem.value
  const language=preferredSub.value
  const {query,episode}=subtitleIdentity(item)
  if (!autoSubs.value || matching.value || online.value || language==='off' || !query || !Number.isFinite(snap.duration) || snap.duration<60 ||
    subtitleDirectory(localStorage) || localStorage.getItem(progressKey('subtitle'))!==null ||
    localStorage.getItem(progressKey('assrt')) || localStorage.getItem(progressKey('sidecar')) ||
    preferredSubtitle(snap.tracks,language) || Object.keys(mountedSubs.value).length) {
    return
  }
  const session=playbackId.value
  const current=matchGate()
  matching.value=true
  matchStatus.value='search'
  try {
    const [,entries]=await invoke<[string,SubtitleHit[]]>('public_subtitles',{generation:session,provider:'xunlei',query,episode})
    if (revision!==generation || !current() || online.value || !autoSubs.value || language!==preferredSub.value) {
      return
    }
    const scope=localStorage.getItem('subtitleReviews')?await reviewScope(session):''
    if (revision!==generation || !current()) {
      return
    }
    const hits=reviewed(entries.map(entry=>({...entry,provider:'xunlei' as const})),scope)
    matchStatus.value='matching'
    let best=autoSubtitleCandidate(hits,item,language,snap.duration,undefined,subtitleVersion.value)
    if (!best && hits.length && syncEnabled.value) {
      matchStatus.value='alias'
      const alias=await invoke<string>('original_title',{generation:session})
      if (revision!==generation || !current()) {
        return
      }
      matchStatus.value='matching'
      best=autoSubtitleCandidate(hits,item,language,snap.duration,alias,subtitleVersion.value)
    }
    if (!best) {
      matchStatus.value='unmatched'
      return
    }
    if (revision!==generation || !current() || language!==preferredSub.value) {
      return
    }
    const choice:CachedSubtitle={provider:'xunlei',id:best.id,index:0,name:best.name}
    matchStatus.value='apply'
    const [id,track]=await invoke<[number,number]>('subtitle_apply',{...choice,generation:session,automatic:true})
    if (revision===generation && current()) {
      rememberExternal({...choice,id},track)
      matchStatus.value='matched'
    }
  } catch (error) {
    if (revision===generation && current()) {
      matchStatus.value=error==='cancelled'?'idle':matchStatus.value+'-failed'
      if (error!=='cancelled') {
        backgroundFailure('subtitles')
      }
    }
  } finally {
    if (revision===generation && current()) {
      matching.value=false
    }
  }
}

/** 主动打开搜索、关闭联网或切换语言时使在途下载失效。 */
function cancelMatch() {
  if (!matching.value) {
    return
  }
  matchGate()
  matching.value=false
  matchStatus.value='idle'
  void invoke('cancel_auto_subtitle',{generation:playbackId.value}).catch(()=>{})
}

/** 获取当前媒体源的同名或关联字幕，先恢复手选项，再考虑自动选择。 */
async function discover(revision:number,snap:Snapshot,saved:string|null,pendingSecondary?:number) {
  try {
    const entries=await invoke<SourceSubtitle[]>('source_subtitles',{generation:playbackId.value})
    if (revision!==generation) {
      return
    }
    serverSubs.value=entries
    const cached=localStorage.getItem(progressKey('assrt'))
    let index:number|undefined
    if (!cached && saved===null) {
      index=savedSidecar(entries,localStorage.getItem(progressKey('sidecar')))
    }
    if (!cached && index===undefined && !rendition.value) {
      index=preferredSidecar(entries,saved,snap.tracks,preferredSub.value)
    }
    if (index!==undefined) {
      const primary=await applySource(index,true)
      if (revision!==generation || !primary) {
        return
      }
      if (pendingSecondary && pendingSecondary!==primary) {
        await adjust('secondarySubtitle',pendingSecondary)
        return
      }
    }
    if (saved==='0') {
      return
    }
    const secondary=savedSidecar(entries,localStorage.getItem(progressKey('secondarySidecar')))
    if (secondary!==undefined && secondary!==index) {
      await applySource(secondary,true,true)
    }
  } catch (error) {
    if (revision===generation && error!=='cancelled') {
      sourceError.value=true
    }
  } finally {
    if (revision===generation) {
      checkingSource.value=false
      if (saved===null && !rendition.value) {
        void matchSubtitle(revision,snap)
      }
    }
  }
}

/** 副轨的本机文件或下载缓存与内嵌轨特征互斥，关闭后不再自动恢复。 */
function clearSecondary() {
  localStorage.removeItem(progressKey('secondarySubtitle'))
  localStorage.removeItem(progressKey('secondaryFile'))
  localStorage.removeItem(progressKey('secondarySidecar'))
}

/** 切换成功才写入记忆；服务器临时轨道不能直接按数字轨号恢复。 */
async function chooseSecondary(value:string) {
  if (value.startsWith('source-')) {
    await applySource(Number(value.slice(7)),false,true)
    return
  }
  const id=Number(value)
  const revision=generation
  const track=subtitles.value.find(entry=>entry.id===id)
  if (!await adjust('secondarySubtitle',id) || revision!==generation) {
    return
  }
  subtitleNotice(id,true)
  if (rendition.value && id && !externalSubs.has(id)) {
    return
  }
  clearSecondary()
  const external=externalSubs.get(id)
  if (external) {
    localStorage.setItem(progressKey('secondaryFile'),JSON.stringify(external))
    return
  }
  if (track) {
    localStorage.setItem(progressKey('secondarySubtitle'),JSON.stringify(subtitlePreference(track)))
  }
}

/** 外挂轨保存来源，内嵌轨保存特征，显式关闭保存零。 */
function rememberSubtitle(id:number) {
  if (!id || id===state.value?.secondarySubtitle) {
    clearSecondary()
  }
  const external=externalSubs.get(id)
  if (external) {
    rememberExternal(external,id)
    return
  }
  localStorage.removeItem(progressKey('sidecar'))
  localStorage.removeItem(progressKey('assrt'))
  const track=subtitles.value.find(entry=>entry.id===id)
  localStorage.setItem(progressKey('subtitle'),track?JSON.stringify(subtitlePreference(track)):String(id))
}

/** 仅卸载当前会话中的外挂轨，保留源文件和未受影响的主副轨偏好。 */
async function removeSubtitle(id:number) {
  const revision=generation
  const track=subtitles.value.find(entry=>entry.id===id)
  if (!track?.external || !playbackId.value || closing) {
    return
  }
  const primary=selectedSub.value===id
  const secondary=state.value?.secondarySubtitle===id
  cancelMatch()
  try {
    await invoke('control',{action:{type:'removeSubtitle',value:id},generation:playbackId.value})
    if (revision!==generation) {
      return
    }
    externalSubs.delete(id)
    if (primary) {
      localStorage.removeItem(progressKey('assrt'))
      localStorage.removeItem(progressKey('sidecar'))
      localStorage.setItem(progressKey('subtitle'),'0')
    }
    if (secondary) {
      clearSecondary()
    }
    adjustmentFailed.value=false
    notice.value?.show(CaptionsOff,t('subtitleRemoved'))
  } catch {
    if (revision===generation) {
      adjustmentFailed.value=true
    }
  }
}

/** 手选先取消自动匹配，只有内核切换成功后才更新偏好。 */
function chooseSubtitle(id:number) {
  cancelMatch()
  void action('subtitle',id,true)
}

/** 临时隐藏字幕时保留轨道和外部文件偏好；无选中轨时打开选择面板。 */
function toggleSubtitles() {
  if (!selectedSub.value) {
    tab.value='subtitle'
    panel.value='tracks'
    notice.value?.show(Captions,t('trackSettings'))
    return
  }
  void action('subEnabled',!state.value?.subEnabled)
}

/** 重新载入或退出后，旧会话排队的字幕偏移不得写入下一集。 */
function playbackTiming() {
  const revision=generation
  return subtitleTiming(async seconds=>{
    if (revision===generation && !closing) {
      await action('delay',seconds,true)
    }
  })
}

/** 单片延迟只保存播放器支持的范围，允许连续按键累加。 */
function adjustDelay(seconds:number) {
  if (!state.value || !Number.isFinite(seconds)) {
    return
  }
  const delay=Math.max(-60,Math.min(60,Math.round(seconds*10)/10))
  state.value.subDelay=delay
  void timing.set(delay)
}

/** 恢复文字样式、字号与垂直位置，同时只清零当前版本的时间偏移。 */
async function resetSubtitles() {
  syncAnchor.value=undefined
  if (primarySubtitle.value?.calibrated) {
    const session=playbackId.value
    try {
      await invoke('subtitle_calibrate',{track:selectedSub.value,generation:session,language:preferredSub.value,edit:'reset'})
    } catch {
      if (session===playbackId.value) {
        notice.value?.show(Captions,t('adjustError'))
      }
      return
    }
    if (session!==playbackId.value) {
      return
    }
  }
  if (!bitmapSub.value && subPreset.value!=='standard') {
    void adjust('subPreset','standard')
  }
  scale.value=1
  subPosition.value=100
  adjustDelay(0)
  void action('scale',1)
  void action('subPosition',100)
}

/** 仅导出原生解码帧，连拍中暂停、拖动或切片时停止，不重复保存同一帧。 */
async function captureFrames(count:1|3) {
  if (capturing.value || !ready.value || !playbackId.value) {
    return
  }
  const revision=generation
  capturing.value=true
  captureNotice.value=''
  try {
    let last=-1
    for (let index=0;index<count;index++) {
      if (index>0) {
        await new Promise(resolve=>window.setTimeout(resolve,500))
      }
      const snap=state.value
      if (closing || revision!==generation || !snap?.loaded || snap.seeking || scrubbing.value!==undefined ||
        (index>0 && (snap.paused || snap.ended || snap.position<=last))) {
        return
      }
      last=snap.position
      await invoke('capture_frame',{generation:playbackId.value})
      if (revision!==generation || closing) {
        return
      }
      captureNotice.value=t('frameSaved',{count:index+1})
    }
  } catch {
    if (revision===generation) {
      captureNotice.value=t('frameError')
    }
  } finally {
    if (revision===generation) {
      capturing.value=false
    }
  }
}

/** 设置播放停止条件，仅在本次打开播放器期间有效。 */
function setSleep(mode:string) {
  sleepMode.value=mode
  sleepDeadline=Date.now()+Number(mode)*60000
}

/** 使用原生播放时钟标记区间，清除或切片后不遗留循环。 */
async function markLoop(clear=false) {
  if (looping.value || !ready.value || !state.value?.loaded || resumeAt.value) {
    return
  }
  const start=loopStart.value
  const position=currentPosition.value
  if (clear || loopEnd.value!==undefined) {
    looping.value=true
    if (loopEnd.value===undefined || await adjust('loopRange',null)) {
      loopStart.value=undefined
      loopEnd.value=undefined
      notice.value?.show(Repeat,t('settings.loop'),t('notice.closed'))
    }
    looping.value=false
    return
  }
  if (state.value.seeking || seekClock.value.target!==undefined) {
    return
  }
  if (start===undefined || position<=start) {
    loopStart.value=position
    notice.value?.show(Repeat,t('notice.loopStart'),clock(position))
    return
  }
  looping.value=true
  if (await adjust('loopRange',[start,position])) {
    loopEnd.value=position
    notice.value?.show(Repeat,t('settings.loop'),clock(start)+' – '+clock(position))
    await nextTick()
    saveIntroButton.value?.scrollIntoView({block:'nearest'})
    await seek(start)
  }
  looping.value=false
}

/** 将已试听的 A–B 区间保存到当前文件版本，解除原生循环后再生效。 */
async function saveIntro() {
  const start=loopStart.value
  const end=loopEnd.value
  const duration=state.value?.duration
  if (start===undefined || end===undefined || !duration || looping.value || rendition.value) {
    return
  }
  const saved=JSON.stringify({start,end,duration})
  const segment=customIntro(saved,duration)
  if (!segment) {
    return
  }
  const revision=generation
  await markLoop(true)
  if (revision!==generation || loopStart.value!==undefined) {
    return
  }
  localStorage.setItem(progressKey('intro'),saved)
  localIntro.value=segment
  introHandled=true
}

/** 清除本机标记，不修改服务器记录或影片章节。 */
function clearIntro() {
  localStorage.removeItem(progressKey('intro'))
  localIntro.value=undefined
}

/** 翻页后只滚动目录，不触发播放器音量、章节或实际播放选择。 */
async function focusQueue(position:number) {
  queueCursor.value=Math.max(0,Math.min(position,page.value.count-1))
  await nextTick()
  const entry=queueList.value?.querySelector<HTMLElement>('[data-position="'+queueCursor.value+'"]')
  if (!entry) {
    const fallback=queueSearch.value??undoButton.value
    fallback?.focus()
    return
  }
  entry.focus({preventScroll:true})
  entry.scrollIntoView({block:'nearest'})
}

/** 清空筛选并翻至当前项，不触发切片或定位。 */
function locateCurrent() {
  queueFilter.value=''
  void focusQueue(activeIndex.value)
}

/** 仅移动章节焦点，确认后才真正跳转。 */
function navigateChapters(event:KeyboardEvent,position:number) {
  if (event.isComposing || event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) {
    return
  }
  const last=chapterRows.value.length-1
  const targets:Record<string,number>={Home:0,End:last,ArrowUp:position-1,ArrowDown:position+1}
  if (!Object.hasOwn(targets,event.key)) {
    return
  }
  event.preventDefault()
  const index=Math.max(0,Math.min(last,targets[event.key]))
  queueList.value?.querySelectorAll<HTMLButtonElement>('[data-chapter]')[index]?.focus()
}

/** 从搜索框进入结果，不接管输入法候选、文本撤销和光标移动。 */
function enterQueue(event:KeyboardEvent) {
  if (event.isComposing || event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) {
    return
  }
  if (event.key==='ArrowDown' || event.key==='Enter') {
    event.preventDefault()
    if (hasQueue.value && page.value.count) {
      void focusQueue(0)
      return
    }
    queueList.value?.querySelector<HTMLButtonElement>('[data-chapter]')?.focus()
  }
}

/** 只在条目获得焦点时接管方向键，输入框仍可移动光标。 */
function navigateQueue(event:KeyboardEvent,position:number) {
  if (event.ctrlKey && !event.altKey && !event.metaKey && !event.shiftKey && event.code==='KeyZ' && removals.value.length) {
    event.preventDefault()
    if (!event.repeat) {
      undoRemoval()
    }
    return
  }
  if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) {
    return
  }
  if (event.key==='Delete') {
    event.preventDefault()
    const row=page.value.rows[position-page.value.start]
    if (row && !event.repeat) {
      changeQueue(row.index,0,position)
    }
    return
  }
  const targets:Record<string,number>={
    Home:0,End:page.value.count-1,ArrowUp:position-1,ArrowDown:position+1,
    PageUp:position-queuePageSize,PageDown:position+queuePageSize
  }
  if (Object.hasOwn(targets,event.key)) {
    event.preventDefault()
    void focusQueue(targets[event.key])
  }
}

/** 不改变当前播放项，删除后将焦点交给相邻结果。 */
function changeQueue(index:number,offset:-1|0|1,position:number) {
  const edit=editQueue(queue.value,queueEdit.value?.removed,index,offset,activeIndex.value)
  if (!edit) {
    return
  }
  if (!offset) {
    removals.value=[...removals.value.slice(-19),{key:queueKey(queue.value[index]),index}]
  }
  queueEdit.value=edit
  if (queue.value.length<=12) {
    queueFilter.value=''
    position=index
  }
  void focusQueue(position+offset)
}

/** 恢复最近移除的条目，原来的筛选条件不再匹配时才清空。 */
function undoRemoval() {
  const removal=removals.value.pop()
  if (!removal || !queueEdit.value) {
    return
  }
  queueEdit.value=restoreQueue(queue.value,queueEdit.value,removal)
  const index=queue.value.findIndex(entry=>queueKey(entry)===removal.key)
  if (index<0) {
    return
  }
  const position=matches.value?.indexOf(index)??index
  if (position<0) {
    queueFilter.value=''
    void focusQueue(index)
    return
  }
  void focusQueue(position)
}

/** 取消连播或重新定位时立即释放待用的播放描述和首段。 */
function discardNext() {
  if (prefetchedKey && playbackId.value) {
    prefetchedKey=undefined
    void invoke('prefetch_next',{generation:playbackId.value}).catch(()=>{})
  }
}

/** 在缓存充足时先解析同源下一集，当前集未结束前不得请求视频字节。 */
function prepareNext(snap:Snapshot) {
  const next=nextEpisode.value
  const remaining=snap.duration-snap.position
  const eligible=ready.value && autoplay.value && !skipNext && sleepMode.value!=='end' &&
    sleepDeadlineAllows(remaining/snap.speed) && loopEnd.value===undefined &&
    snap.network && snap.loaded && snap.duration>0 && remaining<=30 && next?.key.startsWith('video:')
  const key=eligible?next?.key:undefined
  if (key===prefetchedKey || !playbackId.value || (key && !snap.ended && (snap.paused || snap.seeking || snap.buffering || snap.cache<Math.min(3,remaining-0.25)))) {
    return
  }
  prefetchedKey=key
  const version=key && next?next.version??localStorage.getItem(playbackKey('version',next.id,key)):undefined
  void invoke('prefetch_next',{generation:playbackId.value,key,version,preload:preloadOpening.value}).catch(()=>{})
}

/** 停止时间早于片尾时无需准备下一集。 */
function sleepDeadlineAllows(seconds:number) {
  return sleepMode.value==='off' || sleepDeadline>Date.now()+seconds*1000+countdownMs
}

/** 每集只自动跳过一次，解码时钟追上目标后才提供撤销入口。 */
function advanceIntro(snap:Snapshot) {
  const segment=skip.value
  if (!autoIntro.value || introHandled || !segment || snap.paused || snap.buffering || mini.value ||
    loopStart.value!==undefined || failure.value || qualityStatus.value==='switching' ||
    !canSkipIntro(segment,snap.position,snap.duration,lastSeek)) {
    return
  }
  introHandled=true
  void seek(segment.end)
  undoIntro.value=segment.start
}

/** 仅在真实片尾触发，重新定位、取消或切片都会清空倒计时。 */
function advance(snap:Snapshot) {
  prepareNext(snap)
  if (ready.value && snap.loaded && sleepElapsed(sleepMode.value,sleepDeadline,Date.now(),snap.ended && !snap.seeking)) {
    setSleep('off')
    if (snap.ended) {
      cancelNext()
    }
    if (!snap.paused) {
      void action('pause',true)
    }
    return
  }
  advanceIntro(snap)
  if (!snap.ended || snap.seeking || !snap.loaded || panel.value || contextOpen.value || !nextEpisode.value || !autoplay.value || skipNext || failure.value) {
    advanceAt=0
    secondsLeft.value=0
    return
  }
  if (!advanceAt) {
    advanceAt=performance.now()+countdownMs
    if (preloadOpening.value && prefetchedKey===nextEpisode.value.key && !snap.buffering && !rendition.value) {
      void invoke('prime_next',{generation:playbackId.value,key:prefetchedKey}).catch(()=>{})
    }
  }
  secondsLeft.value=Math.max(0,Math.ceil((advanceAt-performance.now())/1000))
  if (secondsLeft.value===0) {
    step(1)
  }
}

/** 本地记住是否允许连续播放，不向服务器更改偏好。 */
function toggleAutoplay() {
  autoplay.value=!autoplay.value
  if (!autoplay.value) {
    discardNext()
  }
  skipNext=false
  localStorage.setItem('autoplay',autoplay.value?'on':'off')
}

/** 只取消这次片尾倒计时，不覆盖用户的跨会话连播设置。 */
function cancelNext() {
  wake()
  discardNext()
  skipNext=true
  secondsLeft.value=0
  advanceAt=0
}

/** 指针经过时显示目标时刻；仅在提交拖动时触发一次原生定位。 */
function hoverTime(event:PointerEvent) {
  const rect=(event.currentTarget as HTMLElement).getBoundingClientRect()
  hovering.value=Math.min(1,Math.max(0,(event.clientX-rect.left-7)/Math.max(1,rect.width-14)))
  if (pointer===event.pointerId) {
    scrubbing.value=hovering.value*timelineDuration.value
  }
}

/** 捕获指针后只移动预览，保留开始位置和原暂停状态。 */
function beginDrag(event:PointerEvent) {
  if (!canSeek.value || pointer!==undefined || event.button!==0) {
    return
  }
  const input=event.currentTarget as HTMLInputElement
  input.setPointerCapture(event.pointerId)
  pointer=event.pointerId
  dragStart.value=currentPosition.value
  resumeDrag=ready.value && !!state.value?.loaded && !state.value.paused && !state.value.ended
  dragPause=resumeDrag?action('pause',true):Promise.resolve()
  hoverTime(event)
}

/** 松手只提交一次，取消时原位恢复；切片或新拖动优先于旧回调。 */
async function endDrag(event?:PointerEvent) {
  if (pointer===undefined || (event && pointer!==event.pointerId)) {
    return
  }
  if (event) {
    hoverTime(event)
  }
  const revision=generation
  const target=scrubbing.value
  const restore=resumeDrag
  const pause=dragPause
  pointer=undefined
  hovering.value=undefined
  dragStart.value=undefined
  if (!event) {
    scrubbing.value=undefined
  }
  await pause
  if (closing || revision!==generation || pause!==dragPause) {
    return
  }
  if (event && target!==undefined) {
    await seek(target)
  }
  if (restore && !closing && revision===generation && pause===dragPause && !failure.value) {
    await action('pause',false)
  }
}

/** 失焦和系统取消按原位置处理，不把未提交的预览当断点。 */
function abortDrag() {
  void endDrag()
}

/** 网络流丢失时保留有效断点；切片、退出及手动操作均使旧定时器失效。 */
function reconnect(revision:number) {
  const point=recovery.point
  if (!point || revision!==generation || closing) {
    return
  }
  recoveryVersion=version.value??recoveryVersion
  if (!recoveryTimeline.value) {
    recoveryTimeline.value=new RecoveryTimeline(timelineDuration.value,seekClock.value.target??point.position,Date.now(),point.paused)
    if (syncEnabled.value && playbackId.value) {
      void invoke('retire_progress',{generation:playbackId.value}).catch(()=>{})
    }
  }
  ready.value=false
  const delay=recovery.next()
  if (delay===undefined) {
    failure.value='error.network'
    return
  }
  timer=window.setTimeout(()=>{
    if (revision===generation && !closing) {
      void start(recoveryVersion,point,undefined,true)
    }
  },delay)
}

/** 手动重试仍使用中断位置，首次开片失败则重新解析媒体。 */
function retryPlayback() {
  if (closing || !failure.value) {
    return
  }
  const point=recoveryTimeline.value?recovery.point:undefined
  const requested=recoveryTimeline.value?recoveryVersion:undefined
  recovery=new StreamRecovery()
  recovery.point=point
  void start(requested,point,undefined,!!point)
}

/** 轮询不重叠，切片或退出后丢弃迟到快照，所有时钟数据来自 mpv。 */
async function poll(revision:number) {
  if (revision!==generation || closing) {
    return
  }
  try {
    const serial=seekClock.value.serial
    const timingSerial=timing.serial
    const waiting=seekClock.value.target!==undefined
    const canReport=syncEnabled.value && !syncBlocked.value && ready.value && !resumeAt.value && !waiting && scrubbing.value===undefined
    const qualityDue=automaticQuality.value && !panel.value && performance.now()>=nextQualitySample
    const details=!ready.value || (panel.value==='stats' && performance.now()-lastDiagnostic>=750) || qualityDue
    const snap=await invoke<Snapshot>('snapshot',{details,syncGeneration:canReport?playbackId.value:undefined,seeked:canReport && reportSeek})
    if (revision!==generation || closing) {
      return
    }
    if (snap.staleOpening) {
      const carry=ready.value?{position:currentPosition.value,paused:!!state.value?.paused}:switching
      void start(version.value,carry)
      return
    }
    if (!rendition.value && (ready.value || recoveryTimeline.value && snap.failed) && !resumeAt.value && (!waiting || snap.failed) &&
      scrubbing.value===undefined && recovery.observe(snap,performance.now())) {
      reconnect(revision)
      return
    }
    if (snap.failed) {
      if (rendition.value) {
        const carry=switching??{position:currentPosition.value,paused:!!state.value?.paused}
        void start(version.value,carry)
        qualityStatus.value='unavailable'
        return
      }
      failure.value='error.playback'
      return
    }
    if (!seekClock.value.accept(serial,snap,performance.now())) {
      timer=window.setTimeout(()=>poll(revision),50)
      return
    }
    if (canReport && !snap.seeking && !snap.buffering) {
      reportSeek=false
    }
    if (waiting) {
      reportSeek=true
      if (!rendition.value && !snap.ended && scrubbing.value===undefined) {
        recovery.observe(snap,performance.now())
      }
    }
    snap.subDelay=timing.read(timingSerial,snap.subDelay,state.value?.subDelay??snap.subDelay)
    state.value=snap
    if (qualityDue) {
      const now=performance.now()
      monitorQuality(snap,now)
      nextQualitySample=now+950
    }
    if (snap.signal && panel.value==='stats') {
      lastDiagnostic=performance.now()
      void adjust('diagnostics',diagnosticRows(snap,snap.signal))
    }
    if (scrubbing.value===undefined) {
      advance(snap)
    }
    if (snap.fullscreenRequest) {
      await fullscreen()
    }
    if (snap.cursor && snap.cursor.join(':')!==lastCursor) {
      lastCursor=snap.cursor.join(':')
      wake()
    }
    if (snap.loaded && !ready.value) {
      mediaFps.value=snap.signal?.fps
      localIntro.value=customIntro(localStorage.getItem(progressKey('intro')),snap.duration)
      void invoke<Chapter[]>('chapters',{generation:playbackId.value}).then(entries=>{
        if (revision===generation) {
          chapters.value=entries
        }
      }).catch(()=>{})
      const last=await positionRequest
      if (revision!==generation) {
        return
      }
      syncBlocked.value=!!last.unavailable
      if (syncBlocked.value && syncEnabled.value && playbackId.value) {
        void invoke('retire_progress',{generation:playbackId.value,resumeUnavailable:true}).catch(()=>{})
      }
      lastPosition=checkpoint(last.position,snap.duration)
      const savedSub=localStorage.getItem(progressKey('subtitle'))
      const originalSub=selectedSub.value
      const fileSub=savedSub!=='0'?await restoreOnline(revision,'secondaryFile'):undefined
      if (revision!==generation) {
        return
      }
      const cached=savedSub===null && await restoreOnline(revision)
      if (revision!==generation) {
        return
      }
      const subtitle=cached || localStorage.getItem(progressKey('sidecar'))?undefined:
        rendition.value?savedSubtitle(snap.tracks,savedSub,true):
        resolveTrack(snap.tracks,'sub',savedSub,preferredSub.value)
      const profile=profileKey.value?localStorage.getItem(profileKey.value):null
      const previous=switching?.audio && !localStorage.getItem(preferenceKey(scopes.value,'file','preferredAudio'))?switching.audio:undefined
      const audioId=rendition.value?undefined:resolveTrack(snap.tracks,'audio',localStorage.getItem(progressKey('audio')),preferredAudio.value,profile,previous)
      const primary=cached || (subtitle??originalSub)
      if (!cached && (fileSub || subtitle!==undefined && subtitle!==originalSub)) {
        await action('subtitle',primary)
      }
      if (revision!==generation) {
        return
      }
      const secondary=fileSub??secondaryTrack(snap.tracks,localStorage.getItem(progressKey('secondarySubtitle')),primary)
      if (primary && secondary && primary!==secondary) {
        await adjust('secondarySubtitle',secondary)
        if (revision!==generation) {
          return
        }
      }
      const discovered=discover(revision,snap,savedSub,primary?undefined:secondary)
      if (switching?.subHidden) {
        await discovered
        if (revision!==generation) {
          return
        }
        await action('subEnabled',false)
        if (revision!==generation) {
          return
        }
      }
      if (audioId!==undefined && audioId!==selectedAudio.value) {
        await action('audio',audioId)
      }
      if (revision!==generation) {
        return
      }
      if (localStorage.getItem('subPreset')!==null) {
        await adjust('subPreset',subPreset.value)
        if (revision!==generation) {
          return
        }
      }
      const soundOffset=Number(localStorage.getItem(progressKey('audioDelay')))
      if (audio.value.length && localStorage.getItem('soundProfile')!==null) {
        await adjust('soundProfile',soundProfile.value)
        if (revision!==generation) {
          return
        }
      }
      if (localStorage.getItem('nightMode')!==null && audio.value.length) {
        await adjust('nightMode',nightMode.value)
        if (revision!==generation) {
          return
        }
      }
      if (soundOffset) {
        await adjust('audioDelay',soundOffset)
      }
      if (revision!==generation) {
        return
      }
      const delay=Number(localStorage.getItem(progressKey('delay')))
      if (delay) {
        await action('delay',delay)
      }
      if (revision===generation && localStorage.getItem('mute')==='true') {
        await action('mute',true)
      }
      for (const name of ['volume','speed','scale','subPosition']) {
        if (revision!==generation) {
          return
        }
        const stored=name==='speed'?effective('speed'):localStorage.getItem(name)
        if (stored!==null) {
          await action(name,Number(stored))
        }
      }
      if (revision!==generation) {
        return
      }
      const intent=initialIntent
      initialIntent=undefined
      const carry=switching
      switching=undefined
      const target=recoveryTimeline.value?.resolve(last.position,last.remoteUpdated)??carry?.position
      const stayPaused=recoveryTimeline.value?.paused??carry?.paused
      recoveryTimeline.value=undefined
      resumeAt.value=target!==undefined?Math.min(target,Math.max(0,snap.duration-0.1)):intent==='restart'?0:lastPosition
      if ((carry || intent==='resume' || syncEnabled.value) && resumeAt.value && !failure.value) {
        ready.value=true
        await seek(resumeAt.value)
      }
      if (revision!==generation) {
        return
      }
      if (!stayPaused && !resumeAt.value && !failure.value) {
        await action('pause',false)
      }
      if (revision!==generation) {
        return
      }
      ready.value=true
      if (carry?.qualityId && !failure.value && !closing) {
        const current=rendition.value
        const label=current?qualityName(current)+' · '+qualityRate(current):t(carry.qualityId==='direct'?'directQuality':'notice.restored')
        notice.value?.show(MonitorPlay,t('quality'),label)
      }
    }
    if (snap.loaded && (snap.ended || waiting || (!snap.paused && performance.now()>=nextSave))) {
      nextSave=performance.now()+3000
      remember()
    }
    if (revision===generation && !closing) {
      timer=window.setTimeout(()=>poll(revision),!snap.loaded?16:!waiting && seekClock.value.target===undefined?250:50)
    }
  } catch {
    if (revision===generation) {
      failure.value='error.playback'
    }
  }
}

let positionRequest:ReturnType<typeof readPosition>
let initialIntent=props.intent

/** 播放请求标记代次，防止旧网络请求覆盖当前影片。 */
async function start(requested?:string,carry?:typeof switching,quality?:Quality,retry=false) {
  notice.value?.clear()
  if (!retry) {
    recovery=new StreamRecovery()
    recoveryTimeline.value=undefined
    recoveryVersion=undefined
    pointer=undefined
    dragStart.value=undefined
    scrubbing.value=undefined
    hovering.value=undefined
  }
  const preparedFor=quality?[playbackId.value,quality]:undefined
  switching=carry
  if (!carry?.picture) {
    rendition.value=undefined
  }
  if (!quality || !automaticQuality.value) {
    automaticQuality.value=false
    if (carry?.picture) {
      qualityStatus.value=quality?'switching':'ready'
    } else {
      renditions.value=[]
      qualityStatus.value='idle'
    }
  } else {
    qualityStatus.value='ready'
  }
  menuOpen.value=false
  contextOpen.value=false
  dismissOnly=false
  syncBlocked.value=false
  window.clearTimeout(clickTimer)
  const revision=++generation
  timing=playbackTiming()
  const versionKey=playbackKey('version',props.item.id,props.item.key)
  const preferred=requested??props.item.version??localStorage.getItem(versionKey)
  versions.value=[]
  mediaFps.value=undefined
  window.clearTimeout(timer)
  state.value=undefined
  ready.value=false
  lastInset=-1
  nextSave=0
  lastPosition=0
  lastFinished=false
  seekClock.value.reset()
  seekQueue=Promise.resolve()
  reportSeek=false
  undoIntro.value=undefined
  window.clearTimeout(undoTimer)
  skipNext=false
  prefetchedKey=undefined
  capturing.value=false
  captureNotice.value=''
  loopStart.value=undefined
  loopEnd.value=undefined
  secondsLeft.value=0
  advanceAt=0
  matching.value=false
  matchStatus.value='idle'
  playbackId.value=0
  checkingSource.value=true
  applying.value=false
  sourceError.value=false
  serverSubs.value=[]
  mountedSubs.value={}
  externalSubs.clear()
  aspect.value='fit'
  adjustmentFailed.value=false
  if (!carry?.picture) {
    panel.value=undefined
  }
  chapters.value=[]
  localIntro.value=undefined
  failure.value=''
  resumeAt.value=0
  try {
    await nextTick()
    await resize()
    if (revision!==generation || closing) {
      return
    }
    const bufferMib=bufferLimit(localStorage.getItem('bufferMib'))
    const [sessionId,choices,transcoding]=await invoke<[number,Version[],boolean]>('play',{id:props.item.id,key:props.item.key,version:preferred,hold:true,preparedFor,bufferMib})
    if (revision===generation) {
      versions.value=choices
      editScope.value=scopes.value.has('series')?'series':'global'
      if (transcoding) {
        rendition.value=quality
      } else if (carry?.picture) {
        rendition.value=undefined
      }
      if (carry?.picture) {
        qualityStatus.value='ready'
      }
      if (version.value) {
        localStorage.setItem(versionKey,version.value)
      }
      positionRequest=readPosition(props.item,version.value,choices.length>1,props.account,!!recoveryTimeline.value)
      playbackId.value=sessionId
      for (const key of adjustments) {
        const saved=Number(localStorage.getItem(key))
        if (localStorage.getItem(key)!==null && Number.isInteger(saved) && Math.abs(saved)<=100 && revision===generation) {
          await adjust(key,saved)
        }
      }
      if (revision!==generation) {
        return
      }
      const output=localStorage.getItem('audioDevice')
      if (output) {
        const action={type:'audioDevice',value:output}
        await invoke('control',{action,generation:sessionId}).catch(()=>{
          return invoke('control',{action:{type:'audioDevice',value:'auto'},generation:sessionId}).catch(()=>{})
        })
      }
      if (localStorage.getItem('sdr')!==null && revision===generation) {
        await adjust('sdr',sdr.value)
      }
      if (localStorage.getItem('sdrTransfer')!==null && revision===generation) {
        await adjust('sdrTransfer',sdrTransfer.value)
      }
      if (localStorage.getItem('stereo')!==null && revision===generation) {
        await adjust('stereo',stereo.value)
      }
      await poll(revision)
    }
  } catch (error) {
    if (revision===generation && error!=='cancelled') {
      if (quality && carry) {
        void start(requested,carry)
        return
      }
      if (retry && (error==='network' || error==='server')) {
        reconnect(revision)
        return
      }
      failure.value=te('error.'+error)?'error.'+error:'error.playback'
    }
  }
}

/** 切换色彩子页时将键盘焦点交给返回按钮，退出时还给原入口。 */
async function showColors(open:boolean) {
  editingColors.value=open
  await nextTick()
  const target=open?colorBack.value:colorButton.value
  target?.focus({preventScroll:true})
}

/** 只还原色彩，不改动片源、画面比例或 HDR 偏好。 */
function resetPicture() {
  for (const key of adjustments) {
    if (colors.value[key]) {
      void adjust(key,0)
    }
  }
}

/** 从指定时间继续，暂停状态下也能在结束后重新播放。 */
async function resume(position:number) {
  const revision=generation
  await seek(position)
  if (revision!==generation) {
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
  const revision=generation
  if (resumeAt.value || state.value.ended) {
    skipNext=false
    await resume(resumeAt.value)
  } else {
    await action('pause',!state.value.paused)
  }
  if (revision===generation && !failure.value && !closing && state.value) {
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

/** 将定位范围限制在当前时长内，拖动过程中只更新预览。 */
async function seek(position:number,label?:string) {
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
  if (advanceAt || state.value.ended) {
    discardNext()
  }
  resumeAt.value=0
  secondsLeft.value=0
  advanceAt=0
  const target=Math.min(state.value.duration,Math.max(0,position))
  lastSeek=target
  undoIntro.value=undefined
  window.clearTimeout(undoTimer)
  const serial=seekClock.value.begin(target)
  scrubbing.value=undefined
  seekQueue=seekQueue.then(async()=>{
    if (serial!==seekClock.value.serial || closing) {
      return
    }
    await action('seek',target)
    if (serial!==seekClock.value.serial || closing) {
      return
    }
    if (failure.value) {
      seekClock.value.reset()
      return
    }
    seekClock.value.sent(serial,performance.now())
    if (label) {
      notice.value?.show(icon,label,clock(target))
    }
    nextSave=0
  })
  await seekQueue
}

/** 切换时先收起面板和全屏，保留原播放会话。 */
async function switchMini() {
  if (changing.value || closing) {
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

/** 优先释放原生窗口与会话，再恢复片库界面。 */
async function leave() {
  if (closing || changing.value) {
    return
  }
  if (mini.value) {
    await switchMini()
    if (mini.value) {
      return
    }
  }
  closing=true
  ++generation
  window.clearTimeout(timer)
  const [,clock,fullscreen]=await Promise.all([
    invoke('surface',{bounds:null}),
    invoke<PlaybackClock|null>('control',{action:{type:'stop'},generation:playbackId.value||undefined}),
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

/** 只读选择本地字幕，取消操作不改变当前轨道。 */
async function attach() {
  const revision=generation
  const path=await open({multiple:false,filters:[{name:t('subtitle'),extensions:subtitleExtensions}]})
  if (path && revision===generation) {
    await attachPath(path)
  }
}

/** 选择和拖放共用当前会话的字幕入口，失败只提示字幕不可用，不阻断主播放。 */
async function attachPath(path:string) {
  if (!state.value?.loaded || closing) {
    return
  }
  cancelMatch()
  const revision=generation
  try {
    const track=await invoke<number>('attach',{path,generation:playbackId.value})
    if (revision===generation) {
      chooseExternal({id:0,index:0,name:path.split(/[\\/]/).at(-1)??'',path},track)
      sourceError.value=false
    }
  } catch (error) {
    if (revision===generation && error!=='cancelled') {
      notice.value?.show(CaptionsOff,t('subDownloadFailed'))
    }
  }
}

defineExpose({attachPath,remember,retryPlayback})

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

/** 面板快捷键按切换后的实际状态提示，不影响鼠标打开面板。 */
function shortcutPanel(name:'tracks'|'picture'|'stats'|'contents') {
  const icons={tracks:Captions,picture:SlidersHorizontal,stats:ChartNoAxesColumn,contents:ListVideo}
  const labels={tracks:'trackSettings',picture:'picturePanel',stats:'stats',contents:'contents'}
  notice.value?.show(icons[name],t(labels[name]),panel.value===name?'':t('notice.closed'))
}

/** 快捷键仅在播放器生效，输入控件保留原有键盘交互。 */
async function keydown(event:KeyboardEvent) {
  if (event.isComposing || document.querySelector('dialog[open]')) {
    return
  }
  if (pointer!==undefined) {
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
    keyboardNavigation=event.key==='Tab'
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
    if (panel.value==='picture' && editingColors.value) {
      void showColors(false)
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
        lastDiagnostic=-Infinity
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

/** 从浏览器原生控件提取数值，不将事件对象传给 Rust。 */
function value(event:Event) {
  return Number((event.target as HTMLInputElement).value)
}

/** 等二级菜单退出完毕再定位，避免把背景页面和未挂载的选项一起滚动。 */
function revealSelection() {
  document.querySelector('.track-scroll [aria-pressed="true"]')?.scrollIntoView({block:'nearest'})
}

/** 通过当前播放代次的通道接收系统媒体键，不将其他程序的快捷键拦截到播放器内。 */
function mediaButton(command:string) {
  if (closing || !ready.value || !state.value) {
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
  void invoke('system_media',{generation:session,title:title.value,paused,previous:index>0,next:index>=0 && index+1<count,events})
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
watch([playbackId,community,ready],([session,allowed,loaded],_,onCleanup)=>{
  markers.value=[]
  const local=!!props.item.id && !syncEnabled.value && localStorage.getItem('localOpenings')==='on'
  if (!loaded || !session || !syncEnabled.value && !local) {
    return
  }
  let current=true
  onCleanup(()=>{current=false})
  void invoke<Segment[]>('media_segments',{generation:session,community:allowed,local}).then(result=>{
    if (current) {
      markers.value=local?result.map(segment=>({...segment,inferred:true})):result
    }
  }).catch(()=>{})
})
watch(autoIntro,enabled=>localStorage.setItem('autoIntro',enabled?'on':'off'))
watch(()=>seekClock.value.target,target=>{
  if (target===undefined && undoIntro.value!==undefined) {
    undoTimer=window.setTimeout(()=>{undoIntro.value=undefined},6000)
  }
})
watch([online,preferredSub],cancelMatch)
watch([playbackId,selectedSub,()=>state.value?.subDelay],()=>{
  syncAnchor.value=undefined
})
watch([()=>panel.value==='tracks' && tab.value==='audio',playbackId,()=>state.value?.audioRevision],([visible,session,revision],_,onCleanup)=>{
  const preference=localStorage.getItem('audioDevice')
  if (!session || revision===undefined || !visible && (!preference || preference==='auto')) {
    return
  }
  const choice=outputChoice
  let current=true
  onCleanup(()=>{current=false})
  void invoke<[string,[string,string][]]>('audio_devices',{generation:session}).then(async ([value,list])=>{
    if (!current || choice!==outputChoice || preference!==localStorage.getItem('audioDevice')) {
      return
    }
    outputs.value=list
    device.value=availableOutput(value,list)
    const target=availableOutput(preference,list)
    if (target!==value) {
      await invoke('control',{generation:session,action:{type:'audioDevice',value:target}})
      if (current && choice===outputChoice) {
        device.value=target
      }
    }
  }).catch(()=>{
    if (current) {
      outputs.value=[]
    }
  })
})
watch(panel,current=>{
  if (current==='contents') {
    queueCursor.value=activeIndex.value
    void nextTick(()=>queueList.value?.querySelector('[aria-pressed=true]')?.scrollIntoView({block:'nearest'}))
  }
  if (current==='speed' || current==='picture') {
    alignQuickMenu()
  }
  if (current==='speed') {
    quickMenu.value?.querySelector<HTMLElement>('[role=listbox]')?.focus({preventScroll:true})
  }
},{flush:'post'})
watch(panel,async current=>{
  const session=playbackId.value
  if (current!=='picture' || !session || !syncEnabled.value || !['idle','unavailable','denied','incompatible'].includes(qualityStatus.value)) {
    return
  }
  qualityStatus.value='loading'
  try {
    const choices=await invoke<Quality[]>('quality_choices',{generation:session})
    if (session===playbackId.value) {
      renditions.value=choices
      qualityStatus.value='ready'
    }
  } catch (error) {
    if (session===playbackId.value) {
      renditions.value=[]
      qualityStatus.value=qualityFailure(error)
    }
  }
})
watch(panel,(current,previous)=>{
  lastDiagnostic=-Infinity
  lastBuffer=undefined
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
watch(()=>props.item,()=>{
  introHandled=false
  lastSeek=-1
  void start()
})
watch(canHide,()=>{
  if (!secondsLeft.value) {
    wake()
  }
})
watch([ready,immersive],syncInset,{flush:'post'})
onMounted(()=>{
  observer=new ResizeObserver(resize)
  observer.observe(viewport.value!)
  insetObserver=new ResizeObserver(syncInset)
  insetObserver.observe(controls.value!)
  insetObserver.observe(viewport.value!)
  window.addEventListener('keydown',keydown)
  window.addEventListener('beforeunload',remember)
  window.addEventListener('blur',abortDrag)
  void start()
})
onBeforeUnmount(()=>{
  window.clearTimeout(undoTimer)
  window.clearTimeout(idleTimer)
  window.clearTimeout(clickTimer)
  observer?.disconnect()
  insetObserver?.disconnect()
  window.clearTimeout(timer)
  window.removeEventListener('keydown',keydown)
  window.removeEventListener('beforeunload',remember)
  window.removeEventListener('blur',abortDrag)
})
</script>

<template>
  <main class="player" :class="{mini}" data-testid="player" :data-mini="mini" :data-system-media="systemMedia" :data-sub-match="matchStatus" :data-loaded="state?.loaded" :data-paused="playbackPaused" :data-fullscreen="full" :data-immersive="immersive" @pointermove="pointerWake" @pointerdown="pointerWake" @focusout="!idle && wake()">
    <Transition name="controls">
    <header v-show="headerVisible" class="row">
      <div class="row now-playing">
      <button data-testid="back" :aria-label="t('back')" @click="leave"><ArrowLeft/></button>
      <strong class="cut" data-tauri-drag-region>{{title}}</strong>
      </div>
      <div class="spacer drag-space" data-tauri-drag-region></div>
      <div v-if="!failure" class="row player-tools">
      <button data-testid="mini-window" :disabled="changing || !ready" :data-tip="miniLabel+' · P'" :aria-label="miniLabel" @click="switchMini"><ArrowUpLeft v-if="mini"/><PictureInPicture2 v-else/></button>
      <button v-if="!mini" ref="contentsButton" data-testid="contents" :aria-label="t('contents')" :data-key="shortcuts.contents" :aria-pressed="panel==='contents'||loopStart!==undefined||sleepMode!=='off'" @click="showPanel('contents')"><ListVideo/></button>
      <button v-if="!mini" data-testid="stats" :aria-label="t('stats')" :data-tip="t('stats')+' · I / ⇧ I'" :aria-pressed="panel==='stats'" @click="showPanel('stats')"><ChartNoAxesColumn/></button>
      </div>
      <WindowButtons v-if="!full && !mini"/>
    </header>
    </Transition>
    <div class="stage">
      <PlayerContextMenu :open="contextOpen" :ready="ready" :paused="!!state?.paused || !!state?.ended" :muted="!!state?.muted"
        :full="full" :shortcuts="shortcuts" has-contents :options="contextOpen?contextOptions:undefined"
        @update:open="setContext" @toggle="toggle" @fullscreen="fullscreen" @mute="action('mute',!state?.muted)"
        @leave="leave" @panel="contextPanel" @select="selectContext">
        <div ref="viewport" class="viewport" data-testid="surface" @pointerdown="surfaceDown" @click="surfaceClick" @wheel.prevent="wheelVolume"></div>
      </PlayerContextMenu>
      <PlaybackLoading :pending="waitingForFrame"/>
      <PlaybackNotice ref="notice" :below-header="headerVisible" :dragging="dragging"/>
      <Transition name="controls">
        <section v-if="failure" class="playback-issue" data-testid="playback-issue" role="alert">
          <CloudOff v-if="networkFailure"/><CircleAlert v-else/>
          <h2>{{networkFailure?t('streamOffline'):t(failure)}}</h2>
          <p v-if="networkFailure && !mini">{{t('streamOfflineHelp')}}</p>
          <div class="row">
            <button v-if="needsLogin" class="primary" data-testid="playback-login" @click="emit('renew')"><RefreshCw/>{{t('reconnect')}}</button>
            <button v-else class="primary" @click="retryPlayback"><RefreshCw/>{{t('retry')}}</button>
            <button class="glass" @click="leave">{{t('back')}}</button>
          </div>
        </section>
      </Transition>
      <Transition name="controls">
        <div v-if="secondsLeft && nextEpisode" class="up-next row" data-testid="up-next" :style="{'--countdown':countdownMs+'ms'}">
          <button :aria-label="t('upNext',{seconds:secondsLeft})" :title="nextEpisode.name" @click="step(1)">
            <span class="countdown" aria-hidden="true">
              <svg viewBox="0 0 24 24" fill="none"><circle cx="12" cy="12" r="10"/><circle cx="12" cy="12" r="10" pathLength="1"/></svg>
              {{secondsLeft}}
            </span>
            {{t('next')}}
          </button>
          <button data-testid="cancel-next" :aria-label="t('cancel')" :data-tip="t('cancel')+' · Esc'" @click="cancelNext"><X/></button>
        </div>
      </Transition>
      <Transition name="controls">
        <button v-if="undoIntro!==undefined && seekClock.target===undefined && !panel && !contextOpen && !mini && !failure && !secondsLeft" key="undo" class="skip-segment" data-testid="undo-intro" @click="seek(undoIntro)">
          <RotateCcw/>{{t('introUndo')}}
        </button>
        <button v-else-if="skip && !mini" :key="skip.kind" class="skip-segment" data-testid="skip-segment" :title="skip.community?'IntroDB':undefined" @click="seek(skip.end)">
          <SkipForward/>{{t(skipLabels[skip.kind])}}
        </button>
      </Transition>
      <Transition name="sheet">
      <aside v-if="panel==='contents'" class="track-panel contents" data-testid="contents-panel">
        <div class="panel-head">
          <strong class="spacer">{{t('contents')}}</strong>
          <button v-if="hasQueue && (queue.length>queuePageSize || queueFilter.trim())" data-testid="queue-current" :aria-label="t('locateCurrent')" :title="t('locateCurrent')" @click="locateCurrent"><LocateFixed/></button>
          <button v-if="removals.length" ref="undoButton" class="queue-undo" data-testid="queue-undo" :title="t('undoRemoval')" @click="undoRemoval"><RotateCcw/>{{t('undoRemoval')}}</button>
          <button :aria-label="t('close')" @click="closeContents"><X/></button>
        </div>
        <input v-if="hasQueue && queue.length>12 || chapters.length>1" ref="queueSearch" data-testid="queue-filter" type="search" v-model="queueFilter" :aria-label="t('findContents')" :placeholder="t('findContents')" @keydown="enterQueue" @input="queueCursor=0; queueList?.scrollTo(0,0)"/>
        <div v-if="activeIndex>=0 && page.count>queuePageSize" class="row queue-pages">
          <button :disabled="!page.start" :aria-label="t('prevPage')" :title="t('prevPage')" data-testid="queue-page-prev" @click="focusQueue(page.start-queuePageSize)"><ChevronUp/></button>
          <span aria-live="polite">{{page.start+1}}–{{page.start+page.rows.length}} / {{page.count}}</span>
          <button :disabled="page.start+page.rows.length===page.count" :aria-label="t('nextPage')" :title="t('nextPage')" data-testid="queue-page-next" @click="focusQueue(page.start+queuePageSize)"><ChevronDown/></button>
        </div>
        <div ref="queueList" class="track-scroll">
          <small v-if="queueFilter.trim() && (!hasQueue || !page.count) && !chapterRows.length" data-testid="queue-empty">{{t('emptyQueueSearch')}}</small>
          <template v-if="hasQueue">
            <div v-for="{entry,index,position} in page.rows" :key="queueKey(entry)" class="row queue-item">
              <button class="spacer" data-testid="queue-entry" :data-position="position" :aria-pressed="index===activeIndex" :title="entry.name" @keydown="navigateQueue($event,position)" @click="index!==activeIndex && step(index-activeIndex)">
                <span class="cut">{{entry.name}}</span>
              </button>
              <div v-if="index!==activeIndex" class="row queue-actions">
                <template v-if="!queueFilter.trim()">
                  <button :disabled="!index" :aria-label="t('moveUp')" :title="t('moveUp')" data-testid="queue-up" @click="changeQueue(index,-1,position)"><ChevronUp/></button>
                  <button :disabled="index===queue.length-1" :aria-label="t('moveDown')" :title="t('moveDown')" data-testid="queue-down" @click="changeQueue(index,1,position)"><ChevronDown/></button>
                </template>
                <button :aria-label="t('unqueue')" :title="t('unqueue')" data-testid="queue-remove" @click="changeQueue(index,0,position)"><Minus/></button>
              </div>
            </div>
          </template>
          <button v-if="!queueFilter.trim()" data-testid="bookmark-add" :disabled="!canBookmark" :title="t('addBookmark')+' · '+shortcuts.addBookmark" @click="updateBookmark()">
            <BookmarkPlus/>{{t(bookmarked?'bookmarked':bookmarksFull?'bookmarksFull':'addBookmark')}}
            <time class="bookmark-time">{{clock(currentPosition)}}</time>
          </button>
          <small v-if="bookmarkFailed" role="alert">{{t('bookmarkFailed')}}</small>
          <div v-if="bookmarks.length && !queueFilter.trim()" class="bookmark-list">
            <div v-for="time in bookmarks" :key="time" class="row bookmark">
              <button data-testid="bookmark-jump" :disabled="!canSeek" :title="t('jumpBookmark',{time:clock(time)})" @click="jumpBookmark(time)">
                <Bookmark/><time>{{clock(time)}}</time>
              </button>
              <button data-testid="bookmark-remove" :aria-label="t('removeBookmark',{time:clock(time)})" :title="t('removeBookmark',{time:clock(time)})" @click="updateBookmark(time)"><X/></button>
            </div>
          </div>
          <small v-if="chapterRows.length">{{t('chapters')}}</small>
          <button v-for="(chapter,position) in chapterRows" :key="chapter.index" data-chapter data-testid="chapter" :aria-pressed="chapter.index===activeChapter" @keydown="navigateChapters($event,position)" @click="jumpChapter(chapter.index)">
            <time>{{chapter.time}}</time><span class="cut">{{chapter.title}}</span>
          </button>
          <template v-if="!queueFilter.trim()">
          <label class="row playback-switch">
            <span class="spacer">{{t('autoIntro')}}</span>
            <input v-model="autoIntro" type="checkbox" role="switch" data-testid="auto-intro"/>
          </label>
          <div class="row playback-tool">
          <button class="spacer" data-testid="loop-range" :disabled="!ready || looping || !!resumeAt || (loopEnd===undefined && (state?.seeking || seekClock.target!==undefined))" :aria-pressed="loopStart!==undefined" @click="markLoop()">
              <Repeat/>{{t(loopStart===undefined?'markA':loopEnd===undefined?'markB':'clearLoop')}}
              <time v-if="loopStart!==undefined">{{clock(loopStart)}}{{loopEnd===undefined?'':' – '+clock(loopEnd)}}</time>
              <kbd v-else>{{shortcuts['settings.loop']}}</kbd>
            </button>
            <button v-if="loopStart!==undefined && loopEnd===undefined" :aria-label="t('clearLoop')" @click="markLoop(true)"><X/></button>
          </div>
          <button v-if="!rendition && loopStart!==undefined && loopEnd!==undefined && loopEnd-loopStart>=1 && loopEnd<(state?.duration??0)" ref="saveIntroButton" data-testid="save-intro" :disabled="looping" @click="saveIntro">
            <SkipForward/>{{t('saveIntro')}}
          </button>
          <div v-else-if="localIntro" class="row playback-tool">
            <button class="spacer" data-testid="custom-intro" @click="panel=undefined;seek(localIntro.start)">
              <SkipForward/>{{t('customIntro')}}<time>{{clock(localIntro.start)}} – {{clock(localIntro.end)}}</time>
            </button>
            <button data-testid="clear-intro" :aria-label="t('clearIntro')" @click="clearIntro"><X/></button>
          </div>
          <div class="row playback-tool">
            <Timer/><span class="spacer">{{t('sleepTimer')}}</span>
            <ChoiceMenu test-id="sleep" :options="sleepOptions" :model-value="sleepMode" :label="t('sleepTimer')" @opened="menuOpen=$event" @update:model-value="setSleep"/>
          </div>
          <div class="row playback-tool">
            <button class="spacer" data-testid="capture" :disabled="!ready || capturing" @click="captureFrames(1)"><Camera/>{{t('saveFrame')}}</button>
            <button data-testid="capture-burst" :disabled="!ready || capturing || state?.paused || state?.ended" @click="captureFrames(3)">{{t('burst')}}</button>
          </div>
          <small v-if="captureNotice" role="status" data-testid="capture-result">{{captureNotice}}</small>
          <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
          </template>
        </div>
      </aside>
      </Transition>
      <Transition name="sheet">
      <aside v-if="panel==='picture'||panel==='speed'" ref="quickMenu" class="track-panel quick-menu"
        :class="panel==='speed'?'speed-panel':'picture-panel'" :style="{'--trigger-offset':menuOffset+'px'}"
        :aria-label="t(panel==='speed'?'speed':'picturePanel')" :data-testid="panel==='speed'?'speed-menu':'picture-panel'">
        <ListboxRoot v-if="panel==='speed'" class="speed-root" :model-value="String(state?.speed??1)" selection-behavior="replace" highlight-on-hover loop>
          <ListboxContent class="panel-scroll" :aria-label="t('speed')">
            <ListboxItem v-for="rate in speeds" :key="rate.value" :value="rate.value" :data-testid="'speed-'+rate.value" class="choice-entry" @select="chooseSpeed(rate.value)">
              {{rate.label}}<Check v-if="Number(rate.value)===state?.speed"/>
            </ListboxItem>
          </ListboxContent>
        </ListboxRoot>
        <template v-else>
        <template v-if="editingColors">
          <div class="panel-head">
            <button ref="colorBack" data-testid="color-back" :aria-label="t('goBack')" @click="showColors(false)"><ArrowLeft/></button>
            <strong class="spacer">{{t('colorSettings')}}</strong>
            <button v-if="adjustments.some(key=>colors[key])" data-testid="reset-picture" :aria-label="t('resetPicture')" @click="resetPicture"><RotateCcw/></button>
          </div>
          <div class="panel-scroll style-pane color-adjustments">
            <label v-for="key in adjustments" :key="key">
              <span>{{t(key)}}</span><output>{{colors[key]}}</output>
              <input type="range" :data-testid="key" min="-100" max="100" :value="colors[key]" :style="{'--fill':(100+colors[key])/2+'%'}" @input="adjust(key,value($event))"/>
            </label>
            <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
          </div>
        </template>
        <div v-else class="panel-scroll picture-options">
          <div class="quality" :aria-busy="qualityStatus==='loading' || qualityStatus==='switching'">
            <template v-if="renditions.length || rendition">
              <ChoiceMenu test-id="quality" :options="resolutionOptions"
                :model-value="resolutionValue" :label="t('resolution')" :disabled="qualityStatus==='switching'"
                @update:model-value="chooseResolution" @opened="menuOpen=$event">
                <span class="spacer">{{t(qualityStatus==='switching'?'notice.switching':'resolution')}}</span>
              </ChoiceMenu>
              <ChoiceMenu test-id="quality-bitrate" :options="bitrateOptions"
                :model-value="bitrateValue" :label="t('bitrate')"
                :disabled="qualityStatus==='switching' || automaticQuality || !rendition"
                @update:model-value="chooseBitrate" @opened="menuOpen=$event">
                <span class="spacer">{{t('bitrate')}}</span>
              </ChoiceMenu>
            </template>
            <div v-else class="row direct-quality" data-testid="direct-quality" :data-state="qualityStatus" :data-tip="qualityStatus==='unavailable'?t('qualityUnavailable'):undefined">
              <span class="spacer">{{t('quality')}}</span>
              <span v-if="qualityStatus==='loading'" class="loading-quality" :aria-label="t('loading')"></span>
              <span v-else>{{t('directQuality')}}</span>
            </div>
            <small class="quality-current cut" data-testid="quality-current" :title="currentQuality">{{currentQuality}}</small>
            <small v-if="qualityStatus==='denied'" role="status" data-testid="quality-denied">{{t('qualityDenied')}}</small>
            <small v-if="qualityStatus==='incompatible'" role="status" data-testid="quality-incompatible">{{t('qualityIncompatible')}}</small>
            <small v-if="qualityStatus==='rejected'" role="status" data-testid="quality-rejected">{{t('qualityRejected')}}</small>
            <ChoiceMenu v-if="versions.length>1" test-id="versions" :options="versionOptions" :model-value="version" :label="t('version')" @update:model-value="switchVersion" @opened="menuOpen=$event">
              <span class="spacer">{{t('version')}}</span>
            </ChoiceMenu>
          </div>
          <ChoiceMenu test-id="aspect" :options="aspectOptions" :model-value="aspect" :label="t('aspect')" @opened="menuOpen=$event" @update:model-value="adjust('aspect',$event)">
            <span class="spacer">{{t('aspect')}}</span>
          </ChoiceMenu>
          <ChoiceMenu test-id="hdr" :options="hdrOptions" :model-value="sdr?'sdr':'auto'" :label="t('hdrMode')" @opened="menuOpen=$event" @update:model-value="adjust('sdr',$event==='sdr')">
            <span class="spacer">{{t('hdrMode')}}</span>
          </ChoiceMenu>
          <ChoiceMenu test-id="sdr-transfer" :options="transferOptions" :model-value="sdrTransfer" :label="t('sdrTransfer')" @opened="menuOpen=$event" @update:model-value="adjust('sdrTransfer',$event)">
            <span class="spacer">{{t('sdrTransfer')}}</span>
          </ChoiceMenu>
          <button ref="colorButton" data-testid="picture-colors" @click="showColors(true)">
            <span class="spacer">{{t('colorSettings')}}</span><ChevronRight/>
          </button>
          <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
        </div>
        </template>
      </aside>
      </Transition>
      <Transition name="sheet">
      <aside v-if="panel==='tracks'" class="track-panel track-dialog" :class="{'online-panel':online}" data-testid="track-panel" @contextmenu="!($event.target as Element).closest('input') && $event.preventDefault()">
          <OnlineSubtitles v-if="online && playbackId && state?.loaded" ref="onlinePanel" :key="playbackId" :generation="playbackId" :item="subtitleItem" :duration="state.duration" :position="currentPosition" :profile="subtitleVersion" :preferred="preferredSub" @back="online=false" @close="panel=undefined" @applied="chooseExternal"/>
          <SubtitleTranscript v-else-if="dialogue && primarySubtitle?.external && state" :key="playbackId+':'+selectedSub" :track="selectedSub"
            :generation="playbackId" :position="currentPosition" :delay="state.subDelay" :language="primarySubtitle.lang || preferredSub"
            v-model:anchor="syncAnchor" :calibrated="primarySubtitle.calibrated" @feedback="notice?.show(Captions,t($event))"
            @back="dialogue=false" @close="panel=undefined" @seek="seek($event,t('dialogue'))" @delay="adjustDelay"/>
          <div v-else-if="styling" class="track-root">
            <div class="panel-head">
              <button data-testid="style-back" :aria-label="t('goBack')" @click="styling=false"><ArrowLeft/></button>
              <strong class="spacer">{{t('subStyle')}}</strong>
              <button data-testid="sub-reset" :aria-label="t('resetSub')" :disabled="(!!bitmapSub || subPreset==='standard') && scale===1 && subPosition===100 && !state?.subDelay && !primarySubtitle?.calibrated" @click="resetSubtitles"><RotateCcw/></button>
              <button :aria-label="t('close')" @click="panel=undefined"><X/></button>
            </div>
            <div class="style-pane panel-scroll subtitle-style">
              <div v-if="!bitmapSub" class="sub-samples" data-testid="sub-preset" :data-value="subPreset" role="group" :aria-label="t('subPreset')">
                <button v-for="option in presetOptions" :key="option.value" :data-testid="'sub-preset-'+option.value" :class="option.value"
                  :aria-pressed="subPreset===option.value" @click="adjust('subPreset',option.value)">
                  <span aria-hidden="true">Aa</span>
                  {{option.label}}
                </button>
              </div>
              <label class="sub-slider">{{t(bitmapSub?'subZoom':'subSize')}}
                <input data-testid="sub-scale" type="range" min="0.5" max="2.5" step="0.1" :style="{'--fill':(scale-0.5)*50+'%'}" v-model.number="scale" @input="action('scale',value($event))"/>
                <span>{{scale.toFixed(1)}}×</span>
              </label>
              <label class="sub-slider">{{t('subPlacement')}}
                <input data-testid="sub-position" type="range" min="0" max="100" :style="{'--fill':subPosition+'%'}" v-model.number="subPosition" @input="action('subPosition',value($event))"/>
                <span>{{subPosition}}%</span>
              </label>
              <div class="sub-timing">
                <button data-testid="delay-minus" :aria-label="t('earlierSub')" @click="adjustDelay((state?.subDelay??0)-0.1)"><ArrowLeft/>{{t('subEarlier')}}</button>
                <label>
                  <input data-testid="delay" :aria-label="t('delay')" type="number" min="-60" max="60" step="0.1" :value="(state?.subDelay??0).toFixed(1)" @change="adjustDelay(value($event))"/>
                  {{t('secondUnit')}}
                </label>
                <button data-testid="delay-plus" :aria-label="t('laterSub')" @click="adjustDelay((state?.subDelay??0)+0.1)">{{t('subLater')}}<ArrowRight/></button>
              </div>
              <div v-if="selectedSub" class="line-jump">
                <button data-testid="previous-line" @click="jumpLine(false)"><SkipBack/>{{t('previousLine')}}</button>
                <button data-testid="next-line" @click="jumpLine(true)">{{t('nextLine')}}<SkipForward/></button>
              </div>
              <button v-if="primarySubtitle?.external && !bitmapSub" data-testid="dialogue" @click="dialogue=true">
                <span class="spacer">{{t('dialogue')}}</span><ChevronRight/>
              </button>
              <div v-if="displayedSub && secondaryOptions.length>1" class="row second-track">
                <small class="spacer">{{t('secondSub')}}</small>
                <ChoiceMenu test-id="secondary-sub" :label="t('secondSub')" :model-value="secondaryValue" :options="secondaryOptions" @opened="menuOpen=$event" @update:model-value="chooseSecondary"/>
              </div>
              <small v-if="applying" role="status">{{t('loading')}}</small>
              <small v-else-if="sourceError && displayedSub" role="status">{{t('subtitleUnavailable')}}</small>
            </div>
          </div>
          <div v-else-if="editingDefaults" class="track-root">
            <div class="panel-head">
              <button data-testid="defaults-back" :aria-label="t('goBack')" @click="editingDefaults=false"><ArrowLeft/></button>
              <strong class="spacer">{{t('playbackDefaults')}}</strong>
              <button :aria-label="t('close')" @click="panel=undefined"><X/></button>
            </div>
            <div class="style-pane panel-scroll">
              <div v-if="scopeOptions.length>1" class="row">
                <small class="spacer">{{t('preferenceScope')}}</small>
                <ChoiceMenu :model-value="editScope" test-id="preference-scope" :options="scopeOptions" :label="t('playbackDefaults')" @update:model-value="editScope=$event as Scope"/>
              </div>
              <div v-for="row in preferenceRows" :key="row.field" class="row">
                <small class="spacer">{{row.label}}</small>
                <ChoiceMenu :model-value="configured(row.field)" :test-id="row.test" :options="editScope==='global'?row.choices:[{value:'inherit',label:t('inheritSetting')},...row.choices]" :label="row.label" @update:model-value="configure(row.field,$event)"/>
              </div>
            </div>
          </div>
          <TabsRoot v-else v-model="tab" class="track-root">
            <div class="panel-head">
              <TabsList class="track-tabs" :aria-label="t('trackSettings')">
                <TabsIndicator class="indicator"/>
                <TabsTrigger value="audio" data-testid="audio-tab">{{t('audio')}}</TabsTrigger>
                <TabsTrigger value="subtitle" data-testid="subtitle-tab">{{t('subtitle')}}</TabsTrigger>
              </TabsList>
              <button :aria-label="t('close')" @click="panel=undefined"><X/></button>
            </div>
            <TabsContent value="audio" class="track-entries">
              <div class="track-scroll">
              <button v-for="track in audio" :key="track.id" :data-testid="'audio-'+track.id" :aria-pressed="selectedAudio===track.id" @click="action('audio',track.id,true)">
                <span class="cut spacer">{{trackLabel(track,t('audio')+' '+track.id)}}</span>
                <small>{{[track.codec,track.channels?t('channelCount',{count:track.channels}):''].filter(Boolean).join(' · ')}}</small>
                <Check v-if="selectedAudio===track.id"/>
              </button>
              <div v-if="audio.length" class="row">
                <small class="spacer">{{t('soundProfile')}}</small>
                <ChoiceMenu test-id="sound-profile" :label="t('soundProfile')" :options="soundOptions" :model-value="soundProfile" @opened="menuOpen=$event" @update:model-value="adjust('soundProfile',$event)"/>
              </div>
              <label v-if="audio.length" class="row playback-switch night-mode">
                <span class="spacer">{{t('nightMode')}}<small>{{t('nightModeHelp')}}</small></span>
                <input type="checkbox" role="switch" data-testid="night-mode" :checked="nightMode" @click.prevent="adjust('nightMode',!nightMode)"/>
              </label>
              </div>
              <button class="row" data-testid="audio-defaults" @click="editingDefaults=true"><span class="spacer">{{t('playbackDefaults')}}</span><ChevronRight/></button>
              <div class="row"><small class="spacer">{{t('outputDevice')}}</small><ChoiceMenu test-id="audio-device" :options="deviceOptions" :label="t('outputDevice')" :model-value="device" @opened="menuOpen=$event" @update:model-value="adjust('audioDevice',$event)"/></div>
              <div class="row"><small class="spacer">{{t('channelMode')}}</small><ChoiceMenu test-id="channels" :label="t('channelMode')" :model-value="stereo?'stereo':'auto'" :options="channelOptions" @opened="menuOpen=$event" @update:model-value="adjust('stereo',$event==='stereo')"/></div>
              <div class="row sound-delay">
                <label class="spacer" for="sound-offset">{{t('audioDelay')}}</label>
                <button data-testid="audio-minus" :aria-label="t('earlierAudio')" @click="adjustAudio((state?.audioDelay??0)-0.1)">−</button>
                <input id="sound-offset" type="number" min="-10" max="10" step="0.1" :value="state?.audioDelay" @change="adjustAudio(value($event))"/>
                <button data-testid="audio-plus" :aria-label="t('laterAudio')" @click="adjustAudio((state?.audioDelay??0)+0.1)">+</button>
              </div>
            </TabsContent>
            <TabsContent value="subtitle" class="track-entries">
              <div class="track-scroll">
              <button v-if="subtitles.length" data-testid="subtitle-0" :aria-pressed="!displayedSub" @click="chooseSubtitle(0)"><span class="spacer">{{t('off')}}</span><Check v-if="!displayedSub"/></button>
              <ContextMenuRoot v-for="{track,title,format} in subtitleEntries" :key="track.id">
                <ContextMenuTrigger as-child :disabled="!track.external">
                  <button :data-testid="'subtitle-'+track.id" :aria-pressed="displayedSub===track.id" @contextmenu="track.external && $event.stopPropagation()" @click="chooseSubtitle(track.id)">
                    <span class="cut spacer">{{title||t('subtitle')+' '+track.id}}</span>
                    <small v-if="track.forced">{{t('forcedSub')}}</small>
                    <small v-else-if="format">{{format}}</small>
                    <Check v-if="displayedSub===track.id"/>
                  </button>
                </ContextMenuTrigger>
                <ContextMenuPortal v-if="track.external">
                  <ContextMenuContent class="play-menu branch" :collision-padding="12" @contextmenu.prevent>
                    <ContextMenuItem class="play-command" data-testid="remove-subtitle" @select="removeSubtitle(track.id)">
                      <Trash2/>{{t('removeSubtitle')}}
                    </ContextMenuItem>
                  </ContextMenuContent>
                </ContextMenuPortal>
              </ContextMenuRoot>
              <small v-if="matching">{{t('matchingSubs')}}</small>
              <small v-if="checkingSource">{{t('loading')}}</small>
              <small v-if="sourceError">{{t('subtitleUnavailable')}}</small>
              <small v-if="!subtitles.length && !serverSubs.length && !matching && !checkingSource && !sourceError">{{t('noTracks')}}</small>
              <button v-for="(track,index) in serverSubs" :key="'source:'+index" :data-testid="'server-subs-'+index" :disabled="applying" :aria-pressed="mountedSubs[index]===displayedSub" @click="applySource(index)">
                <span class="cut spacer">{{trackLabel(track,t('subtitle')+' '+(index+1))}}</span><small>{{t('sourceSubtitles')}}</small><Check v-if="mountedSubs[index]===displayedSub"/>
              </button>
              </div>
              <div class="track-actions">
                <button data-testid="find-subs" :data-tip="t('subNotice')" @click="online=true"><Search/>{{t('findSubs')}}</button>
                <button data-testid="sub-file" :aria-label="t('subFile')" @click="attach"><FilePlus2/></button>
                <button data-testid="sub-style" :aria-label="t('subStyle')" @click="styling=true"><SlidersHorizontal/></button>
                <button data-testid="playback-defaults" :aria-label="t('playbackDefaults')" @click="editingDefaults=true"><Settings/></button>
              </div>
            </TabsContent>
          </TabsRoot>
        <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
      </aside>
      </Transition>
    </div>
    <Transition name="controls">
    <footer ref="controls" v-show="!failure && (!immersive || secondsLeft>0)" :class="{reserved:immersive && secondsLeft>0}">
      <div class="row timeline">
        <time v-if="mini">{{clock(currentPosition)}}</time>
        <div class="seek-track">
        <span v-for="tick in chapterTicks" :key="tick" class="chapter-mark" :style="{left:tick}"></span>
        <span v-for="time in bookmarks" :key="'bookmark-'+time" class="bookmark-mark" :style="{left:100*time/timelineDuration+'%'}" aria-hidden="true"></span>
        <span v-if="dragStart!==undefined" class="drag-origin" :style="{left:100*dragStart/(timelineDuration||1)+'%'}"></span>
        <output v-if="previewTime!==undefined" :style="{'--position':100*previewTime/(timelineDuration||1)+'%'}">
          <span v-if="!mini && (previewPending || previewFrame)" class="preview-picture" :aria-busy="previewPending">
            <img v-if="previewFrame" data-testid="preview-frame" :src="previewFrame" alt=""/>
          </span>
          <span class="preview-caption">
            <span v-if="previewChapter" class="cut">{{previewChapter}}</span>
            <strong>{{clock(previewTime)}}</strong>
            <span v-if="previewDelta" class="delta" data-testid="drag-delta">{{previewDelta}}</span>
          </span>
        </output>
        <input type="range" :style="{'--filled':elapsed,'--buffered':buffered}" data-testid="seek" :aria-label="t('seek')" :aria-valuetext="clock(currentPosition)" min="0" step="0.1" :max="timelineDuration" :value="currentPosition"
          :disabled="!canSeek" @pointerdown.prevent="beginDrag" @pointerup="endDrag" @pointermove="hoverTime" @pointerleave="hovering=undefined"
          @pointercancel="abortDrag" @lostpointercapture="abortDrag" @input="scrubbing=value($event)" @change="seek(value($event))"/>
        </div>
        <time v-if="mini">−{{clock(timelineDuration-currentPosition)}}</time>
      </div>
      <div v-if="resumeAt" class="row prompt">
        <History/><span class="spacer">{{t('resume',{time:clock(resumeAt)})}}</span>
        <button class="accent" data-testid="resume" @click="resume(resumeAt)"><Play fill="currentColor"/>{{t('continuePlay')}}</button>
        <button class="restart" @click="resume(0)"><RotateCcw/>{{t('restart')}}</button>
      </div>
      <div class="playback">
        <div v-if="!mini" class="row sound">
          <div class="timecode">
            <time :title="chapters[activeChapter]?.title">{{clock(currentPosition)}}</time>
            <time :title="'−'+clock(timelineDuration-currentPosition)">{{clock(timelineDuration)}}</time>
          </div>
          <button data-testid="mute" :aria-label="t(state?.muted?'unmute':'mute')" :data-key="shortcuts.mute" :aria-pressed="state?.muted" @click="action('mute',!state?.muted)"><VolumeX v-if="state?.muted"/><Volume2 v-else/></button>
          <input type="range" data-testid="volume" :aria-label="t('volume')" :value="state?.volume" :style="{'--volume':(state?.volume??0)+'%'}" @input="action('volume',value($event))"/>
        </div>
        <div class="row transport">
        <button v-if="queue.length>1" :aria-label="t('prev')" :disabled="activeIndex<=0" @click="step(-1)"><SkipBack/></button>
        <button class="skip" data-testid="skip-back" :aria-label="t('earlier',{count:backStep})" data-key="←" @click="seek(currentPosition-backStep)"><RotateCcw/><span>{{backStep}}</span></button>
        <button class="toggle" data-testid="toggle" :disabled="!ready && (!recoveryTimeline || !!failure)" :aria-label="t(showPlay?'playing':'pause')" :data-key="t('spaceKey')" @click="toggle">
          <svg viewBox="0 0 40 40" fill="currentColor" aria-hidden="true">
            <path v-if="showPlay" d="M8 7.8Q8 2 13 4.8L35 17.1Q40 20 35 22.9L13 35.2Q8 38 8 32.2Z"/>
            <g v-else>
              <rect x="7" y="5" width="10" height="30" rx="3"/>
              <rect x="23" y="5" width="10" height="30" rx="3"/>
            </g>
          </svg>
        </button>
        <button class="skip" data-testid="skip-forward" :aria-label="t('later',{count:forwardStep})" data-key="→" @click="seek(currentPosition+forwardStep)"><RotateCw/><span>{{forwardStep}}</span></button>
        <button v-if="queue.length>1" data-testid="queue-next" :aria-label="t('next')" :disabled="activeIndex<0||activeIndex+1>=queue.length" @click="step(1)"><SkipForward/></button>
        </div>
        <div v-if="!mini" class="row options">
        <button ref="speedButton" class="quick-trigger" data-testid="speed" :aria-label="t('speed')" aria-haspopup="listbox" :aria-expanded="panel==='speed'" @click="showPanel('speed')">{{state?.speed??1}}×</button>
        <button v-if="item.episode" data-testid="autoplay" :aria-label="t('autoplay')" :aria-pressed="autoplay" @click="toggleAutoplay"><Repeat2/></button>
        <button ref="pictureButton" class="quick-trigger" data-testid="picture" :disabled="!ready" :aria-expanded="panel==='picture'" :aria-label="t('picturePanel')" :data-key="shortcuts.picturePanel" @click="showPanel('picture')">{{resolution}}</button>
        <button data-testid="tracks" :disabled="!ready" :aria-pressed="panel==='tracks'" :aria-label="t('trackSettings')" :data-key="shortcuts.trackSettings" @click="showPanel('tracks')"><CaptionsOff v-if="selectedSub && !state?.subEnabled"/><Captions v-else/></button>
        <button data-testid="fullscreen" :aria-label="t(full?'exitFull':'fullscreen')" :data-key="shortcuts.fullscreen" @click="fullscreen"><Minimize v-if="full"/><Maximize v-else/></button>
        </div>
      </div>
    </footer>
    </Transition>
  </main>
</template>

<style scoped>
.player .playback .options .quick-trigger { width: auto; min-width: 42px; padding-inline: 8px; border-radius: 20px; font-size: 14px; font-weight: 600 }
.player .options .quick-trigger[aria-expanded=true] { color: var(--accent); background: #ffffff14 }
.quick-menu { margin-right: max(var(--edge),var(--trigger-offset)); padding: 6px; border-radius: 16px; transform-origin: bottom center }
.quick-menu .panel-scroll { margin-right: -3px; padding-right: 3px }
.speed-panel { width: 124px }
.speed-root { display: flex; flex-direction: column; min-height: 0 }
.speed-panel .choice-entry[data-highlighted] { background: #ffffff17 }
.picture-panel { width: min(280px,calc(100% - 2 * var(--edge))) }
.picture-options :deep(button),.direct-quality { width: 100%; min-height: 39px; padding: 7px 10px; gap: 8px; border-radius: 10px; font-weight: 400; text-align: left }
.direct-quality { box-sizing: border-box }
.picture-options :deep(.spacer) { white-space: nowrap }
.picture-options :deep(.cut) { color: #fffb; max-width: 65% }
.picture-options :deep(svg) { width: 14px; height: 14px; color: #fff9 }
.quality { margin-bottom: 5px; padding-bottom: 6px; border-bottom: 1px solid var(--line) }
.quality :deep(.choice-trigger + .choice-trigger) { margin-top: 2px }
.quality :deep(.choice-trigger .cut),.direct-quality span:last-child { color: var(--accent); font-weight: 600 }
.quality :deep(.choice-trigger:disabled) { opacity: .55 }
.quality small { display: block; margin: 5px 10px 0; color: var(--muted); line-height: 1.45 }
.quality .quality-current { margin-top: 4px; font-size: 12px; font-variant-numeric: tabular-nums }
.loading-quality { width: 52px; height: 12px; border-radius: 6px; background: #ffffff24 }
@media (prefers-reduced-motion: no-preference) {
  .loading-quality { animation: quality-load .7s ease-in-out infinite alternate }
}
@keyframes quality-load { to { opacity: .35 } }
.color-adjustments { padding: 10px 10px 2px; gap: 14px; animation: step-in .18s var(--ease) }
.color-adjustments label { display: grid; grid-template-columns: 1fr auto; align-items: center }
.color-adjustments input { grid-column: 1/-1; width: 100%; margin-inline: 0 }
.color-adjustments output { color: var(--muted); font-variant-numeric: tabular-nums }
.sound-delay { gap: 3px; font-size: 13px }
.sound-delay input { width: 44px; border: 0; background: #ffffff0c; border-radius: 10px; text-align: center; padding: 6px; font-variant-numeric: tabular-nums }
.sound-delay input::-webkit-inner-spin-button { appearance: none }
</style>
