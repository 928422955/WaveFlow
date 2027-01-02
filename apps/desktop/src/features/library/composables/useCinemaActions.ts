import { isSeries } from '../model/collections'
import { offerCopies } from '../model/versionChoice'
import type { Card } from '@/shared/media/domain'
import { type Item } from '@/shared/media/domain'
import type { CinemaModel } from './useCinemaModel'

/** 按卡片类型分发播放或导航操作，保留来源和用户指定的版本。 */
export function useCinemaActions(model:CinemaModel) {
  const {
    props,emit,expanded,unifiedHome,workFor,season,episode,position,progress
  }=model

  /** 人物查询中的剧集可能不在已浏览目录中，使用其真实剧集键直接选季。 */
  function openRelated(item:Card) {
    if (item.folder && item.sourceId) {
      emit('show',{id:item.sourceId,item,parent:'',series:null})
      return
    }
    details(item)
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
    const source=item.saved?.id??item.sourceId
    if (source && props.unavailable.has(source) && offerCopies(source,workFor(item)?.copies,props.unavailable)) {
      details(item)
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

  return {
    openRelated,details,choose,expandShelf,selectSeason,primary
  }
}
