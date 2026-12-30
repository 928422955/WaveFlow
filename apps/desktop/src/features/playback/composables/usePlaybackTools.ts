import { nextTick, watch } from 'vue'
import { canSkipIntro, customIntro } from '../model/segments'
import { Repeat } from 'lucide-vue-next'
import { clock, type Snapshot } from '@/shared/media/domain'
import type { PlaybackState } from './usePlaybackState'
import { playbackRequest } from '../services/playback'
import type { PlaybackCallbacks } from '../model/session'

/** 管理跳片头、片段循环与截图，切片后丢弃未完成的操作。 */
export function usePlaybackTools(model:PlaybackState,
  callbacks:Pick<PlaybackCallbacks,'adjust'|'seek'>) {
  const {adjust,seek}=callbacks
  const {
    runtime,props,t,state,failure,markers,community,autoIntro,notice,undoIntro,localIntro,skip,playbackId,
    syncEnabled,loopStart,loopEnd,saveIntroButton,looping,capturing,captureNotice,mini,resumeAt,scrubbing,
    seekClock,currentPosition,ready,rendition,qualityStatus,progressKey
  }=model

  /** 仅导出原生解码帧，连拍中暂停、拖动或切片时停止，不重复保存同一帧。 */
  async function captureFrames(count:1|3) {
    if (capturing.value || !ready.value || !playbackId.value) {
      return
    }
    const revision=runtime.generation
    capturing.value=true
    captureNotice.value=''
    try {
      let last=-1
      for (let index=0;index<count;index++) {
        if (index>0) {
          await new Promise(resolve=>window.setTimeout(resolve,500))
        }
        const snap=state.value
        if (runtime.closing || revision!==runtime.generation || !snap?.loaded || snap.seeking || scrubbing.value!==undefined ||
          (index>0 && (snap.paused || snap.ended || snap.position<=last))) {
          return
        }
        last=snap.position
        await playbackRequest('capture_frame',{generation:playbackId.value})
        if (revision!==runtime.generation || runtime.closing) {
          return
        }
        captureNotice.value=t('frameSaved',{count:index+1})
      }
    } catch {
      if (revision===runtime.generation) {
        captureNotice.value=t('frameError')
      }
    } finally {
      if (revision===runtime.generation) {
        capturing.value=false
      }
    }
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
    const revision=runtime.generation
    await markLoop(true)
    if (revision!==runtime.generation || loopStart.value!==undefined) {
      return
    }
    localStorage.setItem(progressKey('intro'),saved)
    localIntro.value=segment
    runtime.introHandled=true
  }

  /** 清除本机标记，不修改服务器记录或影片章节。 */
  function clearIntro() {
    localStorage.removeItem(progressKey('intro'))
    localIntro.value=undefined
  }

  /** 每集只自动跳过一次，解码时钟追上目标后才提供撤销入口。 */
  function advanceIntro(snap:Snapshot) {
    const segment=skip.value
    if (!autoIntro.value || runtime.introHandled || !segment || snap.paused || snap.buffering || mini.value ||
      loopStart.value!==undefined || failure.value || qualityStatus.value==='switching' ||
      !canSkipIntro(segment,snap.position,snap.duration,runtime.lastSeek)) {
      return
    }
    runtime.introHandled=true
    void seek(segment.end)
    undoIntro.value=segment.start
  }

  watch([playbackId,community,ready],([session,allowed,loaded],_,onCleanup)=>{
    markers.value=[]
    const local=!!props.item.id && !syncEnabled.value && localStorage.getItem('localOpenings')==='on'
    if (!loaded || !session || !syncEnabled.value && !local) {
      return
    }
    let current=true
    onCleanup(()=>{current=false})
    void playbackRequest('media_segments',{generation:session,community:allowed,local}).then(result=>{
      if (current) {
        markers.value=local?result.map(segment=>({...segment,inferred:true})):result
      }
    }).catch(()=>{})
  })
  watch(autoIntro,enabled=>localStorage.setItem('autoIntro',enabled?'on':'off'))
  watch(()=>seekClock.value.target,target=>{
    if (target===undefined && undoIntro.value!==undefined) {
      runtime.undoTimer=window.setTimeout(()=>{undoIntro.value=undefined},6000)
    }
  })

  return {
    captureFrames,markLoop,saveIntro,clearIntro,advanceIntro
  }
}
