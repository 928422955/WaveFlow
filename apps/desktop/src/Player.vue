<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { LiquidGlass } from '@mizuui/liquid-glass-vue'
import { useI18n } from 'vue-i18n'
import { Channel, invoke } from '@tauri-apps/api/core'
import { open } from '@tauri-apps/plugin-dialog'
import { readPosition, saveTitle } from './history'
import { useMiniWindow } from './miniWindow'
import { previewSecond, usePreview } from './preview'
import { SeekClock } from './seek'
import { bufferRate, byteSize, streamRate, type BufferSample } from './playbackStats'
import { ListboxContent, ListboxItem, ListboxRoot, TabsRoot, TabsList, TabsTrigger, TabsIndicator, TabsContent } from 'reka-ui'
import ChoiceMenu from './ChoiceMenu.vue'
import PlayerContextMenu from './PlayerContextMenu.vue'
import PlaybackLoading from './PlaybackLoading.vue'
import WindowButtons from './WindowButtons.vue'
import type { Version } from './domain'
import { activeSegment, chapterSegments, type Chapter, type Segment } from './segments'
import { autoSubtitleCandidate, searchLanguage, subtitleIdentity, type SubtitleHit } from './subtitleSearch'
import OnlineSubtitles from './OnlineSubtitles.vue'
import { getCurrentWindow } from '@tauri-apps/api/window'
import { CloudOff, CircleAlert, RefreshCw, PictureInPicture2, ArrowUpLeft, ArrowLeft, AudioLines, Captions, CaptionsOff, Check, ChevronRight, SlidersHorizontal, ChartNoAxesColumn, FilePlus2, History, ListVideo, Maximize, Minimize, Play, Repeat2, RotateCcw, RotateCw, Search, SkipBack, SkipForward, Volume2, VolumeX, X } from 'lucide-vue-next'
import { preferredSubtitle, allowsShortcut, checkpoint, clock, languageName, trackLanguage, qualityLabel, followingEpisode, playbackKey, preferredSidecar, resolveTrack, subtitleExtensions, type CachedSubtitle, type Selection, type Snapshot, type SourceSubtitle } from './domain'

const props=defineProps<{item:Selection,queue:Selection[],dragging:boolean,intent?:'resume'|'restart'}>()
const emit=defineEmits<{close:[],change:[item:Selection],storageError:[]}>()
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
const autoSubs=ref(localStorage.getItem('autoSubs')==='on')
const matching=ref(false)
const matchStatus=ref('idle')
const skipLabels={intro:'skipIntro',recap:'skipRecap',outro:'skipOutro'}
const segments=computed(()=>[...markers.value,...chapterSegments(chapters.value).filter(segment=>!markers.value.some(entry=>entry.kind===segment.kind))])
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
const online=ref(false)
const detailed=ref(false)
const mountedSubs=ref<Record<number,number>>({})
const visibleSubs=computed(()=>{
  const mounted=new Set(Object.values(mountedSubs.value))
  return subtitles.value.filter(track=>!mounted.has(track.id))
})
const names=computed(()=>new Intl.DisplayNames([locale.value],{type:'language'}))
const serverSubs=ref<SourceSubtitle[]>([])
const checkingSource=ref(true)
const applying=ref(false)
const sourceError=ref(false)
const playbackId=ref(0)
const systemMedia=ref(false)
const syncEnabled=computed(()=>!!props.item.id && props.item.key.startsWith('video:'))
const syncBlocked=ref(false)
const menuOpen=ref(false)
const contextOpen=ref(false)
let dismissOnly=false
const nearTop=ref(false)
const tab=ref('subtitle')
const styling=ref(false)
const editingColors=ref(false)
const colorButton=ref<HTMLButtonElement>()
const colorBack=ref<HTMLButtonElement>()
const hasContents=computed(()=>syncEnabled.value || chapters.value.length>0 || props.queue.length>1)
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
const activeIndex=computed(()=>props.queue.findIndex(entry=>entry.id===props.item.id && entry.key===props.item.key))
const subtitleItem=computed(()=>{
  const queued=props.queue[activeIndex.value]
  return {...props.item,seriesName:queued?.seriesName||props.item.seriesName,seasonNumber:queued?.seasonNumber??props.item.seasonNumber}
})
const nextEpisode=computed(()=>followingEpisode(props.queue,activeIndex.value))
const autoplay=ref(localStorage.getItem('autoplay')!=='off')
const countdownMs=5000
const secondsLeft=ref(0)
let advanceAt=0
const seekClock=ref(new SeekClock())
const currentPosition=computed(()=>scrubbing.value??seekClock.value.target??(resumeAt.value||state.value?.position||0))
const activeChapter=computed(()=>{
  const next=chapters.value.findIndex(chapter=>chapter.time>currentPosition.value+0.05)
  return (next<0?chapters.value.length:next)-1
})
const nearby=computed(()=>{
  if (panel.value!=='contents') {
    return []
  }
  const filter=queueFilter.value.trim().toLocaleLowerCase()
  if (!filter) {
    const start=Math.max(0,activeIndex.value-30)
    return props.queue.slice(start,start+100).map((entry,index)=>({entry,index:index+start}))
  }
  const results=[]
  for (const [index,entry] of props.queue.entries()) {
    if (entry.name.toLocaleLowerCase().includes(filter)) {
      results.push({entry,index})
      if (results.length===100) {
        break
      }
    }
  }
  return results
})
const elapsed=computed(()=>Math.min(100,100*currentPosition.value/(state.value?.duration||1))+'%')
const buffered=computed(()=>{
  const stable=seekClock.value.target===undefined && scrubbing.value===undefined && !resumeAt.value
  const cache=stable?state.value?.cache??0:0
  return Math.min(100,100*(currentPosition.value+cache)/(state.value?.duration||1))+'%'
})
const hovering=ref<number>()
const canHide=computed(()=>{
  const snap=state.value
  return ready.value && !!snap?.loaded && !snap.paused && !snap.buffering && !snap.ended && !snap.seeking
    && !props.dragging && !menuOpen.value && !contextOpen.value && (!panel.value || panel.value==='stats') && !failure.value && !resumeAt.value && !secondsLeft.value
    && scrubbing.value===undefined && seekClock.value.target===undefined && hovering.value===undefined
})
const immersive=computed(()=>idle.value && (canHide.value || secondsLeft.value>0))
const previewTime=computed(()=>scrubbing.value??(hovering.value===undefined?undefined:hovering.value*(state.value?.duration??0)))
const previewTarget=computed(()=>mini.value?undefined:previewSecond(previewTime.value,state.value?.duration??0))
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
const audio=computed(()=>state.value?.tracks.filter(track=>track.kind==='audio')??[])
const subtitles=computed(()=>state.value?.tracks.filter(track=>track.kind==='sub')??[])
const selectedSub=computed(()=>subtitles.value.find(track=>track.selected)?.id??0)
const displayedSub=computed(()=>state.value?.subEnabled?selectedSub.value:0)
const selectedAudio=computed(()=>audio.value.find(track=>track.selected)?.id)
const device=ref('auto')
const outputs=ref<[string,string][]>([])
const deviceOptions=computed(()=>[{value:'auto',label:t('defaultDevice')},...outputs.value.map(([value,label])=>({value,label:label||value}))])
const secondaryOptions=computed(()=>[
  {value:'0',label:t('off')},
  ...subtitles.value.filter(track=>track.id!==selectedSub.value).map(track=>({value:String(track.id),label:trackLabel(track,t('subtitle')+' '+track.id)}))
])
const preferredAudio=ref(localStorage.getItem('preferredAudio')??'original')
const preferredSub=ref(localStorage.getItem('preferredSub')??searchLanguage(null,locale.value))
const languages=computed(()=>Object.entries({en:'english',ja:'japanese',ko:'korean'}).map(([value,key])=>({value,label:t(key)})))
const audioOptions=computed(()=>[{value:'original',label:t('original')},{value:'zh',label:t('chinese')},...languages.value])
const subOptions=computed(()=>[{value:'zh',label:'简体中文'},{value:'zh-Hant',label:'繁體中文'},...languages.value,{value:'off',label:t('off')}])
const aspect=ref('fit')
const aspectOptions=computed(()=>[
  {value:'fit',label:t('fitPicture')},{value:'fill',label:t('fillPicture')},
  {value:'wide',label:'16:9'},{value:'classic',label:'4:3'},{value:'cinema',label:'2.39:1'}
])
const sdr=ref(localStorage.getItem('sdr')==='true')
const adjustments=['brightness','contrast','saturation'] as const
type Adjustment=typeof adjustments[number]
const colors=ref({brightness:0,contrast:0,saturation:0})
const stereo=ref(localStorage.getItem('stereo')==='true')
const hdrOptions=computed(()=>[{value:'auto',label:t('followDisplay')},{value:'sdr',label:t('mapSdr')}])
const channelOptions=computed(()=>[{value:'auto',label:t('followSystem')},{value:'stereo',label:t('stereo')}])
const adjustmentFailed=ref(false)
let lastDiagnostic=0
let lastBuffer:BufferSample|undefined
const speeds=[0.5,0.75,1,1.25,1.5,1.75,2].map(rate=>({value:String(rate),label:rate+'×'}))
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
type Quality={resolution:string,bitrate:number}
const renditions=ref<Quality[]>([])
const rendition=ref<Quality>()
const qualityStatus=ref<'idle'|'loading'|'ready'|'unavailable'|'denied'|'switching'|'rejected'>('idle')
const qualityOptions=computed(()=>[
  {value:'direct',label:t('directQuality')},
  ...renditions.value.map(entry=>({value:profileId(entry),label:entry.resolution+' · '+(entry.bitrate/1_000_000).toFixed(1)+' Mbps'}))
])
const currentQuality=computed(()=>{
  if (rendition.value) {
    return [qualityLabel(undefined,state.value),(rendition.value.bitrate/1_000_000).toFixed(1)+' Mbps'].filter(Boolean).join(' · ')
  }
  return qualityLabel(versions.value.find(entry=>entry.active),state.value)
})
const resolution=computed(()=>{
  const {width,height}=state.value??{}
  if (!height || !width) {
    return t('quality')
  }
  const pixels=Math.max(width,height)
  if (pixels>=7680) {
    return '8K'
  }
  if (pixels>=3840) {
    return '4K'
  }
  return Math.min(width,height)+'p'
})
const versionOptions=computed(()=>versions.value.map(entry=>{
  const quality=qualityLabel(entry)
  return {value:entry.id,label:quality?quality+'  ·  '+entry.title.replace(/ · \d+p$/,''):entry.title}
}))
let switching:{position:number;paused:boolean}|undefined
const windowApi=getCurrentWindow()
let generation=0
let timer:number|undefined
let observer:ResizeObserver|undefined
let insetObserver:ResizeObserver|undefined
let lastInset=-1
let closing=false
const ready=ref(false)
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
  void action('speed',Number(rate))
}

