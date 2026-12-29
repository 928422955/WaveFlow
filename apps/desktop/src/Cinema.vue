<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { useI18n } from 'vue-i18n'
import { motion } from 'motion-v'
import { ArrowLeft, Bookmark, ChevronLeft, ChevronRight, Clapperboard, Folder, Heart, Info, Layers, ListVideo, MonitorPlay, Pencil, Play, RotateCcw, Star, Trash2, TvMinimalPlay } from 'lucide-vue-next'
import { collection, genreRepresentatives, isSeries } from './collections'
import { remoteWins } from './progress'
import type { Card, Credit, SearchHit } from './domain'
import type { MovieLookup, MovieWork } from './movieLibrary'
import type { useEpisodeUpdates } from './episodeUpdates'
import { arrangeHome, filmSets, relatedFilms, type HomeLayout } from './discovery'
import { fileKey, isSeparated, separateMovie } from './movieGroups'
import ChoiceMenu from './ChoiceMenu.vue'
import MediaInfo from './MediaInfo.vue'
import { useEpisodeDetails } from './episodeDetails'
import Artwork from './Artwork.vue'
import ArtworkEditor from './ArtworkEditor.vue'
import TitleLogo from './TitleLogo.vue'
import { artChoice } from './customArt'
import { isMediaServer, isSpecialSeason, checkpoint, clock, episodeGaps, qualityLabel, savedCover, selectionFor, type Item, type SavedTitle, type Source } from './domain'

const props=defineProps<{source:Source,sources:Source[],saved:SavedTitle[],items:Card[],trail:Item[],seasons:Item[],smart:boolean,search:string,playing:boolean,singleLibrary:boolean,expanded:string,posterSize:string,selection?:Card,detailLoading:boolean,
  filmCards:Card[],updates:ReturnType<typeof useEpisodeUpdates>,layout:HomeLayout,works:MovieLookup,progressMap:Map<string,SavedTitle>,unavailable:Set<string>}>()
const emit=defineEmits<{choose:[item:Item],navigate:[path:Item[]],startSeries:[item:Item],openSaved:[title:SavedTitle],updateShelf:[title:SavedTitle,remove:boolean],correct:[item:Item],expand:[label:string],details:[item:Card],copy:[item:Card],show:[hit:SearchHit,season?:number,special?:Item],back:[],playDetail:[item:Card,mode?:'resume'|'restart'],version:[value:string]}>()
const {t,locale}=useI18n()
const watchedDate=computed(()=>new Intl.DateTimeFormat(locale.value,{dateStyle:'medium'}))
const scroll=ref<HTMLElement>()
const lastFocus=ref<HTMLElement>()
const expanded=computed(()=>props.expanded)
const unifiedHome=computed(()=>expanded.value==='unified' && !props.search)
const sourceNames=computed(()=>new Map(props.sources.map(entry=>[entry.id,entry.name])))
const selectionSource=computed(()=>props.selection?sourceId(props.selection):props.source.id)
const libraryName=computed(()=>sourceNames.value.get(selectionSource.value))
const work=computed(()=>props.selection?workFor(props.selection):undefined)
const copyIndex=computed(()=>work.value?.copies.findIndex(hit=>hit.id===selectionSource.value && hit.item.key===props.selection?.key))
const copyOptions=computed(()=>work.value?.copies.map((hit,index)=>{
  const entry=props.progressMap.get(fileKey(hit.id,hit.item.key))
  const status=props.unavailable.has(hit.id)?t('offline'):hit===work.value?.recommended?t('recommendedCopy'):''
  const label=/^(video|dlna):/.test(hit.item.key)?hit.item.name:hit.item.key.split(/[\\/]/).at(-1)
  return {value:String(index),label:[sourceNames.value.get(hit.id),label,entry?.position?clock(entry.position):'',status].filter(Boolean).join(' · ')}
})??[])

/** 所有图片、详情和播放操作都使用封面对应的真实来源。 */
function sourceId(item:Card) {
  return item.sourceId??item.saved?.id??props.source.id
}

/** 按来源和文件定位作品，不用片名或者服务器内部编号跨源匹配。 */
function workFor(item:Card) {
  return props.works.get(fileKey(sourceId(item),item.key))
}

