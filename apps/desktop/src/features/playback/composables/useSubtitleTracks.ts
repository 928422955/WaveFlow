import { watch } from 'vue'
import { open } from '@tauri-apps/plugin-dialog'
import { backgroundFailure, subtitleDirectory } from '@/features/settings/model/settings'
import { autoSubtitleCandidate, subtitleIdentity, xunleiQuery } from '@/features/subtitles/model/subtitleSearch'
import { reviewed, reviewScope } from '@/features/subtitles/model/subtitleReviews'
import { seasonRank } from '@/features/subtitles/model/seasonPreference'
import { Captions, CaptionsOff } from 'lucide-vue-next'
import { preferredSubtitle, preferredSidecar, savedSidecar, subtitleExtensions, subtitlePreference, type CachedSubtitle, type Snapshot } from '@/shared/media/domain'
import type { PlaybackState } from './usePlaybackState'
import { playbackRequest } from '../services/playback'
import type { PlaybackCallbacks } from '../model/session'

/** 管理字幕匹配、挂载、校准和双字幕选择，旧代次的结果不写回新影片。 */
export function useSubtitleTracks(model:PlaybackState,
  callbacks:Pick<PlaybackCallbacks,'submitControl'|'action'|'subtitleNotice'|'adjust'>) {
  const {submitControl,action,subtitleNotice,adjust}=callbacks
  const {
    runtime,t,state,panel,notice,autoSubs,matching,matchStatus,online,mountedSubs,externalSubs,matchGate,
    serverSubs,checkingSource,applying,sourceError,playbackId,syncEnabled,tab,syncAnchor,subtitleVersion,
    resumeAt,scrubbing,scale,subPosition,subPreset,subtitleItem,seekClock,subtitles,primarySubtitle,
    selectedSub,bitmapSub,preferredSub,adjustmentFailed,rendition,progressKey,trackLabel
  }=model

  /** 按当前字幕事件跳转而不改延迟，拖动和断点确认期间不抢占时钟。 */
  async function jumpLine(next:boolean) {
    if (!selectedSub.value || resumeAt.value || scrubbing.value!==undefined || seekClock.value.target!==undefined) {
      return
    }
    if (await adjust(next?'nextSubtitle':'previousSubtitle')) {
      runtime.reportSeek=true
      runtime.nextSave=0
      notice.value?.show(Captions,t(next?'nextLine':'previousLine'))
    }
  }

  /** 先尝试来源自带字幕，失败只影响字幕面板，不阻止播放或在线搜索。 */
  async function applySource(index:number,automatic=false,secondary=false) {
    if (!automatic) {
      cancelMatch()
    }
    const revision=runtime.generation
    applying.value=true
    sourceError.value=false
    try {
      const trackId=await playbackRequest('source_subtitle_apply',{index,automatic,secondary,generation:playbackId.value})
      if (revision===runtime.generation) {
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
      if (revision===runtime.generation && error!=='cancelled') {
        sourceError.value=true
      }
    } finally {
      if (revision===runtime.generation) {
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
        ?await playbackRequest('attach',{path,generation:playbackId.value,restore:true})
        :(await playbackRequest('subtitle_apply',{id,index,name,provider,cachedOnly:true,generation:playbackId.value}))[1]
      if (revision!==runtime.generation) {
        return
      }
      externalSubs.set(track,choice)
      return track
    } catch (error) {
      if (revision===runtime.generation && error!=='cancelled' && localStorage.getItem(key)===raw) {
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
    const identity=subtitleIdentity(item)
    const {episode}=identity
    const query=xunleiQuery(item,identity)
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
      const [,entries]=await playbackRequest('public_subtitles',{generation:session,provider:'xunlei',query,episode})
      if (revision!==runtime.generation || !current() || online.value || !autoSubs.value || language!==preferredSub.value) {
        return
      }
      const scope=localStorage.getItem('subtitleReviews')?await reviewScope(session):''
      if (revision!==runtime.generation || !current()) {
        return
      }
      const hits=reviewed(entries.map(entry=>({...entry,provider:'xunlei' as const})),scope)
      matchStatus.value='matching'
      const preference=seasonRank(localStorage,item,snap.duration)
      let best=autoSubtitleCandidate(hits,item,language,snap.duration,undefined,subtitleVersion.value,preference)
      if (!best && hits.length && syncEnabled.value) {
        matchStatus.value='alias'
        const alias=await playbackRequest('original_title',{generation:session})
        if (revision!==runtime.generation || !current()) {
          return
        }
        matchStatus.value='matching'
        best=autoSubtitleCandidate(hits,item,language,snap.duration,alias,subtitleVersion.value,preference)
      }
      if (!best) {
        matchStatus.value='unmatched'
        return
      }
      if (revision!==runtime.generation || !current() || language!==preferredSub.value) {
        return
      }
      const choice:CachedSubtitle={provider:'xunlei',id:best.id,index:0,name:best.name}
      matchStatus.value='apply'
      const [id,track]=await playbackRequest('subtitle_apply',{...choice,generation:session,automatic:true})
      if (revision===runtime.generation && current()) {
        rememberExternal({...choice,id},track)
        matchStatus.value='matched'
      }
    } catch (error) {
      if (revision===runtime.generation && current()) {
        matchStatus.value=error==='cancelled'?'idle':matchStatus.value+'-failed'
        if (error!=='cancelled') {
          backgroundFailure('subtitles')
        }
      }
    } finally {
      if (revision===runtime.generation && current()) {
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
    void playbackRequest('cancel_auto_subtitle',{generation:playbackId.value}).catch(()=>{})
  }

  /** 获取当前媒体源的同名或关联字幕，先恢复手选项，再考虑自动选择。 */
  async function discover(revision:number,snap:Snapshot,saved:string|null,pendingSecondary?:number) {
    try {
      const entries=await playbackRequest('source_subtitles',{generation:playbackId.value})
      if (revision!==runtime.generation) {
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
        if (revision!==runtime.generation || !primary) {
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
      if (revision===runtime.generation && error!=='cancelled') {
        sourceError.value=true
      }
    } finally {
      if (revision===runtime.generation) {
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
    const revision=runtime.generation
    const track=subtitles.value.find(entry=>entry.id===id)
    if (!await adjust('secondarySubtitle',id) || revision!==runtime.generation) {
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
    const revision=runtime.generation
    const track=subtitles.value.find(entry=>entry.id===id)
    if (!track?.external || !playbackId.value || runtime.closing) {
      return
    }
    const primary=selectedSub.value===id
    const secondary=state.value?.secondarySubtitle===id
    cancelMatch()
    try {
      await playbackRequest('control',{action:{type:'removeSubtitle',value:id},generation:playbackId.value})
      if (revision!==runtime.generation) {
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
      if (revision===runtime.generation) {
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

  /** 单片延迟只保存播放器支持的范围，允许连续按键累加。 */
  function adjustDelay(seconds:number) {
    if (!state.value || !Number.isFinite(seconds)) {
      return
    }
    const delay=Math.max(-60,Math.min(60,Math.round(seconds*10)/10))
    void submitControl('delay',delay)
  }

  /** 恢复文字样式、字号与垂直位置，同时只清零当前版本的时间偏移。 */
  async function resetSubtitles() {
    syncAnchor.value=undefined
    if (primarySubtitle.value?.calibrated) {
      const session=playbackId.value
      try {
        await playbackRequest('subtitle_calibrate',{track:selectedSub.value,generation:session,language:preferredSub.value,edit:'reset'})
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

  /** 只读选择本地字幕，取消操作不改变当前轨道。 */
  async function attach() {
    const revision=runtime.generation
    const path=await open({multiple:false,filters:[{name:t('subtitle'),extensions:subtitleExtensions}]})
    if (path && revision===runtime.generation) {
      await attachPath(path)
    }
  }

  /** 选择和拖放共用当前会话的字幕入口，失败只提示字幕不可用，不阻断主播放。 */
  async function attachPath(path:string) {
    if (!state.value?.loaded || runtime.closing) {
      return
    }
    cancelMatch()
    const revision=runtime.generation
    try {
      const track=await playbackRequest('attach',{path,generation:playbackId.value})
      if (revision===runtime.generation) {
        chooseExternal({id:0,index:0,name:path.split(/[\\/]/).at(-1)??'',path},track)
        sourceError.value=false
      }
    } catch (error) {
      if (revision===runtime.generation && error!=='cancelled') {
        notice.value?.show(CaptionsOff,t('subDownloadFailed'))
      }
    }
  }

  watch([online,preferredSub],cancelMatch)
  watch([playbackId,selectedSub],([generation,track])=>{
    const current=primarySubtitle.value
    if (!generation || !track || !current?.external || current.calibrated || bitmapSub.value) {
      return
    }
    void playbackRequest('subtitle_timeline',{generation,track,language:current.lang || preferredSub.value,save:false})
      .catch(error=>{
        if (error==='storage') {
          backgroundFailure('subtitles')
        }
      })
  })
  watch([playbackId,selectedSub,()=>state.value?.subDelay],()=>{
    syncAnchor.value=undefined
  })

  return {
    jumpLine,applySource,chooseExternal,restoreOnline,discover,chooseSecondary,rememberSubtitle,
    removeSubtitle,chooseSubtitle,toggleSubtitles,adjustDelay,resetSubtitles,attach,attachPath
  }
}
