<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { motion } from 'motion-v'
import { ArrowLeft, Bookmark, ChevronLeft, ChevronRight, Clapperboard, Folder, Heart, Info, Layers, ListVideo, MonitorPlay, Pencil, Play, RotateCcw, Star, Trash2, TvMinimalPlay } from 'lucide-vue-next'
import { collection, genreRepresentatives, isSeries } from './collections'
import { remoteWins } from './progress'
import type { Card } from './domain'
import ChoiceMenu from './ChoiceMenu.vue'
import Artwork from './Artwork.vue'
import { isMediaServer, checkpoint, clock, qualityLabel, savedCover, selectionFor, type Item, type SavedTitle, type Source } from './domain'

const props=defineProps<{source:Source,sources:Source[],saved:SavedTitle[],items:Item[],trail:Item[],seasons:Item[],smart:boolean,search:string,playing:boolean,singleLibrary:boolean,expanded:string,selection?:Card,detailLoading:boolean}>()
const emit=defineEmits<{choose:[item:Item],navigate:[path:Item[]],startSeries:[item:Item],openSaved:[title:SavedTitle],updateShelf:[title:SavedTitle,remove:boolean],correct:[item:Item],expand:[label:string],details:[item:Card],back:[],playDetail:[item:Card,mode?:'resume'|'restart'],version:[value:string]}>()
const {t,locale}=useI18n()
const watchedDate=computed(()=>new Intl.DateTimeFormat(locale.value,{dateStyle:'medium'}))
const scroll=ref<HTMLElement>()
const lastFocus=ref<HTMLElement>()
const expanded=computed(()=>props.expanded)
const focusKey=ref('')
const story=ref<HTMLElement>()
const expandedStory=ref(false)
const clippedStory=ref(false)
const directors=computed(()=>props.selection?.feature?.credits?.filter(person=>person.director).map(person=>person.name).join(' / '))
const cast=computed(()=>props.selection?.feature?.credits?.filter(person=>!person.director).slice(0,12).map(person=>({
  name:person.name,detail:person.role,folder:false,key:'person:'+person.id,
  feature:{cover:!!person.tag,backdrop:false,tags:[person.id && person.tag || '',''] as [string,string],overview:'',genres:[],rating:null,minutes:null}
})))
const detailProgress=computed(()=>{
  const item=props.selection
  if (!item) {
    return
  }
  const version=item.selectedVersion
  const local=props.saved.find(entry=>!entry.pinned && entry.id===(item.saved?.id??props.source.id) && entry.key===item.key && (!version || entry.version===version))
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
const library=computed(()=>!props.search && !expanded.value && (catalog.value || !!season.value))
const feature=computed(()=>season.value?props.trail.at(-2):props.smart && !props.trail.length && props.items.length===1?props.items[0]:undefined)
const hero=computed(()=>props.selection??(library.value?feature.value:undefined))
const current=computed(()=>props.selection??episode.value??hero.value)
const position=computed(()=>props.selection?resumePosition.value:current.value && !watched(current.value)?progress(current.value):0)
const duration=computed(()=>props.selection?detailProgress.value?.duration:current.value && progressByKey.value.get(current.value.key)?.duration)
const summary=computed(()=>current.value?.feature?.overview || hero.value?.feature?.overview)
const minutes=computed(()=>current.value?.feature?.minutes??hero.value?.feature?.minutes)
const genresLabel=computed(()=>(current.value?.feature?.genres.length?current.value.feature:hero.value?.feature)?.genres.join(' / '))
const editionFacts=computed(()=>{
  const selected=props.selection
  const version=selected?.versions?.find(entry=>entry.id===selected.selectedVersion)
  return qualityLabel(version)
})
const score=computed(()=>current.value?.feature?.rating??hero.value?.feature?.rating)
const shortcuts=[
  {label:'catalog',icon:MonitorPlay},{label:'movies',icon:Clapperboard},{label:'shows',icon:TvMinimalPlay},
  {label:'favorites',icon:Heart},{label:'continueWatching',icon:ListVideo},{label:'genres',icon:Layers}
]
const genres=computed(()=>expanded.value==='genres'?genreRepresentatives(props.items):[])
const finishedKeys=computed(()=>new Set([...progressByKey.value].filter(([,entry])=>entry.finished).map(([key])=>key)))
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
    return [
      personalRows[0],
      {label:'shortcuts',entries:[],shape:'shortcuts'},
      {label:'unwatched',entries:unseen,shape:'poster'},
      {label:'topRated',entries:rated.length>1?rated:[],shape:'poster'},
      ...personalRows.slice(1)
    ].filter(row=>row.label==='shortcuts' || row.entries.length)
  }
  return [
    ...home && !props.search?personalRows.slice(0,1):[],
    {label:catalog.value?'movies':'videos',entries:props.items.filter(item=>!item.folder),shape:catalog.value?'poster':'wide'},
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
watch([shelves,library,()=>props.selection],measureRails,{flush:'post'})
watch(summary,()=>{
  expandedStory.value=false
  clippedStory.value=false
})
watch([summary,expandedStory],measureRails,{flush:'post'})

/** 在滚动到视口末尾前增量加载，避免每个滚动事件都重建封面。 */
function railScroll(event:Event,label:string,total:number) {
  const target=event.currentTarget as HTMLElement
  measureRail(target)
  if (library.value && visibleCount(label)<total && target.scrollLeft+target.clientWidth*1.5>=target.scrollWidth) {
    reveal(label,total)
  }
}

/** 进入某季时定位到最近的续播集；用户选集后不再跟随进度变化跳转。 */
watch([season,()=>props.items],async ([current],[previous])=>{
  cancelPreview()
  if (current===previous && props.items.some(item=>item.key===episodeKey.value)) {
    return
  }
  episodeKey.value=''
  if (!current) {
    return
  }
  const saved=props.saved.find(entry=>entry.id===props.source.id && entry.position && entry.season===current.key)
  const index=props.items.findIndex(item=>item.key===saved?.key)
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
},{immediate:true,flush:'post'})

/** 鼠标短暂划过不跳集，也不为预览额外请求资料。 */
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
  const duration=!item.folder && item.feature?.minutes?t('minutes',{n:item.feature.minutes}):''
  const genre=item.feature?.genres[0]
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
    limits:{...limits.value},focus:focusKey.value,episode:episodeKey.value,story:expandedStory.value}
}

