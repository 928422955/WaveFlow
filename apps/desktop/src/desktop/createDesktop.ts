import { onBeforeUnmount, onMounted } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { getCurrentWindow } from '@tauri-apps/api/window'
import { provideTray } from '@/features/settings/composables/useDesktopTray'
import { loadArtChoices } from '@/features/library/model/customArt'
import { fileQueue, type Source,type Selection } from '@/shared/media/domain'
import { useDesktopWorkspace } from './useDesktopWorkspace'
import { useDirectoryBrowser } from './useDirectoryBrowser'
import { usePersonalShelf } from './usePersonalShelf'
import { useSourceManagement } from './useSourceManagement'
import { useSourceRefresh } from './useSourceRefresh'
import { useLibraryNavigation } from './useLibraryNavigation'
import { useServerFolders } from '@/features/library/composables/useServerFolders'

/** 连接桌面会话与功能模块，仅向各页面暴露自己的引用和操作。 */
export function createDesktop() {
  provideTray()
  let disposed=false
  let unsubscribe:(()=>void)|undefined
  let restoreAfterPlayback=false
  const workspace=useDesktopWorkspace({
    publishSeason:(...args)=>publishSeason(...args),
    connectionIssue:(...args)=>connectionIssue(...args),
    refreshInBackground:(...args)=>refreshInBackground(...args),
    cancelBackground:source=>cancelBackground(source),
    enableLibrary:source=>enableLibrary(source),
    openFiles,leavePlayer
  })
  const {publishSeason,cacheDirectory,directory,connectionIssue,browse}=useDirectoryBrowser(workspace,item=>choose(item))
  const {refreshShelf,updateShelf,eraseHistory,openSaved}=usePersonalShelf(workspace)
  const {leaveSourceMenu,selectSource,navigate,enableLibrary,startDav,switchMode,renewPlayback,requestRemoval,
  remove}=useSourceManagement(workspace,{browse,refreshShelf})
  const {visibilityChanged,checkNow,cancelBackground,refreshInBackground,refreshSource,networkRestored}=useSourceRefresh(workspace,{directory,connectionIssue,browse})
  const {openSection,filterLibrary,changeSort,showDetail,playDetail,choose,playFirst,openShow,pickHit}=useLibraryNavigation(workspace,{cacheDirectory,openSaved,browse,selectSource,navigate})
  const {
    sources,active,trail,rootTrail,singleLibrary,search,loading,failure,saved,shelf,section,detail,
    detailLoading,expired,movies,unified,layout,deferredSource,movieLoading,movieCards,needsLogin,
    disconnected,personal,unavailable,isCatalog,seasonPage,sortMode,posterSize,posterSizes,sectionName,
    heading,smart,scanning,canIndex,indexed,invalidateMovies,filtered,filmSet,filmOrder,films,filmCards,
    orderFilms,fail,settingsOpen,managedId,settingsTrigger,settingsTab,toggleSettings,queueGate,starting,
    editor,showEditor,removal,removalTarget,removing,erase,playing,player,cinema,intent,updates,seasonReport,
    stopChecking,canCheckSeasons,seasonStatus,retrying,past,future,restoredQueue,davScan,scraping,
    scrapeProgress,davProgress,cancelDav,enrich,finder,menu,sortMenu,dragging,pickFile,correction,editing,
    editName,editYear,editError,correcting,metadata,metadataKey,metadataSource,metadataSaving,metadataEnabled,
    metadataProvider,metadataError,editTitle,saveCorrection,showMetadata,configureMetadata,preference,
    supportsRefresh,queue,invalidate,travel
  }=workspace
  const folders=useServerFolders(workspace)

  /** 从统一首页重启时直接打开本机索引，选择具体来源后才请求对应目录。 */
  async function restore() {
    try {
      sources.value=await invoke<Source[]>('sources')
      starting.value=false
      void refreshShelf()
      const last=sources.value.find(entry=>entry.id===localStorage.getItem('lastSource'))??sources.value[0]
      if (last && sources.value.length>1 && localStorage.getItem('lastLibrary')==='unified') {
        active.value=last
        deferredSource.value=true
        section.value='unified'
        return
      }
      if (last) {
        await selectSource(last)
      }
    } catch (error) {
      fail(error)
    }
  }

  /** 结束跨来源播放后返回原来的滚动位置，不切换用户正在浏览的目录。 */
  function leavePlayer() {
    intent.value=undefined
    queueGate()
    playing.value=undefined
    workspace.detachPlayer(false)
    restoredQueue.value=undefined
    if (restoreAfterPlayback) {
      restoreAfterPlayback=false
      void restore()
      return
    }
    void refreshShelf()
    if (smart.value && active.value && !scanning.value) {
      void enrich(active.value)
    }
  }

  /** 切换为临时队列前保留当前断点，列表顺序沿用系统返回的选择顺序。 */
  function openFiles(paths:string[]) {
    const entries=fileQueue(paths)
    if (!entries.length) {
      return
    }
    playList(entries)
  }

  function playList(entries:Selection[]) {
    if(!entries.length){return}
    editor.value?.close()
    player.value?.remember()
    queueGate()
    restoredQueue.value=entries
    playing.value=entries[0]
  }

  /** 先处理系统传入的文件，返回片库后才恢复之前的来源，避免开片被离线服务器拖慢。 */
  async function startDesktop() {
    let opening=Promise.resolve()
    unsubscribe=await getCurrentWindow().listen('desktop-open',()=>{
      opening=opening.then(async()=>{
        const files=await invoke<string[]>('startup_files')
        if (!disposed && files.length) {
          if (settingsOpen.value) {
            await toggleSettings(false)
          }
          if (!disposed) {
            intent.value=undefined
            openFiles(files)
          }
        }
      }).catch(fail)
    }).catch(()=>undefined)
    if (disposed) {
      unsubscribe?.()
      return
    }
    const paths=await invoke<string[]>('startup_files').catch(()=>[])
    if (disposed) {
      return
    }
    if (paths.length && !playing.value) {
      starting.value=false
      openFiles(paths)
      if (playing.value) {
        restoreAfterPlayback=true
        return
      }
    }
    await restore()
  }

  onMounted(()=>{
    void loadArtChoices()
    document.addEventListener('visibilitychange',visibilityChanged)
    window.addEventListener('online',networkRestored)
    void startDesktop().finally(()=>{starting.value=false})
  })
  onBeforeUnmount(()=>{
    disposed=true
    unsubscribe?.()
    document.removeEventListener('visibilitychange',visibilityChanged)
    stopChecking()
    window.removeEventListener('online',networkRestored)
  })

  return {
    folders,
    shell:{editor,playing},
    library:{
      settingsOpen,menu,dragging,playing:workspace.foreground,starting,loading,failure,editor,active,needsLogin,showEditor,refreshSource,
      scanning,davProgress,cancelDav,scraping,scrapeProgress,pickFile,sources,unavailable,disconnected,retrying,
      personal,unified,movieLoading,movies,cinema,movieCards,filtered,rootTrail,trail,seasons:folders.choices,smart,search,
      singleLibrary,filmCards,updates,layout,showDetail,openShow,section,posterSize,detail,detailLoading,openSection,
      travel,playDetail,choose,playFirst,navigate,openSaved,updateShelf,editTitle,indexed,davScan,finder,shelf,
      pickHit,playList,refreshShelf
    },
    sidebar:{
      active,sources,sectionName,isCatalog,loading,scanning,search,openSection,filterLibrary,finder,needsLogin,
      unavailable,showEditor,disconnected,retrying,refreshSource,seasonReport,seasonStatus,stopChecking,menu,
      leaveSourceMenu,unified,selectSource,requestRemoval,pickFile,canCheckSeasons,checkNow,settingsTrigger,
      toggleSettings
    },
    toolbar:{
      active,past,future,travel,heading,detail,personal,unavailable,settingsOpen,search,section,isCatalog,seasonPage,
      layout,posterSize,unified,canIndex,smart,switchMode,filmSet,sortMenu,films,orderFilms,filmOrder,changeSort,
      sortMode,scanning,loading,retrying,refreshSource,playing,settingsTab
    },
    playback:{
      playing,player,intent,queue,shelf,dragging,leavePlayer,fail,renewPlayback,detachPlayer:workspace.detachPlayer
    },
    settings:{
      settingsTab,toggleSettings,posterSize,posterSizes,layout,unified,saved,erase,failure,showEditor
    },
    sourcePreferences:{
      managedId,active,sources,unified,supportsRefresh,preference,showEditor,canIndex,scanning,showMetadata,
      requestRemoval,failure,editor
    },
    editor:{
      failure,playing,expired,player,invalidate,selectSource,cacheDirectory,invalidateMovies,sources,managedId,fail,pickFile
    },
    dialogs:{
      correction,correcting,editing,editName,editYear,editError,saveCorrection,erase,eraseHistory,davScan,active,
      startDav,metadata,metadataKey,metadataEnabled,metadataProvider,metadataError,configureMetadata,scanning,
      metadataSaving,metadataSource,removal,removing,removalTarget,remove
    }
  }
}
