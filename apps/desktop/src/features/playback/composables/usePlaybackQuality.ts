import { watch } from 'vue'
import { QualityMonitor, profileId, qualityName } from '../model/autoQuality'
import { MonitorPlay } from 'lucide-vue-next'
import { type Snapshot } from '@/shared/media/domain'
import type { PlaybackState } from './usePlaybackState'
import { playbackRequest } from '../services/playback'
import type { PlaybackCallbacks } from '../model/session'

/** 切换画质或版本并保留可恢复的播放状态。 */
export function usePlaybackQuality(model:PlaybackState,
  callbacks:Pick<PlaybackCallbacks,'remember'|'start'>) {
  const {remember,start}=callbacks
  const {
    runtime,t,state,panel,notice,matching,mountedSubs,externalSubs,applying,playbackId,syncEnabled,versions,
    version,scrubbing,seekClock,currentPosition,ready,primarySubtitle,selectedSub,currentAudioProfile,sdr,
    stereo,automaticQuality,renditions,rendition,qualityStatus,qualityFailure,progressKey
  }=model

  /** 原画起播，按本次播放显式启用；手选任意档位即停止自动调整。 */
  function chooseQuality(id:string) {
    if (qualityStatus.value==='switching') {
      return
    }
    automaticQuality.value=id==='auto'
    runtime.qualityMonitor=new QualityMonitor()
    if (automaticQuality.value || id===(rendition.value?profileId(rendition.value):'direct')) {
      notice.value?.show(MonitorPlay,t('quality'),automaticQuality.value?t('autoQuality'):rendition.value?qualityName(rendition.value):t('directQuality'))
      return
    }
    void switchQuality(id)
  }


  /** 只自动重开能按文件标识恢复的外挂轨，避免把临时轨号带到另一条流。 */
  function resumableSubtitles(snap:Snapshot) {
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
    if (!signal || !automaticQuality.value || now<runtime.nextQualitySample || !ready.value || snap.seeking ||
      snap.paused || snap.ended || snap.position<3 || snap.duration-snap.position<10 ||
      applying.value || matching.value || !resumableSubtitles(snap) ||
      qualityStatus.value==='switching' || panel.value || scrubbing.value!==undefined || seekClock.value.target!==undefined) {
      return
    }
    const currentRate=rendition.value?.bitrate || versions.value.find(entry=>entry.active)?.bitrate ||
      (signal.videoBitrate??0)+(signal.audioBitrate??0)
    const target=runtime.qualityMonitor.next(now,renditions.value,{
      conserve:snap.conserve,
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
        await playbackRequest('prepare_quality',{generation:session,quality:choice,stereo:stereo.value,sdr:sdr.value,automatic:automaticQuality.value})
      } catch (error) {
        if (session===playbackId.value && !runtime.closing) {
          automaticQuality.value=false
          if (error==='cancelled') {
            qualityStatus.value='ready'
            return
          }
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
      if (session!==playbackId.value || runtime.closing || !state.value) {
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

  watch(panel,async current=>{
    const session=playbackId.value
    if (current!=='picture' || !session || !syncEnabled.value || !['idle','unavailable','denied','incompatible'].includes(qualityStatus.value)) {
      return
    }
    qualityStatus.value='loading'
    try {
      const choices=await playbackRequest('quality_choices',{generation:session})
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

  return {
    chooseQuality,monitorQuality,switchVersion
  }
}
