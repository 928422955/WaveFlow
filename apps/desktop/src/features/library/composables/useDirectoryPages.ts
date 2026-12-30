import { computed,shallowRef,watchEffect,type Ref } from 'vue'
import { directorySlice,directoryWindow } from '../model/directoryPages'
import type { Item } from '@/shared/media/domain'
import type { Shelf } from '../model/cinema'
import { backgroundFailure } from '@/features/settings/model/settings'

/** 修订被取代属于正常取消；仅将实际存储异常写入本地日志。 */
function pageFailure(error:unknown) {
  if (error!=='cancelled') {
    backgroundFailure('scan')
  }
}

/** 搜索、类型和排序都针对完整目录。切换来源或修订时立即丢弃上一批结果。 */
export function useDirectorySelection(items:Ref<Item[]>,search:Ref<string>,sort:Ref<string>,section:Ref<string>) {
  const selected=shallowRef<Item[]>()
  let scope=''
  watchEffect(onCleanup=>{
    const current=items.value
    const page=directoryWindow(current)
    if (!page) {
      scope=''
      selected.value=undefined
      return
    }
    const label=section.value
    const category=label==='genres' || label.startsWith('filmSet:')?label:undefined
    const filter={term:search.value.trim(),sort:sort.value,section:category}
    const next=JSON.stringify([page.id,page.key,filter])
    const retain=next===scope
    scope=next
    const window=directorySlice(current,filter)
    if (!category && Array.isArray(window)) {
      selected.value=window
      return
    }
    let valid=true
    onCleanup(()=>{valid=false})
    if (!retain) {
      selected.value=[]
    }
    void Promise.resolve(window).then(async first=>{
      const entries=category?first.slice():first
      const total=directoryWindow(first)?.total??first.length
      for (let offset=first.length;category && valid && offset<total;offset+=128) {
        entries.push(...await directorySlice(current,filter,offset))
      }
      if (valid) {
        selected.value=entries
      }
    }).catch(pageFailure)
  })
  return selected
}

/** 只请求实际显示的分栏；历史命中同步返回，让导航恢复时已有可定位的卡片。 */
export function usePagedShelves(rows:()=>Shelf[],items:()=>Item[],finished:Ref<Set<string>>) {
  const visible=shallowRef<Shelf[]>([])
  let previous:Shelf[]=[]
  let scope=''
  watchEffect(onCleanup=>{
    const entries=items()
    const current=directoryWindow(entries)
    if (!current) {
      previous=[]
      scope=''
      visible.value=[]
      return
    }
    const next=JSON.stringify([current.id,current.key,current.query])
    const prior=next===scope?previous:[]
    scope=next
    const result=rows()
    let valid=true
    onCleanup(()=>{valid=false})
    const slots=result.map((row,index)=>{
      const section=row.label
      if (!['movies','videos','shows','collections','unwatched','topRated','catalog','filmSets'].includes(section) &&
          !section.startsWith('genre:')) {
        return row
      }
      const exclude=section==='unwatched'?[...finished.value]:undefined
      const window=directorySlice(entries,{section:section==='catalog'?undefined:section,exclude})
      if (Array.isArray(window)) {
        return {...row,entries:window}
      }
      void window.then(page=>{
        if (valid) {
          slots[index]={...row,entries:page}
          visible.value=slots.slice()
        }
      }).catch(pageFailure)
      return prior.find(shelf=>shelf.label===section)??{...row,entries:[]}
    })
    previous=slots
    visible.value=slots
  })
  return computed(()=>{
    const paged=directoryWindow(items())
    return (paged?visible.value:rows()).filter(row=>row.label==='shortcuts' ||
      row.entries.length>(paged && row.label==='topRated'?1:0))
  })
}