/** 侧栏只占一份宽度，切换面板时不叠加多个独立窗口。 */
function showPanel(name:Panel) {
  online.value=false
  detailed.value=name==='stats'
  adjustmentFailed.value=false
  queueFilter.value=''
  styling.value=false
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
    case 'speed': void action('speed',Number(value)); break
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

/** 章节定位复用正常定位逻辑，暂停时选章不会强行恢复播放。 */
function jumpChapter(index:number) {
  const chapter=chapters.value[index]
  if (chapter) {
    panel.value=undefined
    void seek(chapter.time)
  }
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

/** 分辨率相同的多个码率不能合并为一个选项。 */
function profileId(entry:Quality) {
  return entry.resolution+':'+entry.bitrate
}

/** 先协商再切换，失败时不重开原片；成功后按最新播放时钟恢复。 */
async function switchQuality(id:string) {
  const choice=renditions.value.find(entry=>profileId(entry)===id)
  if (qualityStatus.value==='switching' || !ready.value || !state.value?.loaded || (!choice && id!=='direct') ||
    id===(rendition.value?profileId(rendition.value):'direct')) {
    return
  }
  if (choice) {
    const session=playbackId.value
    qualityStatus.value='switching'
    try {
      await invoke('prepare_quality',{generation:session,quality:choice})
    } catch (error) {
      if (session===playbackId.value && !closing) {
        qualityStatus.value=error==='qualityAuthorization'?'denied':'rejected'
      }
      return
    }
    if (session!==playbackId.value || closing) {
      return
    }
  }
  remember()
  void start(version.value,{position:currentPosition.value,paused:state.value.paused},choice)
}

/** 当次切换画质沿用当前播放时钟与暂停状态；正常重新打开仍以所选版本的断点为准。 */
function switchVersion(id:string) {
  if (id===version.value || !state.value?.loaded || !ready.value) {
    return
  }
  remember()
  void start(id,{position:currentPosition.value,paused:state.value.paused})
}

/** 仅保存真实播放状态，不以未知时长覆盖上次进度。 */
function remember() {
  const snap=state.value
  if (!snap?.loaded || !ready.value || snap.seeking || snap.duration<=0 || resumeAt.value || seekClock.value.target!==undefined || scrubbing.value!==undefined) {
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
    await invoke('control',{action:{type,value},generation:playbackId.value})
    if (revision!==generation) {
      return
    }
    if (rememberChoice) {
      localStorage.setItem(key,String(value))
    }
    if (state.value && typeof value==='boolean') {
      if (type==='mute') {
        state.value.muted=value
      }
      if (type==='pause') {
        state.value.paused=value
      }
      if (type==='subEnabled') {
        state.value.subEnabled=value
      }
    }
    if (['volume','scale','subPosition','speed','mute'].includes(type)) {
      localStorage.setItem(type,String(value))
    }
  } catch (error) {
    if (revision===generation && error!=='cancelled') {
      failure.value='error.playback'
    }
  }
}

/** 省去无语义的重复语言码，保留同语种的版本、字幕组及强制轨标题。 */
function trackLabel(track:SourceSubtitle,fallback:string) {
  const title=track.title.trim()
  const language=trackLanguage(track,names.value)
  if (language!==languageName(track.lang,names.value) || !title || title.toLowerCase()===track.lang.toLowerCase()) {
    return language||fallback
  }
  return title
}

/** 只在查看信息时格式化原生 OSD；分开显示源帧率、解码估计值和显示器刷新率。 */
function diagnosticRows(snap:Snapshot,signal:NonNullable<Snapshot['signal']>) {
  const rows:[string,string][]=[]
  const sample={time:lastDiagnostic,end:snap.seeking?null:signal.cacheEnd,serial:seekClock.value.serial}
  const rate=bufferRate(lastBuffer,sample)
  lastBuffer=sample
  const audioTrack=snap.tracks.find(track=>track.kind==='audio' && track.selected)
  const speedLabel=signal.network?'fetchRate':'readRate'
  const speed=signal.bytesPerSecond===null?'—':byteSize(signal.bytesPerSecond)+'/s'
  const buffered=signal.cacheSeconds===null?'—':signal.cacheSeconds.toFixed(1)+' s'
  const fill=rate===undefined?'—':rate.toFixed(1)+'×'
  if (!detailed.value) {
    const frameRate=signal.fps?Number(signal.fps.toFixed(3))+' fps':''
    const transfer=signal.transfer.toLowerCase()
    const range=['pq','hlg'].includes(transfer)?'HDR '+transfer.toUpperCase():''
    const primary=[snap.width+' × '+snap.height,frameRate,snap.codec.toUpperCase(),range].filter(Boolean).join('  ·  ')
    const sound=[audioTrack?.codec?.toUpperCase(),signal.speakers,signal.sampleRate && signal.sampleRate/1000+' kHz'].filter(Boolean).join('  ·  ')
    const timing=[snap.decoder==='no'?t('soft'):snap.decoder,t('frameLoss')+' '+(snap.decoderDropped+snap.dropped),
      snap.avsync===null?'':'A/V '+Math.round(snap.avsync*1000)+' ms'].filter(Boolean).join('  ·  ')
    const transferLine=signal.network?[t(speedLabel)+' '+speed,t('buffer')+' '+buffered,fill].join('  ·  '):''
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
  add(speedLabel,speed,signal.cacheIdle?t('cacheIdle'):'')
  if (signal.network || signal.cacheEnd!==null) {
    add('bufferSpeed',fill)
    add('buffer',buffered,signal.cacheEnd!==null && signal.cacheEnd>=0?clock(signal.cacheEnd):'')
  }
  rows.push([t('video'),''])
  add('resolution',snap.width+' × '+snap.height,snap.codec.toUpperCase())
  add('bitrate',streamRate(signal.videoBitrate))
  add('rate',signal.fps && Number(signal.fps.toFixed(3))+' fps',signal.displayHz && signal.displayHz.toFixed(2)+' Hz')
  add('fpsEstimate',signal.estimatedFps && signal.estimatedFps.toFixed(2)+' fps')
  add('signal',signal.primaries,signal.transfer,signal.pixelFormat)
  add('targetColor',signal.targetPrimaries,signal.targetTransfer)
  add('decode',snap.decoder==='no'?t('soft'):snap.decoder,snap.renderer)
  add('frameLoss',snap.decoderDropped+' / '+snap.dropped)
  if (audioTrack) {
    rows.push([t('audio'),''])
    add('audioInput',audioTrack.codec?.toUpperCase(),signal.audioChannels,signal.audioRate && signal.audioRate/1000+' kHz')
    add('bitrate',streamRate(signal.audioBitrate))
    add('output',signal.audioOutput,signal.speakers,signal.sampleRate && signal.sampleRate/1000+' kHz')
    add('sync',snap.avsync===null?'—':Math.round(snap.avsync*1000)+' ms')
  }
  for (const track of snap.tracks.filter(entry=>entry.kind==='sub' && entry.selected)) {
    add('subtitle',track.codec,languageName(track.lang,names.value))
  }
  return rows
}

/** 非必要的画面、声道和 OSD 操作失败时保留播放，不进入开片失败页。 */
async function adjust(type:Adjustment|'audioDevice'|'secondarySubtitle'|'aspect'|'sdr'|'stereo'|'audioDelay'|'diagnostics'|'previousSubtitle'|'nextSubtitle',value?:string|boolean|number|[string,string][]) {
  const revision=generation
  if (!playbackId.value || closing) {
    return false
  }
  try {
    const payload=type==='diagnostics'?{height:viewport.value?.clientHeight??720,rows:value}:value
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
      case 'audioDevice': device.value=String(value); break
      case 'aspect': aspect.value=String(value); break
      case 'audioDelay': localStorage.setItem(progressKey(type),String(value)); break
      case 'stereo': stereo.value=Boolean(value); localStorage.setItem(type,String(value)); break
      case 'sdr': sdr.value=Boolean(value); localStorage.setItem(type,String(value)); break
    }
    return true
  } catch {
    if (revision===generation) {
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
  }
}

/** 先尝试来源自带字幕，失败只影响字幕面板，不阻止播放或在线搜索。 */
async function applySource(index:number,automatic=false) {
  const revision=generation
  applying.value=true
  sourceError.value=false
  try {
    const trackId=await invoke<number>('source_subtitle_apply',{index,automatic,generation:playbackId.value})
    if (revision===generation) {
      mountedSubs.value[index]=trackId
      if (!automatic) {
        localStorage.removeItem(progressKey('assrt'))
        localStorage.removeItem(progressKey('subtitle'))
        localStorage.setItem(progressKey('sidecar'),JSON.stringify(serverSubs.value[index]))
      }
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

/** 手动加载成功后只记录服务文件标识，不保存下载链接或令牌。 */
function rememberOnline(choice:CachedSubtitle) {
  localStorage.removeItem(progressKey('sidecar'))
  localStorage.removeItem(progressKey('subtitle'))
  localStorage.setItem(progressKey('assrt'),JSON.stringify(choice))
}

/** 恢复缓存失败时仍允许内嵌及片库字幕参与自动选择。 */
async function restoreOnline(revision:number) {
  const key=progressKey('assrt')
  const raw=localStorage.getItem(key)
  if (!raw) {
    return false
  }
  try {
    const {id,index,name,provider,path}=JSON.parse(raw) as CachedSubtitle
    if (path) {
      await invoke('attach',{path,generation:playbackId.value})
      return revision===generation
    }
    await invoke('subtitle_apply',{id,index,name,provider,cachedOnly:true,generation:playbackId.value})
    return revision===generation
  } catch (error) {
    if (revision===generation && error!=='cancelled' && localStorage.getItem(key)===raw) {
      localStorage.removeItem(key)
    }
    return false
  }
}

/** 只有获得明确授权、无可用优先轨道及手选记录时才向迅雷提交片名。 */
async function matchSubtitle(revision:number,snap:Snapshot) {
  const item=subtitleItem.value
  const language=preferredSub.value
  const {query,episode}=subtitleIdentity(item)
  if (!autoSubs.value || matching.value || online.value || language==='off' || !query || !Number.isFinite(snap.duration) || snap.duration<60 ||
    localStorage.getItem('subtitleDirectory') || localStorage.getItem(progressKey('subtitle'))!==null ||
    localStorage.getItem(progressKey('assrt')) || localStorage.getItem(progressKey('sidecar')) ||
    preferredSubtitle(snap.tracks,language) || Object.keys(mountedSubs.value).length) {
    return
  }
  const session=playbackId.value
  matching.value=true
  matchStatus.value='search'
  try {
    const [,entries]=await invoke<[string,SubtitleHit[]]>('public_subtitles',{generation:session,provider:'xunlei',query,episode})
    if (revision!==generation || !matching.value || online.value || !autoSubs.value || language!==preferredSub.value) {
      return
    }
    const hits=entries.map(entry=>({...entry,provider:'xunlei' as const}))
    matchStatus.value='matching'
    let best=autoSubtitleCandidate(hits,item,language,snap.duration)
    if (!best && hits.length && syncEnabled.value) {
      matchStatus.value='alias'
      const alias=await invoke<string>('original_title',{generation:session})
      if (revision!==generation || !matching.value) {
        return
      }
      matchStatus.value='matching'
      best=autoSubtitleCandidate(hits,item,language,snap.duration,alias)
    }
    if (!best) {
      matchStatus.value='unmatched'
      return
    }
    if (revision!==generation || !matching.value || language!==preferredSub.value) {
      return
    }
    const choice:CachedSubtitle={provider:'xunlei',id:best.id,index:0,name:best.name}
    matchStatus.value='apply'
    const id=await invoke<number>('subtitle_apply',{...choice,generation:session,automatic:true})
    if (revision===generation && matching.value) {
      rememberOnline({...choice,id})
      matchStatus.value='matched'
    }
  } catch (error) {
    if (revision===generation && matching.value) {
      matchStatus.value=error==='cancelled'?'idle':matchStatus.value+'-failed'
    }
  } finally {
    if (revision===generation) {
      matching.value=false
    }
  }
}

/** 主动打开搜索、关闭联网或切换语言时使在途下载失效。 */
function cancelMatch() {
  if (!matching.value) {
    return
  }
  matching.value=false
  matchStatus.value='idle'
  void invoke('cancel_auto_subtitle',{generation:playbackId.value}).catch(()=>{})
}

/** 获取当前媒体源的同名或关联字幕，先恢复手选项，再考虑自动选择。 */
async function discover(revision:number,snap:Snapshot,saved:string|null) {
  try {
    const entries=await invoke<SourceSubtitle[]>('source_subtitles',{generation:playbackId.value})
    if (revision!==generation) {
      return
    }
    serverSubs.value=entries
    if (localStorage.getItem(progressKey('assrt'))) {
      return
    }
    const selection=localStorage.getItem(progressKey('sidecar'))
    const prior=entries.findIndex(entry=>JSON.stringify(entry)===selection)
    const index=prior>=0 && saved===null?prior:preferredSidecar(entries,saved,snap.tracks,preferredSub.value)
    if (index!==undefined) {
      await applySource(index,true)
    }
  } catch (error) {
    if (revision===generation && error!=='cancelled') {
      sourceError.value=true
    }
  } finally {
    if (revision===generation) {
      checkingSource.value=false
      if (saved===null) {
        void matchSubtitle(revision,snap)
      }
    }
  }
}

/** 手动切回内嵌轨或关闭字幕时清除外部文件偏好。 */
function chooseSubtitle(id:number) {
  localStorage.removeItem(progressKey('sidecar'))
  localStorage.removeItem(progressKey('assrt'))
  void action('subtitle',id,true)
}

/** 临时隐藏字幕时保留轨道和外部文件偏好；无选中轨时打开选择面板。 */
function toggleSubtitles() {
  if (!selectedSub.value) {
    panel.value='tracks'
    return
  }
  void action('subEnabled',!state.value?.subEnabled)
}

/** 单片延迟只保存播放器支持的范围，允许连续按键累加。 */
function adjustDelay(seconds:number) {
  if (!state.value || !Number.isFinite(seconds)) {
    return
  }
  const delay=Math.max(-60,Math.min(60,Math.round(seconds*10)/10))
  state.value.subDelay=delay
  void action('delay',delay,true)
}

/** 恢复字号与垂直位置，同时只清零当前版本的时间偏移。 */
function resetSubtitles() {
  scale.value=1
  subPosition.value=100
  adjustDelay(0)
  void action('scale',1)
  void action('subPosition',100)
}

/** 仅在真实片尾触发，重新定位、取消或切片都会清空倒计时。 */
function advance(snap:Snapshot) {
  if (!snap.ended || snap.seeking || !snap.loaded || panel.value || contextOpen.value || !nextEpisode.value || !autoplay.value || skipNext || failure.value) {
    advanceAt=0
    secondsLeft.value=0
    return
  }
  advanceAt ||= performance.now()+countdownMs
  secondsLeft.value=Math.max(0,Math.ceil((advanceAt-performance.now())/1000))
  if (secondsLeft.value===0) {
    step(1)
  }
}

/** 本地记住是否允许连续播放，不向服务器更改偏好。 */
function toggleAutoplay() {
  autoplay.value=!autoplay.value
  skipNext=false
  localStorage.setItem('autoplay',autoplay.value?'on':'off')
}

/** 只取消这次片尾倒计时，不覆盖用户的跨会话连播设置。 */
function cancelNext() {
  wake()
  skipNext=true
  secondsLeft.value=0
  advanceAt=0
}

/** 指针经过时显示目标时刻；仅在提交拖动时触发一次原生定位。 */
function hoverTime(event:PointerEvent) {
  const rect=(event.currentTarget as HTMLElement).getBoundingClientRect()
  hovering.value=Math.min(1,Math.max(0,(event.clientX-rect.left-7)/Math.max(1,rect.width-14)))
  if (pointer===event.pointerId) {
    scrubbing.value=hovering.value*(state.value?.duration??0)
  }
}

/** 捕获指针后只移动预览，保留开始位置和原暂停状态。 */
function beginDrag(event:PointerEvent) {
  if (!ready.value || !state.value?.loaded || pointer!==undefined || event.button!==0) {
    return
  }
  const input=event.currentTarget as HTMLInputElement
  input.setPointerCapture(event.pointerId)
  pointer=event.pointerId
  dragStart.value=currentPosition.value
  resumeDrag=!state.value.paused && !state.value.ended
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

/** 轮询不重叠，切片或退出后丢弃迟到快照，所有时钟数据来自 mpv。 */
async function poll(revision:number) {
  if (revision!==generation || closing) {
    return
  }
  try {
    const serial=seekClock.value.serial
    const waiting=seekClock.value.target!==undefined
    const canReport=syncEnabled.value && !syncBlocked.value && ready.value && !resumeAt.value && !waiting && scrubbing.value===undefined
    const details=panel.value==='stats' && performance.now()-lastDiagnostic>=750
    const snap=await invoke<Snapshot>('snapshot',{details,syncGeneration:canReport?playbackId.value:undefined,seeked:canReport && reportSeek})
    if (revision!==generation || closing) {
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
    }
    state.value=snap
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
      lastPosition=checkpoint(last.position,snap.duration)
      const savedSub=localStorage.getItem(progressKey('subtitle'))
      const cached=savedSub===null && await restoreOnline(revision)
      if (revision!==generation) {
        return
      }
      const subtitle=cached || localStorage.getItem(progressKey('sidecar'))?undefined:resolveTrack(snap.tracks,'sub',savedSub,preferredSub.value)
      const audioId=resolveTrack(snap.tracks,'audio',localStorage.getItem(progressKey('audio')),preferredAudio.value)
      if (subtitle!==undefined && subtitle!==selectedSub.value) {
        await action('subtitle',subtitle)
      }
      if (revision!==generation) {
        return
      }
      void discover(revision,snap,savedSub)
      if (audioId!==undefined && audioId!==selectedAudio.value) {
        await action('audio',audioId)
      }
      if (revision!==generation) {
        return
      }
      const soundOffset=Number(localStorage.getItem(progressKey('audioDelay')))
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
        const stored=localStorage.getItem(name)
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
      resumeAt.value=carry?Math.min(carry.position,Math.max(0,snap.duration-0.1)):intent==='restart'?0:lastPosition
      if ((carry || intent==='resume' || syncEnabled.value) && resumeAt.value && !failure.value) {
        ready.value=true
        await seek(resumeAt.value)
      }
      if (revision!==generation) {
        return
      }
      if (!carry?.paused && !resumeAt.value && !failure.value) {
        await action('pause',false)
      }
      if (revision!==generation) {
        return
      }
      ready.value=true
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
async function start(requested?:string,carry?:typeof switching,quality?:Quality) {
  const preparedFor=quality?playbackId.value:undefined
  switching=carry
  rendition.value=undefined
  renditions.value=[]
  qualityStatus.value='idle'
  menuOpen.value=false
  contextOpen.value=false
  dismissOnly=false
  syncBlocked.value=false
  window.clearTimeout(clickTimer)
  const revision=++generation
  const versionKey=playbackKey('version',props.item.id,props.item.key)
  const preferred=requested??props.item.version??localStorage.getItem(versionKey)
  versions.value=[]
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
  pointer=undefined
  dragStart.value=undefined
  skipNext=false
  hovering.value=undefined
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
  aspect.value='fit'
  adjustmentFailed.value=false
  panel.value=undefined
  chapters.value=[]
  failure.value=''
  resumeAt.value=0
  scrubbing.value=undefined
  try {
    await nextTick()
    await resize()
    if (revision!==generation || closing) {
      return
    }
    const [sessionId,choices,transcoding]=await invoke<[number,Version[],boolean]>('play',{id:props.item.id,key:props.item.key,version:preferred,hold:true,preparedFor})
    if (revision===generation) {
      versions.value=choices
      if (transcoding) {
        rendition.value=quality
      }
      if (version.value) {
        localStorage.setItem(versionKey,version.value)
      }
      positionRequest=carry?Promise.resolve({position:carry.position}):readPosition(props.item,version.value,choices.length>1)
      playbackId.value=sessionId
      for (const key of adjustments) {
        const saved=Number(localStorage.getItem(key))
        if (saved && Number.isInteger(saved) && Math.abs(saved)<=100 && revision===generation) {
          await adjust(key,saved)
        }
      }
      if (revision!==generation) {
        return
      }
      if (sdr.value) {
        await adjust('sdr',true)
      }
      if (stereo.value && revision===generation) {
        await adjust('stereo',true)
      }
      await poll(revision)
    }
  } catch (error) {
    if (revision===generation && error!=='cancelled') {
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

/** 结束时从头开始，有续播提示时优先响应提示。 */
async function toggle() {
  if (!ready.value || !state.value?.loaded) {
    return
  }
  if (resumeAt.value || state.value.ended) {
    await resume(resumeAt.value)
    return
  }
  await action('pause',!state.value.paused)
}

/** 将定位范围限制在当前时长内，拖动过程中只更新预览。 */
async function seek(position:number) {
  if (!ready.value || !state.value?.loaded) {
    return
  }
  resumeAt.value=0
  secondsLeft.value=0
  advanceAt=0
  const target=Math.min(state.value.duration,Math.max(0,position))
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
    wake()
  } catch {
    adjustmentFailed.value=true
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
  remember()
  closing=true
  ++generation
  window.clearTimeout(timer)
  const [, , fullscreen]=await Promise.all([
    invoke('surface',{bounds:null}),
    invoke('control',{action:{type:'stop'},generation:playbackId.value||undefined}),
    windowApi.isFullscreen()
  ])
  if (fullscreen) {
    await windowApi.setFullscreen(false)
  }
  emit('close')
}

/** 切换相邻视频，不绕回列表首尾。 */
function step(offset:number) {
  const item=props.queue[activeIndex.value+offset]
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
  const revision=generation
  try {
    await invoke('attach',{path,generation:playbackId.value})
    if (revision===generation) {
      localStorage.removeItem(progressKey('assrt'))
      localStorage.removeItem(progressKey('sidecar'))
      sourceError.value=false
    }
  } catch (error) {
    if (revision===generation && error!=='cancelled') {
      sourceError.value=true
      panel.value='tracks'
    }
  }
}

defineExpose({attachPath,remember})

/** 使用当前 Tauri 窗口切换全屏，布局变化由观察器同步。 */
async function fullscreen() {
  if (mini.value) {
    await switchMini()
    return
  }
  const next=!await windowApi.isFullscreen()
  await windowApi.setFullscreen(next)
  full.value=next
  wake()
}

/** 快捷键仅在播放器生效，输入控件保留原有键盘交互。 */
async function keydown(event:KeyboardEvent) {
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
  wake()
  if (event.key==='Escape') {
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
      online.value=false
      return
    }
    if (panel.value==='tracks' && styling.value) {
      styling.value=false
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
      void start()
    }
    return
  }
  const tag=(event.target as HTMLElement)?.tagName
  if (event.ctrlKey && !event.altKey && !event.metaKey && !event.shiftKey && allowsShortcut(tag==='BUTTON'?'BODY':tag,false) && selectedSub.value &&
      (event.code==='ArrowLeft' || event.code==='ArrowRight')) {
    event.preventDefault()
    void jumpLine(event.code==='ArrowRight')
    return
  }
  if (!allowsShortcut(tag==='BUTTON' && event.code!=='Space'?'BODY':tag,event.ctrlKey||event.altKey||event.metaKey) || !state.value?.loaded) {
    return
  }
  switch(event.code) {
    case 'Space': void toggle(); break
    case 'ArrowLeft': void seek(currentPosition.value-10); break
    case 'ArrowRight': void seek(currentPosition.value+10); break
    case 'ArrowUp': void action('volume',state.value.volume+5); break
    case 'ArrowDown': void action('volume',state.value.volume-5); break
    case 'KeyP': void switchMini(); break
    case 'KeyF': void fullscreen(); break
    case 'KeyM': void action('mute',!state.value.muted); break
    case 'KeyZ': adjustDelay(state.value.subDelay-0.1); break
    case 'KeyX': adjustDelay(state.value.subDelay+0.1); break
    case 'KeyV': toggleSubtitles(); break
    case 'KeyS': showPanel('tracks'); break
    case 'KeyQ': showPanel('picture'); break
    case 'KeyI': {
      if (panel.value==='stats' && detailed.value!==event.shiftKey) {
        detailed.value=event.shiftKey
        lastDiagnostic=-Infinity
        break
      }
      showPanel('stats')
      detailed.value=event.shiftKey
      break
    }
    case 'Period': void action('frameForward'); break
    case 'Comma': void action('frameBack'); break
    case 'PageDown': jumpChapter(activeChapter.value+1); break
    case 'PageUp': jumpChapter(Math.max(0,activeChapter.value-1)); break
    case 'BracketLeft': void action('speed',Math.max(0.5,state.value.speed-0.25)); break
    case 'BracketRight': void action('speed',Math.min(2,state.value.speed+0.25)); break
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

watch([playbackId,ready,()=>!!state.value?.paused || !!state.value?.ended,activeIndex,()=>props.queue.length],([session,loaded,paused,index,count])=>{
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
  if (!loaded || !session || !syncEnabled.value) {
    return
  }
  let current=true
  onCleanup(()=>{current=false})
  void invoke<Segment[]>('media_segments',{generation:session,community:allowed}).then(result=>{
    if (current) {
      markers.value=result
    }
  }).catch(()=>{})
})
watch(community,enabled=>localStorage.setItem('introdb',enabled?'on':'off'))
watch(autoSubs,enabled=>{
  localStorage.setItem('autoSubs',enabled?'on':'off')
  if (!enabled) {
    cancelMatch()
    return
  }
  if (ready.value && state.value && !checkingSource.value) {
    void matchSubtitle(generation,state.value)
  }
})
watch([online,preferredSub],cancelMatch)
watch([panel,tab,playbackId],([visible,selected,session],_,onCleanup)=>{
  if (visible!=='tracks' || selected!=='audio' || !session) {
    return
  }
  let current=true
  onCleanup(()=>{current=false})
  void invoke<[string,[string,string][]]>('audio_devices',{generation:session}).then(([value,list])=>{
    if (!current) {
      return
    }
    outputs.value=list
    device.value=list.some(([name])=>name===value)?value:'auto'
  }).catch(()=>{
    if (current) {
      outputs.value=[]
    }
  })
})
watch(panel,current=>{
  if (current==='speed' || current==='picture') {
    alignQuickMenu()
  }
  if (current==='speed') {
    quickMenu.value?.querySelector<HTMLElement>('[role=listbox]')?.focus({preventScroll:true})
  }
},{flush:'post'})
watch(panel,async current=>{
  const session=playbackId.value
  if (current!=='picture' || !session || !syncEnabled.value || !['idle','unavailable'].includes(qualityStatus.value)) {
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
      qualityStatus.value=error==='qualityAuthorization'?'denied':'unavailable'
    }
  }
})
watch(panel,(current,previous)=>{
  lastDiagnostic=-Infinity
  lastBuffer=undefined
  if (current!=='tracks') {
    online.value=false
  }
  if (previous==='stats' && playbackId.value) {
    void adjust('diagnostics',[])
  }
})
watch([panel,tab,styling,online,displayedSub,selectedAudio],()=>{
  if (panel.value==='tracks' && !online.value && !styling.value) {
    revealSelection()
  }
},{flush:'post'})
watch(()=>props.item,()=>start())
watch(canHide,()=>{
  if (!secondsLeft.value) {
    wake()
  }
})
watch([ready,immersive],syncInset,{flush:'post'})
watch(preferredAudio,language=>localStorage.setItem('preferredAudio',language))
watch(preferredSub,language=>localStorage.setItem('preferredSub',language))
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
  <main class="player" :class="{mini}" data-testid="player" :data-mini="mini" :data-system-media="systemMedia" :data-sub-match="matchStatus" :data-loaded="state?.loaded" :data-paused="state?.paused" :data-fullscreen="full" :data-immersive="immersive" @pointermove="pointerWake" @pointerdown="pointerWake" @focusout="!idle && wake()">
    <Transition name="controls">
    <header v-show="!immersive && (panel!=='tracks' && panel!=='picture' && !online || nearTop || !!failure)" class="row">
      <div class="row now-playing">
      <button data-testid="back" :aria-label="t('back')" @click="leave"><ArrowLeft/></button>
      <strong class="cut" data-tauri-drag-region>{{title}}</strong>
      </div>
      <div class="spacer drag-space" data-tauri-drag-region></div>
      <small v-if="dragging">{{t('dropSubtitle')}}</small>
      <small v-if="state?.syncFailed || syncBlocked" data-testid="sync-failed" role="status">{{t('syncFailed')}}</small>
      <div v-if="!failure" class="row player-tools">
      <button data-testid="mini-window" :disabled="changing || !ready" :data-tip="miniLabel+' · P'" :aria-label="miniLabel" @click="switchMini"><ArrowUpLeft v-if="mini"/><PictureInPicture2 v-else/></button>
      <button v-if="!mini && hasContents" data-testid="contents" :aria-label="t('contents')" :aria-pressed="panel==='contents'" @click="showPanel('contents')"><ListVideo/></button>
      <button v-if="!mini" data-testid="stats" :aria-label="t('stats')" :data-tip="t('stats')+' · I / ⇧ I'" :aria-pressed="panel==='stats'" @click="showPanel('stats')"><ChartNoAxesColumn/></button>
      </div>
      <WindowButtons v-if="!full && !mini"/>
    </header>
    </Transition>
    <div class="stage">
      <PlayerContextMenu :open="contextOpen" :ready="ready" :paused="!!state?.paused || !!state?.ended" :muted="!!state?.muted"
        :full="full" :has-contents="hasContents" :options="contextOpen?contextOptions:undefined"
        @update:open="setContext" @toggle="toggle" @fullscreen="fullscreen" @mute="action('mute',!state?.muted)"
        @leave="leave" @panel="contextPanel" @select="selectContext">
        <div ref="viewport" class="viewport" data-testid="surface" @pointerdown="surfaceDown" @click="surfaceClick" @wheel.prevent="wheelVolume"></div>
      </PlayerContextMenu>
      <PlaybackLoading :pending="waitingForFrame"/>
      <Transition name="controls">
        <section v-if="failure" class="playback-issue" data-testid="playback-issue" role="alert">
          <CloudOff v-if="networkFailure"/><CircleAlert v-else/>
          <h2>{{networkFailure?t('streamOffline'):t(failure)}}</h2>
          <p v-if="networkFailure && !mini">{{t('streamOfflineHelp')}}</p>
          <div class="row">
            <button class="primary" @click="start()"><RefreshCw/>{{t('retry')}}</button>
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
        <button v-if="skip && !mini" :key="skip.kind" class="skip-segment" data-testid="skip-segment" :title="skip.community?'IntroDB':undefined" @click="seek(skip.end)">
          <SkipForward/>{{t(skipLabels[skip.kind])}}
        </button>
      </Transition>
      <Transition name="sheet">
      <aside v-if="panel==='contents'" class="track-panel contents" data-testid="contents-panel">
        <div class="panel-head">
          <strong class="spacer">{{t('contents')}}</strong>
          <button :aria-label="t('close')" @click="panel=undefined"><X/></button>
        </div>
        <input v-if="activeIndex>=0 && queue.length>12" type="search" v-model="queueFilter" :placeholder="t('search')"/>
        <div class="track-scroll">
          <template v-if="activeIndex>=0 && queue.length>1">
            <button v-for="{entry,index} in nearby" :key="entry.key" data-testid="queue-entry" :aria-pressed="index===activeIndex" @click="index!==activeIndex && step(index-activeIndex)">
              <span class="cut">{{entry.name}}</span>
            </button>
          </template>
          <small v-if="chapters.length">{{t('chapters')}}</small>
          <button v-for="(chapter,index) in chapters" :key="index" data-testid="chapter" :aria-pressed="index===activeChapter" @click="jumpChapter(index)">
            <time>{{clock(chapter.time)}}</time><span class="cut">{{chapter.title||t('chapter',{number:index+1})}}</span>
          </button>
          <label v-if="syncEnabled" class="row playback-switch">
            <span class="spacer">{{t('communityMarkers')}}<small>{{t('communityNotice')}}</small></span>
            <input v-model="community" type="checkbox" role="switch" data-testid="community-markers"/>
          </label>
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
        <div v-if="editingColors" class="panel-head">
          <button ref="colorBack" data-testid="color-back" :aria-label="t('goBack')" @click="showColors(false)"><ArrowLeft/></button>
          <strong class="spacer">{{t('colorSettings')}}</strong>
          <button v-if="adjustments.some(key=>colors[key])" data-testid="reset-picture" :aria-label="t('resetPicture')" @click="resetPicture"><RotateCcw/></button>
        </div>
        <div v-if="editingColors" class="panel-scroll style-pane color-adjustments">
          <label v-for="key in adjustments" :key="key">
            <span>{{t(key)}}</span><output>{{colors[key]}}</output>
            <input type="range" :data-testid="key" min="-100" max="100" :value="colors[key]" :style="{'--fill':(100+colors[key])/2+'%'}" @input="adjust(key,value($event))"/>
          </label>
          <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
        </div>
        <div v-else class="panel-scroll picture-options">
          <div class="quality">
            <ChoiceMenu v-if="renditions.length || rendition" test-id="quality" :options="qualityOptions" :model-value="rendition?profileId(rendition):'direct'" :label="t('quality')+' · '+t('bitrate')" @update:model-value="switchQuality" @opened="menuOpen=$event">
              <span class="spacer">{{t('quality')}}</span>
            </ChoiceMenu>
            <div v-else class="row direct-quality" :data-tip="qualityStatus==='unavailable'?t('qualityUnavailable'):undefined">
              <span class="spacer">{{t('quality')}}</span><span>{{t('directQuality')}}</span>
            </div>
            <small data-testid="quality-current">{{currentQuality}}</small>
            <small v-if="qualityStatus==='denied'" role="status" data-testid="quality-denied">{{t('qualityDenied')}}</small>
            <small v-if="qualityStatus==='rejected'" role="status" data-testid="quality-rejected">{{t('qualityRejected')}}</small>
            <small v-if="qualityStatus==='switching'" role="status">{{t('loading')}}</small>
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
          <button ref="colorButton" data-testid="picture-colors" @click="showColors(true)">
            <span class="spacer">{{t('colorSettings')}}</span><ChevronRight/>
          </button>
          <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
        </div>
        </template>
      </aside>
      </Transition>
      <Transition name="sheet">
      <aside v-if="panel==='tracks'" class="track-panel" :class="{'online-panel':online}" data-testid="track-panel">
        <Transition name="swap" mode="out-in" @after-enter="revealSelection">
          <OnlineSubtitles v-if="online && playbackId && state?.loaded" :key="playbackId" :generation="playbackId" :item="subtitleItem" :duration="state.duration" :preferred="preferredSub" @back="online=false" @close="panel=undefined" @applied="rememberOnline"/>
          <div v-else-if="styling" class="track-root">
            <div class="panel-head">
              <button data-testid="style-back" :aria-label="t('goBack')" @click="styling=false"><ArrowLeft/></button>
              <strong class="spacer">{{t('subStyle')}}</strong>
              <button :aria-label="t('close')" @click="panel=undefined"><X/></button>
            </div>
            <div class="style-pane panel-scroll">
              <div class="row">
                <label class="spacer" for="offset">{{t('delay')}}</label>
                <button data-testid="delay-minus" :aria-label="t('earlierSub')" @click="adjustDelay((state?.subDelay??0)-0.1)">−</button>
                <input id="offset" data-testid="delay" type="number" min="-60" max="60" step="0.1" :value="state?.subDelay" @change="adjustDelay(value($event))"/>
                <button data-testid="delay-plus" :aria-label="t('laterSub')" @click="adjustDelay((state?.subDelay??0)+0.1)">+</button>
              </div>
              <div v-if="selectedSub" class="row line-jump">
                <button data-testid="previous-line" @click="jumpLine(false)"><SkipBack/>{{t('previousLine')}}</button>
                <button data-testid="next-line" @click="jumpLine(true)">{{t('nextLine')}}<SkipForward/></button>
              </div>
              <label class="row">{{t('scale')}}<input data-testid="sub-scale" type="range" min="0.5" max="2.5" step="0.1" :style="{'--fill':(scale-0.5)*50+'%'}" v-model.number="scale" @change="action('scale',value($event))"/>{{scale.toFixed(1)}}×</label>
              <label class="row">{{t('subPosition')}}<input data-testid="sub-position" type="range" min="0" max="100" :style="{'--fill':subPosition+'%'}" v-model.number="subPosition" @change="action('subPosition',value($event))"/>{{subPosition}}%</label>
              <button data-testid="sub-reset" @click="resetSubtitles"><RotateCcw/>{{t('resetSub')}}</button>
              <div v-if="displayedSub && secondaryOptions.length>1" class="row">
                <small class="spacer">{{t('secondSub')}}</small>
                <ChoiceMenu test-id="secondary-sub" :label="t('secondSub')" :model-value="String(state?.secondarySubtitle||0)" :options="secondaryOptions" @opened="menuOpen=$event" @update:model-value="adjust('secondarySubtitle',Number($event))"/>
              </div>
              <label class="row playback-switch">
                <span class="spacer">{{t('autoSubs')}}<small>{{t('autoSubsNotice')}}</small></span>
                <input v-model="autoSubs" data-testid="auto-subs" type="checkbox" role="switch"/>
              </label>
              <div class="row"><small class="spacer">{{t('preferredSub')}}</small><ChoiceMenu v-model="preferredSub" test-id="preferred-sub" :options="subOptions" :label="t('preferredSub')"/></div>
            </div>
          </div>
          <TabsRoot v-else v-model="tab" class="track-root">
            <div class="panel-head">
              <TabsList class="track-tabs" :aria-label="t('trackSettings')">
                <TabsIndicator class="indicator">
                  <LiquidGlass class="lens" :radius="11" :depth="8" :strength="6" :resolution="160" :specular=".4" :shadow="false"/>
                </TabsIndicator>
                <TabsTrigger value="audio" data-testid="audio-tab"><AudioLines/>{{t('audio')}}</TabsTrigger>
                <TabsTrigger value="subtitle" data-testid="subtitle-tab"><Captions/>{{t('subtitle')}}</TabsTrigger>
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
              </div>
              <div class="row"><small class="spacer">{{t('preferredAudio')}}</small><ChoiceMenu v-model="preferredAudio" test-id="preferred-audio" :options="audioOptions" :label="t('preferredAudio')"/></div>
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
              <button v-for="track in visibleSubs" :key="track.id" :data-testid="'subtitle-'+track.id" :aria-pressed="displayedSub===track.id" @click="chooseSubtitle(track.id)">
                <span class="cut spacer">{{trackLabel(track,t('subtitle')+' '+track.id)}}</span><small v-if="track.title && trackLanguage(track,names)!==trackLabel(track,'')">{{trackLanguage(track,names)}}</small><Check v-if="displayedSub===track.id"/>
              </button>
              <small v-if="matching">{{t('matchingSubs')}}</small>
              <small v-if="checkingSource">{{t('loading')}}</small>
              <small v-if="sourceError">{{t('subtitleUnavailable')}}</small>
              <button v-for="(track,index) in serverSubs" :key="'source:'+index" :data-testid="'server-subs-'+index" :disabled="applying" :aria-pressed="mountedSubs[index]===displayedSub" @click="applySource(index)">
                <span class="cut spacer">{{trackLabel(track,t('subtitle')+' '+(index+1))}}</span><small>{{t('sourceSubtitles')}}</small><Check v-if="mountedSubs[index]===displayedSub"/>
              </button>
              </div>
              <div class="track-actions">
                <button data-testid="find-subs" :title="t('subNotice')" @click="online=true"><Search/><span class="spacer">{{t('findSubs')}}</span><ChevronRight/></button>
                <button @click="attach"><FilePlus2/>{{t('subFile')}}</button>
                <button data-testid="sub-style" @click="styling=true"><SlidersHorizontal/><span class="spacer">{{t('subStyle')}}</span><ChevronRight/></button>
              </div>
            </TabsContent>
          </TabsRoot>
        </Transition>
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
        <span v-if="dragStart!==undefined" class="drag-origin" :style="{left:100*dragStart/(state?.duration||1)+'%'}"></span>
        <output v-if="previewTime!==undefined" :style="{'--position':100*previewTime/(state?.duration||1)+'%'}">
          <span v-if="!mini && (previewPending || previewFrame)" class="preview-picture" :aria-busy="previewPending">
            <img v-if="previewFrame" data-testid="preview-frame" :src="previewFrame" alt=""/>
          </span>
          <span class="preview-caption">
            <span v-if="previewChapter" class="cut">{{previewChapter}}</span>
            <strong>{{clock(previewTime)}}</strong>
            <span v-if="previewDelta" class="delta" data-testid="drag-delta">{{previewDelta}}</span>
          </span>
        </output>
        <input type="range" :style="{'--filled':elapsed,'--buffered':buffered}" data-testid="seek" :aria-label="t('seek')" :aria-valuetext="clock(currentPosition)" min="0" step="0.1" :max="state?.duration||0" :value="currentPosition"
          :disabled="!ready" @pointerdown.prevent="beginDrag" @pointerup="endDrag" @pointermove="hoverTime" @pointerleave="hovering=undefined"
          @pointercancel="abortDrag" @lostpointercapture="abortDrag" @input="scrubbing=value($event)" @change="seek(value($event))"/>
        </div>
        <time v-if="mini">−{{clock((state?.duration??0)-currentPosition)}}</time>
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
            <time :title="'−'+clock((state?.duration??0)-currentPosition)">{{clock(state?.duration??0)}}</time>
          </div>
          <button data-testid="mute" :aria-label="t(state?.muted?'unmute':'mute')" data-key="M" :aria-pressed="state?.muted" @click="action('mute',!state?.muted)"><VolumeX v-if="state?.muted"/><Volume2 v-else/></button>
          <input type="range" data-testid="volume" :aria-label="t('volume')" :value="state?.volume" :style="{'--volume':(state?.volume??0)+'%'}" @input="action('volume',value($event))"/>
        </div>
        <div class="row transport">
        <button v-if="queue.length>1" :aria-label="t('prev')" :disabled="activeIndex<=0" @click="step(-1)"><SkipBack/></button>
        <button class="skip" :aria-label="t('earlier')" data-key="←" @click="seek(currentPosition-10)"><RotateCcw/><span>10</span></button>
        <button class="toggle" data-testid="toggle" :disabled="!ready" :aria-label="t(state?.paused||state?.ended?'playing':'pause')" :data-key="t('spaceKey')" @click="toggle">
          <svg viewBox="0 0 40 40" fill="currentColor" aria-hidden="true">
            <path v-if="state?.paused||state?.ended" d="M8 7.8Q8 2 13 4.8L35 17.1Q40 20 35 22.9L13 35.2Q8 38 8 32.2Z"/>
            <g v-else>
              <rect x="7" y="5" width="10" height="30" rx="3"/>
              <rect x="23" y="5" width="10" height="30" rx="3"/>
            </g>
          </svg>
        </button>
        <button class="skip" :aria-label="t('later')" data-key="→" @click="seek(currentPosition+10)"><RotateCw/><span>10</span></button>
        <button v-if="queue.length>1" :aria-label="t('next')" :disabled="activeIndex<0||activeIndex+1>=queue.length" @click="step(1)"><SkipForward/></button>
        </div>
        <div v-if="!mini" class="row options">
        <button ref="speedButton" class="quick-trigger" data-testid="speed" :aria-label="t('speed')" aria-haspopup="listbox" :aria-expanded="panel==='speed'" @click="showPanel('speed')">{{state?.speed??1}}×</button>
        <button v-if="item.episode" data-testid="autoplay" :aria-label="t('autoplay')" :aria-pressed="autoplay" @click="toggleAutoplay"><Repeat2/></button>
        <button ref="pictureButton" class="quick-trigger" data-testid="picture" :disabled="!ready" :aria-expanded="panel==='picture'" :aria-label="t('picturePanel')" data-key="Q" @click="showPanel('picture')">{{resolution}}</button>
        <button data-testid="tracks" :disabled="!ready" :aria-pressed="panel==='tracks'" :aria-label="t('trackSettings')" data-key="S" @click="showPanel('tracks')"><CaptionsOff v-if="selectedSub && !state?.subEnabled"/><Captions v-else/></button>
        <button data-testid="fullscreen" :aria-label="t(full?'exitFull':'fullscreen')" data-key="F" @click="fullscreen"><Minimize v-if="full"/><Maximize v-else/></button>
        </div>
      </div>
      <small v-if="panel==='stats' && adjustmentFailed" role="status">{{t('adjustError')}}</small>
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
.picture-panel { width: min(264px,calc(100% - 2 * var(--edge))) }
.picture-options :deep(button),.direct-quality { width: 100%; min-height: 39px; padding: 7px 10px; gap: 8px; border-radius: 10px; font-weight: 400; text-align: left }
.picture-options :deep(.spacer) { white-space: nowrap }
.picture-options :deep(.cut) { color: #fffb; max-width: 65% }
.picture-options :deep(svg) { width: 14px; height: 14px; color: #fff9 }
.quality { margin-bottom: 5px; padding-bottom: 8px; border-bottom: 1px solid var(--line) }
.quality :deep(.cut),.direct-quality span:last-child { color: var(--accent) }
.direct-quality { box-sizing: border-box }
.quality small { display: block; margin: -2px 10px 3px; color: var(--muted); font-variant-numeric: tabular-nums }
.color-adjustments { padding: 10px 10px 2px; gap: 14px; animation: step-in .18s var(--ease) }
.color-adjustments label { display: grid; grid-template-columns: 1fr auto; align-items: center }
.color-adjustments input { grid-column: 1/-1; width: 100%; margin-inline: 0 }
.color-adjustments output { color: var(--muted); font-variant-numeric: tabular-nums }
.sound-delay { gap: 3px; font-size: 13px }
.sound-delay input { width: 44px; border: 0; background: #ffffff0c; border-radius: 10px; text-align: center; padding: 6px; font-variant-numeric: tabular-nums }
.sound-delay input::-webkit-inner-spin-button { appearance: none }
.line-jump button { flex: 1; font-size: 13px; background: #ffffff0c }
.line-jump svg { width: 15px; height: 15px }
</style>
