import { computed, ref, watch } from 'vue'
import { storeToRefs } from 'pinia'
import { useLibraryStore } from '../stores/libraryStore'
import { useHistoryStore } from '../stores/historyStore'
import { useSourceStore } from '@/features/sources/stores/sourceStore'
import { useSettingsStore } from '@/features/settings/stores/settingsStore'
import { useI18n } from 'vue-i18n'
import { directoryTitles, sortTitles } from '../model/collections'
import { homeLayout, moveFilm, orderedFilms } from '../model/discovery'
import { episodeOrder, isMediaServer, requestGate, selectionFor, type Item, type Selection } from '@/shared/media/domain'
import { fileKey } from '../model/movieGroups'
import { moviePosters, useMovieLibrary } from './useMovieLibrary'
import { mergeShelf } from '@/shared/media/progress'
import { episodeMask, hideSpoilers } from '@/shared/media/spoilers'
import { useDirectorySelection } from './useDirectoryPages'
import { matchedEpisodes, seasonEntry } from '../model/seasonFolders'

/** 片库数据、筛选与展示偏好由同一会话持有，切换路由不重建跨源索引。 */
export function useCatalog() {
  const {t,te}=useI18n()
  const {sources,active,offline,expired,needsLogin,disconnected}=storeToRefs(useSourceStore())
  const {trail,singleLibrary,seasons,items,search,loading,failure,section,detail,detailLoading,
    smart,scanning,indexed,grouped,unified,deferredSource,movieLoading,sortMode}=storeToRefs(useLibraryStore())
  const history=useHistoryStore()
  const {saved,shelfReady,accountShelf}=storeToRefs(history)
  const {accountProgress}=history
  const settings=useSettingsStore()
  const {posterSize}=storeToRefs(settings)
  const {posterSizes}=settings
  const rootTrail:Item[]=[]
  const shelf=computed(()=>{
    const records=accountShelf.value
    const source=active.value
    return source && isMediaServer(source.kind)?mergeShelf(records,source.id,items.value,trail.value):records
  })
  const canIndex=computed(()=>active.value?.kind==='local' || active.value?.kind==='dav')
  const movies=useMovieLibrary(sources,active,shelf,offline,expired)
  const layouts=ref({
    unified:homeLayout(true,localStorage.getItem('home:unified')),
    catalog:homeLayout(false,localStorage.getItem('home:catalog'))
  })
  const layout=computed({
    get:()=>layouts.value[unified.value?'unified':'catalog'],
    set:value=>{
      const scope=unified.value?'unified':'catalog'
      layouts.value[scope]=value
      localStorage.setItem('home:'+scope,JSON.stringify(value))
    }
  })
  watch([active,unified],([source,all])=>{
    if (source && all) {
      localStorage.setItem('lastLibrary','unified')
      return
    }
    localStorage.removeItem('lastLibrary')
  })
  const movieGate=requestGate()
  const movieRevision=ref(0)
  const movieCards=computed(()=>sortTitles(moviePosters(movies.works.value,search.value),sortMode.value))
  const personal=computed(()=>['favorites','continueWatching','recentlyFinished'].includes(section.value))
  const unavailable=computed(()=>(needsLogin.value || disconnected.value) && !personal.value && !unified.value && !detail.value && !items.value.length)
  const isCatalog=computed(()=>isMediaServer(active.value?.kind) && !!trail.value.length || smart.value)
  const seasonPage=computed(()=>!unified.value && !!seasonEntry(trail.value))
  const sectionName=computed(()=>unified.value?'unified':section.value.startsWith('genre:')?'genres':section.value||'home')
  const heading=computed(()=>{
    if (detail.value) {
      const item=detail.value
      if (hideSpoilers.value) {
        const source=item.sourceId??item.saved?.id??active.value?.id
        const record=source?movies.progress.value.get(fileKey(source,item.key)):undefined
        const parent=seasonPage.value && !item.saved && !item.sourceId?trail.value.at(-2):undefined
        return episodeMask(item,record,{parent})?.name??item.name
      }
      return item.name
    }
    if (seasonPage.value) {
      return trail.value.at(-2)?.name
    }
    if (section.value.startsWith('genre:')) {
      return section.value.slice(6)
    }
    if (section.value.startsWith('filmSet:') || section.value.startsWith('unifiedSet:')) {
      return section.value.slice(section.value.indexOf(':')+1)
    }
    if (section.value==='unifiedSets') {
      return t('filmSets')
    }
    return t(['movies','unifiedMovies'].includes(section.value)?'allMovies':['shows','unifiedShows'].includes(section.value)?'allShows':sectionName.value)
  })

  /** 仅展示已翻译的错误码，不将原始异常中的地址拼进页面。 */
  function fail(error:unknown) {
    const key='error.'+String(error)
    failure.value=te(key)?key:'error.other'
  }

  const needsMovies=computed(()=>unified.value || seasonPage.value || !!detail.value || saved.value.some(title=>title.pinned))

  /** 只有目录内容变化才使全库快照失效，不随前进后退重新读取。 */
  function invalidateMovies(clear=false) {
    movies.invalidate(clear)
    movieRevision.value++
  }

  watch([needsMovies,()=>sources.value.length,loading,scanning,movieRevision],async()=>{
    const current=movieGate()
    movieLoading.value=false
    if (!needsMovies.value || sources.value.length<2 || loading.value || scanning.value) {
      return
    }
    movieLoading.value=true
    try {
      await movies.load()
    } catch {
      if (current()) {
        fail('storage')
      }
    } finally {
      if (current()) {
        movieLoading.value=false
      }
    }
  })
  const selected=useDirectorySelection(items,search,sortMode,section)
  const filtered=computed(()=>{
    if (selected.value) {
      return selected.value
    }
    if ((smart.value && trail.value.length) || seasonEntry(trail.value)) {
      const entries=items.value.filter(item=>item.name.toLocaleLowerCase().includes(search.value.trim().toLocaleLowerCase()))
      return trail.value.at(-1)?.matchedSeason?matchedEpisodes(entries):episodeOrder(entries)
    }
    return directoryTitles(items.value,search.value,sortMode.value)
  })
  const filmSet=computed(()=>/^(?:filmSet|unifiedSet):(.+)$/.exec(section.value)?.[1])
  const orderKey=computed(()=>JSON.stringify(['filmOrder',unified.value?null:active.value?.id,filmSet.value]))
  const filmOrder=ref<string|null>(null)
  watch(orderKey,key=>{
    filmOrder.value=filmSet.value?localStorage.getItem(key):null
  },{immediate:true})
  const films=computed(()=>filmSet.value && active.value?orderedFilms(unified.value?movieCards.value:filtered.value,
    filmSet.value,active.value.id,unified.value?movies.byFile.value:new Map(),filmOrder.value):[])
  const filmCards=computed(()=>films.value.map(row=>row.item))

  /** 排序以完整系列为准，搜索结果不能覆盖隐藏影片的位置。 */
  function orderFilms(index?:number,step?:-1|1) {
    if (search.value || !filmSet.value) {
      return
    }
    const order=step && index!==undefined?moveFilm(films.value,index,step):null
    if (order===undefined) {
      return
    }
    try {
      if (order) {
        localStorage.setItem(orderKey.value,JSON.stringify(order))
      } else {
        localStorage.removeItem(orderKey.value)
      }
      filmOrder.value=order?JSON.stringify(order):null
    } catch {
      fail('storage')
    }
  }

  /** 从系列启动时固定这一次的队列，片源推荐变化不会重排正在播放的影片。 */
  function filmQueue(title:Selection) {
    const source=active.value
    if (!source || !filmSet.value || !filmCards.value.some(item=>(item.sourceId??source.id)===title.id && item.key===title.key)) {
      return
    }
    return filmCards.value.map(item=>{
      const id=item.sourceId??source.id
      if (id===title.id && item.key===title.key) {
        return title
      }
      return {...selectionFor(item,id,[]),version:movies.progress.value.get(fileKey(id,item.key))?.version}
    })
  }

  return {sources,active,trail,rootTrail,singleLibrary,seasons,items,search,loading,failure,saved,accountProgress,shelfReady,
    shelf,section,detail,detailLoading,offline,expired,movies,unified,layout,deferredSource,movieLoading,movieCards,
    needsLogin,disconnected,personal,unavailable,isCatalog,seasonPage,sortMode,posterSize,posterSizes,sectionName,
    heading,smart,scanning,canIndex,indexed,grouped,invalidateMovies,filtered,filmSet,filmOrder,films,filmCards,
    orderFilms,filmQueue,fail}
}

export type Catalog=ReturnType<typeof useCatalog>
