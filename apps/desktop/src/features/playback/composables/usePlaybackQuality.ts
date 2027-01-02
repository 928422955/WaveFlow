import { watch } from 'vue'
import { profileId } from '../model/quality'
import type { PlaybackState } from './usePlaybackState'
import { playbackRequest } from '../services/playback'
import type { PlaybackCallbacks } from '../model/session'

/** 切换画质或版本并保留可恢复的播放状态。 */
export function usePlaybackQuality(model:PlaybackState,
  callbacks:Pick<PlaybackCallbacks,'remember'|'start'>) {
  const {remember,start}=callbacks
  const {
    runtime,state,panel,playbackId,syncEnabled,version,scrubbing,seekClock,currentPosition,ready,
    currentAudioProfile,sdr,stereo,renditions,rendition,qualityStatus,qualityFailure,progressKey
  }=model

  async function chooseQuality(id:string) {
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
        await playbackRequest('prepare_quality',{generation:session,quality:choice,stereo:stereo.value,sdr:sdr.value})
      } catch (error) {
        if (session===playbackId.value && !runtime.closing) {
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
    chooseQuality,switchVersion
  }
}
