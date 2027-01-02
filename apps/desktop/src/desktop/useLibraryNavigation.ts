import { nextTick } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import type { SortMode } from '@/features/library/model/collections'
import type { Card } from '@/shared/media/domain'
import { isMediaServer, isSpecialSeason, matchSpecial, episodeOrder, groupMedia, localSeasons, selectionFor, type Indexed, type SearchHit, type Source, type Item } from '@/shared/media/domain'
import { fileKey } from '@/features/library/model/movieGroups'
import type { DesktopWorkspace } from './useDesktopWorkspace'
import type { useDirectoryBrowser } from './useDirectoryBrowser'
import type { usePersonalShelf } from './usePersonalShelf'
import type { useSourceManagement } from './useSourceManagement'

/** 处理目录、详情、搜索结果与特别篇跳转，不跨来源复用条目标识。 */
export function useLibraryNavigation(workspace:DesktopWorkspace,
  actions:Pick<ReturnType<typeof useDirectoryBrowser>,'cacheDirectory'|'browse'> &
    Pick<ReturnType<typeof usePersonalShelf>,'openSaved'> & Pick<ReturnType<typeof useSourceManagement>,'selectSource'|'navigate'>) {
  const {
    sources,active,trail,singleLibrary,seasons,items,search,loading,failure,saved,section,detail,
    detailLoading,offline,movies,deferredSource,disconnected,sortMode,smart,indexed,filtered,filmQueue,fail,
    showGate,playing,cinema,intent,restoredQueue,begin,cancelScrape,cancelDav,localPage,sortMenu,loadDetail,
    pushPage
  }=workspace
  const {cacheDirectory,openSaved,browse,selectSource,navigate}=actions

  /** 从选集回到所属片库，再切到目标分类；已有目录只用内存快照。 */
  async function openSection(label:string) {
    const source=active.value
    if (!source || (loading.value && !['favorites','continueWatching','recentlyFinished','home'].includes(label))) {
      return
    }
    const target=label==='home'?'':label
    if (!target && deferredSource.value) {
      return selectSource(source)
    }
    const root=isMediaServer(source.kind) && !trail.value[0]?.key.startsWith('series:')?trail.value.slice(0,1):[]
    const nested=!target.startsWith('unified') && trail.value.length>root.length
    if (!nested && !detail.value && section.value===target && !search.value) {
      cinema.value?.toTop()
      return
    }
    pushPage()
    search.value=''
    section.value=target
    if (nested) {
      if (smart.value) {
        localPage([])
        return
      }
      await browse(source,root,!root.length,false,disconnected.value)
    }
  }

  /** 在详情开始输入时回到可筛选目录，不隐藏用户输入。 */
  function filterLibrary(term:string) {
    if (detail.value) {
      pushPage()
    }
    search.value=term
  }

  /** 排序只影响展示顺序，不重新扫描媒体库。 */
  function changeSort(mode:SortMode) {
    sortMode.value=mode
    if (sortMenu.value) {
      sortMenu.value.open=false
    }
    cinema.value?.toTop()
  }

  /** 优先显示已有资料，再按需补齐单片信息；迟到的响应不得污染下一页。 */
  async function showDetail(item:Card,replace=false) {
    const id=item.sourceId??item.saved?.id??active.value?.id
    const source=sources.value.find(entry=>entry.id===id)
    if (!source) {
      return
    }
    if (!replace) {
      pushPage('detail')
    }
    const existing=source.id===active.value?.id?items.value.find(entry=>entry.key===item.key):undefined
    const progress=movies.progress.value.get(fileKey(source.id,item.key))
    detail.value={...item,feature:existing?.feature??item.feature,selectedVersion:item.selectedVersion??item.saved?.version??(item.sourceId?progress?.version:undefined)}
    detailLoading.value=false
    if (!isMediaServer(source.kind) || item.folder) {
      return
    }
    await loadDetail(source,detail.value,false)
  }

  /** 已在详情明确选择继续或重播时，播放页不再询问第二次。 */
  function playDetail(item:Card,mode?:'resume'|'restart') {
    intent.value=mode
    if (item.sourceId) {
      const version=item.selectedVersion??item.saved?.version??movies.progress.value.get(fileKey(item.sourceId,item.key))?.version
      void openSaved({...selectionFor(item,item.sourceId,[]),version})
      return
    }
    if (item.saved) {
      void openSaved({...item.saved,version:item.selectedVersion??item.saved.version})
      return
    }
    if (active.value) {
      playing.value={...selectionFor(item,active.value.id,trail.value),version:item.selectedVersion}
      restoredQueue.value=filmQueue(playing.value)
    }
  }

  /** 按条目类型进入目录或以当前来源播放。 */
  function choose(item:Item) {
    if (!active.value) {
      return
    }
    if (item.folder) {
      void navigate(active.value,[...trail.value,item])
      return
    }
    playing.value=selectionFor(item,active.value.id,trail.value)
    restoredQueue.value=filmQueue(playing.value)
  }

  /** 从剧集横幅进入第一季并直接播放首个可用单集。 */
  function playFirst(item:Item) {
    pushPage()
    section.value=''
    if (smart.value && item.key.startsWith('["show"')) {
      localPage([item],true)
      if (filtered.value.length) {
        choose(filtered.value[0])
      }
      return
    }
    if (active.value && item.key.startsWith('series:')) {
      void browse(active.value,[...trail.value,item],false,true)
      return
    }
    choose(item)
  }

  /** 切换特别篇前先核对目标季和单集，不匹配时不改变当前来源或历史。 */
  async function openSpecial(source:Source,hit:SearchHit,special:Item,current:()=>boolean) {
    const revision=workspace.revision()
    const path=trail.value
    const valid=()=>current() && revision===workspace.revision() && path===trail.value && !workspace.foreground.value
    const id=source.id
    try {
      const remote=isMediaServer(source.kind)
      const records=remote?[]:await invoke<Indexed[]>('indexed',{id})
      const files=remote?undefined:localSeasons(groupMedia(records).groups.get(hit.item.key)??[])
      const options=files?.options??await invoke<Item[]>('browse',{id,key:hit.item.key})
      if (!valid()) {
        return
      }
      const candidates=options.filter(item=>item.folder && isSpecialSeason(item))
      if (candidates.length!==1) {
        cinema.value?.selectSpecial()
        return
      }
      const season=candidates[0]
      const entries=files?files.groups.get(season.key)??[]:await invoke<Item[]>('browse',{id,key:season.key})
      if (!valid()) {
        return
      }
      const match=matchSpecial(special,entries)
      if (!match) {
        cinema.value?.selectSpecial()
        return
      }
      pushPage()
      section.value=''
      search.value=''
      if (remote) {
        const parent={key:hit.parent,name:source.name,folder:true,detail:''}
        cacheDirectory(id,hit.item.key,options)
        cacheDirectory(id,season.key,entries)
        seasons.value=episodeOrder(options)
        singleLibrary.value=false
        await browse(source,hit.parent?[parent,hit.item,season]:[hit.item,season])
      } else {
        selectIndexedShow(source,records,[hit.item,season])
      }
      await nextTick()
      if (current() && active.value?.id===id && trail.value.at(-1)?.key===season.key) {
        cinema.value?.selectSpecial(match.key)
      }
    } catch (error) {
      if (valid()) {
        fail(error)
      }
    }
  }

  /** 使用已读取的索引切换整剧，不发起新的递归扫描。 */
  function selectIndexedShow(source:Source,records:Indexed[],path:Item[]) {
    cancelDav()
    cancelScrape()
    active.value=source
    deferredSource.value=false
    localStorage.setItem('lastSource',source.id)
    smart.value=true
    indexed.value=records
    search.value=''
    localPage(path)
  }

  /** 进入整剧或切换片源时按真实季号定位，只加载选定来源，不混合不同版本的单集。 */
  async function openShow(hit:SearchHit,preferredSeason?:number,special?:Item) {
    const latest=showGate()
    const source=sources.value.find(entry=>entry.id===hit.id)
    if (!source || !hit.item.folder) {
      return
    }
    if (preferredSeason===0) {
      if (special) {
        await openSpecial(source,hit,special,latest)
      }
      return
    }
    pushPage()
    section.value=''
    if (isMediaServer(source.kind)) {
      const parent={key:hit.parent,name:source.name,folder:true,detail:''}
      singleLibrary.value=false
      await browse(source,hit.parent?[parent,hit.item]:[hit.item],false,false,offline.value.has(source.id),preferredSeason)
      return
    }
    cancelDav()
    cancelScrape()
    const current=begin()
    loading.value=true
    failure.value=''
    try {
      const records=await invoke<Indexed[]>('indexed',{id:source.id})
      if (!current()) {
        return
      }
      const files=groupMedia(records).groups.get(hit.item.key)
      if (!files) {
        throw 'missing'
      }
      const split=localSeasons(files)
      const recent=saved.value.find(entry=>entry.id===source.id && entry.position && entry.season?.startsWith(hit.item.key+':'))
      const target=split.options.find(option=>Number(option.detail)===(preferredSeason??recent?.seasonNumber))
      selectIndexedShow(source,records,target?[hit.item,target]:[hit.item])
    } catch (error) {
      if (current()) {
        fail(error)
      }
    } finally {
      if (current()) {
        loading.value=false
      }
    }
  }

  /** 搜索结果使用所属来源播放；剧集则打开真实季列表，不串用当前来源。 */
  function pickHit(hit:SearchHit,version?:string) {
    const source=sources.value.find(entry=>entry.id===hit.id)
    if (!source) {
      return
    }
    const parent={key:hit.parent,name:source.name,folder:true,detail:''}
    if (hit.item.folder) {
      void openShow(hit)
      return
    }
    if (hit.series) {
      parent.key=JSON.stringify(['show',hit.series.toLocaleLowerCase(),null])
    }
    void openSaved({...selectionFor(hit.item,hit.id,parent.key?[{...parent,name:hit.series??''}]:[]),version})
  }

  return {openSection,filterLibrary,changeSort,showDetail,playDetail,choose,playFirst,openShow,pickHit}
}