/** 手动切换只替换详情，不在浏览历史插入一层或沿用上一份文件的版本。 */
function selectCopy(value:string) {
  const hit=work.value?.copies[Number(value)]
  if (hit) {
    emit('copy',{...hit.item,sourceId:hit.id})
  }
}
const focusKey=ref('')
const story=ref<HTMLElement>()
const expandedStory=ref(false)
const clippedStory=ref(false)
const detailProgress=computed(()=>{
  const item=props.selection
  if (!item) {
    return
  }
  const version=item.selectedVersion
  const local=props.saved.find(entry=>!entry.pinned && entry.id===sourceId(item) && entry.key===item.key && (!version || entry.version===version))
  const remote=item.feature?.remote
  if (remote && remoteWins(remote,local,version,(item.versions?.length??0)>1)) {
    return remote
  }
  return local
})
const resumePosition=computed(()=>detailProgress.value?.finished?0:checkpoint(detailProgress.value?.position??0,detailProgress.value?.duration??0))
const limits=ref<Record<string,number>>({})
const progressByKey=computed(()=>{
  const positions=new Map<string,SavedTitle>()
  for (const entry of props.saved) {
    if (entry.id===props.source.id && !entry.pinned && !positions.has(entry.key)) {
      positions.set(entry.key,entry)
    }
  }
  return positions
})
const personal=computed(()=>{
  const names=new Map(props.sources.map(entry=>[entry.id,entry.name]))
  const recent:Card[]=[]
  const favorites:Card[]=[]
  const finished:Card[]=[]
  for (const entry of props.saved) {
    const target=entry.pinned?favorites:entry.finished?finished:recent
    const date=entry.finished && entry.updatedAt?watchedDate.value.format(entry.updatedAt*1000):''
    const detail=[names.get(entry.id),date].filter(Boolean).join(' · ')
    target.push({...savedCover(entry,detail),saved:entry})
  }
  return {recent,favorites,finished}
})
const season=computed(()=>props.trail.at(-1)?.key.startsWith('season:')?props.trail.at(-1):undefined)
const showKey=computed(()=>props.trail.at(-2)?.key??'')
const seasonNumber=computed(()=>Number(season.value?.detail.replace(/^#/,'')) || props.items[0]?.feature?.seasonNumber || 0)
const unread=computed(()=>new Set(season.value?props.updates.pending(props.source.id,showKey.value,seasonNumber.value):[]))

/** 下拉列表保留原始季名，只给有新增集的季加提示。 */
function seasonLabel(item:Item) {
  const count=props.updates.pending(props.source.id,showKey.value,Number(item.detail.replace(/^#/,''))).length
  return count && item.key!==season.value?.key?seasonName(item)+' · '+t('newEpisodes',{count},count):seasonName(item)
}

/** 按明确集号显示更新标识，不将未看过的旧集误标为新增。 */
function newEpisode(item:Card) {
  return unread.value.has(Number(/^(?:S\d+E|#)(\d+)$/.exec(item.detail)?.[1]))
}
const show=computed(()=>{
  const parent=season.value && props.trail.at(-2)
  return parent?workFor(parent):undefined
})
const showIndex=computed(()=>show.value?.copies.findIndex(hit=>hit.id===props.source.id && hit.item.key===props.trail.at(-2)?.key))
const showOptions=computed(()=>show.value?.copies.map((hit,index)=>{
  const count=props.updates.count(hit.id,hit.item.key)
  const status=props.unavailable.has(hit.id)?t('offline'):count?t('newEpisodes',{count},count):''
  return {value:String(index),label:[sourceNames.value.get(hit.id),hit.item.name,status].filter(Boolean).join(' · ')}
})??[])

const specialMismatch=ref(false)

/** 正季传季号；特别篇需要核对真实标题，不能按序号直接跳转。 */
function switchShow(index:string) {
  const hit=show.value?.copies[Number(index)]
  if (hit) {
    specialMismatch.value=false
    if (season.value && isSpecialSeason(season.value)) {
      emit('show',hit,0,episode.value)
      return
    }
    const number=season.value?.detail.replace(/^#/,'')??''
    emit('show',hit,/^\d+$/.test(number)?Number(number):undefined)
  }
}
const missingEpisodes=computed(()=>{
  if (!season.value || props.search) {
    return ''
  }
  const gaps=episodeGaps(props.items,season.value)
  return gaps.length?t('episodeGaps',{numbers:gaps.join(locale.value.startsWith('zh')?'、':', ')}):''
})
const episodeKey=ref('')
let previewTimer:number|undefined
const episode=computed(()=>{
  if (!season.value) {
    return
  }
  return props.items.find(item=>item.key===episodeKey.value)??props.items[0]
})
const episodeLabel=computed(()=>{
  if (!episode.value || !season.value) {
    return ''
  }
  return [seasonName(season.value),episode.value.detail,episode.value.name].filter(Boolean).join(' · ')
})
const overflow=ref<Record<string,{prev:boolean,next:boolean}>>({})
let observer:ResizeObserver|undefined
const catalog=computed(()=>props.smart && !props.trail.length || isMediaServer(props.source.kind) && props.trail.length===1)
const library=computed(()=>unifiedHome.value || !props.search && !expanded.value && (catalog.value || !!season.value))
const feature=computed(()=>season.value?props.trail.at(-2):props.smart && !props.trail.length && props.items.length===1?props.items[0]:undefined)
const hero=computed(()=>props.selection??(library.value?feature.value:undefined))
const scenic=computed(()=>hero.value && (hero.value.feature?.backdrop || artChoice(selectionSource.value,hero.value,true)?.missing===false))
const cover=computed(()=>hero.value && (hero.value.feature?.cover || artChoice(selectionSource.value,hero.value,false)?.missing===false))
const current=computed(()=>props.selection??episode.value??hero.value)
const position=computed(()=>props.selection?resumePosition.value:current.value && !watched(current.value)?progress(current.value):0)
const duration=computed(()=>props.selection?detailProgress.value?.duration:current.value && progressByKey.value.get(current.value.key)?.duration)
const episodeSource=computed(()=>season.value && !props.selection && !props.playing && !props.search &&
  isMediaServer(props.source.kind) && !props.unavailable.has(props.source.id)?props.source.id:'')
const showData=useEpisodeDetails(episodeSource,computed(()=>showKey.value.startsWith('series:')?showKey.value:''),80)
const episodeData=useEpisodeDetails(episodeSource,computed(()=>episode.value?.key??''),320)
const summary=computed(()=>episodeData.value?.[0].overview || current.value?.feature?.overview || showData.value?.[0].overview || hero.value?.feature?.overview)
const minutes=computed(()=>episodeData.value?.[0].minutes??current.value?.feature?.minutes??hero.value?.feature?.minutes)
const metadata=computed(()=>[episodeData.value?.[0],current.value?.feature,showData.value?.[0],hero.value?.feature])
const genresLabel=computed(()=>metadata.value.find(entry=>entry?.genres.length)?.genres.join(' / '))
const studios=computed(()=>metadata.value.find(entry=>entry?.studios?.length)?.studios??[])
const countries=computed(()=>metadata.value.find(entry=>entry?.countries?.length)?.countries?.join(' / '))
const ratingLabel=computed(()=>metadata.value.find(entry=>entry?.ageRating)?.ageRating)
const premiered=computed(()=>metadata.value.find(entry=>entry?.premiered)?.premiered)
const credits=computed(()=>{
  const people=new Map<string,Credit>()
  for (const entry of metadata.value) {
    for (const person of entry?.credits??[]) {
      const key=JSON.stringify([person.id||person.name,person.director])
      if (!people.has(key)) {
        people.set(key,person)
      }
    }
  }
  return [...people.values()]
})
const directors=computed(()=>credits.value.filter(person=>person.director))
const cast=computed(()=>credits.value.map(person=>({
  person,name:person.name,detail:person.director?t('director'):person.role,folder:false,key:'person:'+person.id,
  feature:{cover:!!person.id && !!person.tag,backdrop:false,tags:[person.id && person.tag || '',''] as [string,string],overview:'',genres:[],rating:null,minutes:null}
})))
const mediaVersion=computed(()=>{
  const versions=props.selection?.versions??episodeData.value?.[1]
  const preferred=props.selection?.selectedVersion??(episode.value && progressByKey.value.get(episode.value.key)?.version)
  return versions?.find(entry=>entry.id===preferred)??versions?.find(entry=>entry.active)??versions?.[0]
})
const editionFacts=computed(()=>{
  const selected=props.selection
  const version=selected?.versions?.find(entry=>entry.id===selected.selectedVersion)
  return qualityLabel(version)
})
const score=computed(()=>metadata.value.find(entry=>entry?.rating)?.rating)
const shortcuts=[
  {label:'catalog',icon:MonitorPlay},{label:'movies',icon:Clapperboard},{label:'shows',icon:TvMinimalPlay},
  {label:'favorites',icon:Heart},{label:'continueWatching',icon:ListVideo},{label:'genres',icon:Layers}
]
const genres=computed(()=>expanded.value==='genres'?genreRepresentatives(props.items):[])
const finishedKeys=computed(()=>new Set([...progressByKey.value].filter(([,entry])=>entry.finished).map(([key])=>key)))
const sets=computed(()=>({label:'filmSets',entries:filmSets(props.items,props.source.id,props.works),shape:'poster'}))
const filmography=shallowRef<{person:Credit,status:'loading'|'ready'|'failed',items:Card[]}>()
const recommendations=computed(()=>props.selection && !season.value && (catalog.value || expanded.value.startsWith('unified'))
  ?relatedFilms(props.selection,props.items,props.source.id,props.works):[])
const related=computed(()=>filmography.value?.items??recommendations.value)
const relatedHeading=computed(()=>filmography.value?t('personFilms',{name:filmography.value.person.name}):t('relatedFilms'))
const relatedRow=ref<HTMLElement>()

/** 同一人可能同时担任导演和演员，切换时按职务区分。 */
function isFeatured(person:Credit) {
  const active=filmography.value?.person
  return !!person.id && active?.id===person.id && active.director===person.director
}

/** 只向当前影片所属服务器查询。切片、返回或改选人物后忽略迟到的响应。 */
async function featurePerson(person:Credit) {
  if (!person.id || !current.value) {
    return
  }
  if (isFeatured(person) && filmography.value?.status!=='failed') {
    filmography.value=undefined
    return
  }
  const id=selectionSource.value
  const key=props.selection?.key??showKey.value
  const pending={person,status:'loading' as const,items:[]}
  filmography.value=pending
  delete limits.value.related
  try {
    const entries=await invoke<Item[]>('person_titles',{id,person:person.id,director:person.director})
    if (filmography.value!==pending) {
      return
    }
    const items=entries.filter(item=>item.key!==key).map(item=>({...item,sourceId:id}))
    filmography.value={person,status:'ready',items}
  } catch {
    if (filmography.value!==pending) {
      return
    }
    filmography.value={person,status:'failed',items:[]}
  }
  await nextTick()
  if (!props.playing && isFeatured(person)) {
    relatedRow.value?.scrollIntoView({block:'nearest'})
  }
}

/** 人物查询中的剧集可能不在已浏览目录中，使用其真实剧集键直接选季。 */
function openRelated(item:Card) {
  if (item.folder && item.sourceId) {
    emit('show',{id:item.sourceId,item,parent:'',series:null})
    return
  }
  details(item)
}

watch([()=>props.selection,selectionSource,episode],()=>{
  filmography.value=undefined
})
const shelves=computed<{label:string,entries:Card[],shape:string}[]>(()=>{
  const section=expanded.value
  const home=!props.trail.length || catalog.value
  const personalRows=[
    {label:'continueWatching',entries:personal.value.recent,shape:'resume'},
    {label:'favorites',entries:personal.value.favorites,shape:'favorites'},
    {label:'recentlyFinished',entries:personal.value.finished,shape:'resume'}
  ]
  if (section==='genres') {
    return []
  }
  if (section==='filmSets' || section==='unifiedSets') {
    return sets.value.entries.length?[sets.value]:[]
  }
  if (section.startsWith('filmSet:') || section.startsWith('unifiedSet:')) {
    const entries=props.filmCards
    return entries.length?[{label:'filmSets',entries,shape:'poster'}]:[]
  }
  if (['unified','unifiedMovies','unifiedShows'].includes(section)) {
    const movies={label:'movies',entries:props.items.filter(item=>!item.folder),shape:'poster'}
    const shows={label:'shows',entries:props.items.filter(isSeries),shape:'poster'}
    if (!unifiedHome.value) {
      const results=section==='unified'?[shows,movies]:[section==='unifiedMovies'?movies:shows]
      return results.filter(row=>row.entries.length)
    }
    const seen=new Set<MovieWork>()
    const recent=personal.value.recent.filter(item=>{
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
    return arrangeHome([{...personalRows[0],entries:recent},movies,shows,sets.value,...personalRows.slice(1)].filter(row=>row.entries.length),props.layout)
  }
  const saved=personalRows.find(row=>row.label===section)
  if (saved) {
    const term=props.search.trim().toLocaleLowerCase()
    const entries=saved.entries.filter(item=>item.name.toLocaleLowerCase().includes(term))
    return entries.length?[{...saved,entries}]:[]
  }
  if (section) {
    const entries=collection(props.items,section,finishedKeys.value)
    return entries.length?[{label:section,entries,shape:'poster'}]:[]
  }
  if (catalog.value && !props.search && props.items.length) {
    const unseen=collection(props.items,'unwatched',finishedKeys.value)
    const rated=collection(props.items,'topRated',finishedKeys.value)
    return arrangeHome([
      personalRows[0],
      {label:'shortcuts',entries:[],shape:'shortcuts'},
      {label:'unwatched',entries:unseen,shape:'poster'},
      sets.value,
      {label:'topRated',entries:rated.length>1?rated:[],shape:'poster'},
      ...personalRows.slice(1)
    ].filter(row=>row.label==='shortcuts' || row.entries.length),props.layout)
  }
  return [
    ...home && !props.search?personalRows.slice(0,1):[],
    {label:catalog.value?'movies':'videos',entries:props.items.filter(item=>!item.folder),shape:catalog.value || props.source.kind==='dlna'?'poster':'wide'},
    {label:catalog.value?'shows':'collections',entries:props.items.filter(item=>item.folder),shape:catalog.value?'poster':'wide'},
    ...home && !props.search?personalRows.slice(1):[]
  ].filter(row=>row.entries.length)
})

/** 首屏限制渲染数量，逐段追加，不影响整个片库的搜索和播放队列。 */
function visibleCount(label:string) {
  return limits.value[label]??(library.value?24:60)
}

/** 接近横向分区末端再挂载下一批海报，普通网格也可手动加载。 */
function reveal(label:string,total:number) {
  limits.value[label]=Math.min(visibleCount(label)+(library.value?24:60),total)
}

/** 只有确实可以翻页时才显示箭头，端点变化以外的滚动不触发渲染。 */
function measureRail(rail:HTMLElement) {
  const label=rail.dataset.rail!
  const prev=rail.scrollLeft>1
  const next=rail.scrollLeft+rail.clientWidth<rail.scrollWidth-1
  const old=overflow.value[label]
  if (old?.prev!==prev || old.next!==next) {
    overflow.value[label]={prev,next}
  }
}

/** 横排数量和窗口宽度改变后重新测量边界。 */
function measureRails() {
  if (story.value && !expandedStory.value) {
    clippedStory.value=story.value.scrollHeight>story.value.clientHeight+1
  }
  for (const rail of scroll.value?.querySelectorAll<HTMLElement>('.rail')??[]) {
    measureRail(rail)
  }
}

onMounted(()=>{
  observer=new ResizeObserver(measureRails)
  observer.observe(scroll.value!)
})
onBeforeUnmount(()=>{
  cancelPreview()
  observer?.disconnect()
})
watch([shelves,library,related,cast,()=>props.selection,()=>props.posterSize],measureRails,{flush:'post'})
watch(summary,()=>{
  expandedStory.value=false
  clippedStory.value=false
})
watch([summary,expandedStory],measureRails,{flush:'post'})

/** 在滚动到视口末尾前增量加载，避免每个滚动事件都重建封面。 */
function railScroll(event:Event,label:string,total:number) {
  const target=event.currentTarget as HTMLElement
  measureRail(target)
  if ((library.value || label==='related') && visibleCount(label)<total && target.scrollLeft+target.clientWidth*1.5>=target.scrollWidth) {
    reveal(label,total)
  }
}

/** 进入某季时定位到最近的续播集；用户选集后不再跟随进度变化跳转。 */
watch([season,()=>props.items],async ([current],[previous])=>{
  cancelPreview()
  specialMismatch.value=false
  if (current===previous && props.items.some(item=>item.key===episodeKey.value)) {
    return
  }
  episodeKey.value=''
  if (!current) {
    return
  }
  const seasonKey=current.key.startsWith('season:.local:')?showKey.value+':'+current.detail:current.key
  const saved=props.saved.find(entry=>entry.id===props.source.id && entry.position && entry.season===seasonKey)
  const resume=props.items.findIndex(item=>item.key===saved?.key)
  const index=resume>=0?resume:props.items.findIndex(newEpisode)
  await highlightEpisode(index)
},{immediate:true,flush:'post'})

/** 选中实际存在的分集并恢复可见范围，不触发播放。 */
async function highlightEpisode(index:number) {
  if (index<0) {
    return
  }
  episodeKey.value=props.items[index].key
  limits.value.videos=Math.max(24,index+1)
  await nextTick()
  const card=scroll.value?.querySelector<HTMLElement>('.current-episode')
  const rail=card?.closest<HTMLElement>('.rail')
  if (card && rail) {
    rail.scrollLeft=card.getBoundingClientRect().left-rail.getBoundingClientRect().left-(rail.clientWidth-card.clientWidth)/2
  }
}

/** 切源只接受核对过的目标键；没有匹配时原页保持可用。 */
function selectSpecial(key?:string) {
  specialMismatch.value=!key
  if (key) {
    void highlightEpisode(props.items.findIndex(item=>item.key===key))
  }
}

/** 鼠标短暂划过不跳集，资料请求另行防抖。 */
function previewEpisode(item:Card) {
  cancelPreview()
  if (!season.value || props.playing || item.key===episode.value?.key) {
    return
  }
  previewTimer=window.setTimeout(()=>{
    episodeKey.value=item.key
  },160)
}

/** 换页、移开或键盘操作时，取消尚未生效的悬停预览。 */
function cancelPreview() {
  window.clearTimeout(previewTimer)
}

/** 海报只展示已有资料，剧集不把某一集时长误作全剧时长。 */
function posterFacts(item:Card) {
  if (isSeries(item)) {
    const group=item.sourceId && workFor(item)
    const count=group && !isSeparated(group)?props.updates.total(group.copies):props.updates.count(sourceId(item),item.key)
    if (count) {
      return t('newEpisodes',{count},count)
    }
  }
  if (item.setName) {
    return t('filmCount',{count:item.parts})
  }
  const duration=!item.folder && item.feature?.minutes?t('minutes',{n:item.feature.minutes}):''
  const genre=item.feature?.genres[0]
  if (item.sourceId) {
    const group=workFor(item)
    const label=group && group.copies.length>1 && !isSeparated(group)?t('copyCount',{count:group.copies.length}):sourceNames.value.get(item.sourceId)
    return [label,item.detail,duration].filter(Boolean).join(' · ')
  }
  return [item.detail,duration,genre].filter(Boolean).join(' · ')
}

/** 只让当前季的卡片更新上方简介，方向键不自动开播。 */
function focusCard(event:FocusEvent,item:Card) {
  cancelPreview()
  focusKey.value=(event.target as HTMLElement).dataset.card!
  if (season.value) {
    episodeKey.value=item.key
  }
}

/** 切换页面时仅重置可视层；历史记录随后恢复具体位置。 */
watch([()=>props.source.id,()=>props.trail,()=>props.search,expanded,()=>props.selection],()=>{
  toTop()
})

/** 同页排序或再次进入首页时归位，历史恢复仍能重建已展开的横排。 */
function toTop() {
  cancelPreview()
  limits.value={}
  focusKey.value=''
  expandedStory.value=false
  clippedStory.value=false
  scroll.value?.scrollTo(0,0)
  for (const rail of scroll.value?.querySelectorAll('.covers')??[]) {
    rail.scrollLeft=0
  }
}

/** 保存纵向位置、每条横排的偏移以及最后操作的封面。 */
function capture() {
  const rails=Array.from(scroll.value?.querySelectorAll<HTMLElement>('[data-rail]')??[])
  return {top:scroll.value?.scrollTop??0,left:Object.fromEntries(rails.map(rail=>[rail.dataset.rail!,rail.scrollLeft])),
    limits:{...limits.value},focus:focusKey.value,episode:episodeKey.value,story:expandedStory.value,
    films:filmography.value?.status==='ready'?filmography.value:undefined}
}

/** 等待增量渲染的卡片挂载后再定位，不触发浏览器的自动滚动。 */
async function restoreView(view:ReturnType<typeof capture>) {
  limits.value=view.limits
  episodeKey.value=view.episode
  expandedStory.value=view.story
  filmography.value=view.films
  await nextTick()
  if (!scroll.value) {
    return
  }
  for (const rail of scroll.value.querySelectorAll<HTMLElement>('[data-rail]')) {
    rail.scrollLeft=view.left[rail.dataset.rail!]??0
  }
  scroll.value.scrollTop=view.top
  const cards=Array.from(scroll.value.querySelectorAll<HTMLElement>('[data-card]'))
  cards.find(card=>card.dataset.card===view.focus)?.focus({preventScroll:true})
}

defineExpose({capture,restoreView,toTop,selectSpecial,episode})

watch(()=>props.playing,async playing=>{
  if (playing) {
    lastFocus.value=document.activeElement as HTMLElement
    return
  }
  await nextTick()
  lastFocus.value?.focus({preventScroll:true})
})

/** 续播卡绑定具体版本，跨源海报和收藏卡按文件读取状态。 */
function cardRecord(item:Card) {
  if (item.saved && !item.saved.pinned) {
    return item.saved
  }
  if (item.sourceId || item.saved) {
    return props.progressMap.get(fileKey(sourceId(item),item.key))
  }
  return progressByKey.value.get(item.key)
}

/** 按来源区分同名文件，收藏卡沿用对应来源的最新状态。 */
function watched(item:Card) {
  return cardRecord(item)?.finished
}

/** 多个来源可能有相同文件键，跨来源卡片必须使用自己的记录。 */
function progress(item:Card) {
  return cardRecord(item)?.position??0
}

/** 可靠匹配的作品共享收藏；没有匹配时保持旧的文件级收藏。 */
function isPinned(item:Card) {
  return workFor(item)?.pinned??props.saved.some(entry=>entry.pinned && entry.key===item.key && entry.id===sourceId(item))
}

/** 仅保留播放定位和封面字段，不持久化目录列表。 */
function pin(item:Card) {
  const entry=item.saved??selectionFor(item,sourceId(item),item.sourceId?[]:props.trail)
  emit('updateShelf',{...entry,id:entry.id!,pinned:true,position:0,duration:0},isPinned(item))
}

/** 按可见宽度翻动一个分区，保留少量重叠以便用户跟踪位置。 */
function slide(event:MouseEvent,direction:number) {
  const rail=(event.currentTarget as HTMLElement).closest('.shelf')?.querySelector('.rail')
  if (rail) {
    rail.scrollBy({left:direction*rail.clientWidth*0.84,behavior:matchMedia('(prefers-reduced-motion: reduce)').matches?'instant':'smooth'})
  }
}

/** 已有进度用底部橙线表达，不在封面中央重复时间。 */
function watchedPercent(item:Card) {
  const record=cardRecord(item)
  return record?.duration && !record.finished?Math.min(100,100*record.position/record.duration):0
}

/** 剧集进入季，单片进入详情，原始文件和续播卡保留快捷播放。 */
function details(item:Card) {
  if (item.folder) {
    choose(item)
    return
  }
  emit('details',item)
}

/** 播放不离开当前目录。 */
function choose(item:Card) {
  if (item.setName) {
    emit('expand',(expanded.value.startsWith('unified')?'unifiedSet:':'filmSet:')+item.setName)
    return
  }
  if (item.sourceId && item.folder) {
    const hit=workFor(item)?.copies.find(entry=>entry.id===item.sourceId && entry.item.key===item.key)
    if (hit) {
      emit('show',hit)
    }
    return
  }
  if (item.sourceId) {
    emit('playDetail',item,progress(item)?'resume':undefined)
    return
  }
  if (item.saved?.position && !item.saved.finished) {
    emit('playDetail',item,'resume')
    return
  }
  if (item.saved) {
    emit('openSaved',item.saved)
    return
  }
  emit('choose',item)
}

/** 统一首页的“查看全部”保留全库范围，不跳回当前单源分类。 */
function expandShelf(label:string) {
  if (unifiedHome.value && label==='filmSets') {
    emit('expand','unifiedSets')
    return
  }
  if (unifiedHome.value && ['movies','shows'].includes(label)) {
    emit('expand',label==='movies'?'unifiedMovies':'unifiedShows')
    return
  }
  emit('expand',label==='shortcuts'?'catalog':label)
}

/** 切换同一部剧的季，不在路径中叠加多个季。 */
function selectSeason(key:string) {
  const next=props.seasons.find(entry=>entry.key===key)
  if (next) {
    emit('navigate',[...props.trail.slice(0,-1),next])
  }
}

/** 本地季号随界面语言实时翻译，服务端季名称保留原文。 */
function seasonName(item:Item) {
  if (isSpecialSeason(item)) {
    return t('specials')
  }
  if (!item.key.startsWith('season:.local:')) {
    return item.name
  }
  return item.name?t('seasonNumber',{number:item.name}):t('otherEpisodes')
}

/** 单集页播放当前所选集，剧集主页才从服务端获取首季。 */
function primary(item:Item) {
  if (season.value) {
    if (episode.value) {
      emit('playDetail',episode.value,progress(episode.value)?'resume':undefined)
    }
    return
  }
  if (isSeries(item)) {
    emit('startSeries',item)
    return
  }
  emit('playDetail',item,position.value?'resume':undefined)
}

/** 生成简短的动作名称，不把文件夹标为可直接播放的影片。 */
function verb(item:Item) {
  if (isSeries(item) || item.key.startsWith('season:')) {
    return t('episodes')
  }
  return t(item.folder?'enter':'playing')
}

/** 方向键沿实际卡片位置移动，列数由当前窗口宽度决定。 */
function move(event:KeyboardEvent) {
  if (event.altKey || !['ArrowRight','ArrowLeft','ArrowDown','ArrowUp'].includes(event.key)) {
    return
  }
  const current=(event.target as HTMLElement).closest<HTMLElement>('.cover-card')
  if (!current || !scroll.value) {
    return
  }
  const cards=Array.from(scroll.value.querySelectorAll<HTMLElement>('.cover-card'))
  const bounds=current.getBoundingClientRect()
  const vertical=['ArrowUp','ArrowDown'].includes(event.key)
  const direction=['ArrowLeft','ArrowUp'].includes(event.key)?-1:1
  let best:HTMLElement|undefined
  let distance=Infinity
  for (const card of cards) {
    const rect=card.getBoundingClientRect()
    const deltaX=rect.left-bounds.left
    const deltaY=rect.top-bounds.top
    const forward=vertical?deltaY:deltaX
    const cross=Math.abs(vertical?deltaX:deltaY)
    if (forward*direction<=1 || (!vertical && cross>1)) {
      continue
    }
    const score=Math.abs(forward)+cross*1.2
    if (score<distance) {
      best=card
      distance=score
    }
  }
  event.preventDefault()
  best?.focus()
}

</script>

<template>
  <section ref="scroll" class="cinema" :data-poster-size="posterSize" @keydown="move">
    <motion.article v-if="hero && current" :key="hero.key" :initial="{opacity:0,y:10}" :animate="{opacity:1,y:0}" class="details" :class="{scenic,episodic:season && !selection}" :data-testid="selection?'movie-detail':'feature'">
      <Artwork v-if="scenic" :item="hero" :id="selectionSource" wide/>
      <div class="details-copy">
        <div class="title-stack">
          <Artwork v-if="!scenic && cover" :item="hero" :id="selectionSource"/>
          <TitleLogo :id="selectionSource" :item-key="hero.artKey ?? hero.key" :name="hero.name"/>
          <button class="play-pill" :data-testid="selection?'detail-play':'hero-play'" :disabled="!selection && !items.length"
            :style="{'--progress':position && duration?100*position/duration+'%':'100%'}"
            @click="selection?emit('playDetail',selection,position?'resume':undefined):primary(hero)">
            <Play v-if="!position" fill="currentColor"/>{{position?t('continuePlay'):!selection && !episode && isSeries(hero)?t('firstEpisode'):verb(current)}}
            <time v-if="position">{{clock(position)}}</time>
          </button>
          <div class="row actions">
            <button v-if="position" data-testid="detail-restart" :aria-label="t('restart')" @click="emit('playDetail',current,'restart')"><RotateCcw/></button>
            <button v-if="!selection && !season && isSeries(hero)" data-testid="episodes" :aria-label="t('episodes')" @click="choose(hero)"><Layers/></button>
            <button v-if="!selection && !current.folder" data-testid="details" :aria-label="t('details')" @click="details(current)"><Info/></button>
            <button v-if="!current.folder" :data-testid="selection?'detail-pin':'pin'" :aria-pressed="isPinned(current)" :aria-label="t(isPinned(current)?'unpin':'pin')" @click="pin(current)"><Bookmark :fill="isPinned(current)?'currentColor':'none'"/></button>
            <ArtworkEditor v-if="selection || isSeries(hero)" :key="selectionSource+hero.key" :id="selectionSource" :item="hero"/>
            <button v-if="selection && smart && !selection.saved && !selection.sourceId" data-testid="correct-title" :aria-label="t('correctTitle')" @click="emit('back');emit('correct',selection)"><Pencil/></button>
            <button v-if="selection?.saved && !selection.saved.pinned && !selection.saved.remoteOnly" data-testid="forget-progress" :aria-label="t(selection.saved.finished?'forgetFinished':'clearProgress')" @click="emit('updateShelf',selection.saved,true);emit('back')"><Trash2/></button>
          </div>
        </div>
        <div :key="current.key" class="synopsis">
          <h2 v-if="episode && !selection" data-testid="episode-title">{{episodeLabel}}</h2>
          <div class="facts">
            <div class="row fact-line">
              <span v-if="hero.detail">{{hero.detail}}</span>
              <span v-if="countries">{{countries}}</span>
              <span v-if="genresLabel">{{genresLabel}}</span>
              <span v-if="ratingLabel" class="media-badge">{{ratingLabel}}</span>
              <span v-if="mediaVersion?.info?.range" class="media-badge">{{mediaVersion.info.range}}</span>
            </div>
            <div class="row fact-line">
              <span v-if="minutes">{{t('minutes',{n:minutes})}}</span>
              <span v-if="libraryName" class="row fact-library"><Clapperboard/>{{libraryName}}</span>
              <span v-if="score" class="row fact-score" :aria-label="t('rating')"><Star fill="currentColor"/>{{score.toFixed(1)}}</span>
            </div>
          </div>
          <p v-if="selection || summary" ref="story" :data-testid="selection?'synopsis':'episode-story'" :class="{full:expandedStory}">{{summary || t(detailLoading?'loading':'noOverview')}}</p>
          <button v-if="clippedStory || expandedStory" class="read-more" :aria-expanded="expandedStory" @click="expandedStory=!expandedStory">{{t(expandedStory?'collapseStory':'expandStory')}}</button>
          <div v-if="directors.length" class="row credits">
            <span v-if="directors.length" class="directors"><small>{{t('director')}}</small>
              <template v-for="person in directors" :key="person.id??person.name">
                <button v-if="person.id" data-testid="director-films" :aria-pressed="isFeatured(person)" :data-tip="t('personFilms',{name:person.name})" @click="featurePerson(person)">{{person.name}}</button>
                <span v-else>{{person.name}}</span>
              </template>
            </span>
          </div>
          <div v-if="!selection && season && show && showOptions.length>1" class="row edition">
            <ChoiceMenu test-id="show-copy" :label="t('chooseCopy')" :model-value="String(showIndex)" :options="showOptions" @update:model-value="switchShow"/>
            <button class="copy-layout" data-testid="show-layout" @click="separateMovie(show,!isSeparated(show))">{{t(isSeparated(show)?'mergeFilm':'splitFilm')}}</button>
          </div>
          <small v-if="specialMismatch && !selection" data-testid="special-mismatch" role="status">{{t('specialMismatch')}}</small>
          <div v-if="selection" class="row edition">
            <ChoiceMenu v-if="selection.versions && selection.versions.length>1" test-id="detail-version" :label="t('version')" :model-value="selection.selectedVersion" :options="selection.versions.map(entry=>({value:entry.id,label:entry.title}))" @update:model-value="emit('version',$event)"/>
            <span v-else-if="selection.versions?.length" class="cut">{{selection.versions[0].title}}</span>
            <span v-if="editionFacts" data-testid="edition-facts">{{editionFacts}}</span>
            <template v-if="work && work.copies.length>1">
              <ChoiceMenu test-id="detail-copy" :label="t('chooseCopy')" :model-value="String(copyIndex)" :options="copyOptions" @update:model-value="selectCopy"/>
              <button class="copy-layout" data-testid="copy-layout" @click="separateMovie(work,!isSeparated(work))">{{t(isSeparated(work)?'mergeFilm':'splitFilm')}}</button>
            </template>
            <span v-else>{{sourceNames.get(selectionSource)}}</span>
          </div>
        </div>
      </div>
    </motion.article>
    <motion.div v-show="!selection" :key="expanded" :initial="{opacity:0,y:7}" :animate="{opacity:1,y:0}" class="sections">
    <div v-if="!season && trail.length && !(singleLibrary && trail.length===1)" class="row path">
      <button data-testid="up" :aria-label="t('returnTo')" @click="emit('navigate',trail.slice(0,-1))"><ArrowLeft/></button>
      <button @click="emit('navigate',[])">{{source.name}}</button>
      <template v-for="(entry,index) in trail" :key="entry.key">
        <ChevronRight/><button class="cut" @click="emit('navigate',trail.slice(0,index+1))">{{entry.name}}</button>
      </template>
    </div>
    <div v-if="genres.length" class="genres">
      <button v-for="[name,item] in genres" :key="name" data-testid="genre" class="cover-card" :data-card="'genre:'+name" @focus="focusKey='genre:'+name" @click="emit('expand','genre:'+name)">
        <Artwork v-if="item.feature?.backdrop" :item="item" :id="source.id" wide/>
        <strong>{{name}}</strong>
      </button>
    </div>
    <section v-for="shelf in shelves" :key="shelf.label" class="shelf">
      <div v-if="season || unifiedHome || !expanded && !(library && shelf.label==='continueWatching')" class="row shelf-heading">
        <ChoiceMenu v-if="season && shelf.label==='videos'" class="season" test-id="season" :label="t('episodes')" :model-value="season.key" :options="seasons.map(entry=>({value:entry.key,label:seasonLabel(entry)}))" @update:model-value="selectSeason"/>
        <div v-if="season && shelf.label==='videos'" class="row season-count">
          <button v-if="unread.size && !search" class="see-all" data-testid="read-episodes" :title="t('readEpisodes')" :aria-label="t('readEpisodes')" @click="updates.read(source.id,showKey,seasonNumber)">{{t('newEpisodes',{count:unread.size},unread.size)}} · {{t('dismissUpdates')}}</button>
          <small v-if="missingEpisodes" class="cut" data-testid="episode-gaps" :title="missingEpisodes">{{missingEpisodes}}</small>
          <small data-testid="season-count">{{t('episodeCount',{count:shelf.entries.length},shelf.entries.length)}}</small>
        </div>
        <h2 v-if="!season || shelf.label!=='videos'">{{t(shelf.label)}}<small class="sr-only">{{shelf.entries.length}}</small></h2>
        <button v-if="library && !season" class="see-all" :data-testid="'expand-'+shelf.label" @click="expandShelf(shelf.label)">{{t('seeAll')}}</button>
      </div>
      <div v-if="shelf.shape==='shortcuts'" class="covers rail shortcuts" data-rail="shortcuts" @scroll.passive="measureRail($event.currentTarget as HTMLElement)">
        <button v-for="link in shortcuts" :key="link.label" class="cover-card" :data-testid="'shortcut-'+link.label" :data-card="'shortcut:'+link.label" @focus="focusKey='shortcut:'+link.label" @click="emit('expand',link.label)">
          <span class="cover"><component :is="link.icon"/></span><span class="caption">{{t(link.label)}}</span>
        </button>
      </div>
      <div v-else class="covers" :data-rail="shelf.label" :aria-label="t(shelf.label.startsWith('genre:')?'genres':shelf.label)" :class="[shelf.shape,{rail:library}]" @scroll.passive="railScroll($event,shelf.label,shelf.entries.length)">
        <div v-for="item in shelf.entries.slice(0,visibleCount(shelf.label))" :key="JSON.stringify([sourceId(item),item.key,item.saved?.version])" class="tile">
          <button class="cover-card" :data-testid="item.setName?'film-set':item.saved?(item.saved.pinned?'favorite':item.saved.finished?'finished':'continue'):item.folder?'folder':'video'" :title="!item.setName && shelf.shape==='poster' && item.feature?.overview?undefined:item.name"
            :class="{'current-episode':episode?.key===item.key}" :aria-current="season && episode?.key===item.key?'true':undefined"
            @pointerenter="season && $event.pointerType==='mouse' && previewEpisode(item)" @pointerleave="cancelPreview" :data-card="JSON.stringify([shelf.label,sourceId(item),item.key,item.saved?.version])" @focus="focusCard($event,item)"
            @click="shelf.shape==='poster' || item.saved?.pinned?details(item):choose(item)">
            <span class="cover">
              <Artwork :item="item" :id="sourceId(item)" :poster="shelf.shape==='poster'" :wide="shelf.shape!=='poster' && !!item.feature?.backdrop"/>
              <span v-if="!item.setName && shelf.shape==='poster' && item.feature?.overview" class="poster-preview" data-testid="poster-preview">
                <span v-if="item.feature.genres.length" class="cut">{{item.feature.genres.join(' / ')}}</span>
                <span>{{item.feature.overview}}</span>
              </span>
              <span v-if="watchedPercent(item)" class="watched" :style="{'--watched':watchedPercent(item)+'%'}"></span>
              <span v-if="item.folder && !item.feature" class="folder-symbol"><Folder/></span>
              <span v-if="season && newEpisode(item)" class="episode-badge" data-testid="new-episode">{{t('newEpisode')}}</span>
              <span v-else-if="!item.setName && !watched(item) && !progress(item) && (shelf.shape==='poster' || season)" class="new-corner" :aria-label="t('unwatched')"></span>
              <span v-if="shelf.shape!=='poster' || item.folder && !item.feature?.overview" class="cover-action"><component :is="item.folder?ChevronRight:Play" fill="currentColor"/></span>
            </span>
            <template v-if="shelf.shape==='poster'">
              <span class="poster-title">
                <span class="caption">{{item.name}}</span>
                <span v-if="!item.setName && item.feature?.rating" class="poster-score" :aria-label="t('rating')+' '+item.feature.rating.toFixed(1)"><Star fill="currentColor"/>{{item.feature.rating.toFixed(1)}}</span>
              </span>
              <small class="poster-facts" data-testid="poster-facts">{{posterFacts(item)}}</small>
            </template>
            <span v-else class="caption" @click="season && $event.stopPropagation()"><span v-if="season" class="episode-no">{{item.detail.replace('#','')}}</span>{{item.name}}</span>
            <small v-if="item.saved?.position">{{t('remaining',{time:clock(item.saved.duration-item.saved.position)})}}</small>
            <small v-else-if="item.detail && !season && shelf.shape!=='poster'">{{item.detail}}</small>
            <small v-else-if="season && progress(item)">{{t('remaining',{time:clock((progressByKey.get(item.key)?.duration??0)-progress(item))})}}</small>
            <small v-else-if="season && item.feature?.minutes">{{t('minutes',{n:item.feature.minutes})}}</small>
          </button>
          <button v-if="shelf.shape==='poster' && !item.folder" class="quick-play" data-testid="quick-play" :aria-label="t('quickPlay')+' · '+item.name" @click="choose(item)"><Play fill="currentColor"/></button>
          <button v-if="!item.folder" class="tile-info" :aria-label="t('info')" @click="details(item)"><Info/></button>
        </div>
        <button v-if="visibleCount(shelf.label)<shelf.entries.length" class="load-more" @click="reveal(shelf.label,shelf.entries.length)">{{t('more')}}</button>
      </div>
      <template v-if="library">
        <button v-if="overflow[shelf.label]?.prev" class="slide prev" :aria-label="t('prevPage')" @click="slide($event,-1)"><ChevronLeft/></button>
        <button v-if="overflow[shelf.label]?.next" class="slide next" :aria-label="t('nextPage')" @click="slide($event,1)"><ChevronRight/></button>
      </template>
    </section>
    <section v-if="expanded==='favorites' && !search && !shelves.length" class="personal-empty" data-testid="favorites-empty">
      <Bookmark/><h2>{{t('noFavorites')}}</h2><p>{{t('favoriteHint')}}</p>
    </section>
    <p v-else-if="library && !season && items.length && !shelves.length" class="empty">{{t('hiddenShelves')}}</p>
    <p v-else-if="expanded && !shelves.length && !genres.length" class="empty">{{t(unifiedHome?'unifiedEmpty':'noItems')}}</p>
    </motion.div>
    <template v-if="hero && current">
      <section v-if="cast.length" class="shelf cast">
        <h2>{{t('castAndCrew')}}</h2>
        <div class="row rail" data-rail="cast" @scroll.passive="measureRail($event.currentTarget as HTMLElement)">
          <component :is="actor.person.id?'button':'div'" v-for="actor in cast" :key="actor.key+actor.name+actor.person.director" class="credit"
            :data-testid="actor.person.id && !actor.person.director?'actor-films':undefined" :aria-pressed="actor.person.id?isFeatured(actor.person):undefined"
            :data-tip="actor.person.id?t('personFilms',{name:actor.name}):undefined" @click="featurePerson(actor.person)">
            <span class="portrait" aria-hidden="true">
              <Artwork v-if="actor.feature.cover" :id="selectionSource" :item="actor"/>
              <template v-else>{{actor.name.slice(0,1)}}</template>
            </span>
            <span class="cut">{{actor.name}}</span><small v-if="actor.detail" class="cut">{{actor.detail}}</small>
          </component>
        </div>
        <button v-if="overflow.cast?.prev" class="slide prev" :aria-label="t('prevPage')" @click="slide($event,-1)"><ChevronLeft/></button>
        <button v-if="overflow.cast?.next" class="slide next" :aria-label="t('nextPage')" @click="slide($event,1)"><ChevronRight/></button>
      </section>
      <MediaInfo :key="current.key+mediaVersion?.id" :version="mediaVersion" :studios="studios" :premiered="premiered"/>
      <section v-if="filmography || related.length" ref="relatedRow" class="shelf related">
        <div class="row shelf-heading">
          <h2 class="cut">{{relatedHeading}}</h2>
          <button v-if="filmography" class="see-all" data-testid="close-person" @click="filmography=undefined">{{t('close')}}</button>
        </div>
        <div v-if="filmography && !related.length" class="row" role="status" data-testid="person-status">
          <small>{{t(filmography.status==='loading'?'loading':filmography.status==='failed'?'personFailed':'noPersonFilms')}}</small>
          <button v-if="filmography.status==='failed'" class="see-all" data-testid="retry-person" @click="featurePerson(filmography.person)">{{t('retry')}}</button>
        </div>
        <div v-else :key="relatedHeading" class="covers rail poster" data-rail="related" :aria-label="relatedHeading" @scroll.passive="railScroll($event,'related',related.length)">
          <div v-for="item in related.slice(0,visibleCount('related'))" :key="fileKey(sourceId(item),item.key)" class="tile">
            <button class="cover-card" :data-testid="filmography?'person-film':'related-film'" :data-card="'related:'+fileKey(sourceId(item),item.key)" @focus="focusCard($event,item)" @click="openRelated(item)">
              <span class="cover"><Artwork :item="item" :id="sourceId(item)" poster/></span>
              <span class="caption">{{item.name}}</span>
            </button>
          </div>
        </div>
        <button v-if="related.length && overflow.related?.prev" class="slide prev" :aria-label="t('prevPage')" @click="slide($event,-1)"><ChevronLeft/></button>
        <button v-if="related.length && overflow.related?.next" class="slide next" :aria-label="t('nextPage')" @click="slide($event,1)"><ChevronRight/></button>
      </section>
    </template>
  </section>
</template>
