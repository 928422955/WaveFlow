import { nextTick } from 'vue'
import { readPosition, resumeDetails } from '@/shared/media/history'
import { bufferLimit } from '@/features/settings/model/settings'
import { StreamRecovery } from '../model/recovery'
import { restoreAudio } from '../model/preferences'
import { qualityName, qualityRate, type Quality } from '../model/quality'
import { customIntro } from '../model/segments'
import { MonitorPlay } from 'lucide-vue-next'
import { checkpoint, playbackKey, resolveTrack, secondaryTrack, savedSubtitle } from '@/shared/media/domain'
import type { PlaybackState } from './usePlaybackState'
import type { usePlaybackCommands } from './usePlaybackCommands'
import { playbackRequest } from '../services/playback'
import type { PlaybackCarry, PlaybackCallbacks } from '../model/session'
import { nearEnd, snapshotInterval } from '../model/polling'
import { mergeSnapshot } from '../model/snapshot'

/** 启动媒体并串行轮询，忽略已关闭或被替换的会话。 */
export function usePlaybackStream(model:PlaybackState,commands:ReturnType<typeof usePlaybackCommands>,
  callbacks:Pick<PlaybackCallbacks,'wake'|'remember'|'resize'|'submitControl'|'action'|'adjust'|'restoreOnline'|'discover'|'reconnect'|'seek'|'fullscreen'>) {
  const {wake,remember,resize,submitControl,action,adjust,restoreOnline,discover,reconnect,
    seek,fullscreen}=callbacks
  const {
    runtime,props,t,te,state,publish,resetSnapshot,failure,panel,chapters,notice,undoIntro,matching,
    matchStatus,localIntro,mountedSubs,externalSubs,serverSubs,checkingSource,applying,sourceError,playbackId,
    syncEnabled,syncBlocked,menuOpen,contextOpen,loopStart,loopEnd,capturing,captureNotice,versions,version,
    mediaFps,resumeAt,scrubbing,subPreset,seekClock,recoveryTimeline,switching,timelineDuration,currentPosition,ready,resetDrag,audio,
    selectedSub,selectedAudio,resetScope,profileKey,preferredAudio,preferredSub,hasFileAudio,preferredSpeed,
    aspect,sdr,sdrTransfer,adjustments,adjustmentFailed,diagnosticsDue,
    resetDiagnostics,diagnosticRows,renditions,rendition,qualityStatus,advance,resetAdvance,
    progressKey,immersive,detached
  }=model
  let disc=false
  let retryMain=false
  let earlyDetails:ReturnType<typeof resumeDetails>|undefined
  let startupDeadline=0

  /** 版本确定后再选取断点，避免原盘加载时读取错误播放列表的记录。 */
  function applyVersions(choices:typeof versions.value) {
    versions.value=choices
    resetScope()
    if (version.value) {
      localStorage.setItem(playbackKey('version',props.item.id,props.item.key),version.value)
    }
    positionRequest=readPosition(props.item,version.value,choices.length>1,props.account,!!recoveryTimeline.value,earlyDetails)
    earlyDetails=undefined
  }

  /** 轮询不重叠，切片或退出后丢弃迟到快照，所有时钟数据来自 mpv。 */
  async function poll(revision:number) {
    runtime.timer=undefined
    if (revision!==runtime.generation || runtime.closing) {
      return
    }
    try {
      const serial=seekClock.value.serial
      const controlSerial=commands.capture()
      const waiting=seekClock.value.target!==undefined
      const canReport=syncEnabled.value && !syncBlocked.value && ready.value && !resumeAt.value && !waiting && scrubbing.value===undefined
      const details=panel.value==='stats' && diagnosticsDue()
      const targetReady=ready.value && !resumeAt.value && !waiting?playbackId.value:undefined
      const reply=await playbackRequest('snapshot',{opening:!ready.value,details,targetReady,displayInfo:details && panel.value==='stats',syncGeneration:canReport?playbackId.value:undefined,seeked:canReport && runtime.reportSeek,baseRevision:state.value?.revision})
      const snap=mergeSnapshot(state.value,reply)
      if (revision!==runtime.generation || runtime.closing) {
        return
      }
      if (serial!==seekClock.value.serial) {
        runtime.timer=window.setTimeout(()=>poll(revision),50)
        return
      }
      commands.reconcile(controlSerial,snap,state.value)
      if (targetReady && snap.frameReady && !snap.seeking && !snap.buffering && (snap.position>0 || snap.paused)) {
        startupDeadline=0
      }
      if (snap.staleOpening) {
        const carry=ready.value?{position:currentPosition.value,paused:!!state.value?.paused}:switching.value
        void start(version.value,carry)
        return
      }
      const observedAt=performance.now()
      const interrupted=snap.network && snap.ended && snap.position+3<snap.duration
      const accepted=!snap.failed && !interrupted && seekClock.value.accept(serial,snap,observedAt)
      const lostSeek=waiting && snap.network && !accepted && (snap.failed || interrupted || seekClock.value.needsRecovery(observedAt))
      if (!rendition.value && (lostSeek || !waiting && (ready.value || recoveryTimeline.value && snap.failed) && !resumeAt.value &&
        scrubbing.value===undefined && runtime.recovery.observe(snap,observedAt))) {
        reconnect(revision)
        return
      }
      if (snap.failed || lostSeek || interrupted) {
        if (retryMain && !ready.value) {
          retryMain=false
          void start('')
          return
        }
        if (rendition.value) {
          const carry=switching.value??{position:currentPosition.value,paused:!!state.value?.paused,qualityId:'direct',subHidden:!state.value?.subEnabled}
          void start(version.value,carry)
          qualityStatus.value='unavailable'
          return
        }
        failure.value='error.playback'
        return
      }
      if (!accepted) {
        runtime.timer=window.setTimeout(()=>poll(revision),50)
        return
      }
      if (canReport && !snap.seeking && !snap.buffering) {
        runtime.reportSeek=false
      }
      if (waiting) {
        runtime.reportSeek=true
        if (!rendition.value && !snap.ended && scrubbing.value===undefined) {
          runtime.recovery.observe(snap,observedAt,true)
        }
      }
      publish(snap)
      if (snap.signal && panel.value==='stats') {
        void adjust('diagnostics',diagnosticRows(snap,snap.signal))
      }
      if (scrubbing.value===undefined) {
        advance(snap)
      }
      if (snap.fullscreenRequest) {
        await fullscreen()
      }
      if (snap.cursor && snap.cursor.join(':')!==runtime.lastCursor) {
        runtime.lastCursor=snap.cursor.join(':')
        wake()
      }
      if (snap.loaded && !ready.value) {
        if (disc) {
          const playlists=await playbackRequest('disc_playlists',{generation:playbackId.value})
          if (revision!==runtime.generation || runtime.closing) {
            return
          }
          applyVersions(playlists)
        }
        mediaFps.value=snap.sourceFps??snap.signal?.fps
        localIntro.value=customIntro(localStorage.getItem(progressKey('intro')),snap.duration)
        void playbackRequest('chapters',{generation:playbackId.value}).then(entries=>{
          if (revision===runtime.generation) {
            chapters.value=entries
          }
        }).catch(()=>{})
        const last=await positionRequest
        if (revision!==runtime.generation) {
          return
        }
        syncBlocked.value=!!last.unavailable
        if (syncBlocked.value && syncEnabled.value && playbackId.value) {
          void playbackRequest('retire_progress',{generation:playbackId.value,resumeUnavailable:true}).catch(()=>{})
        }
        runtime.lastPosition=checkpoint(last.position,snap.duration)
        const savedSub=localStorage.getItem(progressKey('subtitle'))
        const originalSub=selectedSub.value
        const fileSub=savedSub!=='0'?await restoreOnline(revision,'secondaryFile'):undefined
        if (revision!==runtime.generation) {
          return
        }
        const cached=savedSub===null && await restoreOnline(revision)
        if (revision!==runtime.generation) {
          return
        }
        const subtitle=cached || localStorage.getItem(progressKey('sidecar'))?undefined:
          rendition.value?savedSubtitle(snap.tracks,savedSub,true):
          resolveTrack(snap.tracks,'sub',savedSub,preferredSub.value)
        const profile=profileKey.value?localStorage.getItem(profileKey.value):null
        const previous=switching.value?.audio && !hasFileAudio()?switching.value.audio:undefined
        const audioId=rendition.value?undefined:resolveTrack(snap.tracks,'audio',localStorage.getItem(progressKey('audio')),preferredAudio.value,profile,previous)
        const primary=cached || (subtitle??originalSub)
        if (!cached && (fileSub || subtitle!==undefined && subtitle!==originalSub)) {
          await action('subtitle',primary)
        }
        if (revision!==runtime.generation) {
          return
        }
        const secondary=fileSub??secondaryTrack(snap.tracks,localStorage.getItem(progressKey('secondarySubtitle')),primary)
        if (primary && secondary && primary!==secondary) {
          await adjust('secondarySubtitle',secondary)
          if (revision!==runtime.generation) {
            return
          }
        }
        const discovered=discover(revision,snap,savedSub,primary?undefined:secondary)
        if (switching.value?.subHidden) {
          await discovered
          if (revision!==runtime.generation) {
            return
          }
          await action('subEnabled',false)
          if (revision!==runtime.generation) {
            return
          }
        }
        const session=playbackId.value
        await restoreAudio(audioId,selectedAudio.value,async value=>{
          if (revision===runtime.generation && !runtime.closing) {
            await playbackRequest('control',{action:{type:'audio',value},generation:session})
          }
        })
        if (revision!==runtime.generation) {
          return
        }
        if (localStorage.getItem('subPreset')!==null) {
          await adjust('subPreset',subPreset.value)
          if (revision!==runtime.generation) {
            return
          }
        }
        const delay=Number(localStorage.getItem(progressKey('delay')))
        if (delay) {
          await action('delay',delay)
        }
        if (revision===runtime.generation && localStorage.getItem('mute')==='true') {
          await action('mute',true)
        }
        if (revision!==runtime.generation || runtime.closing) {
          return
        }
        await Promise.all(['volume','speed','scale','subPosition'].map(async name=>{
          const stored=name==='speed'?preferredSpeed():localStorage.getItem(name)
          if (stored!==null) {
            await action(name,Number(stored))
          }
        }))
        if (revision!==runtime.generation) {
          return
        }
        if (audio.value.length) {
          await commands.restoreOutput()
          if (revision!==runtime.generation || runtime.closing) {
            return
          }
        }
        await commands.files.restore()
        if (revision!==runtime.generation || runtime.closing) {
          return
        }
        const intent=initialIntent
        initialIntent=undefined
        const carry=switching.value
        switching.value=undefined
        const target=recoveryTimeline.value?.resolve(last.position,last.remoteUpdated)??(disc?undefined:carry?.position)
        const stayPaused=recoveryTimeline.value?.paused??carry?.paused
        recoveryTimeline.value=undefined
        resumeAt.value=target!==undefined?Math.min(target,Math.max(0,snap.duration-0.1)):intent==='restart'?0:runtime.lastPosition
        if ((carry || intent==='resume' || syncEnabled.value) && resumeAt.value && !failure.value) {
          ready.value=true
          await seek(resumeAt.value)
        }
        if (revision!==runtime.generation) {
          return
        }
        if (!stayPaused && !resumeAt.value && !failure.value) {
          await action('pause',false)
        }
        if (revision!==runtime.generation) {
          return
        }
        ready.value=true
        if (carry?.qualityId && !failure.value && !runtime.closing) {
          const current=rendition.value
          const label=current?qualityName(current)+' · '+qualityRate(current):t(carry.qualityId==='direct'?'directQuality':'notice.restored')
          notice.value?.show(MonitorPlay,t('quality'),label)
        }
      }
      if (snap.loaded && (snap.ended || waiting || (!snap.paused && performance.now()>=runtime.nextSave))) {
        runtime.nextSave=performance.now()+3000
        remember()
      }
      if (revision===runtime.generation && !runtime.closing) {
        runtime.timer=window.setTimeout(()=>poll(revision),snapshotInterval({
          loaded:snap.loaded,
          opening:performance.now()<startupDeadline && !resumeAt.value,
          waiting:waiting || seekClock.value.target!==undefined,
          hidden:immersive.value || detached.value,
          nearEnd:nearEnd(snap)
        }))
      }
    } catch {
      if (revision===runtime.generation) {
        failure.value='error.playback'
      }
    }
  }

  /** 控制栏重新出现时立即取一次最新状态，避免沿用降频期间的位置。 */
  runtime.pollNow=()=>{
    if (runtime.closing || runtime.timer===undefined) {
      return
    }
    window.clearTimeout(runtime.timer)
    void poll(runtime.generation)
  }

  let positionRequest:ReturnType<typeof readPosition>
  let initialIntent=props.intent

  /** 播放请求标记代次，防止旧网络请求覆盖当前影片。 */
  async function start(requested?:string,carry?:PlaybackCarry,quality?:Quality,retry=false) {
    const started=performance.getEntriesByName('waveflow:open','mark').at(-1)?.startTime??performance.now()
    const viewMs=Math.round(performance.now()-started)
    performance.clearMarks('waveflow:open')
    earlyDetails=syncEnabled.value && !retry && !carry && !recoveryTimeline.value?resumeDetails(props.item):undefined
    if (!carry) {
      initialIntent=props.intent
    }
    notice.value?.clear()
    if (!retry) {
      runtime.recovery=new StreamRecovery()
      recoveryTimeline.value=undefined
      runtime.recoveryVersion=undefined
    }
    const preparedFor:[number,Quality]|undefined=quality?[playbackId.value,quality]:undefined
    const qualityFrom=!quality && carry?.qualityId && playbackId.value?playbackId.value:undefined
    switching.value=carry?{...carry,duration:timelineDuration.value}:undefined
    if (!carry?.picture) {
      rendition.value=undefined
    }
    if (carry?.picture) {
      qualityStatus.value=quality?'switching':'ready'
    } else {
      renditions.value=[]
      qualityStatus.value='idle'
    }
    menuOpen.value=false
    contextOpen.value=false
    runtime.dismissOnly=false
    syncBlocked.value=false
    window.clearTimeout(runtime.clickTimer)
    const revision=++runtime.generation
    resetDrag(retry)
    resetDiagnostics()
    commands.resetCommands(!!carry?.qualityId || retry)
    const versionKey=playbackKey('version',props.item.id,props.item.key)
    const explicitPlaylist=props.item.key.toLowerCase().endsWith('.mpls')
    const preferred=requested??props.item.version??(explicitPlaylist?null:localStorage.getItem(versionKey))
    versions.value=[]
    mediaFps.value=undefined
    window.clearTimeout(runtime.timer)
    window.clearTimeout(runtime.retryTimer)
    runtime.timer=undefined
    runtime.retryTimer=undefined
    resetSnapshot()
    ready.value=false
    runtime.lastInset=-1
    runtime.nextSave=0
    runtime.lastPosition=0
    runtime.lastFinished=false
    seekClock.value.reset()
    runtime.seekQueue=Promise.resolve()
    runtime.reportSeek=false
    undoIntro.value=undefined
    window.clearTimeout(runtime.undoTimer)
    resetAdvance(true)
    capturing.value=false
    captureNotice.value=''
    loopStart.value=undefined
    loopEnd.value=undefined
    matching.value=false
    matchStatus.value='idle'
    playbackId.value=0
    checkingSource.value=true
    applying.value=false
    sourceError.value=false
    serverSubs.value=[]
    mountedSubs.value={}
    externalSubs.clear()
    if (!carry?.qualityId && !retry) {
      aspect.value='fit'
    }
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
      if (revision!==runtime.generation || runtime.closing) {
        return
      }
      const bufferMib=bufferLimit(localStorage.getItem('bufferMib'))
      const decoder=localStorage.getItem('decoder')
      const presentation={
        decoder:decoder==='software'||decoder==='compatible'?decoder:'auto',
        softSubtitles:localStorage.getItem('softSubtitles')==='on',
        hqUpscale:localStorage.getItem('hqUpscale')==='on',
        reduceBanding:localStorage.getItem('reduceBanding')==='on',
        disableDeinterlace:localStorage.getItem('autoDeinterlace')==='off'
      }
      const beforePlayMs=Math.round(performance.now()-started)
      const sharpen=Math.round(Math.max(0,Math.min(100,Number(localStorage.getItem('sharpen'))||0)))
      const [sessionId,choices,transcoding,isDisc]=await playbackRequest('play',{id:props.item.id,key:props.item.key,version:preferred,hold:true,preparedFor,qualityFrom,bufferMib,viewMs,beforePlayMs,presentation,sharpen})
      if (revision===runtime.generation) {
        startupDeadline=performance.now()+2000
        disc=isDisc
        retryMain=disc && !!preferred?.startsWith('mpls:')
        if (!disc) {
          applyVersions(choices)
        }
        if (transcoding) {
          rendition.value=quality
        }
        if (!transcoding && carry?.picture) {
          rendition.value=undefined
        }
        if (carry?.picture) {
          qualityStatus.value='ready'
        }
        playbackId.value=sessionId
        if (aspect.value!=='fit') {
          await adjust('aspect',aspect.value)
        }
        for (const key of adjustments) {
          const saved=Number(localStorage.getItem(key))
          if ((localStorage.getItem(key)!==null || model.colors.value[key]!==0) && Number.isInteger(saved) && Math.abs(saved)<=100 && revision===runtime.generation) {
            await submitControl(key,saved)
          }
        }
        if (revision!==runtime.generation) {
          return
        }
        if (localStorage.getItem('sdr')!==null && revision===runtime.generation) {
          await adjust('sdr',sdr.value)
        }
        if (localStorage.getItem('sdrTransfer')!==null && revision===runtime.generation) {
          await adjust('sdrTransfer',sdrTransfer.value)
        }
        await poll(revision)
      }
    } catch (error) {
      if (revision===runtime.generation && error!=='cancelled') {
        if (quality && carry) {
          void start(requested,carry)
          return
        }
        if (retry && (error==='network' || error==='server')) {
          reconnect(revision)
          return
        }
        if (error==='versionUnavailable') {
          const details=await (earlyDetails??resumeDetails(props.item))
          if (revision===runtime.generation && !runtime.closing) {
            versions.value=details?.[1].filter(entry=>entry.id!==preferred)??[]
            failure.value='cinemaTools.unavailableVersion'
          }
          return
        }
        failure.value=te('error.'+error)?'error.'+error:'error.playback'
      }
    }
  }

  return {
    start
  }
}
