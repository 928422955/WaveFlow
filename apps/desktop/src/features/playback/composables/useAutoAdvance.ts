import { computed, ref, type Ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { invoke } from '@tauri-apps/api/core'
import { playbackKey, type Selection, type Snapshot } from '@/shared/media/domain'
import { canPrepareNext, sleepElapsed } from '../model/playbackTools'

interface AdvanceContext {
  playbackId:Ref<number>
  nextEpisode:Ref<Selection|undefined>
  loopEnd:Ref<number|undefined>
  ready:Ref<boolean>
  blocked:()=>boolean
  transcoding:()=>boolean
  closing:()=>boolean
  wake:()=>void
  pause:()=>Promise<void>
  step:(offset:number)=>void
  advanceIntro:(snap:Snapshot)=>void
}

/** 连播倒计时、休眠和预读共享同一会话，不持有播放器的菜单或窗口实例。 */
export function useAutoAdvance(context:AdvanceContext) {
  const {t}=useI18n()
  const {playbackId,nextEpisode,loopEnd,ready,wake,step,advanceIntro}=context
  const sleepMode=ref('off')
  let sleepDeadline=0
  const sleepOptions=computed(()=>[
    {value:'off',label:t('off')},
    ...[15,30,60,90].map(minutes=>({value:String(minutes),label:t('minutes',{n:minutes})})),
    {value:'end',label:t('stopAtEnd')}
  ])
  const autoplay=ref(localStorage.getItem('autoplay')!=='off')
  const preloadOpening=ref(localStorage.getItem('preloadOpening')==='on')
  const countdownMs=5000
  const secondsLeft=ref(0)
  let advanceAt=0
  let skipNext=false
  let prefetchedKey:string|undefined
  let prefetchRequest:Promise<void>|undefined

  /** 设置播放停止条件，仅在本次打开播放器期间有效。 */
  function setSleep(mode:string) {
    sleepMode.value=mode
    sleepDeadline=Date.now()+Number(mode)*60000
  }

  /** 取消连播或重新定位时立即释放待用的播放描述和首段。 */
  function discardNext() {
    if (prefetchedKey && playbackId.value) {
      prefetchedKey=undefined
      prefetchRequest=undefined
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
    const key=eligible && canPrepareNext(snap,remaining,prefetchedKey===next?.key)?next?.key:undefined
    if (key===prefetchedKey || !playbackId.value) {
      return
    }
    if (!key || !next) {
      discardNext()
      return
    }
    prefetchedKey=key
    const version=next.version??localStorage.getItem(playbackKey('version',next.id,key))
    prefetchRequest=invoke<void>('prefetch_next',{generation:playbackId.value,key,version,preload:preloadOpening.value})
    void prefetchRequest.catch(()=>{})
  }

  /** 弱网下可能到片尾才发出预取；等待原生登记完成，切集、取消或定位后放弃首段。 */
  async function primeOpening(key:string) {
    const request=prefetchRequest
    const session=playbackId.value
    if (!request) {
      return
    }
    try {
      await request
      if (context.closing() || !advanceAt || request!==prefetchRequest || session!==playbackId.value || key!==nextEpisode.value?.key) {
        return
      }
      await invoke('prime_next',{generation:session,key})
    } catch {
      return
    }
  }

  /** 停止时间早于片尾时无需准备下一集。 */
  function sleepDeadlineAllows(seconds:number) {
    return sleepMode.value==='off' || sleepDeadline>Date.now()+seconds*1000+countdownMs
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
        void context.pause()
      }
      return
    }
    advanceIntro(snap)
    if (!snap.ended || snap.seeking || !snap.loaded || context.blocked() || !nextEpisode.value || !autoplay.value || skipNext) {
      advanceAt=0
      secondsLeft.value=0
      return
    }
    if (!advanceAt) {
      advanceAt=performance.now()+countdownMs
      if (preloadOpening.value && prefetchedKey===nextEpisode.value.key && !snap.buffering && !context.transcoding()) {
        void primeOpening(prefetchedKey)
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

  /** 切换媒体时原生会话已清空；手动定位必须主动撤销本集的预读。 */
  function resetAdvance(newMedia:boolean) {
    if (newMedia) {
      skipNext=false
      prefetchedKey=undefined
      prefetchRequest=undefined
    } else {
      discardNext()
    }
    secondsLeft.value=0
    advanceAt=0
  }

  /** 用户选择重播时重新允许本集结束后的连播。 */
  function allowNext() {
    skipNext=false
  }

  return {autoplay,sleepMode,sleepOptions,secondsLeft,countdownMs,setSleep,advance,toggleAutoplay,cancelNext,resetAdvance,allowNext}
}
