import { computed, type Ref } from 'vue'
import { collection } from '../model/collections'
import { arrangeHome, filmSets, type HomeLayout } from '../model/discovery'
import type { Card, Item, SavedTitle, Source } from '@/shared/media/domain'
import { isSeparated } from '../model/movieGroups'
import type { MovieLookup, MovieWork } from './useMovieLibrary'
import { usePagedShelves } from './useDirectoryPages'
import type { Shelf } from '../model/cinema'

interface LibraryView {
  items:Card[]
  source:Source
  works:MovieLookup
  layout:HomeLayout
  expanded:string
  search:string
  filmCards:Card[]
  trail:Item[]
}

/** 分栏缓存不可变目录的筛选结果。布局变化只排栏目，播放断点更新不重排评分。 */
export function useLibraryShelves(props:LibraryView,catalog:Ref<boolean>,progress:Ref<Map<string,SavedTitle>>,
  personal:Ref<{recent:Card[];favorites:Card[];finished:Card[]}>,workFor:(item:Card)=>MovieWork|undefined) {
  const finished=computed<Set<string>>(previous=>{
    const keys=new Set<string>()
    for (const [key,entry] of progress.value) {
      if (entry.finished) {
        keys.add(key)
      }
    }
    if (previous && previous.size===keys.size && [...keys].every(key=>previous.has(key))) {
      return previous
    }
    return keys
  })
  const movies=computed(()=>collection(props.items,'movies'))
  const shows=computed(()=>collection(props.items,'shows'))
  const folders=computed(()=>props.items.filter(item=>item.folder))
  const sets=computed(()=>filmSets(props.items,props.source.id,props.works))
  const unseen=computed(()=>collection(props.items,'unwatched',finished.value))
  const rated=computed(()=>collection(props.items,'topRated'))
  const recent=computed(()=>{
    const seen=new Set<MovieWork>()
    return personal.value.recent.filter(item=>{
      const group=workFor(item)
      if (!group || isSeparated(group)) {
        return true
      }
      if (seen.has(group)) {
        return false
      }
      seen.add(group)
      return true
    })
  })

  const catalogRows=[
    {label:'shortcuts',entries:computed<Card[]>(()=>[]),shape:'shortcuts'},
    {label:'unwatched',entries:unseen,shape:'poster'},
    {label:'topRated',entries:computed(()=>rated.value.length>1?rated.value:[]),shape:'poster'}
  ]
  const unifiedRows=[{label:'movies',entries:movies,shape:'poster'},{label:'shows',entries:shows,shape:'poster'}]
  const continuing=computed(()=>personal.value.recent)
  const sharedRows=[
    {label:'filmSets',entries:sets,shape:'poster'},
    {label:'favorites',entries:computed(()=>personal.value.favorites),shape:'favorites'},
    {label:'recentlyFinished',entries:computed(()=>personal.value.finished),shape:'resume'}
  ]

  /** 先过滤隐藏栏目，再读取对应的计算属性，避免无用的全库扫描。 */
  function home(unified:boolean) {
    const rows=[
      {label:'continueWatching',entries:unified?recent:continuing,shape:'resume'},
      ...(unified?unifiedRows:catalogRows),...sharedRows
    ]
    return arrangeHome(rows,props.layout).map(row=>({...row,entries:row.entries.value}))
  }

  /** 展开页不受首页栏目显隐影响，目录仍保留普通子文件夹。 */
  function rows():Shelf[] {
    const section=props.expanded
    switch (section) {
      case 'genres': return []
      case 'folders': return [{label:'folders',entries:collection(props.items,'folders'),shape:'wide'}]
      case 'filmSets':
      case 'unifiedSets': return [{label:'filmSets',entries:sets.value,shape:'poster'}]
      case 'unifiedMovies':
      case 'movies': return [{label:'movies',entries:movies.value,shape:'poster'}]
      case 'unifiedShows':
      case 'shows': return [{label:'shows',entries:shows.value,shape:'poster'}]
      case 'unified': {
        if (!props.search) {
          return home(true)
        }
        return [{label:'shows',entries:shows.value,shape:'poster'},{label:'movies',entries:movies.value,shape:'poster'}]
      }
      case 'continueWatching':
      case 'favorites':
      case 'recentlyFinished': {
        const key=section==='favorites'?'favorites':section==='continueWatching'?'recent':'finished'
        const term=props.search.trim().toLocaleLowerCase()
        const entries=personal.value[key].filter(item=>item.name.toLocaleLowerCase().includes(term))
        return [{label:section,entries,shape:key==='favorites'?'favorites':'resume'}]
      }
    }
    if (section.startsWith('filmSet:') || section.startsWith('unifiedSet:')) {
      return [{label:'filmSets',entries:props.filmCards,shape:'poster'}]
    }
    if (section) {
      const entries=section==='unwatched'?unseen.value:section==='topRated'?rated.value:collection(props.items,section)
      return [{label:section,entries,shape:'poster'}]
    }
    if (catalog.value && !props.search && props.items.length) {
      return home(false)
    }
    const showPersonal=(!props.trail.length || catalog.value) && !props.search
    return [
      ...showPersonal?[{label:'continueWatching',entries:personal.value.recent,shape:'resume'}]:[],
      {label:catalog.value?'movies':'videos',entries:movies.value,shape:catalog.value || props.source.kind==='dlna'?'poster':'wide'},
      {label:catalog.value?'shows':'collections',entries:catalog.value?shows.value:folders.value,shape:catalog.value?'poster':'wide'},
      ...showPersonal?[{label:'favorites',entries:personal.value.favorites,shape:'favorites'},
        {label:'recentlyFinished',entries:personal.value.finished,shape:'resume'}]:[]
    ]
  }

  return usePagedShelves(rows,()=>props.items,finished)
}
