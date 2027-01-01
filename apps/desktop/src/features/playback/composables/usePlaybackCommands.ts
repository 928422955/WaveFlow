import { ref, watch } from 'vue'
import { captionStyle } from '@/shared/media/captionStyle'
import { outputKey } from '@/shared/media/audioRoute'
import { effectiveRoute,type SoundPreview } from '../model/liveEffects'
import { presets } from '@/shared/media/equalizer'
import { useLivePicture } from './useLivePicture'
import { useAudioFiles } from './useAudioFiles'
import { useFraming } from './useFraming'
import { useLooks } from './useLooks'
import { availableOutput } from '@/features/settings/model/settings'
import { createPlaybackControls, type PlaybackControl } from '../model/playbackControls'
import { CircleAlert, Captions, CaptionsOff, SkipBack, SkipForward, Volume2, VolumeX, Gauge } from 'lucide-vue-next'
import { audioProfile } from '@/shared/media/domain'
import type { PlaybackState } from './usePlaybackState'
import { playbackRequest } from '../services/playback'
import type { PlaybackCallbacks } from '../model/session'

/** 串行提交播放器属性，隔离切片前的异步回执和设备变化。 */
export function usePlaybackCommands(model:PlaybackState,
  callbacks:Pick<PlaybackCallbacks,'rememberSubtitle'>) {
  const {rememberSubtitle}=callbacks
  const {
    runtime,t,viewport,state,failure,panel,notice,externalSubs,playbackId,tab,subPreset,ready,audio,
    subtitles,device,outputs,profileKey,preferredAudio,aspect,sdr,sdrTransfer,colors,channels,outputMode,nightMode,
    soundProfile,adjustmentFailed,rendition,progressKey,trackLabel
  }=model

  let controlQueues=playbackControls()
  let outputQueue=Promise.resolve()
  const picture=useLivePicture(model)
  const files=useAudioFiles(model)
  const framing=useFraming(model)
  const looks=useLooks(model,framing,submitControl,picture)
  const previews=new Map<string,SoundPreview>()
  const sound=ref({preset:'flat',gain:false,bypass:false})

  function audition(change:SoundPreview|null) {
    const target=device.value
    const previous=previews.get(target)
    if (change) {
      previews.set(target,{...previous,...change})
    } else {
      previews.delete(target)
    }
    const session=playbackId.value
    const pending=applyOutput(target)
    const choice=runtime.outputChoice
    void pending.catch(()=>{
      if (session===playbackId.value && choice===runtime.outputChoice) {
        previews.set(target,previous??{})
        adjustmentFailed.value=true
      }
    })
  }

  /** 仅当前播放代次允许发送指令及保存结果。 */
  function playbackControls() {
    const revision=runtime.generation
    return createPlaybackControls((type,value)=>sendControl(revision,type,value),(type,value)=>{
      if (revision===runtime.generation && !runtime.closing && ready.value && playbackId.value) {
        announceControl(type,value)
      }
    })
  }

  /** 每次成功写入都保留可回退的偏好，最后一次确认才触发提示。 */
  async function sendControl(revision:number,type:PlaybackControl,value:number|boolean) {
    if (revision!==runtime.generation || runtime.closing || !playbackId.value) {
      return
    }
    const endpoint=device.value
    const external=files.current()
    await playbackRequest('control',{action:{type,value},generation:playbackId.value})
    if (revision!==runtime.generation || runtime.closing) {
      return
    }
    switch (type) {
      case 'volume':
      case 'mute':
        localStorage.setItem(type,String(value))
        break
      case 'audioDelay':
        if (external) {
          external.delay=Number(value)
          break
        }
        localStorage.setItem(endpoint==='auto'?progressKey(type):outputKey(endpoint,'delay'),String(value))
        break
      case 'delay':
        localStorage.setItem(progressKey(type),String(value))
        break
    }
  }

  /** 连续操作先反映到界面，等待最后一次命令结束；旧会话的异常不影响当前播放。 */
  async function submitControl(type:PlaybackControl,value:number|boolean) {
    const revision=runtime.generation
    const queues=controlQueues.queues
    const shown=state.value
    try {
      switch (type) {
        case 'mute':
        case 'pause':
        case 'subEnabled': {
          const enabled=Boolean(value)
          if (shown) {
            const field=type==='pause'?'paused':type==='mute'?'muted':'subEnabled'
            shown[field]=enabled
          }
          if (type==='pause' && runtime.recovery.point) {
            runtime.recovery.point.paused=enabled
          }
          await queues[type].set(enabled)
          return
        }
        case 'brightness':
        case 'contrast':
        case 'saturation':
          colors.value[type]=Number(value)
          await queues[type].set(Number(value))
          break
        default:
          if (shown) {
            shown[type==='delay'?'subDelay':type]=Number(value)
          }
          await queues[type].set(Number(value))
      }
      if (revision===runtime.generation && !runtime.closing && type!=='volume' && type!=='speed') {
        adjustmentFailed.value=false
      }
    } catch (error) {
      if (revision!==runtime.generation || runtime.closing || error==='cancelled') {
        return
      }
      switch (type) {
        case 'brightness':
        case 'contrast':
        case 'saturation':
          colors.value[type]=Number(localStorage.getItem(type)) || 0
          adjustmentFailed.value=true
          return
        case 'delay':
        case 'audioDelay':
          adjustmentFailed.value=true
          return
        default:
          failure.value='error.playback'
      }
    }
  }

  /** 发送强类型控制动作；用户选项持久化与引擎状态分开。 */
  async function action(type:string,value?:number|boolean,rememberChoice=false) {
    if (typeof value==='number' && !Number.isFinite(value)) {
      return
    }
    switch (type) {
      case 'volume':
      case 'speed':
      case 'delay':
      case 'audioDelay':
        if (typeof value==='number') {
          await submitControl(type,value)
        }
        return
      case 'mute':
      case 'pause':
      case 'subEnabled':
        if (typeof value==='boolean') {
          await submitControl(type,value)
        }
        return
    }
    const key=progressKey(type)
    const revision=runtime.generation
    try {
      await playbackRequest('control',{action:{type,value},generation:playbackId.value,restore:type==='subtitle' && !rememberChoice})
      if (revision!==runtime.generation) {
        return
      }
      if (type==='audio' && typeof value==='number') {
        files.select(value)
        if (files.current()) {
          announceControl(type,value)
          return
        }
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
      if (type==='scale' || type==='subPosition') {
        localStorage.setItem(type,String(value))
      }
      if (ready.value && !runtime.closing && (rememberChoice || !['subtitle','audio'].includes(type))) {
        announceControl(type,value)
      }
    } catch (error) {
      if (revision===runtime.generation && error!=='cancelled') {
        failure.value='error.playback'
      }
    }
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

  /** 同一会话依次执行设备、音效和声道操作，后一个动作读取前一个确认后的端点和配置。 */
  function applyOutput(target?:string,key?:string,value?:string) {
    const session=playbackId.value
    const choice=++runtime.outputChoice
    const pending=outputQueue.then(async()=>{
      if (!session || session!==playbackId.value || runtime.closing) {
        return false
      }
      const applied=await writeOutput(session,target??device.value,key,value)
      return applied && choice===runtime.outputChoice
    })
    outputQueue=pending.then(()=>{},()=>{})
    return pending
  }

  /** 设备偏好只在内核提交成功后写入，临时掉线不清空首选设备。 */
  async function writeOutput(session:number,target:string,key?:string,value?:string) {
    const stored=key?outputKey(target,key):undefined
    const preview=previews.get(target)
    const route=effectiveRoute(target,name=>name===stored?value??null:localStorage.getItem(name),progressKey('audioDelay'),preview)
    await playbackRequest('control',{generation:session,action:{type:'audioRoute',value:route}})
    if (session!==playbackId.value || runtime.closing) {
      return false
    }
    device.value=target
    channels.value=route.channels
    outputMode.value=route.mode
    model.processing.value=route.processing
    const preset=Object.entries(presets).find(([,bands])=>bands.every((gain,index)=>gain===route.eq[index]))?.[0]??'custom'
    sound.value={preset,gain:route.replayGain,bypass:!!preview?.bypass}
    soundProfile.value=route.profile
    nightMode.value=route.night
    if (key==='audioDevice') {
      localStorage.setItem('audioDevice',target)
    }
    if (stored && value!==undefined && key!=='audioDevice') {
      localStorage.setItem(stored,value)
    }
    adjustmentFailed.value=false
    return true
  }

  /** 开片在音轨和倍速确定后恢复输出，设备断开时退回系统。 */
  async function restoreOutput() {
    const session=playbackId.value
    const target=localStorage.getItem('audioDevice')||'auto'
    try {
      await applyOutput(target)
    } catch {
      if (session===playbackId.value && !runtime.closing) {
        await applyOutput('auto').catch(()=>{adjustmentFailed.value=true})
      }
    }
  }

  /** 非必要的画面、声道和 OSD 操作失败时保留播放，不进入开片失败页。 */
  async function adjust(type:'audioDevice'|'secondarySubtitle'|'subPreset'|'aspect'|'sdr'|'sdrTransfer'|'channels'|'mode'|'nightMode'|'soundProfile'|'diagnostics'|'previousSubtitle'|'nextSubtitle'|'loopRange',value?:string|boolean|number|[string,string][]|[number,number]|null) {
    const revision=runtime.generation
    if (!playbackId.value || runtime.closing) {
      return false
    }
    try {
      const payload=type==='diagnostics'?{height:viewport.value?.clientHeight??720,rows:value}:value
      if (type==='audioDevice') {
        return await applyOutput(String(value),type)
      }
      if (['channels','mode','soundProfile','nightMode'].includes(type)) {
        return await applyOutput(undefined,type,String(value))
      }
      const command=type==='subPreset' && value==='custom'
        ?{type:'subStyle',value:captionStyle(localStorage.getItem('captionStyle'),model.primarySubtitle.value?.lang??'')}
        :{type,value:payload}
      await playbackRequest('control',{action:command,generation:playbackId.value})
      if (revision!==runtime.generation) {
        return false
      }
      adjustmentFailed.value=false
      switch (type) {
        case 'subPreset':
          subPreset.value=String(value)
          if (value==='standard') {
            localStorage.removeItem(type)
            break
          }
          localStorage.setItem(type,String(value))
          break
        case 'aspect': aspect.value=String(value); break
        case 'sdr': sdr.value=Boolean(value); localStorage.setItem(type,String(value)); break
        case 'sdrTransfer': sdrTransfer.value=value==='off'?'off':'auto'; localStorage.setItem(type,sdrTransfer.value); break
      }
      return true
    } catch {
      if (revision===runtime.generation) {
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

  watch([()=>model.primarySubtitle.value?.id,()=>model.primarySubtitle.value?.lang],()=>{
    if (ready.value && subPreset.value==='custom' && !model.bitmapSub.value) {
      void adjust('subPreset','custom')
    }
  })

  /** 单片音频偏移与字幕偏移独立，限制在内核支持的十秒内。 */
  function adjustAudio(seconds:number) {
    if (!state.value || !Number.isFinite(seconds)) {
      return
    }
    const offset=Math.max(-10,Math.min(10,Math.round(seconds*10)/10))
    void submitControl('audioDelay',offset)
  }

  watch([()=>panel.value==='tracks' && tab.value==='audio',playbackId,()=>state.value?.audioRevision,ready],([visible,session,revision],_,onCleanup)=>{
    const preference=localStorage.getItem('audioDevice')
    if (!session || !ready.value || revision===undefined || !visible && (!preference || preference==='auto')) {
      return
    }
    const choice=runtime.outputChoice
    let current=true
    onCleanup(()=>{current=false})
    void playbackRequest('audio_devices',{generation:session}).then(async ([value,list])=>{
      if (!current || choice!==runtime.outputChoice || preference!==localStorage.getItem('audioDevice')) {
        return
      }
      outputs.value=list
      const target=availableOutput(preference,list)
      if (target!==value || target!==device.value) {
        await applyOutput(target)
      }
    }).catch(()=>{
      if (current) {
        outputs.value=[]
      }
    })
  })

  /** 重新打开影片时替换控制队列，旧请求由播放代次隔离。 */
  function resetCommands(sameCut=false) {
    if (!sameCut) {
      previews.clear()
    }
    picture.reset(sameCut)
    looks.reset(sameCut)
    files.reset(sameCut)
    framing.reset(sameCut)
    controlQueues=playbackControls()
    outputQueue=Promise.resolve()
    runtime.outputChoice++
  }

  return {files,picture,sound,audition,framing,looks,submitControl,action,subtitleNotice,adjust,adjustAudio,restoreOutput,resetCommands,capture:()=>controlQueues.capture(),reconcile:(...args:Parameters<typeof controlQueues.reconcile>)=>controlQueues.reconcile(...args)}
}
