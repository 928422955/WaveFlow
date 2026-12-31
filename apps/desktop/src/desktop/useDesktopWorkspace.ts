import { computed, nextTick, onScopeDispose, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import { invoke } from '@tauri-apps/api/core'
import { backgroundFailure, type Section } from '@/features/settings/model/settings'
import { useEpisodeUpdates } from '@/features/library/composables/useEpisodeUpdates'
import { useSeasonCheck } from '@/features/library/composables/useSeasonCheck'
import { useLibraryRefresh } from '@/features/library/composables/useLibraryRefresh'
import { isMediaServer, requestGate, type Source, type Item, type Selection } from '@/shared/media/domain'
import type Player from '@/features/playback/components/Player.vue'
import type Cinema from '@/features/library/components/Cinema.vue'
import { useDesktopInput } from './useDesktopInput'
import { useCatalog } from '@/features/library/composables/useCatalog'
import type LibraryDialog from '@/features/library/components/LibraryDialog.vue'
import { useLibraryIndex } from '@/features/library/composables/useLibraryIndex'
import { usePageHistory } from '@/router/pageHistory'
import { loadPlayerPage } from '@/router'
import { useLibrarySync } from '@/features/library/composables/useLibrarySync'
import { useMetadata } from '@/features/library/composables/useMetadata'
import { useEpisodeQueue } from '@/features/playback/composables/useEpisodeQueue'

interface WorkspaceActions {
  publishSeason:(id:string,key:string,result:Item[])=>void
  connectionIssue:(source:Source,error:unknown)=>'login'|'offline'|undefined
  leavePlayer:()=>void
  openFiles:(paths:string[])=>void
  enableLibrary:(source:Source)=>void
  refreshInBackground:(source:Source,current:()=>boolean)=>Promise<boolean>
  cancelBackground:(source:Source)=>void
}

/** 组装片库、路由和跨页面引用，页面历史只保存轻量快照。 */
export function useDesktopWorkspace(actions:WorkspaceActions) {
  const {
    publishSeason,leavePlayer,connectionIssue,cancelBackground,refreshInBackground,enableLibrary,openFiles
  }=actions
  const {t,locale}=useI18n()
  const catalog=useCatalog()
  const {sources,active,trail,rootTrail,singleLibrary,seasons,items,search,loading,failure,saved,accountProgress,shelfReady,
    shelf,section,detail,detailLoading,offline,expired,movies,unified,layout,deferredSource,movieLoading,movieCards,
    needsLogin,disconnected,personal,unavailable,isCatalog,seasonPage,sortMode,posterSize,posterSizes,sectionName,
    heading,smart,scanning,canIndex,indexed,grouped,invalidateMovies,filtered,filmSet,filmOrder,films,filmCards,
    orderFilms,filmQueue,fail}=catalog
  const router=useRouter()
  const settingsOpen=computed(()=>router.currentRoute.value.name==='settings' || router.currentRoute.value.name==='detailSettings')
  const managedId=ref<string>()
  const settingsTrigger=ref<HTMLButtonElement>()
  let lastSection:Section='general'
  const settingsTab=computed<Section>({
    get:()=>settingsOpen.value?router.currentRoute.value.params.section as Section:lastSection,
    set:section=>{
      lastSection=section
      void history.replace('settings',section,!!detail.value).catch(fail)
    }
  })

  /** 设置作为命名视图覆盖片库，关闭后只恢复入口焦点，不重建片库。 */
  async function toggleSettings(open:boolean) {
    managedId.value=undefined
    try {
      await history.replace(open?'settings':'library',lastSection,!!detail.value)
      if (!open) {
        await nextTick()
        settingsTrigger.value?.focus({preventScroll:true})
      }
    } catch (error) {
      fail(error)
    }
  }

  const queueGate=requestGate()
  const showGate=requestGate()
  const starting=ref(true)
  const editor=ref<{open:boolean;showEditor:(source?:Source)=>void;close:()=>void}>()

  /** 连接表单和凭据只存在于来源编辑器组件中。 */
  function showEditor(source?:Source) {
    editor.value?.showEditor(source)
  }
  const removal=ref<InstanceType<typeof LibraryDialog>>()
  const removalTarget=ref<Source>()
  const removing=ref(false)
  const erase=ref<InstanceType<typeof LibraryDialog>>()
  const playing=ref<Selection>()
  let preparing=false
  function preparePlayback() {
    if (preparing) {
      return
    }
    preparing=true
    void invoke('prepare_player').catch(()=>{preparing=false})
  }

  watch(playing,item=>{
    performance.clearMarks('waveflow:open')
    if (item) {
      performance.mark('waveflow:open')
      preparePlayback()
    }
  },{flush:'sync'})
  const detached=ref(false)
  const foreground=computed(()=>detached.value?undefined:playing.value)
  const player=ref<InstanceType<typeof Player>>()
  const cinema=ref<InstanceType<typeof Cinema>>()
  const intent=ref<'resume'|'restart'>()
  const directoryCache=new Map<string,Item[]>()
  const updates=useEpisodeUpdates(localStorage)
  const {report:seasonReport,check:checkSeasons,stop:stopChecking}=useSeasonCheck(updates,publishSeason,connectionIssue)
  const canCheckSeasons=computed(()=>active.value && !unified.value && isMediaServer(active.value.kind) &&
    !needsLogin.value && !disconnected.value && updates.targets(active.value.id).length>0)
  const seasonStatus=computed(()=>{
    const report=seasonReport.value
    if (!report) {
      return ''
    }
    if (report.busy) {
      return t('checkingSeasons',{checked:report.checked,total:report.total})
    }
    const added=report.added?t('newEpisodes',{count:report.added},report.added):''
    const failed=report.failed?t('failedSeasons',{count:report.failed},report.failed):''
    return [added,failed].filter(Boolean).join(' · ')||t('noNewEpisodes')
  })
  watch([()=>active.value?.id,unified,playing,disconnected,needsLogin],stopChecking,{flush:'sync'})
  const retrying=ref(false)
  type Page=NonNullable<ReturnType<typeof capturePage>>
  const history=usePageHistory<Page>(router,capturePage,restorePage,page=>!!page.detail)
  const {past,future}=history
  let navigation=0
  watch(()=>!!detail.value,selected=>{
    if (!selected && !foreground.value && (router.currentRoute.value.name==='detail' || router.currentRoute.value.name==='detailSettings')) {
      void history.replace(settingsOpen.value?'settings':'library',lastSection,false).catch(fail)
    }
  })
  const restoredQueue=ref<Selection[]>()
  const shelfGate=requestGate()
  const begin=requestGate()
  const davScan=ref<InstanceType<typeof LibraryDialog>>()
  const {scraping,scrapeProgress,davProgress,cancelScrape,cancelDav,scanIndex,library,enrich,localView,localPage}=
    useLibraryIndex(catalog,{playing,begin,updates,invalidate,connectionIssue,
      completed:(id,success)=>{completed(id,success)},clearError:()=>{metadataError.value=''}})
  const {finder,menu,sortMenu,dragging,pickFile}=
    useDesktopInput({active,playing:foreground,player,settingsOpen,search,openFiles,travel,toggleSettings,preparePlayback})
  const {correction,editing,editName,editYear,editError,correcting,metadata,metadataKey,metadataSource,metadataSaving,
    metadataEnabled,metadataProvider,metadataError,editTitle,saveCorrection,showMetadata,configureMetadata}=
    useMetadata({active,indexed,smart,trail,grouped,cancelScrape,invalidateMovies,invalidate,localPage,enrich,enableLibrary})
  const visible=ref(!document.hidden)
  const canAutoRefresh=computed(()=>!unified.value && !!active.value && (
    isMediaServer(active.value.kind)?updates.targets(active.value.id).length>0:
      smart.value && canIndex.value && !scanning.value && (active.value.kind==='local' || localStorage.getItem('davIndexed:'+active.value.id)==='true')
  ))
  const refreshReady=computed(()=>canAutoRefresh.value && visible.value && !playing.value && !loading.value &&
    !scanning.value && !retrying.value && !scraping.value && !correcting.value && !removing.value &&
    !seasonReport.value?.busy && !disconnected.value && !needsLogin.value && !failure.value)
  const {preference,completed}=useLibraryRefresh(localStorage,active,refreshReady,refreshInBackground,cancelBackground)

  /** 片库自动更新只作用于已建索引的目录或支持剧集检查的媒体服务。 */
  function supportsRefresh(source:Source) {
    if (isMediaServer(source.kind) || source.kind==='local') {
      return true
    }
    return source.kind==='dav' && localStorage.getItem('davIndexed:'+source.id)==='true'
  }
  const queue=useEpisodeQueue({playing,restoredQueue,active,trail,items,seasons,filtered,seasonPage,grouped})
  /** 独立小窗继续使用原片队列，切换片库目录只改变主窗口的浏览上下文。 */
  function detachPlayer(enabled:boolean) {
    if (enabled && !restoredQueue.value) {
      restoredQueue.value=queue.value
    }
    detached.value=enabled
  }
  const {progressCursors,progressGate,detailGate,syncProgress,refreshDetail,refreshProgress,loadDetail}=useLibrarySync({
    active,sources,expired,playing:foreground,shelf,shelfReady,unified,personal,needsLogin,detail,detailLoading,
    trail,filtered,accountProgress,episodeKey:()=>cinema.value?.episode?.key,revision:()=>navigation
  })

  let preload:number|undefined
  watch(()=>Boolean(sources.value.length || editor.value?.open),available=>{
    if (!available || !window.requestIdleCallback) {
      return
    }
    preload=window.requestIdleCallback(()=>{
      if (!playing.value) {
        void loadPlayerPage().catch(()=>{})
      }
    })
  },{once:true,flush:'post'})
  onScopeDispose(()=>{
    if (preload!==undefined) {
      window.cancelIdleCallback(preload)
    }
  })

  watch(()=>Boolean(active.value || sources.value.length || dragging.value==='video'),available=>{
    if (available) {
      preparePlayback()
    }
  },{once:true})

  watch([active,playing,scanning,settingsOpen,indexed],([source,item,busy,settings,entries],_,cleanup)=>{
    if (source?.kind!=='local' || item || busy || settings || entries.length<3 || localStorage.getItem('localOpenings')!=='on') {
      return
    }
    const timer=window.setTimeout(()=>{
      void invoke('analyze_openings',{id:source.id}).catch(()=>backgroundFailure('scan'))
    },10000)
    cleanup(()=>{
      window.clearTimeout(timer)
      void invoke('analyze_openings',{id:null}).catch(()=>{})
    })
  })

  watch(foreground,(item,previous)=>{
    if (!!item!==!!previous) {
      void history.replace(item?'player':'library',undefined,!!detail.value).catch(error=>{
        if (item && playing.value===item) {
          leavePlayer()
        }
        fail(error)
      })
    }
    if (item) {
      detailGate()
      detailLoading.value=false
      cancelDav()
      cancelScrape()
    }
  })

  /** 页面只持有不可变目录引用和轻量视图状态，不复制大列表。 */
  function capturePage() {
    if (!active.value || loading.value || failure.value) {
      return
    }
    return {source:active.value,deferred:deferredSource.value,trail:trail.value,items:items.value,seasons:seasons.value,
      smart:smart.value,indexed:indexed.value,single:singleLibrary.value,
      search:search.value,section:section.value,detail:detail.value,sort:sortMode.value,view:cinema.value?.capture()}
  }

  /** 新分支剪掉前进历史；单库和首季的自动跳转不额外入栈。 */
  function pushPage(target:'library'|'detail'='library') {
    if (!settingsOpen.value && !foreground.value) {
      void history.push(target).catch(fail)
    }
    navigation++
    detail.value=undefined
    detailLoading.value=false
  }

  /** 删除、重登、重新索引或刷新后不复用旧来源快照。 */
  function invalidate(id:string) {
    const keep=(page:Page)=>page.source.id!==id && page.detail?.saved?.id!==id && page.detail?.sourceId!==id &&
      (sources.value.length>1 || !page.section.startsWith('unified'))
    history.retain(keep)
    for (const key of directoryCache.keys()) {
      if (key.startsWith(id+':')) {
        directoryCache.delete(key)
      }
    }
    if (active.value?.id===id) {
      section.value=''
    }
    if (active.value?.id===id || detail.value?.saved?.id===id || detail.value?.sourceId===id) {
      detail.value=undefined
      detailLoading.value=false
      navigation++
    }
  }

  /** 前进后退只走桌面路由，播放和设置期间不穿透到片库。 */
  function travel(direction:number) {
    if (!foreground.value && !settingsOpen.value) {
      return history.travel(direction).catch(fail)
    }
  }

  /** 路由确认后恢复目录、过滤、焦点和滚动，不读取远端。 */
  async function restorePage(page:Page) {
    const revision=++navigation
    begin()
    cancelDav()
    cancelScrape()
    scanning.value=false
    loading.value=false
    failure.value=''
    metadataError.value=''
    active.value=page.source
    deferredSource.value=page.deferred
    localStorage.setItem('lastSource',page.source.id)
    smart.value=page.smart
    indexed.value=page.indexed
    singleLibrary.value=page.single
    seasons.value=page.seasons
    trail.value=page.trail
    items.value=page.items
    search.value=page.search
    sortMode.value=page.sort
    section.value=page.section
    detail.value=page.detail
    detailLoading.value=false
    await nextTick()
    if (revision===navigation && page.view) {
      await cinema.value?.restoreView(page.view)
    }
  }

  watch(locale,language=>{
    document.documentElement.lang=language
    localStorage.setItem('locale',language)
  },{immediate:true})

  return {
    revision:()=>navigation,foreground,detachPlayer,active,trail,singleLibrary,seasons,items,search,loading,failure,accountProgress,shelf,offline,expired,
    deferredSource,disconnected,smart,scanning,indexed,invalidateMovies,filtered,fail,directoryCache,updates,
    stopChecking,past,future,begin,cancelScrape,cancelDav,metadataError,sources,saved,shelfReady,movies,
    filmQueue,queueGate,erase,playing,restoredQueue,shelfGate,progressCursors,progressGate,section,detail,
    unified,managedId,editor,showEditor,removal,removalTarget,removing,davScan,library,localPage,menu,
    pushPage,invalidate,travel,seasonReport,checkSeasons,retrying,scanIndex,enrich,localView,visible,
    completed,syncProgress,refreshDetail,refreshProgress,detailLoading,sortMode,showGate,cinema,intent,
    sortMenu,loadDetail,rootTrail,layout,movieLoading,movieCards,needsLogin,personal,unavailable,isCatalog,
    seasonPage,posterSize,posterSizes,sectionName,heading,canIndex,filmSet,filmOrder,films,filmCards,
    orderFilms,settingsOpen,settingsTrigger,settingsTab,toggleSettings,starting,player,canCheckSeasons,
    seasonStatus,scraping,scrapeProgress,davProgress,finder,dragging,pickFile,correction,editing,editName,
    editYear,editError,correcting,metadata,metadataKey,metadataSource,metadataSaving,metadataEnabled,
    metadataProvider,editTitle,saveCorrection,showMetadata,configureMetadata,preference,supportsRefresh,queue
  }
}

export type DesktopWorkspace=ReturnType<typeof useDesktopWorkspace>