/** 等待增量渲染的卡片挂载后再定位，不触发浏览器的自动滚动。 */
async function restoreView(view:ReturnType<typeof capture>) {
  limits.value=view.limits
  episodeKey.value=view.episode
  expandedStory.value=view.story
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

defineExpose({capture,restoreView,toTop})

watch(()=>props.playing,async playing=>{
  if (playing) {
    lastFocus.value=document.activeElement as HTMLElement
    return
  }
  await nextTick()
  lastFocus.value?.focus({preventScroll:true})
})

/** 按来源区分同名文件，收藏卡沿用对应来源的最新状态。 */
function watched(item:Card) {
  if (item.saved && !item.saved.pinned) {
    return item.saved.finished
  }
  return (!item.saved || item.saved.id===props.source.id) && progressByKey.value.get(item.key)?.finished
}

/** 多个来源可能有相同文件键，跨来源卡片必须使用自己的记录。 */
function progress(item:Card) {
  return item.saved?.position??progressByKey.value.get(item.key)?.position??0
}

/** 收藏按文件而非版本区分，允许从详情和跨来源封面取消。 */
function isPinned(item:Card) {
  return props.saved.some(entry=>entry.pinned && entry.key===item.key && entry.id===(item.saved?.id??props.source.id))
}

/** 仅保留播放定位和封面字段，不持久化目录列表。 */
function pin(item:Card) {
  const entry=item.saved??selectionFor(item,props.source.id,props.trail)
  emit('updateShelf',{...entry,id:entry.id!,pinned:true,position:0,duration:0},isPinned(item))
}

/** 按可见宽度翻动一个分区，保留少量重叠以便用户跟踪位置。 */
function slide(event:MouseEvent,direction:number) {
  const rail=(event.currentTarget as HTMLElement).closest('.shelf')?.querySelector('.covers')
  if (rail) {
    rail.scrollBy({left:direction*rail.clientWidth*0.84,behavior:matchMedia('(prefers-reduced-motion: reduce)').matches?'instant':'smooth'})
  }
}

/** 已有进度用底部橙线表达，不在封面中央重复时间。 */
function watchedPercent(item:Card) {
  const record=item.saved??progressByKey.value.get(item.key)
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

/** 切换同一部剧的季，不在路径中叠加多个季。 */
function selectSeason(key:string) {
  const next=props.seasons.find(entry=>entry.key===key)
  if (next) {
    emit('navigate',[...props.trail.slice(0,-1),next])
  }
}

/** 本地季号随界面语言实时翻译，服务端季名称保留原文。 */
function seasonName(item:Item) {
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
  <section ref="scroll" class="cinema" @keydown="move">
    <motion.article v-if="hero && current" :key="hero.key" :initial="{opacity:0,y:10}" :animate="{opacity:1,y:0}" class="details" :class="{scenic:hero.feature?.backdrop,episodic:season && !selection}" :data-testid="selection?'movie-detail':'feature'">
      <Artwork v-if="hero.feature?.backdrop" :item="hero" :id="selection?.saved?.id??source.id" wide/>
      <div class="details-copy">
        <div class="title-stack">
          <Artwork v-if="!hero.feature?.backdrop && hero.feature?.cover" :item="hero" :id="selection?.saved?.id??source.id"/>
          <h1 :title="hero.name">{{hero.name}}</h1>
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
            <button v-if="selection && smart && !selection.saved" data-testid="correct-title" :aria-label="t('correctTitle')" @click="emit('back');emit('correct',selection)"><Pencil/></button>
            <button v-if="selection?.saved && !selection.saved.pinned && !selection.saved.remoteOnly" data-testid="forget-progress" :aria-label="t(selection.saved.finished?'forgetFinished':'clearProgress')" @click="emit('updateShelf',selection.saved,true);emit('back')"><Trash2/></button>
          </div>
        </div>
        <div :key="current.key" class="synopsis">
          <h2 v-if="episode && !selection" data-testid="episode-title">{{episodeLabel}}</h2>
          <div class="row facts">
            <span v-if="minutes">{{t('minutes',{n:minutes})}}</span>
            <span v-if="hero.detail">{{hero.detail}}</span>
            <span v-if="genresLabel">{{genresLabel}}</span>
          </div>
          <p v-if="selection || summary" ref="story" :data-testid="selection?'synopsis':'episode-story'" :class="{full:expandedStory}">{{summary || t(detailLoading?'loading':'noOverview')}}</p>
          <button v-if="clippedStory || expandedStory" class="read-more" :aria-expanded="expandedStory" @click="expandedStory=!expandedStory">{{t(expandedStory?'collapseStory':'expandStory')}}</button>
          <div v-if="score || directors" class="row credits">
            <span v-if="score" class="row" :aria-label="t('rating')"><Star fill="currentColor"/>{{score.toFixed(1)}}</span>
            <span v-if="directors"><small>{{t('director')}}</small> {{directors}}</span>
          </div>
          <div v-if="selection" class="row edition">
            <ChoiceMenu v-if="selection.versions && selection.versions.length>1" test-id="detail-version" :label="t('version')" :model-value="selection.selectedVersion" :options="selection.versions.map(entry=>({value:entry.id,label:entry.title}))" @update:model-value="emit('version',$event)"/>
            <span v-else-if="selection.versions?.length" class="cut">{{selection.versions[0].title}}</span>
            <span v-if="editionFacts" data-testid="edition-facts">{{editionFacts}}</span>
            <span>{{sources.find(entry=>entry.id===(selection?.saved?.id??source.id))?.name}}</span>
          </div>
        </div>
      </div>
      <section v-if="selection && cast?.length" class="cast">
        <h2>{{t('cast')}}</h2>
        <div class="row" data-rail="cast">
          <div v-for="actor in cast" :key="actor.key+actor.name" class="row credit">
            <span v-if="actor.feature.cover" class="portrait"><Artwork :id="selection.saved?.id??source.id" :item="actor"/></span>
            <div>{{actor.name}}<small v-if="actor.detail">{{actor.detail}}</small></div>
          </div>
        </div>
      </section>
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
      <div v-if="season || !expanded && !(library && shelf.label==='continueWatching')" class="row shelf-heading">
        <ChoiceMenu v-if="season && shelf.label==='videos'" class="season" test-id="season" :label="t('episodes')" :model-value="season.key" :options="seasons.map(entry=>({value:entry.key,label:seasonName(entry)}))" @update:model-value="selectSeason"/>
        <small v-if="season && shelf.label==='videos'" class="season-count" data-testid="season-count">{{t('episodeCount',{count:shelf.entries.length},shelf.entries.length)}}</small>
        <h2 v-if="!season || shelf.label!=='videos'">{{t(shelf.label)}}<small class="sr-only">{{shelf.entries.length}}</small></h2>
        <button v-if="library && !season" class="see-all" @click="emit('expand',shelf.label==='shortcuts'?'catalog':shelf.label)">{{t('seeAll')}}</button>
      </div>
      <div v-if="shelf.shape==='shortcuts'" class="covers rail shortcuts" data-rail="shortcuts" @scroll.passive="measureRail($event.currentTarget as HTMLElement)">
        <button v-for="link in shortcuts" :key="link.label" class="cover-card" :data-testid="'shortcut-'+link.label" :data-card="'shortcut:'+link.label" @focus="focusKey='shortcut:'+link.label" @click="emit('expand',link.label)">
          <span class="cover"><component :is="link.icon"/></span><span class="caption">{{t(link.label)}}</span>
        </button>
      </div>
      <div v-else class="covers" :data-rail="shelf.label" :aria-label="t(shelf.label.startsWith('genre:')?'genres':shelf.label)" :class="[shelf.shape,{rail:library}]" @scroll.passive="railScroll($event,shelf.label,shelf.entries.length)">
        <div v-for="item in shelf.entries.slice(0,visibleCount(shelf.label))" :key="item.saved?JSON.stringify([item.saved.id,item.key,item.saved.version]):item.key" class="tile">
          <button class="cover-card" :data-testid="item.saved?(item.saved.pinned?'favorite':item.saved.finished?'finished':'continue'):item.folder?'folder':'video'" :title="shelf.shape==='poster' && item.feature?.overview?undefined:item.name"
            :class="{'current-episode':episode?.key===item.key}" :aria-current="season && episode?.key===item.key?'true':undefined"
            @pointerenter="season && $event.pointerType==='mouse' && previewEpisode(item)" @pointerleave="cancelPreview" :data-card="JSON.stringify([shelf.label,item.saved?.id,item.key,item.saved?.version])" @focus="focusCard($event,item)"
            @click="shelf.shape==='poster' || item.saved?.pinned?details(item):choose(item)">
            <span class="cover">
              <Artwork :item="item" :id="item.saved?.id??source.id" :poster="shelf.shape==='poster'" :wide="shelf.shape!=='poster' && !!item.feature?.backdrop"/>
              <span v-if="shelf.shape==='poster' && item.feature?.overview" class="poster-preview" data-testid="poster-preview">
                <span v-if="item.feature.genres.length" class="cut">{{item.feature.genres.join(' / ')}}</span>
                <span>{{item.feature.overview}}</span>
              </span>
              <span v-if="watchedPercent(item)" class="watched" :style="{'--watched':watchedPercent(item)+'%'}"></span>
              <span v-if="item.folder && !item.feature" class="folder-symbol"><Folder/></span>
              <span v-if="!watched(item) && !progress(item) && (shelf.shape==='poster' || season)" class="new-corner" :aria-label="t('unwatched')"></span>
              <span v-if="shelf.shape!=='poster' || item.folder && !item.feature?.overview" class="cover-action"><component :is="item.folder?ChevronRight:Play" fill="currentColor"/></span>
            </span>
            <template v-if="shelf.shape==='poster'">
              <span class="poster-title">
                <span class="caption">{{item.name}}</span>
                <span v-if="item.feature?.rating" class="poster-score" :aria-label="t('rating')+' '+item.feature.rating.toFixed(1)"><Star fill="currentColor"/>{{item.feature.rating.toFixed(1)}}</span>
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
    <p v-else-if="expanded && !shelves.length && !genres.length" class="empty">{{t('noItems')}}</p>
    </motion.div>
  </section>
</template>
