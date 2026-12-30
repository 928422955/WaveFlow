import { nextTick, onActivated, onBeforeUnmount, onDeactivated, onMounted, watch } from 'vue'
import type { Card } from '@/shared/media/domain'
import type { CinemaModel } from './useCinemaModel'

/** 管理横排可见范围、键盘焦点和滚动快照；页面离开时停止预览和尺寸观察。 */
export function useCinemaViewport(model:CinemaModel) {
  const {
    props,scroll,lastFocus,expanded,focusKey,limits,season,showKey,newEpisode,specialMismatch,episodeKey,
    episode,overflow,library,credits,filmography,related,shelves
  }=model

  const railWindows=new WeakMap<HTMLElement,{restore:(index:number)=>number,capture:()=>number}>()
  let previewTimer:number|undefined
  let observer:ResizeObserver|undefined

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
    for (const rail of scroll.value?.querySelectorAll<HTMLElement>('.rail')??[]) {
      measureRail(rail)
    }
  }

  onMounted(()=>{
    observer=new ResizeObserver(measureRails)
    observer.observe(scroll.value!)
  })
  onDeactivated(()=>{
    cancelPreview()
    observer?.disconnect()
  })
  onActivated(()=>{
    if (scroll.value) {
      observer?.observe(scroll.value)
    }
    if (!props.playing && lastFocus.value?.isConnected) {
      lastFocus.value.focus({preventScroll:true})
      lastFocus.value=undefined
    }
  })
  onBeforeUnmount(()=>{
    cancelPreview()
    observer?.disconnect()
  })
  watch([()=>props.selection?undefined:shelves.value,library,related,credits,()=>props.selection,()=>props.posterSize],measureRails,{flush:'post'})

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
    if (!current) {
      episodeKey.value=''
      return
    }
    if (current===previous && props.items.some(item=>item.key===episodeKey.value)) {
      return
    }
    episodeKey.value=''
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
    scroll.value?.scrollTo(0,0)
    for (const rail of scroll.value?.querySelectorAll<HTMLElement>('.covers')??[]) {
      railWindows.get(rail)?.restore(0)
      rail.scrollLeft=0
    }
  }

  /** 保存纵向位置、每条横排的偏移以及最后操作的封面。 */
  function capture() {
    const rails=Array.from(scroll.value?.querySelectorAll<HTMLElement>('[data-rail]')??[])
    const left=Object.fromEntries(rails.map(rail=>[rail.dataset.rail!,railWindows.get(rail)?.capture()??rail.scrollLeft]))
    return {top:scroll.value?.scrollTop??0,left,
      limits:{...limits.value},focus:focusKey.value,episode:episodeKey.value,
      films:filmography.value?.status==='ready'?filmography.value:undefined}
  }

  /** 等待增量渲染的卡片挂载后再定位，不触发浏览器的自动滚动。 */
  async function restoreView(view:ReturnType<typeof capture>) {
    limits.value=view.limits
    episodeKey.value=view.episode
    filmography.value=view.films
    await nextTick()
    if (!scroll.value) {
      return
    }
    const root=scroll.value
    const rails=root.querySelectorAll<HTMLElement>('[data-rail]')
    const offsets=Array.from(rails,rail=>{
      const left=view.left[rail.dataset.rail!]??0
      return railWindows.get(rail)?.restore(left)??left
    })
    await nextTick()
    if (scroll.value!==root) {
      return
    }
    for (const [index,rail] of rails.entries()) {
      rail.scrollLeft=offsets[index]
    }
    scroll.value.scrollTop=view.top
    const cards=Array.from(scroll.value.querySelectorAll<HTMLElement>('[data-card]'))
    cards.find(card=>card.dataset.card===view.focus)?.focus({preventScroll:true})
  }

  watch(()=>props.playing,playing=>{
    if (playing) {
      lastFocus.value=document.activeElement as HTMLElement
    }
  })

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

  return {
    railWindows,visibleCount,reveal,measureRail,railScroll,selectSpecial,previewEpisode,cancelPreview,focusCard,toTop,
    capture,restoreView,move
  }
}
