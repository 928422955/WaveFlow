<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, provide, ref, shallowReactive, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { Channel, invoke } from '@tauri-apps/api/core'
import { open } from '@tauri-apps/plugin-dialog'
import { getCurrentWebview } from '@tauri-apps/api/webview'
import { ArrowDownWideNarrow, Bell, Cast, Check, ChevronLeft, ChevronRight, HardDrive, Layers, LayoutGrid, Network } from 'lucide-vue-next'
import { sharedFolder, sourceProtocol, type ProviderKind } from './sharedFolder'
import AppTooltip from './AppTooltip.vue'
import { directoryTitles, sortModes, sortTitles, type SortMode } from './collections'
import ChoiceMenu from './ChoiceMenu.vue'
import WindowButtons from './WindowButtons.vue'
import UpdateMenu from './UpdateMenu.vue'
import SettingsPage from './SettingsPage.vue'
import { backgroundFailure, type Section } from './settings'
import LibraryNav from './LibraryNav.vue'
import HomeLayout from './HomeLayout.vue'
import { homeLayout, moveFilm, orderedFilms } from './discovery'
import { useEpisodeUpdates } from './episodeUpdates'
import { useSeasonCheck } from './seasonCheck'
import { useLibraryRefresh } from './libraryRefresh'
import { forgetArt, loadArtChoices } from './customArt'
import { mergeShelf, progressBatch, rememberProgress, remoteWins } from './progress'
import type { Card, Details } from './domain'
import { Diamond, Triangle, ArrowLeft, ChevronDown, Cloud, CloudOff, Eye, EyeOff, FolderOpen, Settings, Link2, Play, Plus, RefreshCw, Search, Server, Trash2, X } from 'lucide-vue-next'
import { nextSeason, sourceLocation, isMediaServer, isSpecialSeason, matchSpecial, episodeOrder, fileQueue, groupMedia, localSeasons, requestGate, restoredEpisodes, selectionFor, subtitleExtensions, videoExtensions, type Indexed, type SearchHit, type Source, type Item, type SavedTitle, type Selection } from './domain'
import { clearHistory, forgetSource, personalShelf, saveFavorites, saveTitle } from './history'
import { favoriteFor, fileKey } from './movieGroups'
import { moviePosters, useMovieLibrary } from './movieLibrary'
import Player from './Player.vue'
import Cinema from './Cinema.vue'
import LibraryEmpty from './LibraryEmpty.vue'
import LibrarySearch from './LibrarySearch.vue'

const {t,locale,te}=useI18n()
const settingsOpen=ref(false)
const managedId=ref<string>()
const settingsTab=ref<Section>('general')
const settingsTrigger=ref<HTMLButtonElement>()

/** 保留片库 DOM 和导航栈；关闭后焦点回到入口。 */
function toggleSettings(open:boolean) {
  managedId.value=undefined
  settingsOpen.value=open
  if (!open) {
    void nextTick(()=>settingsTrigger.value?.focus({preventScroll:true}))
  }
}
const locales=[{value:'zh-CN',label:'简体中文'},{value:'zh-TW',label:'繁體中文'},{value:'en',label:'English'}]
const sources=ref<Source[]>([])
const active=ref<Source>()
const expandedSource=computed(()=>managedId.value??active.value?.id??sources.value[0]?.id)
const sourceGroups=computed(()=>[
  {key:'servers',items:sources.value.filter(source=>isMediaServer(source.kind) || source.kind==='dlna')},
  {key:'network',items:sources.value.filter(source=>['dav','http','smb'].includes(sourceProtocol(source)))},
  {key:'local',items:sources.value.filter(source=>sourceProtocol(source)==='local')}
].filter(group=>group.items.length))

