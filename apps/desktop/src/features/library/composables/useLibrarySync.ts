import { onBeforeUnmount, onMounted, watch, type Ref } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { isMediaServer, requestGate, type Card, type Details, type Item, type SavedTitle, type Selection, type Source } from '@/shared/media/domain'
import { progressBatch, rememberProgress, remoteWins } from '@/shared/media/progress'
import { detailVersion } from '../model/versionChoice'

interface ProgressContext {
  active:Ref<Source|undefined>
  sources:Ref<Source[]>
  expired:Ref<Set<string>>
  playing:Ref<Selection|undefined>
  shelf:Ref<SavedTitle[]>
  shelfReady:Ref<boolean>
  unified:Ref<boolean>
  personal:Ref<boolean>
  needsLogin:Ref<boolean>
  detail:Ref<Card|undefined>
  detailLoading:Ref<boolean>
  trail:Ref<Item[]>
  filtered:Ref<Item[]>
  accountProgress:Map<string,Item[]>
  episodeKey:()=>string|undefined
  revision:()=>number
}

/** 账户进度、详情和回焦轮询单独管理，不依赖导航页面是否挂载。 */
export function useLibrarySync(context:ProgressContext) {
  const {active,sources,expired,playing,shelf,shelfReady,unified,personal,needsLogin,detail,detailLoading,
    trail,filtered,accountProgress}=context
  const progressCursors=new Map<string,number>()
  const progressGate=requestGate()
  let progressTimer:number|undefined
  const detailGate=requestGate()
  let pendingDetail:string|undefined

  /** 离开详情只取消本页的补查，不能打断选集和字幕的独立请求。 */
  function cancelDetail() {
    if (pendingDetail) {
      detailGate()
      detailLoading.value=false
      void invoke('cancel_detail',{request:pendingDetail}).catch(()=>{})
      pendingDetail=undefined
    }
  }
  watch(detail,cancelDetail,{flush:'sync'})
  /** 独立同步片库进度，不刷新目录；播放、换源或清理后丢弃旧请求。 */
  async function syncProgress(manual=false) {
    const current=progressGate()
    if (!shelfReady.value || playing.value || document.hidden || !active.value) {
      return
    }
    const targets=unified.value || personal.value?sources.value:[active.value]
    for (const source of targets) {
      const id=source.id
      if (!isMediaServer(source.kind) || expired.value.has(id)) {
        continue
      }
      const season=id===active.value?.id && !unified.value && !personal.value && trail.value.at(-1)?.key.startsWith('season:')
        ?filtered.value:undefined
      const {keys,next}=progressBatch(shelf.value,id,progressCursors.get(id),manual,season,context.episodeKey())
      const entries=await invoke<Item[]>('shelf_progress',{id,keys}).catch(()=>undefined)
      if (!current() || playing.value || document.hidden) {
        return
      }
      if (!entries || expired.value.has(id)) {
        continue
      }
      progressCursors.set(id,next)
      if (entries.length) {
        accountProgress.set(id,rememberProgress(accountProgress.get(id)??[],entries))
      }
    }
  }

  watch([shelfReady,()=>active.value?.id,unified,needsLogin],()=>syncProgress())
  watch(playing,title=>{
    if (title) {
      progressGate()
      cancelDetail()
    }
  },{flush:'sync'})

  /** 返回前台时同时读取账户进度和已打开的单片，不重载导航。 */
  function refreshProgress() {
    if (document.hidden || playing.value || document.querySelector('dialog[open]')) {
      return
    }
    void syncProgress()
    refreshDetail()
  }

  /** 只更新正在查看的原片，不打断播放或改动手选版本。 */
  function refreshDetail(manual=false) {
    const item=detail.value
    if (!item || playing.value || (!manual && pendingDetail) || document.hidden || document.querySelector('dialog[open]')) {
      return
    }
    const source=sources.value.find(entry=>entry.id===(item.sourceId??item.saved?.id??active.value?.id))
    if (source && isMediaServer(source.kind) && item.key.startsWith('video:')) {
      void loadDetail(source,item,true)
    }
  }

  /** 同一详情只接受最后一次请求；从其他设备返回时保留本机更晚的观看记录。 */
  async function loadDetail(source:Source,item:Card,background:boolean) {
    cancelDetail()
    const revision=context.revision()
    const latest=detailGate()
    const request=crypto.randomUUID()
    pendingDetail=request
    detailLoading.value=!background
    try {
      const [feature,versions]=await invoke<Details>('item_details',{id:source.id,key:item.key,request})
      if (!latest() || revision!==context.revision() || item!==detail.value || playing.value) {
        return
      }
      const current=detail.value
      const prior=current.feature
      const remote=feature.remote
      const records=shelf.value.filter(entry=>entry.id===source.id && entry.key===item.key && !entry.pinned)
      const local=records[0]
      const recent=remote && remoteWins(remote,local,remote.version??undefined,versions.length>1)?remote.version:undefined
      if (remote) {
        const entry={key:item.key,name:item.name,folder:false,detail:item.detail,feature}
        accountProgress.set(source.id,rememberProgress(accountProgress.get(source.id)??[],[entry]))
      }
      current.versions=versions
      current.selectedVersion=detailVersion(versions,current.selectedVersion,recent??local?.version)
      current.feature={...feature,overview:feature.overview||prior?.overview||'',
        filmSet:feature.filmSet??prior?.filmSet,movieIds:feature.movieIds??prior?.movieIds,
        genres:feature.genres.length?feature.genres:prior?.genres??[],
        rating:feature.rating??prior?.rating??null,minutes:feature.minutes??prior?.minutes??null,
        tags:[feature.tags[0]||prior?.tags[0]||'',feature.tags[1]||prior?.tags[1]||''],
        cover:feature.cover||!!prior?.cover,backdrop:feature.backdrop||!!prior?.backdrop}
    } catch {
      return
    } finally {
      if (pendingDetail===request) {
        pendingDetail=undefined
      }
      if (latest() && revision===context.revision()) {
        detailLoading.value=false
      }
    }
  }

  onMounted(()=>{
    window.addEventListener('focus',refreshProgress)
    progressTimer=window.setInterval(refreshProgress,120000)
  })
  onBeforeUnmount(()=>{
    cancelDetail()
    progressGate()
    window.clearInterval(progressTimer)
    window.removeEventListener('focus',refreshProgress)
  })
  return {progressCursors,progressGate,detailGate,syncProgress,refreshDetail,refreshProgress,loadDetail}
}
