import { invoke } from '@tauri-apps/api/core'
import { backgroundFailure } from '@/features/settings/model/settings'
import { isMediaServer, type Source } from '@/shared/media/domain'
import type { DesktopWorkspace } from './useDesktopWorkspace'
import type { useDirectoryBrowser } from './useDirectoryBrowser'

/** 协调后台增量刷新、网络恢复与用户手动刷新。 */
export function useSourceRefresh(workspace:DesktopWorkspace,actions:Pick<ReturnType<typeof useDirectoryBrowser>,'directory'|'connectionIssue'|'browse'>) {
  const {
    active,trail,singleLibrary,items,loading,failure,unified,disconnected,smart,indexed,
    invalidateMovies,fail,editor,playing,directoryCache,updates,seasonReport,checkSeasons,stopChecking,
    retrying,past,future,begin,scanIndex,library,enrich,localView,localPage,menu,visible,completed,
    syncProgress,refreshDetail,refreshProgress,invalidate
  }=workspace
  const {directory,connectionIssue,browse}=actions

  /** 只在当前片库可见时运行，恢复窗口后仍保留一段空闲时间。 */
  function visibilityChanged() {
    visible.value=!document.hidden
  }

  /** 手动检查抢占静默检查；取消操作不改变下次计划。 */
  async function checkNow(source:Source) {
    const success=await checkSeasons(source)
    if (success!==undefined) {
      completed(source.id,success)
    }
  }

  /** 取消时让出原生扫描资源，不能关闭刚接手的手动追剧任务。 */
  function cancelBackground(source:Source) {
    if (isMediaServer(source.kind)) {
      if (!seasonReport.value?.busy) {
        stopChecking()
      }
      return
    }
    void invoke('scan_cancel').catch(()=>{})
  }

  /** 只发布完整扫描；不清除筛选、详情、历史栈或当前季的滚动位置。 */
  async function refreshInBackground(source:Source,current:()=>boolean) {
    if (isMediaServer(source.kind)) {
      return (await checkSeasons(source,true))===true
    }
    const result=await scanIndex(source).catch(error=>{
      if (current() && error!=='cancelled') {
        backgroundFailure('scan')
      }
      throw error
    })
    if (current() && result.skipped) {
      backgroundFailure('scan')
    }
    if (!current() || result.skipped) {
      return false
    }
    indexed.value=result.entries
    updates.scan(source.id,result.entries,0)
    invalidateMovies()
    for (const page of [...past.value,...future.value]) {
      if (page.smart && page.source.id===source.id) {
        page.indexed=result.entries
        Object.assign(page,localView(page.trail))
      }
    }
    localPage(trail.value)
    void enrich(source)
    return true
  }

  /** 关闭菜单后刷新当前视图，不把智能片库的虚拟分组传给远端。 */
  function refreshSource(source:Source) {
    void syncProgress(true)
    refreshDetail(true)
    if (unified.value) {
      failure.value=''
      invalidateMovies()
      if (menu.value) {
        menu.value.open=false
      }
      return
    }
    if (!smart.value && (isMediaServer(source.kind) || source.kind==='dav' || source.kind==='dlna')) {
      return reloadDirectory(source)
    }
    invalidate(source.id)
    if (menu.value) {
      menu.value.open=false
    }
    if (!smart.value) {
      return browse(source,trail.value)
    }
    return library(source,true)
  }

  /** 原地重试，不清除片库、当前分类或收藏；迟到的结果不覆盖已经离开的页面。 */
  async function reloadDirectory(source:Source) {
    if (retrying.value || loading.value) {
      return
    }
    retrying.value=true
    const current=begin()
    const path=trail.value
    const key=path.at(-1)?.key??''
    failure.value=''
    if (menu.value) {
      menu.value.open=false
    }
    try {
      const result=await directory(source,key,current,true)
      if (!current() || active.value?.id!==source.id) {
        return
      }
      if (!key && isMediaServer(source.kind) && result.length===1 && result[0].folder) {
        singleLibrary.value=true
        directoryCache.delete(source.id+':'+result[0].key)
        await browse(source,[result[0]])
        return
      }
      if (key.startsWith('series:') && result.length && result.every(item=>item.key.startsWith('season:'))) {
        await browse(source,path)
        return
      }
      items.value=result
    } catch (error) {
      if (!current()) {
        return
      }
      if (!connectionIssue(source,error)) {
        fail(error)
        return
      }
    } finally {
      retrying.value=false
    }
  }

  /** 网络恢复后仅重连当前受影响来源，后台播放期间不插入目录请求。 */
  function networkRestored() {
    refreshProgress()
    if (active.value && disconnected.value && !playing.value && !smart.value && !editor.value?.open) {
      void reloadDirectory(active.value)
    }
  }

  return {visibilityChanged,checkNow,cancelBackground,refreshInBackground,refreshSource,networkRestored}
}
