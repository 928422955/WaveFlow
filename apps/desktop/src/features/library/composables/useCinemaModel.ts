import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { Clapperboard, Heart, Layers, ListVideo, MonitorPlay, TvMinimalPlay } from 'lucide-vue-next'
import { useFilmography } from './useFilmography'
import { genreRepresentatives, isSeries } from '../model/collections'
import { useLibraryShelves } from './useLibraryShelves'
import { seasonEntry } from '../model/seasonFolders'
import { remoteWins } from '@/shared/media/progress'
import { hideSpoilers, episodeMask } from '@/shared/media/spoilers'
import type { Card, Credit } from '@/shared/media/domain'
import { relatedFilms } from '../model/discovery'
import { fileKey, isSeparated } from '../model/movieGroups'
import { useEpisodeDetails } from './useEpisodeDetails'
import { artChoice } from '../model/customArt'
import { isMediaServer, isSpecialSeason, checkpoint, clock, episodeGaps, qualityLabel, savedCover, selectionFor, type Item, type SavedTitle } from '@/shared/media/domain'
import type { EmitFn } from 'vue'
import type { CinemaProps, CinemaEvents } from '../model/cinema'

/** 计算当前片库、选集与作品详情，保持跨来源的作品和进度映射。 */
export function useCinemaModel(props:CinemaProps,emit:EmitFn<CinemaEvents>) {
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
  const OUTSIDE_SUMMARY_LIMIT=120
  /** 外部页面简介限制最大字数，超出直接省略；详情页始终展示完整简介。 */
  const displayedSummary=computed(()=>{
    const text=summary.value||(season.value?'':t(props.detailLoading?'loading':'noOverview'))
    if (props.selection) {
      return text
    }
    const chars=Array.from(text)
    if (chars.length<=OUTSIDE_SUMMARY_LIMIT) {
      return text
    }
    return chars.slice(0,OUTSIDE_SUMMARY_LIMIT).join('')+'...'
  })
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
  const season=computed(()=>seasonEntry(props.trail))
  const showKey=computed(()=>props.trail.at(-2)?.key??'')
  const seasonNumber=computed(()=>Number(season.value?.detail.replace(/^#/,'')) || props.items[0]?.feature?.seasonNumber || 0)
  const unread=computed(()=>new Set(season.value && !season.value.matchedSeason?props.updates.pending(props.source.id,showKey.value,seasonNumber.value):[]))

  /** 下拉列表保留原始季名，只给有新增集的季加提示。 */
  function seasonLabel(item:Item) {
    if (item.matchedSeason) {
      return seasonName(item)
    }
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
    return mask.value?.name??[seasonName(season.value),episode.value.detail,episode.value.name].filter(Boolean).join(' · ')
  })
  const overflow=ref<Record<string,{prev:boolean,next:boolean}>>({})

  const catalog=computed(()=>props.smart && !props.trail.length || isMediaServer(props.source.kind) && props.trail.length===1)
  const library=computed(()=>unifiedHome.value || !props.search && !expanded.value && (catalog.value || !!season.value))
  const feature=computed(()=>season.value?props.trail.at(-2):props.smart && !props.trail.length && props.items.length===1?props.items[0]:undefined)
  const hero=computed(()=>props.selection??(library.value?feature.value:undefined))
  const scenic=computed(()=>hero.value && (hero.value.feature?.backdrop || artChoice(selectionSource.value,hero.value,true)?.missing===false))
  const cover=computed(()=>hero.value && (hero.value.feature?.cover || artChoice(selectionSource.value,hero.value,false)?.missing===false))
  const current=computed(()=>props.selection??episode.value??hero.value)
  const revealed=ref(false)
  const masked=computed(()=>current.value && maskFor(current.value))
  const mask=computed(()=>revealed.value?undefined:masked.value)
  watch([selectionSource,()=>current.value?.key,()=>props.selection?.key,()=>!!masked.value,()=>props.playing],()=>{
    revealed.value=false
  },{flush:'sync'})

  function maskFor(item:Card) {
    if (!hideSpoilers.value) {
      return
    }
    const inSeason=season.value && !item.saved && !item.sourceId
    return episodeMask(item,cardRecord(item),inSeason?{parent:props.trail.at(-2),season:seasonNumber.value}:undefined)
  }
  const position=computed(()=>props.selection?resumePosition.value:current.value && !cardRecord(current.value)?.finished?progress(current.value):0)
  const duration=computed(()=>props.selection?detailProgress.value?.duration:current.value && progressByKey.value.get(current.value.key)?.duration)
  const episodeSource=computed(()=>season.value && !props.selection && !props.playing && !props.search &&
    isMediaServer(props.source.kind) && !props.unavailable.has(props.source.id)?props.source.id:'')
  const showData=useEpisodeDetails(episodeSource,computed(()=>showKey.value.startsWith('series:')?showKey.value:''),80)
  const episodeData=useEpisodeDetails(episodeSource,computed(()=>mask.value?'':episode.value?.key??''),320)
  const summary=computed(()=>mask.value?'':episodeData.value?.[0].overview || current.value?.feature?.overview || showData.value?.[0].overview || hero.value?.feature?.overview)
  const minutes=computed(()=>episodeData.value?.[0].minutes??current.value?.feature?.minutes??hero.value?.feature?.minutes)
  const metadata=computed(()=>mask.value?(props.selection?[]:[showData.value?.[0],hero.value?.feature]):
    [episodeData.value?.[0],current.value?.feature,showData.value?.[0],hero.value?.feature])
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
  const mediaVersion=computed(()=>{
    if (mask.value) {
      return
    }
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
  const relatedRow=ref<HTMLElement>()
  const {filmography,isFeatured,featurePerson}=useFilmography({
    source:selectionSource,
    currentKey:()=>current.value?(props.selection?.key??showKey.value):undefined,
    reveal:()=>{
      if (!props.playing) {
        relatedRow.value?.scrollIntoView({block:'nearest'})
      }
    },
    resetLimit:()=>{delete limits.value.related}
  })
  const recommendations=computed(()=>props.selection && !mask.value && !season.value && (catalog.value || expanded.value.startsWith('unified'))
    ?relatedFilms(props.selection,props.items,props.source.id,props.works):[])
  const related=computed(()=>filmography.value?.items??recommendations.value)
  const relatedHeading=computed(()=>filmography.value?t('personFilms',{name:filmography.value.person.name}):t('relatedFilms'))

  watch([()=>props.selection,selectionSource,episode],()=>{
    filmography.value=undefined
  })
  const shelves=useLibraryShelves(props,catalog,progressByKey,personal,workFor)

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


  /** 本地季号随界面语言实时翻译，服务端季名称保留原文。 */
  function seasonName(item:Item) {
    if (item.matchedSeason) {
      const label=t('seasonNumber',{number:item.matchedSeason})
      const edition=item.name.replace(/^(?:第\s*\d+\s*季|(?:season|s)\s*\d+)\s*[-·]?\s*/i,'').trim()
      return edition?label+' · '+edition:label
    }
    if (isSpecialSeason(item)) {
      return t('specials')
    }
    if (!item.key.startsWith('season:.local:')) {
      return item.name
    }
    return item.name?t('seasonNumber',{number:item.name}):t('otherEpisodes')
  }

  /** 生成简短的动作名称，不把文件夹标为可直接播放的影片。 */
  function verb(item:Item) {
    if (isSeries(item) || item.key.startsWith('season:')) {
      return t('episodes')
    }
    return t(item.folder?'enter':'playing')
  }

  return {
    props,emit,t,scroll,lastFocus,expanded,unifiedHome,sourceNames,selectionSource,libraryName,work,
    copyIndex,copyOptions,sourceId,workFor,selectCopy,focusKey,displayedSummary,limits,progressByKey,season,
    showKey,seasonNumber,unread,seasonLabel,newEpisode,show,showIndex,showOptions,specialMismatch,switchShow,
    missingEpisodes,episodeKey,episode,episodeLabel,overflow,library,hero,scenic,cover,current,position,mask,maskFor,revealed,
    duration,summary,minutes,genresLabel,studios,countries,ratingLabel,premiered,credits,directors,
    mediaVersion,editionFacts,score,shortcuts,genres,relatedRow,filmography,isFeatured,featurePerson,related,
    relatedHeading,shelves,posterFacts,cardRecord,progress,isPinned,pin,verb
  }
}

export type CinemaModel=ReturnType<typeof useCinemaModel>
