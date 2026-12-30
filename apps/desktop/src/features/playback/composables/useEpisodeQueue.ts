import { computed, shallowRef, watch, type Ref } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { episodeOrder, groupMedia, nextSeason, selectionFor, type Item, type Indexed, type Source, type Selection } from '@/shared/media/domain'

interface QueueContext {
  playing:Ref<Selection|undefined>
  restoredQueue:Ref<Selection[]|undefined>
  active:Ref<Source|undefined>
  trail:Ref<Item[]>
  items:Ref<Item[]>
  seasons:Ref<Item[]>
  filtered:Ref<Item[]>
  seasonPage:Ref<boolean>
  grouped:Ref<ReturnType<typeof groupMedia>>
}

/** 只在打开播放器后解析当前目录的队列，切换来源或退出时放弃迟到的下一季。 */
export function useEpisodeQueue(context:QueueContext) {
  const {playing,restoredQueue,active,trail,items,seasons,filtered,seasonPage,grouped}=context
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
  return queue
}
