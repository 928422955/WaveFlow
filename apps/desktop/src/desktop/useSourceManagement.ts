import { invoke } from '@tauri-apps/api/core'
import { forgetArt } from '@/features/library/model/customArt'
import { useLists } from '@/features/library/stores/listStore'
import { isMediaServer, type Source, type Item } from '@/shared/media/domain'
import { forgetSource } from '@/shared/media/history'
import type { DesktopWorkspace } from './useDesktopWorkspace'
import type { useDirectoryBrowser } from './useDirectoryBrowser'
import type { usePersonalShelf } from './usePersonalShelf'

/** 管理来源切换、索引模式、重连和移除；取消或失败时保留原来源。 */
export function useSourceManagement(workspace:DesktopWorkspace,actions:Pick<ReturnType<typeof useDirectoryBrowser>,'browse'> &
  Pick<ReturnType<typeof usePersonalShelf>,'refreshShelf'>) {
  const {
    sources,active,trail,seasons,items,search,loading,failure,saved,accountProgress,section,detail,offline,
    expired,movies,unified,deferredSource,disconnected,smart,scanning,indexed,invalidateMovies,fail,managedId,
    editor,showEditor,removal,removalTarget,removing,playing,updates,past,begin,davScan,cancelScrape,library,
    localPage,menu,metadataError,progressCursors,progressGate,pushPage,invalidate,travel
  }=workspace
  const {refreshShelf,browse}=actions
  const lists=useLists()

  /** 语言选择层挂在窗口根节点；切入子菜单时不关闭来源面板。 */
  function leaveSourceMenu(event:FocusEvent) {
    if (!menu.value || menu.value.contains(event.relatedTarget as Node) || document.querySelector('.choice-list')) {
      return
    }
    menu.value.open=false
  }

  /** 已索引来源打开聚合视图，其他来源保留各自的原生目录。 */
  function selectSource(source:Source) {
    if (source.id!==active.value?.id || unified.value || deferredSource.value) {
      pushPage()
    }
    detail.value=undefined
    section.value=''
    if (menu.value) {
      menu.value.open=false
    }
    if (['local','dav'].includes(source.kind) && localStorage.getItem('smart:'+source.id)==='true') {
      return library(source)
    }
    return browse(source,[],true)
  }

  /** 聚合视图内仅切换索引层级，不把虚拟分组编号传给文件系统。 */
  function navigate(source:Source,path:Item[]) {
    const previous=past.value.at(-1)
    if (previous && previous.source.id===source.id && !previous.detail && previous.trail.length===path.length && previous.trail.every((item,index)=>item.key===path[index].key)) {
      return travel(-1)
    }
    pushPage()
    section.value=''
    if (!smart.value) {
      return browse(source,path,false,false,disconnected.value)
    }
    search.value=''
    localPage(path)
  }

  /** 首次递归读取远端前单独说明范围；已有索引只读取本机缓存。 */
  function enableLibrary(source:Source) {
    if (source.kind==='dav' && !localStorage.getItem('davIndexed:'+source.id)) {
      davScan.value?.showModal()
      return
    }
    localStorage.setItem('smart:'+source.id,'true')
    return library(source)
  }

  /** 首次授权后立即开始扫描；取消时允许在空片库直接重新开始。 */
  function startDav(source:Source) {
    davScan.value?.close()
    localStorage.setItem('smart:'+source.id,'true')
    return library(source,true)
  }

  /** 退出聚合界面返回原生文件夹，保留已有索引。 */
  function switchMode(source:Source) {
    invalidate(source.id)
    if (!smart.value) {
      return enableLibrary(source)
    }
    localStorage.removeItem('smart:'+source.id)
    return selectSource(source)
  }

  /** 从实际播放的条目找到失效来源，不切换用户正在浏览的片库。 */
  function renewPlayback() {
    const source=sources.value.find(entry=>entry.id===playing.value?.id)
    if (!source || !isMediaServer(source.kind) || editor.value?.open) {
      return
    }
    expired.value.add(source.id)
    showEditor(source)
  }

  /** 确认框绑定点击的来源，既不切换片库，也不向该来源发起连接。 */
  function requestRemoval(source:Source) {
    if (removing.value) {
      return
    }
    removalTarget.value=source
    if (menu.value) {
      menu.value.open=false
      menu.value.querySelector('summary')?.focus()
    }
    removal.value?.showModal()
  }

  /** 只清理目标来源；移除当前源才切换片库，最后一个来源移除后回到空状态。 */
  async function remove() {
    if (!removalTarget.value || removing.value) {
      return
    }
    const id=removalTarget.value.id
    removing.value=true
    try {
      await movies.preserveFavorites(id)
      if (playing.value?.id===id) {
        await workspace.player.value?.stopDetached()
        if (playing.value?.id===id) {
          return
        }
      }
      await invoke('remove_source',{id,activeId:active.value?.id})
      sources.value=sources.value.filter(source=>source.id!==id)
      if (managedId.value===id) {
        managedId.value=undefined
      }
      progressGate()
      accountProgress.delete(id)
      progressCursors.delete(id)
      invalidateMovies(true)
      invalidate(id)
      if (sources.value.length<2 && unified.value) {
        section.value=''
      }
      offline.value.delete(id)
      expired.value.delete(id)
      forgetSource(id)
      lists.reconcile(sources.value.map(entry=>entry.id),saved.value)
      updates.forget(id)
      forgetArt(id)
      saved.value=saved.value.filter(entry=>entry.id!==id)
      void refreshShelf()
      localStorage.removeItem('smart:'+id)
      localStorage.removeItem('davIndexed:'+id)
      if (active.value?.id!==id) {
        if (active.value && deferredSource.value && sources.value.length===1) {
          deferredSource.value=false
          void selectSource(active.value)
        }
        return
      }
      begin()
      cancelScrape()
      metadataError.value=''
      active.value=undefined
      deferredSource.value=false
      smart.value=false
      scanning.value=false
      localStorage.removeItem('lastSource')
      indexed.value=[]
      seasons.value=[]
      search.value=''
      items.value=[]
      trail.value=[]
      loading.value=false
      failure.value=''
      const next=sources.value[0]
      if (next) {
        void selectSource(next)
      }
    } catch (error) {
      fail(error)
    } finally {
      removing.value=false
      removal.value?.close()
    }
  }

  return {leaveSourceMenu,selectSource,navigate,enableLibrary,startDav,switchMode,renewPlayback,requestRemoval,
  remove}
}