/** 同名协议不重复显示，网络地址仅用主机区分不同服务器。 */
function sourceSubtitle(source:Source) {
  const protocol=sourceProtocol(source)
  const kind=t(protocol==='local'?'folders':protocol==='http'?'urlSource':protocol)
  return [kind,sourceLocation(source)].filter(label=>label && label.toLowerCase()!==source.name.toLowerCase()).join(' · ')
}
const trail=ref<Item[]>([])
const rootTrail:Item[]=[]
const singleLibrary=ref(false)
const seasons=ref<Item[]>([])
const items=shallowRef<Item[]>([])
const search=ref('')
const finder=ref<InstanceType<typeof LibrarySearch>>()
const queueGate=requestGate()
const showGate=requestGate()
const loading=ref(false)
const starting=ref(true)
const saving=ref(false)
const failure=ref('')
const editor=ref<HTMLDialogElement>()
const removal=ref<HTMLDialogElement>()
const removalTarget=ref<Source>()
const removing=ref(false)
const erase=ref<HTMLDialogElement>()
const correction=ref<HTMLDialogElement>()
const editing=ref<Indexed>()
const editName=ref('')
const editYear=ref<number|''>('')
const editError=ref('')
const correcting=ref(false)
const metadata=ref<HTMLDialogElement>()
const metadataKey=ref('')
const metadataSource=ref('')
const metadataSaving=ref(false)
const metadataEnabled=ref(false)
const metadataProvider=ref<'tmdb'|'bangumi'>('tmdb')
const metadataError=ref('')
const scraping=ref(false)
const scrapeProgress=ref('')
const menu=ref<HTMLDetailsElement>()
const picking=ref(true)
const revealPassword=ref(false)
const endpointInput=ref<HTMLInputElement>()
const usernameInput=ref<HTMLInputElement>()
const requiresLogin=ref(false)
const reconnecting=ref<Source>()
const playing=ref<Selection>()
const player=ref<InstanceType<typeof Player>>()
const dragging=ref<'video'|'subtitle'>()
let dropListener:Promise<()=>void>|undefined
let restoreAfterPlayback=false
const saved=ref<SavedTitle[]>([])
const accountProgress=shallowReactive(new Map<string,Item[]>())
const progressCursors=new Map<string,number>()
const progressGate=requestGate()
const shelfReady=ref(false)
let progressTimer:number|undefined
const accountShelf=computed(()=>{
  let records=saved.value
  for (const [id,entries] of accountProgress) {
    records=mergeShelf(records,id,entries,[])
  }
  return records
})
const shelf=computed(()=>{
  const records=accountShelf.value
  const source=active.value
  return source && isMediaServer(source.kind)?mergeShelf(records,source.id,items.value,trail.value):records
})
const cinema=ref<InstanceType<typeof Cinema>>()
const section=ref('')
const detail=ref<Card>()
const detailLoading=ref(false)
const detailGate=requestGate()
const intent=ref<'resume'|'restart'>()
const directoryCache=new Map<string,Item[]>()
const updates=useEpisodeUpdates(localStorage)
const offline=ref(new Set<string>())
provide('offlineSources',offline)
const expired=ref(new Set<string>())
const movies=useMovieLibrary(sources,active,shelf,offline,expired)
const unified=computed(()=>section.value.startsWith('unified'))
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
const deferredSource=ref(false)
watch([active,unified],([source,all])=>{
  if (source && all) {
    localStorage.setItem('lastLibrary','unified')
    return
  }
  localStorage.removeItem('lastLibrary')
})
const movieLoading=ref(false)
const movieGate=requestGate()
const movieRevision=ref(0)
const movieCards=computed(()=>sortTitles(moviePosters(movies.works.value,search.value),sortMode.value))
const needsLogin=computed(()=>!!active.value && expired.value.has(active.value.id))
const disconnected=computed(()=>!!active.value && offline.value.has(active.value.id))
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
const personal=computed(()=>['favorites','continueWatching','recentlyFinished'].includes(section.value))
const unavailable=computed(()=>(needsLogin.value || disconnected.value) && !personal.value && !unified.value && !detail.value && !items.value.length)
const retrying=ref(false)
const isCatalog=computed(()=>isMediaServer(active.value?.kind) && !!trail.value.length || smart.value)
const seasonPage=computed(()=>!unified.value && trail.value.at(-1)?.key.startsWith('season:'))
const sortMode=ref<SortMode>('title')
const posterSizes=['compact','regular','large'] as const
const posterSize=ref(posterSizes.find(size=>size===localStorage.getItem('posterSize'))??'regular')
watch(posterSize,size=>localStorage.setItem('posterSize',size))
const sortMenu=ref<HTMLDetailsElement>()
const sectionName=computed(()=>unified.value?'unified':section.value.startsWith('genre:')?'genres':section.value||'home')
const heading=computed(()=>{
  if (detail.value) {
    return detail.value.name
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
type Page=NonNullable<ReturnType<typeof capturePage>>
const past=shallowRef<Page[]>([])
const future=shallowRef<Page[]>([])
let navigation=0
const restoredQueue=ref<Selection[]>()
const shelfGate=requestGate()
const providers:{label:string,kinds:ProviderKind[]}[]=[
  {label:'mediaServers',kinds:['fn','emby','jellyfin','dlna']},
  {label:'fileSources',kinds:['local','smb','dav','http']}
]
const icons={fn:Server,emby:Diamond,jellyfin:Triangle,dlna:Cast,local:FolderOpen,smb:Network,dav:Cloud,http:Link2}
const examples={emby:'http://nas.local:8096/emby',jellyfin:'http://nas.local:8096',fn:'http://nas.local:8005',dlna:'http://nas.local:8200/rootDesc.xml',dav:'https://nas.local/dav/',http:'https://example.org/video.mkv',local:'D:\\Movies',smb:'\\\\NAS\\Movies'}
const form=ref(newInput('fn'))
const serverForm=computed(()=>form.value.kind!=='smb' && isMediaServer(form.value.kind))
const begin=requestGate()
const scrapeGate=requestGate()
const smart=ref(false)
const scanning=ref(false)
const davProgress=ref<[number,number]>([0,0])
const davScan=ref<HTMLDialogElement>()
const canIndex=computed(()=>active.value?.kind==='local' || active.value?.kind==='dav')
const indexed=shallowRef<Indexed[]>([])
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
const grouped=computed(()=>groupMedia(indexed.value))
const filtered=computed(()=>{
  if ((smart.value && trail.value.length) || trail.value.at(-1)?.key.startsWith('season:')) {
    return episodeOrder(items.value.filter(item=>item.name.toLocaleLowerCase().includes(search.value.trim().toLocaleLowerCase())))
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
const baseQueue=computed(()=>{
  if (restoredQueue.value) {
    return restoredQueue.value
  }
  const source=active.value
  if (!source) {
    return []
  }
  const entries=seasonPage.value?episodeOrder(items.value):filtered.value
  return entries.filter(item=>!item.folder).map(item=>selectionFor(item,source.id,trail.value))
})
const upcoming=shallowRef<Selection[]>([])
const queue=computed(()=>upcoming.value.length?[...baseQueue.value,...upcoming.value]:baseQueue.value)

/** 临近季末仅预取下一季目录，不拉取视频字节、不写播放进度，失败不阻断当前集。 */
async function loadNextSeason(last:Selection) {
  const {season,id,seasonNumber}=last
  if (!id || !season || !seasonNumber) {
    return []
  }
  const series=season.slice(0,season.lastIndexOf(':'))
  if (season.startsWith('season:')) {
    const key='series:'+series.slice('season:'.length)
    const options=seasons.value.some(entry=>entry.key===season) && active.value?.id===id?seasons.value:await invoke<Item[]>('browse',{id,key})
    const matches=options.filter(entry=>Number(entry.detail.replace(/^#/,''))===seasonNumber+1 && entry.key.startsWith(series+':'))
    if (matches.length!==1) {
      return []
    }
    const target=matches[0]
    const entries=await invoke<Item[]>('browse',{id,key:target.key})
    const parent={name:last.seriesName??'',key,folder:true,detail:'',artKey:last.artKey}
    return episodeOrder(entries).filter(entry=>!entry.folder).map(item=>selectionFor(item,id,[parent,target]))
  }
  const catalog=active.value?.id===id && grouped.value.groups.has(series)?grouped.value:groupMedia(await invoke<Indexed[]>('indexed',{id}))
  const files=catalog.groups.get(series)??[]
  const parent=catalog.listing.find(item=>item.key===series)
  if (!parent) {
    return []
  }
  return episodeOrder(files).map(item=>selectionFor(item,id,[parent])).filter(entry=>entry.seasonNumber===seasonNumber+1)
}

watch([playing,()=>playing.value?.episode?baseQueue.value:undefined],([item,base],previous,onCleanup)=>{
  if (!item || base!==previous[1]) {
    upcoming.value=[]
  }
  if (!item?.episode || !item.seasonNumber || !base?.length || (base.length===1 && base[0]===item)) {
    return
  }
  const last=queue.value.at(-1)!
  if (last.season!==item.season || last.id!==item.id || !last.episode || last.episode-item.episode>1) {
    return
  }
  let cancelled=false
  onCleanup(()=>{cancelled=true})
  void loadNextSeason(last).then(entries=>{
    if (cancelled || !entries.length || !nextSeason(last,entries[0]) || entries[1]?.episode===1) {
      return
    }
    upcoming.value=[...upcoming.value,...entries]
  }).catch(()=>{})
})

watch(active,source=>{
  if (source && !playing.value) {
    void invoke('prepare_player').catch(()=>{})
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

watch(playing,item=>{
  if (item) {
    settingsOpen.value=false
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
function pushPage() {
  const page=capturePage()
  if (page) {
    past.value=[...past.value.slice(-23),page]
  }
  future.value=[]
  navigation++
  detail.value=undefined
  detailLoading.value=false
}

/** 删除、重登、重新索引或刷新后不复用旧来源快照。 */
function invalidate(id:string) {
  const keep=(page:Page)=>page.source.id!==id && page.detail?.saved?.id!==id && page.detail?.sourceId!==id &&
    (sources.value.length>1 || !page.section.startsWith('unified'))
  past.value=past.value.filter(keep)
  future.value=future.value.filter(keep)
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

/** 前进后退直接恢复快照；丢弃迟到的目录响应，布局挂载后再还原滚动和焦点。 */
async function travel(direction:number) {
  const from=direction<0?past:future
  const to=direction<0?future:past
  const page=from.value.at(-1)
  if (!page || playing.value) {
    return
  }
  const revision=++navigation
  const current=capturePage()
  if (current) {
    to.value=[...to.value.slice(-23),current]
  }
  from.value=from.value.slice(0,-1)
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

/** 只从已核对的季目录补充账户断点；无需整库续播接口或额外单片请求。 */
function rememberSeason(id:string,key:string,entries:Item[]) {
  const watched:Item[]=[]
  for (const item of entries) {
    const remote=item.feature?.remote
    if (!remote || !item.feature || !remote.finished && remote.position<5) {
      continue
    }
    watched.push({...item,feature:{...item.feature,seasonKey:key}})
  }
  if (watched.length) {
    accountProgress.set(id,rememberProgress(accountProgress.get(id)??[],watched))
  }
}

/** 更新同来源同一季的内存目录和历史快照，不改变滚动位置或导航栈。 */
function publishSeason(id:string,key:string,result:Item[]) {
  rememberSeason(id,key,result)
  cacheDirectory(id,key,result)
  for (const page of [...past.value,...future.value]) {
    if (page.source.id===id && page.trail.at(-1)?.key===key) {
      page.items=result
    }
  }
  if (active.value?.id===id && trail.value.at(-1)?.key===key) {
    items.value=result
  }
}

/** 浏览过的目录最多保留二十四个，刷新同一键时不挤掉其他目录。 */
function cacheDirectory(id:string,key:string,result:Item[]) {
  const token=id+':'+key
  directoryCache.delete(token)
  if (directoryCache.size>=24) {
    directoryCache.delete(directoryCache.keys().next().value!)
  }
  directoryCache.set(token,result)
}

/** 前台刷新优先，避免后台批次覆盖新打开的目录。 */
async function directory(source:Source,key:string,current:()=>boolean) {
  stopChecking()
  const result=await invoke<Item[]>('browse',{id:source.id,key})
  if (!key.startsWith('season:') && !key.startsWith('series:')) {
    invalidateMovies()
  }
  if (active.value?.id===source.id && current()) {
    offline.value.delete(source.id)
    expired.value.delete(source.id)
    cacheDirectory(source.id,key,result)
    const season=trail.value.at(-1)
    if (season?.key===key && key.startsWith('season:') && isMediaServer(source.kind)) {
      if (updates.visit(source.id,season,result)!==undefined) {
        rememberSeason(source.id,key,result)
      }
    }
  }
  return result
}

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
    pushPage()
  }
  const existing=source.id===active.value?.id?items.value.find(entry=>entry.key===item.key):undefined
  const progress=movies.progress.value.get(fileKey(source.id,item.key))
  detail.value={...item,feature:existing?.feature??item.feature,selectedVersion:item.saved?.version??(item.sourceId?progress?.version:undefined)}
  detailLoading.value=false
  if (!isMediaServer(source.kind) || item.folder) {
    return
  }
  await loadDetail(source,detail.value,false)
}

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
    const {keys,next}=progressBatch(shelf.value,id,progressCursors.get(id),manual,season,cinema.value?.episode?.key)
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
function refreshDetail() {
  const item=detail.value
  if (!item || playing.value || detailLoading.value || document.hidden || document.querySelector('dialog[open]')) {
    return
  }
  const source=sources.value.find(entry=>entry.id===(item.sourceId??item.saved?.id??active.value?.id))
  if (source && isMediaServer(source.kind) && item.key.startsWith('video:')) {
    void loadDetail(source,item,true)
  }
}

/** 同一详情只接受最后一次请求；从其他设备返回时保留本机更晚的观看记录。 */
async function loadDetail(source:Source,item:Card,background:boolean) {
  const revision=navigation
  const latest=detailGate()
  detailLoading.value=!background
  try {
    const [feature,versions]=await invoke<Details>('item_details',{id:source.id,key:item.key})
    if (!latest() || revision!==navigation || item!==detail.value || playing.value) {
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
    const preferred=current.selectedVersion??recent??local?.version
    current.versions=versions
    current.selectedVersion=versions.find(entry=>entry.id===preferred)?.id??versions[0]?.id
    current.feature={...feature,overview:feature.overview||prior?.overview||'',
      filmSet:feature.filmSet??prior?.filmSet,movieIds:feature.movieIds??prior?.movieIds,
      genres:feature.genres.length?feature.genres:prior?.genres??[],
      rating:feature.rating??prior?.rating??null,minutes:feature.minutes??prior?.minutes??null,
      tags:[feature.tags[0]||prior?.tags[0]||'',feature.tags[1]||prior?.tags[1]||''],
      cover:feature.cover||!!prior?.cover,backdrop:feature.backdrop||!!prior?.backdrop}
  } catch {
    return
  } finally {
    if (latest() && revision===navigation) {
      detailLoading.value=false
    }
  }
}

/** 已在详情明确选择继续或重播时，播放页不再询问第二次。 */
function playDetail(item:Card,mode?:'resume'|'restart') {
  intent.value=mode
  if (item.sourceId) {
    const version=item.selectedVersion??movies.progress.value.get(fileKey(item.sourceId,item.key))?.version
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

/** 支持鼠标侧键，不接管模态层和播放期间的输入。 */
function sideButton(event:MouseEvent) {
  if (playing.value || document.querySelector('dialog[open]') || ![3,4].includes(event.button)) {
    return
  }
  event.preventDefault()
  void travel(event.button===3?-1:1)
}

watch(locale,language=>{
  document.documentElement.lang=language
  localStorage.setItem('locale',language)
},{immediate:true})

/** 切换协议时重置地址与凭据，避免串用上一个来源的登录信息。 */
function newInput(kind:ProviderKind) {
  return {kind,name:'',endpoint:'',username:'',password:''}
}

/** 仅展示已翻译的错误码，不将原始异常中的地址拼进页面。 */
function fail(error:unknown) {
  const key='error.'+String(error)
  failure.value=te(key)?key:'error.other'
}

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

/** 只读取近期断点和收藏；单个来源离线时不影响其他来源的恢复。 */
async function refreshShelf() {
  const current=shelfGate()
  try {
    const entries=await personalShelf()
    if (current()) {
      const ids=new Set(sources.value.map(source=>source.id))
      saved.value=entries.filter(entry=>ids.has(entry.id))
      shelfReady.value=true
    }
  } catch {
    if (current()) {
      fail('storage')
    }
  }
}

/** 本机收藏与观看记录独立，取消其中一种不会移除另一种。 */
async function updateShelf(title:SavedTitle,remove:boolean) {
  try {
    if (title.pinned && sources.value.length>1) {
      await movies.load()
      const work=movies.byFile.value.get(fileKey(title.id,title.key))
      await saveFavorites(work?work.copies.map(favoriteFor):[title],remove)
    } else {
      await saveTitle(title,remove)
    }
    await refreshShelf()
  } catch {
    fail('storage')
  }
}

/** 只有用户确认后才批量清除本机历史，保留所有收藏。 */
async function eraseHistory() {
  erase.value?.close()
  try {
    progressGate()
    stopChecking()
    await clearHistory()
    accountProgress.clear()
    progressCursors.clear()
    await refreshShelf()
  } catch {
    fail('storage')
  }
}

/** 直接播放记录对应的版本，再异步恢复同季队列，失败只影响上下集。 */
async function openSaved(title:Selection) {
  const current=queueGate()
  restoredQueue.value=filmQueue(title)??[title]
  playing.value=title
  const season=title.season
  if (!season || !title.id) {
    return
  }
  try {
    const remote=season.startsWith('season:')
    const key=remote?season:season.slice(0,season.lastIndexOf(':'))
    const entries=remote?await invoke<Item[]>('browse',{id:title.id,key})
      :groupMedia(await invoke<Indexed[]>('indexed',{id:title.id})).groups.get(key)??[]
    if (!current()) {
      return
    }
    restoredQueue.value=restoredEpisodes(title,entries)
  } catch {
    return
  }
}

/** 结束跨来源播放后返回原来的滚动位置，不切换用户正在浏览的目录。 */
function leavePlayer() {
  intent.value=undefined
  queueGate()
  playing.value=undefined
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

/** 取消尚未发起的远端请求；已经完成的识别仍在本地可用。 */
function cancelScrape() {
  scrapeGate()
  if (scraping.value) {
    void invoke('metadata_cancel')
  }
  scraping.value=false
  scrapeProgress.value=''
}

/** 连接问题归属于当前来源；鉴权拒绝时不从磁盘恢复受限目录。 */
function connectionIssue(source:Source,error:unknown) {
  if (isMediaServer(source.kind) && (error==='auth' || error==='credentials')) {
    expired.value.add(source.id)
    offline.value.delete(source.id)
    return 'login'
  }
  if (error==='network' || error==='server') {
    offline.value.add(source.id)
    expired.value.delete(source.id)
    return 'offline'
  }
}

/** 切换来源立即清空旧列表，忽略较慢来源迟到的响应。 */
async function browse(source:Source,path:Item[],enterOnlyLibrary=false,playFirst=false,snapshotOnly=false,preferredSeason?:number) {
  deferredSource.value=false
  cancelDav()
  cancelScrape()
  metadataError.value=''
  const current=begin()
  smart.value=false
  scanning.value=false
  indexed.value=[]
  active.value=source
  localStorage.setItem('lastSource',source.id)
  search.value=''
  trail.value=path
  if (!path.length) {
    singleLibrary.value=false
  }
  if (!path.at(-1)?.key.startsWith('season:')) {
    seasons.value=[]
  }
  const key=path.at(-1)?.key??''
  const cached=directoryCache.get(source.id+':'+key)
  items.value=cached??[]
  loading.value=!cached
  failure.value=''
  try {
    let result=cached
    if (!result && snapshotOnly) {
      result=await invoke<Item[]|null>('directory_snapshot',{id:source.id,key}).catch(()=>null)??[]
    }
    if (!result) {
      try {
        result=await directory(source,key,current)
      } catch (error) {
        if (!current()) {
          return
        }
        const issue=connectionIssue(source,error)
        if (!issue) {
          throw error
        }
        if (issue==='login') {
          return
        }
        result=await invoke<Item[]|null>('directory_snapshot',{id:source.id,key}).catch(()=>null)??[]
      }
    }
    if (current() && enterOnlyLibrary && isMediaServer(source.kind) && result.length===1 && result[0].folder) {
      singleLibrary.value=true
      await browse(source,[result[0]],false,false,disconnected.value)
      return
    }
    if (current()) {
      if (path.at(-1)?.key.startsWith('series:') && result.length && result.every(item=>item.key.startsWith('season:'))) {
        seasons.value=episodeOrder(result)
        const recent=shelf.value.find(entry=>entry.id===source.id && entry.position && seasons.value.some(item=>item.key===entry.season))
        const matched=seasons.value.find(item=>/^#?\d+$/.test(item.detail) && Number(item.detail.replace(/^#/,''))===preferredSeason)
        const updated=playFirst?undefined:updates.firstSeason(source.id,key)
        const first=matched??seasons.value.find(item=>!playFirst && item.key===recent?.season)??
          seasons.value.find(item=>Number(item.detail.replace(/^#/,''))===updated)??seasons.value.find(item=>!isSpecialSeason(item))??seasons.value[0]
        await browse(source,[...path,first],false,playFirst,disconnected.value)
        return
      }
      items.value=result
      if (playFirst && filtered.value[0] && !filtered.value[0].folder) {
        choose(filtered.value[0])
      }
    }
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

/** 立即停用旧进度通道；正在等待的目录响应不能覆盖上次完整索引。 */
function cancelDav() {
  if (active.value?.kind!=='dav' || !scanning.value) {
    return
  }
  begin()
  scanning.value=false
  void invoke('scan_cancel').catch(()=>fail('network'))
}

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

/** 手动与自动扫描共用索引和跳过计数；仅前台扫描展示进度。 */
function scanIndex(source:Source,notify?:(counts:[number,number])=>void) {
  const remote=source.kind==='dav'
  const progress=remote?new Channel<[number,number]>(notify):undefined
  return invoke<{entries:Indexed[],skipped:number}>(remote?'scan_dav':'scan',{id:source.id,progress,silent:!notify})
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

/** 先展示已有索引；未开启自动更新的 WebDAV 只在用户确认或刷新后递归。 */
async function library(source:Source,refresh=false) {
  if (scanning.value && source.id===active.value?.id) {
    return
  }
  cancelDav()
  deferredSource.value=false
  const remote=source.kind==='dav'
  const reuse=smart.value && active.value?.id===source.id
  const current=begin()
  cancelScrape()
  metadataError.value=''
  smart.value=true
  active.value=source
  localStorage.setItem('lastSource',source.id)
  loading.value=false
  failure.value=''
  davProgress.value=[0,0]
  if (!reuse) {
    seasons.value=[]
    trail.value=[]
    search.value=''
    items.value=[]
    indexed.value=[]
  }
  try {
    if (!reuse) {
      loading.value=true
      const cache=await invoke<Indexed[]>('indexed',{id:source.id})
      if (!current()) {
        return
      }
      indexed.value=cache
      items.value=grouped.value.listing
      loading.value=false
    }
    if (remote && (!refresh || playing.value)) {
      void enrich(source)
      return
    }
    scanning.value=true
    const result=await scanIndex(source,counts=>{
      if (current()) {
        davProgress.value=counts
      }
    })
    if (current()) {
      completed(source.id,result.skipped===0)
      indexed.value=result.entries
      updates.scan(source.id,result.entries,result.skipped)
      invalidateMovies()
      invalidate(source.id)
      if (result.skipped) {
        backgroundFailure('scan')
      }
      if (remote) {
        offline.value.delete(source.id)
        localStorage.setItem('davIndexed:'+source.id,'true')
      }
      localPage(trail.value)
      void enrich(source)
    }
  } catch (error) {
    if (current() && error!=='cancelled') {
      completed(source.id,false)
      if (remote && connectionIssue(source,error)) {
        return
      }
      if (items.value.length) {
        backgroundFailure('scan')
        return
      }
      fail(error)
    }
  } finally {
    if (current()) {
      loading.value=false
      scanning.value=false
    }
  }
}

/** 首次匹配与最终完成各刷新一次，避免每批重传整库和反复重排封面。 */
async function enrich(source:Source) {
  const valid=scrapeGate()
  const refresh=requestGate()
  let previewed=0

  /** 队列处理期间进入分组则保持当前页面，离开时再应用最新影片列表。 */
  async function syncIndex() {
    const latest=refresh()
    const refreshed=await invoke<Indexed[]>('indexed',{id:source.id})
    if (latest() && valid() && !playing.value) {
      indexed.value=refreshed
      invalidateMovies()
      if (!trail.value.length) {
        items.value=grouped.value.listing
      }
    }
  }

  try {
    const enabled=await invoke<string|null>('metadata_status',{id:source.id})
    if (!valid() || !enabled || playing.value) {
      return
    }
    scraping.value=true
    const language=locale.value==='en'?'en-US':locale.value
    const progress=new Channel<[number,number,number]>()
    progress.onmessage=([done,total,matched])=>{
      if (!valid() || playing.value) {
        return
      }
      scrapeProgress.value=done+' / '+total
      if (matched && !previewed && done<total) {
        previewed=matched
        void syncIndex().catch(()=>{
          if (valid()) {
            backgroundFailure('metadata')
          }
        })
      }
    }
    const completed=await invoke<number>('metadata_refresh',{id:source.id,language,progress})
    if (completed>previewed && valid() && !playing.value) {
      await syncIndex()
    }
  } catch (error) {
    if (valid() && error!=='cancelled') {
      backgroundFailure('metadata')
    }
  } finally {
    if (valid()) {
      scraping.value=false
    }
  }
}

/** 只允许修正当前智能片库中的真实文件，不让虚拟分组名变成媒体键。 */
function editTitle(item:Item) {
  const entry=indexed.value.find(record=>record.item.key===item.key)
  if (!entry || !smart.value || item.folder) {
    return
  }
  editing.value=entry
  editName.value=entry.title
  editYear.value=entry.year??''
  editError.value=''
  correction.value?.showModal()
}

/** 修正只写应用数据库，重新聚合后回到包含该文件的分组；撤销时恢复磁盘识别。 */
async function saveCorrection(reset=false) {
  const source=active.value
  const entry=editing.value
  if (correcting.value || !source || !entry || !smart.value) {
    return
  }
  correcting.value=true
  editError.value=''
  cancelScrape()
  try {
    const key=entry.item.key
    await invoke('correct_title',{id:source.id,key,title:reset?null:editName.value.trim(),year:reset?null:editYear.value||null})
    const refreshed=await invoke<Indexed[]>('indexed',{id:source.id})
    if (source.id!==active.value?.id || !smart.value) {
      return
    }
    indexed.value=refreshed
    invalidateMovies()
    invalidate(source.id)
    const parent=trail.value.length?grouped.value.listing.find(group=>group.folder && grouped.value.groups.get(group.key)?.some(file=>file.key===key)):undefined
    localPage(parent?[parent,...trail.value.slice(1)]:[])
    correction.value?.close()
    void enrich(source)
  } catch (error) {
    editError.value=error==='invalid'?'error.invalid':'error.storage'
  } finally {
    correcting.value=false
  }
}

/** 显示当前来源授权状态，不回填已保存的密钥。 */
async function showMetadata(source:Source) {
  const provider=await invoke<'tmdb'|'bangumi'|null>('metadata_status',{id:source.id})
  if (active.value?.id!==source.id) {
    return
  }
  metadataEnabled.value=!!provider
  metadataSource.value=source.id
  metadataProvider.value=provider??'tmdb'
  metadataError.value=''
  metadataKey.value=''
  metadata.value?.showModal()
}

/** 保存后刷新当前来源；失败时保持片库可用并允许修正密钥。 */
async function configureMetadata() {
  const source=active.value
  if (!source || source.id!==metadataSource.value || metadataSaving.value) {
    return
  }
  metadataSaving.value=true
  try {
    const provider=metadataEnabled.value?null:metadataProvider.value
    await invoke('metadata_configure',{id:source.id,provider,token:provider==='tmdb'?metadataKey.value:''})
    if (source.id!==active.value?.id || metadataSource.value!==source.id) {
      return
    }
    metadata.value?.close()
    metadataError.value=''
    if (metadataEnabled.value) {
      scrapeGate()
      scraping.value=false
      return
    }
    await enableLibrary(source)
  } catch {
    metadataError.value=metadataProvider.value==='bangumi'?'bangumiFailed':'metadataFailed'
  } finally {
    metadataSaving.value=false
    metadataKey.value=''
  }
}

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

/** 将新索引映射到原目录；季号不变时复用路径，避免触发页面滚动重置。 */
function localView(path:Item[],playFirst=false) {
  const parent=path[0]
  const group=parent && grouped.value.groups.get(parent.key)
  if (!group || !parent.key.startsWith('["show"')) {
    return {trail:group || !path.length?path:[],items:group??grouped.value.listing,seasons:[]}
  }
  const split=localSeasons(group)
  const source=active.value
  const recent=source && !playFirst?saved.value.find(entry=>entry.id===source.id && entry.position && entry.season?.startsWith(parent.key+':')):undefined
  const preferred=recent?.seasonNumber??(source && !playFirst?updates.firstSeason(source.id,parent.key):undefined)
  const season=split.options.find(option=>option.key===path[1]?.key)??split.options.find(option=>Number(option.detail)===preferred)??split.first
  return {trail:season.key===path[1]?.key?path:[parent,season],items:split.groups.get(season.key)??[],seasons:split.options}
}

/** 当前页和导航历史使用同一套选季规则。 */
function localPage(path:Item[],playFirst=false) {
  const page=localView(path,playFirst)
  seasons.value=page.seasons
  trail.value=page.trail
  items.value=page.items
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

/** 关闭菜单后刷新当前视图，不把智能片库的虚拟分组传给远端。 */
function refreshSource(source:Source) {
  void syncProgress(true)
  refreshDetail()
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
    const result=await directory(source,key,current)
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
    if (expired.value.has(source.id)) {
      items.value=[]
      invalidate(source.id)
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

/** 进入具体连接页时只聚焦第一个必填项，不把旧协议的凭据带进来。 */
async function chooseProvider(kind:ProviderKind) {
  form.value=newInput(kind)
  requiresLogin.value=false
  revealPassword.value=false
  picking.value=false
  await nextTick()
  endpointInput.value?.focus()
}

/** 返回选择页时擦除凭据，焦点回到上一步选中的来源。 */
async function backToProviders() {
  const kind=form.value.kind
  form.value=newInput(kind)
  failure.value=''
  picking.value=true
  await nextTick()
  editor.value?.querySelector<HTMLButtonElement>('[data-provider="'+kind+'"]')?.focus()
}

/** 连接期间阻止重复关闭，退出子页优先返回选择页。 */
function cancelEditor() {
  if (saving.value) {
    return
  }
  if (!picking.value && !reconnecting.value) {
    void backToProviders()
    return
  }
  editor.value?.close()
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

/** 显示独立来源编辑器；关闭时清空敏感字段。 */
function showEditor(source?:Source) {
  reconnecting.value=source
  picking.value=!source
  revealPassword.value=false
  requiresLogin.value=false
  form.value=newInput(source?.kind??'fn')
  if (source) {
    form.value.endpoint=source.endpoint
    form.value.name=source.name
  }
  failure.value=''
  void nextTick(()=>{
    editor.value?.showModal()
    if (source) {
      usernameInput.value?.focus()
    }
  })
}

/** 保存前验证连通性，失败保留当前协议及地址以便用户修正。 */
async function add() {
  if (saving.value) {
    return
  }
  saving.value=true
  failure.value=''
  try {
    if (reconnecting.value) {
      const source=reconnecting.value
      const interrupted=playing.value
      await invoke('reconnect',{id:source.id,username:form.value.username,password:form.value.password})
      expired.value.delete(source.id)
      form.value.password=''
      editor.value?.close()
      if (interrupted || playing.value) {
        if (interrupted?.id===source.id && interrupted===playing.value) {
          player.value?.retryPlayback()
        }
        return
      }
      invalidate(source.id)
      await selectSource(source)
      return
    }
    const input={...form.value,name:form.value.name.trim()||(form.value.kind==='dlna'?'':t(form.value.kind))}
    if (input.kind==='smb') {
      const path=sharedFolder(input.endpoint)
      if (!path) {
        failure.value='invalidShare'
        return
      }
      input.kind='local'
      input.endpoint=path
      input.name=form.value.name.trim()||path.split('\\').at(-1)||t('smb')
    }
    if (input.kind==='dav' && !requiresLogin.value) {
      input.username=''
      input.password=''
    }
    const source=await invoke<Source>('add_source',{input})
    invalidateMovies()
    sources.value.push(source)
    managedId.value=source.id
    editor.value?.close()
    await selectSource(source)
  } catch (error) {
    if (form.value.kind==='dlna' && ['invalid','missing','protocol','auth'].includes(String(error))) {
      failure.value='dlnaUnavailable'
      return
    }
    fail(error)
  } finally {
    saving.value=false
    form.value.password=''
  }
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
    scrapeGate()
    scraping.value=false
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

/** 调用原生选择器，取消时保持现有路径不变。 */
async function pickFolder() {
  const path=await open({directory:true,multiple:false})
  if (path) {
    form.value.endpoint=path
    form.value.name ||= path.split(/[\\/]/).at(-1)??''
  }
}

/** 切换为临时队列前保留当前断点，列表顺序沿用系统返回的选择顺序。 */
function openFiles(paths:string[]) {
  const entries=fileQueue(paths)
  if (!entries.length) {
    return
  }
  editor.value?.close()
  player.value?.remember()
  queueGate()
  restoredQueue.value=entries
  playing.value=entries[0]
}

/** 独立打开文件不会为父目录创建持久化媒体源。 */
async function pickFile() {
  const paths=await open({multiple:true,filters:[{name:t('video'),extensions:videoExtensions}]})
  if (paths) {
    openFiles(paths)
  }
}

/** 拖入预览和松手使用同一套格式判断，混合文件不提示可播放。 */
function dropKind(paths:string[]) {
  if (document.querySelector('dialog[open]')) {
    return
  }
  if (paths.length===1 && subtitleExtensions.includes(paths[0].split('.').pop()?.toLowerCase()??'')) {
    return playing.value?'subtitle':undefined
  }
  return fileQueue(paths).length?'video':undefined
}

/** 只接受明确的视频队列或当前播放中的单份字幕，已有对话框不被拖放打断。 */
function handleDrop(paths:string[]) {
  switch (dropKind(paths)) {
    case 'subtitle':
      void player.value?.attachPath(paths[0])
      break
    case 'video':
      openFiles(paths)
      break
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
  const revision=navigation
  const path=trail.value
  const valid=()=>current() && revision===navigation && path===trail.value && !playing.value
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

/** 先处理系统传入的文件，返回片库后才恢复之前的来源，避免开片被离线服务器拖慢。 */
async function startDesktop() {
  const paths=await invoke<string[]>('startup_files').catch(()=>[])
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

/** Ctrl/Cmd+O 可随时选片，跨源检索只用于片库；不劫持编辑窗口的输入。 */
function findShortcut(event:KeyboardEvent) {
  if (event.defaultPrevented || document.querySelector('.choice-list')) {
    return
  }
  if (!playing.value && !event.isComposing && !document.querySelector('dialog[open]')) {
    if (event.code==='Comma' && (event.ctrlKey || event.metaKey)) {
      event.preventDefault()
      toggleSettings(true)
      return
    }
    if (settingsOpen.value) {
      if (event.key==='Escape' || event.altKey && event.key==='ArrowLeft') {
        event.preventDefault()
        toggleSettings(false)
      }
      return
    }
    if (event.target instanceof HTMLInputElement && !(event.target.type==='search' && event.code==='KeyK' && (event.ctrlKey || event.metaKey))) {
      return
    }
    if (event.key==='Escape' && sortMenu.value?.open) {
      sortMenu.value.open=false
      return
    }
    const back=event.key==='Escape' && !menu.value?.open
    if (back || event.altKey && ['ArrowLeft','ArrowRight'].includes(event.key)) {
      event.preventDefault()
      void travel(event.key==='ArrowRight'?1:-1)
      return
    }
  }
  if (event.isComposing || event.repeat || event.altKey || event.shiftKey || !(event.ctrlKey||event.metaKey) || document.querySelector('dialog[open]')) {
    return
  }
  if (event.code==='KeyO') {
    event.preventDefault()
    void pickFile()
    return
  }
  if (!active.value || playing.value || event.code!=='KeyK') {
    return
  }
  event.preventDefault()
  finder.value?.show(search.value)
}

onMounted(()=>{
  void loadArtChoices()
  document.addEventListener('visibilitychange',visibilityChanged)
  window.addEventListener('online',networkRestored)
  window.addEventListener('focus',refreshProgress)
  progressTimer=window.setInterval(refreshProgress,120000)
  window.addEventListener('mouseup',sideButton)
  window.addEventListener('keydown',findShortcut)
  dropListener=getCurrentWebview().onDragDropEvent(({payload})=>{
    if (payload.type==='over') {
      return
    }
    dragging.value=payload.type==='enter'?dropKind(payload.paths):undefined
    if (payload.type==='drop') {
      handleDrop(payload.paths)
    }
  }).catch(()=>()=>{})
  void startDesktop().finally(()=>{starting.value=false})
})
onBeforeUnmount(()=>{
  document.removeEventListener('visibilitychange',visibilityChanged)
  stopChecking()
  window.removeEventListener('online',networkRestored)
  progressGate()
  window.clearInterval(progressTimer)
  window.removeEventListener('focus',refreshProgress)
  window.removeEventListener('mouseup',sideButton)
  window.removeEventListener('keydown',findShortcut)
  void dropListener?.then(stop=>stop())
})
</script>

<template>
  <AppTooltip/>
  <Player v-if="playing" ref="player" :item="playing" :intent="intent" :queue="queue" :account="shelf" :dragging="dragging" @close="leavePlayer" @change="intent=undefined;playing=$event" @storage-error="fail('storage')" @renew="renewPlayback" />
  <main v-show="!playing" :inert="settingsOpen" class="library" @keydown.esc="menu?.open && (menu.open=false,$event.stopPropagation())">
    <div v-if="dragging && !playing" class="drop-hint" data-testid="drop-hint"><FolderOpen/>{{t('dropVideo')}}</div>
    <LibraryNav v-slot="{compact}" :empty="!active" :multiple="sources.length>1" :section="sectionName" :catalog="isCatalog" :busy="loading || scanning" :search="search"
      @open="openSection" @filter="filterLibrary" @find="finder?.show(search)">
      <button v-if="active && needsLogin && !unavailable" class="offline-chip" data-testid="reconnect-alert" @click="showEditor(active)">
        <span></span>{{t('loginRequired')}}<ChevronRight/>
      </button>
      <button v-if="active && disconnected" class="offline-chip" data-testid="offline-source" :disabled="retrying || loading || scanning" :title="t('trySource')" @click="refreshSource(active)">
        <span></span>{{t(retrying?'connecting':'offline')}}<RefreshCw :class="{rotating:retrying}"/>
      </button>
      <button v-if="seasonReport" class="offline-chip" data-testid="season-status" :aria-label="t(seasonReport.busy?'cancel':'close')" :data-tip="seasonStatus" @click="stopChecking">
        <span></span><strong class="cut" role="status">{{seasonStatus}}</strong><X/>
      </button>
      <div class="row source-dock">
      <details v-if="active" ref="menu" class="source-menu" @focusout="leaveSourceMenu">
        <summary data-testid="source-menu" :aria-label="compact?(unified?t('unified'):active.name):undefined"><Layers v-if="unified"/><CloudOff v-else-if="disconnected" :aria-label="t('offline')"/><HardDrive v-else/><span v-if="!compact" class="cut">{{unified?t('unified'):active.name}}</span><ChevronDown v-if="!compact"/></summary>
        <div class="popover">
          <small>{{t('sources')}}</small>
          <div v-for="source in sources" :key="source.id" class="source-entry">
            <button data-testid="source" :aria-current="!unified && source.id===active.id?'true':undefined" :title="source.name" @click="selectSource(source)">
              <component :is="icons[sourceProtocol(source)]"/><span class="cut spacer">{{source.name}}</span>
            </button>
            <button class="remove-source" data-testid="remove" :aria-label="t('remove')+' · '+source.name" @click="requestRemoval(source)"><Trash2/></button>
          </div>
          <hr/>
          <button @click="pickFile"><FolderOpen/>{{t('open')}}</button>
          <button v-if="!unified && isMediaServer(active.kind)" data-testid="reconnect" @click="showEditor(active)"><Server/>{{t('reconnect')}}</button>
          <button v-if="canCheckSeasons" data-testid="check-seasons" :disabled="loading || retrying || seasonReport?.busy" @click="menu && (menu.open=false);checkNow(active)"><Bell/>{{t('checkSeasons')}}</button>
          <button data-testid="refresh" :disabled="scanning || loading || retrying" @click="refreshSource(active)"><RefreshCw/>{{t('refresh')}}</button>
        </div>
      </details>
      <button v-if="active" class="add" data-testid="add" :aria-label="t('add')" @click="showEditor()"><Plus/></button>
      <button ref="settingsTrigger" class="sidebar-settings" data-testid="settings" :aria-label="t('settings.title')" data-key="Ctrl + ," @click="toggleSettings(true)"><Settings/><span v-if="!active && !compact">{{t('settings.title')}}</span></button>
      </div>
    </LibraryNav>
    <div class="browser" :aria-busy="starting || loading">
    <header class="row topbar" data-tauri-drag-region>
      <nav v-if="active && (past.length || future.length)" class="row travel">
        <button v-if="past.length" data-testid="nav-back" :aria-label="t('goBack')" :data-tip="t('goBack')+' · Alt + ←'" @click="travel(-1)"><ChevronLeft/></button>
        <button v-if="future.length" data-testid="nav-forward" :aria-label="t('goForward')" :data-tip="t('goForward')+' · Alt + →'" @click="travel(1)"><ChevronRight/></button>
      </nav>
      <strong class="cut spacer" data-tauri-drag-region>{{active?heading:t('home')}}</strong>
      <div v-if="active && !detail && !personal && !unavailable" class="row tools">
        <HomeLayout v-if="!settingsOpen && !search && (section==='unified' || !section && isCatalog && !seasonPage)" v-model="layout" v-model:posterSize="posterSize" :unified="unified"/>
        <button v-if="canIndex && !unified" data-testid="mode" :aria-label="t(smart?'switchFolders':'switchLibrary')" @click="switchMode(active)">
          <FolderOpen v-if="smart"/><LayoutGrid v-else/>
        </button>
        <details v-if="filmSet && !search" ref="sortMenu" class="sort-menu" @focusout="!($event.currentTarget as HTMLElement).contains($event.relatedTarget as Node) && sortMenu && (sortMenu.open=false)">
          <summary :aria-label="t('filmOrder')" :data-tip="t('filmOrder')" data-testid="film-order"><ArrowDownWideNarrow/></summary>
          <div class="popover film-order">
            <small>{{t('filmOrder')}}</small>
            <TransitionGroup tag="div" class="film-rows" name="film">
              <div v-for="({item,key},index) in films" :key="key" class="row">
                <span class="cut spacer" :title="item.name">{{index+1}}. {{item.name}}</span>
                <button :aria-label="t('moveShelfUp',{name:item.name})" data-testid="film-up" :aria-disabled="!index" @click="orderFilms(index,-1)"><ChevronLeft/></button>
                <button :aria-label="t('moveShelfDown',{name:item.name})" data-testid="film-down" :aria-disabled="index===films.length-1" @click="orderFilms(index,1)"><ChevronRight/></button>
              </div>
            </TransitionGroup>
            <hr/>
            <button data-testid="release-order" @click="orderFilms()">{{t('releaseOrder')}}<Check v-if="!filmOrder"/></button>
          </div>
        </details>
        <details v-else-if="!filmSet && !seasonPage && section!=='genres' && section!=='topRated'" ref="sortMenu" class="sort-menu" @focusout="!($event.currentTarget as HTMLElement).contains($event.relatedTarget as Node) && sortMenu && (sortMenu.open=false)">
          <summary :aria-label="t('sort')" data-testid="sort"><ArrowDownWideNarrow/></summary>
          <div class="popover">
            <button v-for="mode in sortModes" :key="mode" :data-testid="'sort-'+mode" @click="changeSort(mode)">{{t(mode)}}<Check v-if="mode===sortMode"/></button>
          </div>
        </details>
        <button data-testid="refresh-view" :aria-label="t('refresh')" :disabled="scanning || loading || retrying" @click="refreshSource(active)"><RefreshCw :class="{rotating:retrying || scanning}"/></button>
      </div>
      <UpdateMenu :playing="!!playing" :show-settings="settingsOpen && settingsTab==='updates'"/>
      <WindowButtons/>
    </header>
    <div v-if="failure && !editor?.open" class="error row" role="alert">{{t(failure)}}
      <button v-if="active && isMediaServer(active.kind) && ['error.auth','error.credentials'].includes(failure)" data-testid="reconnect-alert" @click="showEditor(active)">{{t('reconnect')}}</button>
      <button v-else-if="active" @click="refreshSource(active)">{{t('retry')}}</button>
    </div>
    <div v-if="scanning && active?.kind==='dav'" class="hint row">
      <small role="status" data-testid="dav-progress">{{t('davProgress',{folders:davProgress[0],videos:davProgress[1]})}}</small>
      <button data-testid="cancel-scan" @click="cancelDav">{{t('cancel')}}</button>
    </div>
    <small v-else-if="scanning" class="hint" role="status">{{t('scanning')}}</small>
    <small v-else-if="scraping" class="hint" role="status">{{t('scraping')}} {{scrapeProgress}}</small>
    <LibraryEmpty v-if="!starting && !active" @add="showEditor()" @open="pickFile"/>
    <template v-else-if="active">
      <section v-if="unavailable && !loading" class="offline-page" role="status" data-testid="offline-page">
        <Server v-if="needsLogin"/><CloudOff v-else/>
        <h2>{{t(needsLogin?'sourceExpired':'sourceUnavailable',{source:active.name})}}</h2>
        <p>{{t(needsLogin?'loginHelp':'offlineHelp')}}</p>
        <div class="row">
          <button v-if="needsLogin" class="primary" data-testid="reconnect-alert" @click="showEditor(active)">{{t('reconnect')}}</button>
          <button v-else class="primary" data-testid="retry-source" :disabled="retrying || scanning" @click="refreshSource(active)"><RefreshCw :class="{rotating:retrying}"/>{{t(retrying?'connecting':'retry')}}</button>
          <button v-if="sources.length>1" class="glass" @click="menu && (menu.open=true)">{{t('switchSource')}}</button>
          <button v-else class="glass" @click="pickFile"><FolderOpen/>{{t('open')}}</button>
        </div>
      </section>
      <div v-else-if="loading && !personal || unified && movieLoading && !movies.works.value.length" class="empty" role="status">{{t('loading')}}</div>
      <Cinema v-else ref="cinema" :source="active" :sources="sources" :saved="movies.shelf.value" :items="unified?movieCards:filtered" :trail="unified?rootTrail:trail" :seasons="seasons" :smart="!unified && smart" :search="search" :playing="!!playing" :single-library="singleLibrary && isMediaServer(active.kind)"
        :film-cards="filmCards" :updates="updates" :layout="layout" :works="movies.byFile.value" :progress-map="movies.progress.value" :unavailable="movies.unavailable.value" @copy="showDetail($event,true)" @show="openShow"
        :expanded="section" :poster-size="posterSize" :selection="detail" :detail-loading="detailLoading" @expand="openSection" @details="showDetail" @back="travel(-1)" @play-detail="playDetail" @version="detail && (detail.selectedVersion=$event)"
        @choose="choose" @start-series="playFirst" @navigate="navigate(active,$event)" @open-saved="openSaved" @update-shelf="updateShelf" @correct="editTitle"/>
      <div v-if="!loading && !needsLogin && !disconnected && !failure && !scanning && !filtered.length && !section && !detail" class="empty">
        <button v-if="smart && active.kind==='dav' && !indexed.length" data-testid="rescan" @click="davScan?.showModal()">{{t('scanNow')}}</button>
        <span v-else>{{t('noItems')}}</span>
      </div>
    </template>
    </div>
  </main>
  <Transition name="prefs">
    <SettingsPage v-if="settingsOpen && !playing" v-model="settingsTab" @close="toggleSettings(false)">
      <template #general>
        <div class="pref">{{t('language')}}<ChoiceMenu v-model="locale" test-id="locale" :label="t('language')" :options="locales"/></div>
        <div class="pref">{{t('posterSize')}}<ChoiceMenu :model-value="posterSize" test-id="settings-poster" :label="t('posterSize')" :options="posterSizes.map(value=>({value,label:t('posterSizes.'+value)}))" @update:model-value="posterSize=posterSizes.find(size=>size===$event)??'regular'"/></div>
        <div class="pref">{{t('settings.layout')}}<HomeLayout v-model="layout" :unified="unified" settings/></div>
        <small>{{t('settings.history')}}</small>
        <div class="pref"><span>{{t('clearHistory')}}<small>{{t('clearHistoryScope')}}</small></span><button class="danger" data-testid="clear-history" :disabled="!saved.some(title=>!title.pinned)" @click="erase?.showModal()">{{t('settings.clear')}}</button></div>
        <small v-if="failure==='error.storage'" class="error" role="alert">{{t(failure)}}</small>
      </template>
      <template #source-action>
        <button class="add-source" data-testid="settings-add" @click="showEditor()"><Plus/>{{t('add')}}</button>
      </template>
      <template #sources>
        <small v-if="!sources.length">{{t('sourceGroups.empty')}}</small>
        <section v-for="group in sourceGroups" :key="group.key" class="source-group" :data-testid="'source-group-'+group.key">
          <h2>{{t('sourceGroups.'+group.key)}} <span>{{group.items.length}}</span></h2>
          <article v-for="source in group.items" :key="source.id" class="source-card" data-testid="source-card">
            <button class="source-link" data-testid="manage-source" :aria-expanded="expandedSource===source.id" @click="managedId=expandedSource===source.id?'':source.id">
              <component :is="icons[sourceProtocol(source)]" class="source-kind"/>
              <span class="cut spacer"><strong>{{source.name}}</strong><small class="cut">{{sourceSubtitle(source)}}</small></span>
              <span v-if="source.id===active?.id && !unified" class="source-current">{{t('sourceGroups.current')}}</span>
              <ChevronRight/>
            </button>
            <div v-if="expandedSource===source.id" class="source-options">
              <label v-if="supportsRefresh(source)" class="pref auth-choice">
                <span>{{t(isMediaServer(source.kind)?'autoSeasons':'autoLibrary')}}<small>{{t(isMediaServer(source.kind)?'autoSeasonsHint':'autoLibraryHint')}}</small></span>
                <input :checked="preference(source.id)" type="checkbox" role="switch" data-testid="auto-library" @change="preference(source.id,($event.target as HTMLInputElement).checked)"/>
              </label>
              <div class="row source-actions">
                <button v-if="isMediaServer(source.kind)" @click="showEditor(source)">{{t('reconnect')}}</button>
                <button v-if="source.id===active?.id && canIndex && !unified" :disabled="scanning" data-testid="metadata" @click="showMetadata(source)">{{t('metadata')}}<ChevronRight/></button>
                <button class="danger" data-testid="settings-remove" @click="requestRemoval(source)"><Trash2/>{{t('remove')}}</button>
              </div>
            </div>
          </article>
        </section>
        <small v-if="failure && !editor?.open" class="error" role="alert">{{t(failure)}}</small>
      </template>
    </SettingsPage>
  </Transition>
  <LibrarySearch ref="finder" :sources="sources" :saved="shelf" @pick="pickHit"/>
  <dialog class="add-source" ref="editor" aria-labelledby="source-heading" @cancel.prevent="cancelEditor" @click.self="!saving && editor?.close()" @close="form.password='';revealPassword=false;failure=''">
    <div class="source-sheet">
      <header class="sheet-bar">
        <button v-if="!picking && !reconnecting" data-testid="provider-back" :disabled="saving" :aria-label="t('returnTo')" @click="backToProviders"><ArrowLeft/></button>
        <h2 id="source-heading"><component v-if="!picking" :is="icons[form.kind]"/>{{t(reconnecting?'reconnect':picking?'add':form.kind)}}</h2>
        <button class="close-sheet" :disabled="saving" :aria-label="t('cancel')" @click="editor?.close()"><X/></button>
      </header>
      <div v-if="picking" class="provider-picker">
        <section v-for="group in providers" :key="group.label" :aria-label="t(group.label)">
          <h3>{{t(group.label)}}</h3>
          <div class="protocols">
            <button v-for="kind in group.kinds" :key="kind" :autofocus="kind==='fn'" :data-provider="kind" :data-testid="'kind-'+kind" :title="t(kind+'Summary')" @click="chooseProvider(kind)">
              <span><component :is="icons[kind]"/></span>
              {{t(kind==='local'?'folders':kind==='http'?'urlSource':kind)}}
              <small>{{t(kind+'Summary')}}</small>
            </button>
          </div>
        </section>
        <div class="single-file">
          <small>{{t('singleFile')}}</small>
          <button data-testid="direct-open" @click="pickFile"><Play fill="currentColor"/>{{t('open')}}</button>
        </div>
      </div>
      <form v-else class="connection" :aria-busy="saving" @input="failure=''" @submit.prevent="add">
        <fieldset :disabled="saving">
          <p v-if="reconnecting" class="cut">{{reconnecting.name}} · {{reconnecting.endpoint}}</p>
          <template v-else>
            <div class="input-group">
              <div class="connection-field">
                <label for="address">{{t(form.kind==='local'?'folders':form.kind==='http'?'urlSource':'address')}}</label>
                <input id="address" ref="endpointInput" v-model.trim="form.endpoint" data-testid="endpoint" required :placeholder="examples[form.kind]" autocomplete="off" spellcheck="false"/>
                <button v-if="form.kind==='local'" type="button" @click="pickFolder">{{t('folder')}}</button>
              </div>
            </div>
            <small>{{t(form.kind==='local'?'localSummary':form.kind+'Tip')}}</small>
          </template>
          <label v-if="form.kind==='dav'" class="auth-choice">{{t('requiresLogin')}}<input type="checkbox" role="switch" v-model="requiresLogin" @change="form.password='';revealPassword=false"/></label>
          <template v-if="serverForm||(form.kind==='dav' && requiresLogin)">
            <div class="input-group">
              <div class="connection-field">
                <label for="account">{{t('user')}}</label>
                <input id="account" ref="usernameInput" v-model.trim="form.username" data-testid="username" required autocomplete="off" spellcheck="false"/>
              </div>
              <div class="connection-field">
                <label for="secret">{{t('password')}}</label>
                <input id="secret" v-model="form.password" data-testid="password" :type="revealPassword?'text':'password'" :required="serverForm" autocomplete="off" spellcheck="false"/>
                <button type="button" :aria-label="t(revealPassword?'hidePassword':'showPassword')" @click="revealPassword=!revealPassword"><EyeOff v-if="revealPassword"/><Eye v-else/></button>
              </div>
            </div>
            <small v-if="form.endpoint.toLowerCase().startsWith('http:')">{{t('insecure')}}</small>
          </template>
          <details v-if="!reconnecting" class="source-name">
            <summary data-testid="custom-name"><ChevronDown/>{{t('name')}} · {{form.name || t('optional')}}</summary>
            <input v-model="form.name" data-testid="name" :aria-label="t('name')" :placeholder="t(form.kind)" maxlength="80"/>
          </details>
        </fieldset>
        <div v-if="failure" role="alert" class="error">{{t(failure)}}</div>
        <button class="accent" type="submit" data-testid="save" :disabled="saving || !form.endpoint || (serverForm && (!form.username || !form.password))">
          <span v-if="saving" class="spinner"></span>{{t(saving?'connecting':reconnecting?'reconnect':form.kind==='http'?'saveAddress':'save')}}
        </button>
      </form>
    </div>
  </dialog>
  <dialog ref="correction" @cancel="correcting && $event.preventDefault()">
    <h2>{{t('correctTitle')}}</h2>
    <p class="cut">{{editing?.item.name}}</p>
    <form @submit.prevent="saveCorrection()">
      <fieldset :disabled="correcting">
        <label>{{t('title')}}<input data-testid="edit-name" v-model.trim="editName" maxlength="120" required/></label>
        <label v-if="editing?.season===null && editing.episode===null">{{t('year')}}<input type="number" data-testid="edit-year" v-model.number="editYear" min="1800" max="2199"/></label>
        <small>{{t('editLocal')}}</small>
        <small class="error" role="alert" v-if="editError">{{t(editError)}}</small>
        <div class="row">
          <button type="button" @click="correction?.close()">{{t('cancel')}}</button>
          <button type="button" v-if="editing?.corrected" data-testid="restore-title" @click="saveCorrection(true)">{{t('restoreTitle')}}</button>
          <button class="accent" data-testid="save-title" :disabled="!editName">{{t('apply')}}</button>
        </div>
      </fieldset>
    </form>
  </dialog>
  <dialog ref="erase">
    <h2>{{t('clearHistory')}}</h2>
    <p>{{t('clearHistoryScope')}}</p>
    <div class="row">
      <button autofocus @click="erase?.close()">{{t('cancel')}}</button>
      <button class="danger" data-testid="confirm-clear-history" @click="eraseHistory">{{t('clearHistory')}}</button>
    </div>
  </dialog>
  <dialog ref="davScan">
    <h2>{{t('index')}} · {{active?.name}}</h2>
    <p>{{t('davScope')}}</p>
    <div class="row">
      <button @click="davScan?.close()">{{t('cancel')}}</button>
      <button class="accent" data-testid="start-scan" @click="active && startDav(active)">{{t('scanNow')}}</button>
    </div>
  </dialog>
  <dialog ref="metadata" @close="metadataKey=''">
    <h2>{{t('metadata')}} · {{active?.name}}</h2>
    <p>{{t(metadataProvider==='bangumi'?'bangumiPrivacy':'metadataPrivacy')}}</p>
    <form @submit.prevent="configureMetadata">
      <div v-if="!metadataEnabled" class="row metadata-provider" role="group" :aria-label="t('metadata')">
        <button type="button" :aria-pressed="metadataProvider==='tmdb'" @click="metadataProvider='tmdb';metadataError=''">TMDB</button>
        <button type="button" data-testid="metadata-bangumi" :aria-pressed="metadataProvider==='bangumi'" @click="metadataProvider='bangumi';metadataKey='';metadataError=''">Bangumi</button>
      </div>
      <fieldset v-if="!metadataEnabled && metadataProvider==='tmdb'">
        <label>TMDB API Read Access Token<input v-model.trim="metadataKey" type="password" autocomplete="off" required minlength="16" maxlength="2048"/></label>
      </fieldset>
      <small v-if="metadataProvider==='tmdb'">This product uses the TMDB API but is not endorsed or certified by TMDB.</small>
      <small v-if="metadataError">{{t(metadataError)}}</small>
      <div class="row">
        <button type="button" @click="metadata?.close()">{{t('cancel')}}</button>
        <button class="accent" :disabled="scanning || metadataSaving || active?.id!==metadataSource">{{t(metadataEnabled?'disableMetadata':'enableMetadata')}}</button>
      </div>
    </form>
  </dialog>
  <dialog ref="removal" aria-labelledby="remove-title" @cancel="removing && $event.preventDefault()" @close="removalTarget=undefined">
    <h2 id="remove-title">{{t('remove')}} · {{removalTarget?.name}}</h2><p>{{t('confirm')}}</p>
    <div class="row"><button :disabled="removing" @click="removal?.close()">{{t('cancel')}}</button><button class="danger" data-testid="confirm-remove" :disabled="removing" @click="remove">{{t('remove')}}</button></div>
  </dialog>
</template>
