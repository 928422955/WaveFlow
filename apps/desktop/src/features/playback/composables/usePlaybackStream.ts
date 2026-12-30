import { nextTick } from 'vue'
import { readPosition } from '@/shared/media/history'
import { bufferLimit } from '@/features/settings/model/settings'
import { StreamRecovery } from '../model/recovery'
import { restoreAudio } from '../model/preferences'
import { qualityName, qualityRate, type Quality } from '../model/autoQuality'
import { customIntro } from '../model/segments'
import { MonitorPlay } from 'lucide-vue-next'
import { checkpoint, playbackKey, resolveTrack, secondaryTrack, savedSubtitle } from '@/shared/media/domain'
import type { PlaybackState } from './usePlaybackState'
import type { usePlaybackCommands } from './usePlaybackCommands'
import { playbackRequest } from '../services/playback'
import type { PlaybackCarry, PlaybackCallbacks } from '../model/session'

/** 启动媒体并串行轮询，忽略已关闭或被替换的会话。 */
export function usePlaybackStream(model:PlaybackState,commands:ReturnType<typeof usePlaybackCommands>,
  callbacks:Pick<PlaybackCallbacks,'wake'|'monitorQuality'|'remember'|'resize'|'submitControl'|'action'|'adjust'|'restoreOnline'|'discover'|'reconnect'|'seek'|'fullscreen'>) {
  const {wake,monitorQuality,remember,resize,submitControl,action,adjust,restoreOnline,discover,reconnect,
    seek,fullscreen}=callbacks
  const {
    runtime,props,t,te,state,publish,resetSnapshot,failure,panel,chapters,notice,undoIntro,matching,
    matchStatus,localIntro,mountedSubs,externalSubs,serverSubs,checkingSource,applying,sourceError,playbackId,
    syncEnabled,syncBlocked,menuOpen,contextOpen,loopStart,loopEnd,capturing,captureNotice,versions,version,
    mediaFps,resumeAt,scrubbing,subPreset,seekClock,recoveryTimeline,currentPosition,ready,resetDrag,audio,
    selectedSub,selectedAudio,resetScope,profileKey,preferredAudio,preferredSub,hasFileAudio,preferredSpeed,
    aspect,sdr,sdrTransfer,adjustments,stereo,nightMode,soundProfile,adjustmentFailed,diagnosticsDue,
    resetDiagnostics,diagnosticRows,automaticQuality,renditions,rendition,qualityStatus,advance,resetAdvance,
    progressKey
  }=model

  /** 轮询不重叠，切片或退出后丢弃迟到快照，所有时钟数据来自 mpv。 */
  async function poll(revision:number) {
    if (revision!==runtime.generation || runtime.closing) {
      return
    }
    try {
      const serial=seekClock.value.serial
      const controlSerial=commands.capture()
      const waiting=seekClock.value.target!==undefined
      const canReport=syncEnabled.value && !syncBlocked.value && ready.value && !resumeAt.value && !waiting && scrubbing.value===undefined
      const qualityDue=automaticQuality.value && !panel.value && performance.now()>=runtime.nextQualitySample
      const details=!ready.value || (panel.value==='stats' && diagnosticsDue()) || qualityDue
      const snap=await playbackRequest('snapshot',{details,syncGeneration:canReport?playbackId.value:undefined,seeked:canReport && runtime.reportSeek})
      if (revision!==runtime.generation || runtime.closing) {
        return
      }
      commands.reconcile(controlSerial,snap,state.value)
      if (snap.staleOpening) {
        const carry=ready.value?{position:currentPosition.value,paused:!!state.value?.paused}:runtime.switching
        void start(version.value,carry)
        return
      }
      if (!rendition.value && (ready.value || recoveryTimeline.value && snap.failed) && !resumeAt.value && (!waiting || snap.failed) &&
        scrubbing.value===undefined && runtime.recovery.observe(snap,performance.now())) {
        reconnect(revision)
        return
      }
      if (snap.failed) {
        if (rendition.value) {
          const carry=runtime.switching??{position:currentPosition.value,paused:!!state.value?.paused}
          void start(version.value,carry)
          qualityStatus.value='unavailable'
          return
        }
        failure.value='error.playback'
        return
      }
      if (!seekClock.value.accept(serial,snap,performance.now())) {
        runtime.timer=window.setTimeout(()=>poll(revision),50)
        return
      }
      if (canReport && !snap.seeking && !snap.buffering) {
        runtime.reportSeek=false
      }
      if (waiting) {
        runtime.reportSeek=true
        if (!rendition.value && !snap.ended && scrubbing.value===undefined) {
          runtime.recovery.observe(snap,performance.now())
        }
      }
      publish(snap)
      if (qualityDue) {
        const now=performance.now()
        monitorQuality(snap,now)
        runtime.nextQualitySample=now+950
      }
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
        mediaFps.value=snap.signal?.fps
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
        const previous=runtime.switching?.audio && !hasFileAudio()?runtime.switching.audio:undefined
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
        if (runtime.switching?.subHidden) {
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
        const soundOffset=Number(localStorage.getItem(progressKey('audioDelay')))
        if (audio.value.length && localStorage.getItem('soundProfile')!==null) {
          await adjust('soundProfile',soundProfile.value)
          if (revision!==runtime.generation) {
            return
          }
        }
        if (localStorage.getItem('nightMode')!==null && audio.value.length) {
          await adjust('nightMode',nightMode.value)
          if (revision!==runtime.generation) {
            return
          }
        }
        if (soundOffset) {
          await action('audioDelay',soundOffset)
        }
        if (revision!==runtime.generation) {
          return
        }
        const delay=Number(localStorage.getItem(progressKey('delay')))
        if (delay) {
          await action('delay',delay)
        }
        if (revision===runtime.generation && localStorage.getItem('mute')==='true') {
          await action('mute',true)
        }
        for (const name of ['volume','speed','scale','subPosition']) {
          if (revision!==runtime.generation) {
            return
          }
          const stored=name==='speed'?preferredSpeed():localStorage.getItem(name)
          if (stored!==null) {
            await action(name,Number(stored))
          }
        }
        if (revision!==runtime.generation) {
          return
        }
        const intent=initialIntent
        initialIntent=undefined
        const carry=runtime.switching
        runtime.switching=undefined
        const target=recoveryTimeline.value?.resolve(last.position,last.remoteUpdated)??carry?.position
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
        runtime.timer=window.setTimeout(()=>poll(revision),!snap.loaded?16:!waiting && seekClock.value.target===undefined?250:50)
      }
    } catch {
      if (revision===runtime.generation) {
        failure.value='error.playback'
      }
    }
  }

  let positionRequest:ReturnType<typeof readPosition>
  let initialIntent=props.intent

  /** 播放请求标记代次，防止旧网络请求覆盖当前影片。 */
  async function start(requested?:string,carry?:PlaybackCarry,quality?:Quality,retry=false) {
    notice.value?.clear()
    if (!retry) {
      runtime.recovery=new StreamRecovery()
      recoveryTimeline.value=undefined
      runtime.recoveryVersion=undefined
    }
    const preparedFor:[number,Quality]|undefined=quality?[playbackId.value,quality]:undefined
    runtime.switching=carry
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
    runtime.dismissOnly=false
    syncBlocked.value=false
    window.clearTimeout(runtime.clickTimer)
    const revision=++runtime.generation
    resetDrag(retry)
    resetDiagnostics()
    commands.resetCommands()
    const versionKey=playbackKey('version',props.item.id,props.item.key)
    const preferred=requested??props.item.version??localStorage.getItem(versionKey)
    versions.value=[]
    mediaFps.value=undefined
    window.clearTimeout(runtime.timer)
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
      if (revision!==runtime.generation || runtime.closing) {
        return
      }
      const bufferMib=bufferLimit(localStorage.getItem('bufferMib'))
      const [sessionId,choices,transcoding]=await playbackRequest('play',{id:props.item.id,key:props.item.key,version:preferred,hold:true,preparedFor,bufferMib})
      if (revision===runtime.generation) {
        versions.value=choices
        resetScope()
        if (transcoding) {
          rendition.value=quality
        }
        if (!transcoding && carry?.picture) {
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
          if (localStorage.getItem(key)!==null && Number.isInteger(saved) && Math.abs(saved)<=100 && revision===runtime.generation) {
            await submitControl(key,saved)
          }
        }
        if (revision!==runtime.generation) {
          return
        }
        const output=localStorage.getItem('audioDevice')
        if (output) {
          const action={type:'audioDevice',value:output}
          await playbackRequest('control',{action,generation:sessionId}).catch(()=>{
            return playbackRequest('control',{action:{type:'audioDevice',value:'auto'},generation:sessionId}).catch(()=>{})
          })
        }
        if (localStorage.getItem('sdr')!==null && revision===runtime.generation) {
          await adjust('sdr',sdr.value)
        }
        if (localStorage.getItem('sdrTransfer')!==null && revision===runtime.generation) {
          await adjust('sdrTransfer',sdrTransfer.value)
        }
        if (localStorage.getItem('stereo')!==null && revision===runtime.generation) {
          await adjust('stereo',stereo.value)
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
        failure.value=te('error.'+error)?'error.'+error:'error.playback'
      }
    }
  }

  return {
    start
  }
}
