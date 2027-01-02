import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch, watchEffect } from 'vue'
import { directoryRange,directoryWindow } from '../model/directoryPages'
import type { Card } from '@/shared/media/domain'
import { backgroundFailure } from '@/features/settings/model/settings'
import { posterDestination, posterTrack, posterWindow } from '../model/posterWindow'
import type { Shelf } from '../model/cinema'
import { useCinema } from './cinemaContext'
import { usePosterAnchor } from './usePosterAnchor'

/** 仅长海报横排使用窗口化，普通网格与选集沿用原有分页和焦点逻辑。 */
export function usePosterWindow(props:{shelf:Shelf}) {
  const {library,visibleCount,measureRail,railScroll,railWindows,props:page}=useCinema()
  const rail=ref<HTMLElement>()
  const total=computed(()=>directoryWindow(props.shelf.entries)?.total??props.shelf.entries.length)
  const bounded=computed(()=>library.value && props.shelf.shape==='poster' && total.value>24)
  const stride=ref(0)
  const range=ref({start:0,end:24})
  const track=ref({start:0,end:24})
  const entries=shallowRef<Card[]>([])
  let prefix:Card[]=[]
  let origin:Card[]|undefined
  const anchor=usePosterAnchor(props,{rail,total,bounded,stride,range,track,entries,position})

  /** 先让刷新定位取得旧卡片，等新窗口准备好再一次性替换，不提前展示错误页。 */
  function renderWindow(onCleanup:(cleanup:()=>void)=>void) {
    if (anchor.locating.value) {
      return
    }
    const {label,entries:source}=props.shelf
    const {start,end}=bounded.value?range.value:{start:0,end:Math.min(total.value,visibleCount(label))}
    const prior=origin && directoryWindow(origin)
    const current=directoryWindow(source)
    if (origin!==source || bounded.value) {
      prefix=[]
    }
    origin=source
    const window=directoryRange(source,start,end,prefix)
    if (Array.isArray(window)) {
      entries.value=window
      prefix=bounded.value?[]:window
      return
    }
    let active=true
    onCleanup(()=>{active=false})
    if (!prior || prior.id!==current?.id || prior.key!==current.key) {
      entries.value=source.slice(0,Math.min(end-start,source.length))
    }
    void window.then(result=>{
      if (active) {
        entries.value=result
        prefix=bounded.value?[]:result
      }
    }).catch(error=>{
      if (error!=='cancelled') {
        backgroundFailure('scan')
      }
    })
  }
  const spacing=computed(()=>{
    if (!bounded.value || !stride.value) {
      return
    }
    const {start,end}=range.value
    return {'--rail-before':(start-track.value.start)*stride.value+'px','--rail-after':(track.value.end-end)*stride.value+'px'}
  })

  /** 记录相对于完整片库的偏移，不让分段滚动的局部坐标进入导航历史。 */
  function offset() {
    return bounded.value?track.value.start*stride.value:0
  }

  /** 以卡片序号保留位置，末尾单独锚定，避免微小的步长差异累积成整屏偏移。 */
  function capture() {
    const target=rail.value
    if (!target || !bounded.value || !stride.value) {
      return target?.scrollLeft??0
    }
    if (track.value.end===total.value && target.scrollWidth-target.clientWidth-target.scrollLeft<1) {
      return total.value
    }
    return track.value.start+target.scrollLeft/stride.value
  }

  /** 先让目标卡片进入挂载范围，再由视口在下一帧设置物理位置。 */
  function restore(index:number) {
    if (rail.value) {
      anchor.releaseAnchor(rail.value)
    }
    return bounded.value?position(index*stride.value):index
  }

  /** 滚动事件只在跨过卡片边界时使窗口失效，不反复读取卡片尺寸。 */
  function position(left:number) {
    const target=rail.value
    if (!target || !bounded.value || !stride.value) {
      return left
    }
    const next=posterWindow(total.value,left,target.clientWidth,stride.value)
    const segment=posterTrack(total.value,next,track.value.start)
    if (segment.start!==track.value.start || segment.end!==track.value.end) {
      track.value=segment
    }
    if (next.start!==range.value.start || next.end!==range.value.end) {
      range.value=next
    }
    return left-offset()
  }

  /** 浏览器跳到首尾时按全库定位，普通翻页跨段时保持当前卡片的屏幕位置。 */
  function syncScroll(target:HTMLElement) {
    const left=target.scrollLeft
    const atEnd=target.scrollWidth-target.clientWidth-left<1
    const origin=track.value.start+(atEnd?total.value-track.value.end:0)
    const local=position(left<=0?0:left+origin*stride.value)
    if (Math.abs(local-left)>0.5) {
      void nextTick(()=>{
        if (rail.value===target) {
          target.scrollLeft=local
          measureRail(target)
        }
      })
    }
  }

  /** 尺寸改变时直接测量相邻卡片，保留 CSS 百分比宽度产生的小数。 */
  function measure() {
    const target=rail.value
    if (!target || !bounded.value || !target.clientWidth) {
      return
    }
    const first=target.firstElementChild
    const second=first?.nextElementSibling
    if (!first || !second) {
      return
    }
    const step=second.getBoundingClientRect().left-first.getBoundingClientRect().left
    if (step>0) {
      stride.value=step
      syncScroll(target)
    }
  }

  /** 窗口化与追加加载互斥，避免在末尾重复追加。 */
  function onScroll(event:Event) {
    const target=event.currentTarget as HTMLElement
    anchor.resumeSnap(target)
    if (!bounded.value) {
      railScroll(event,props.shelf.label,total.value)
      return
    }
    syncScroll(target)
    measureRail(target)
  }

  let movement=0
  async function onPageKey(event:KeyboardEvent) {
    const target=rail.value
    if (!target || !library.value || props.shelf.shape!=='poster' || anchor.locating.value ||
        event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey ||
        !['Home','End','PageUp','PageDown'].includes(event.key)) {
      return
    }
    const cards=Array.from(target.querySelectorAll<HTMLElement>('.cover-card'))
    const current=cards.indexOf(event.target as HTMLElement)
    if (current<0 || cards.length<2) {
      return
    }
    const step=cards[1].getBoundingClientRect().left-cards[0].getBoundingClientRect().left
    if (step<=0) {
      return
    }
    const style=getComputedStyle(target)
    const width=target.clientWidth-parseFloat(style.paddingLeft)-parseFloat(style.paddingRight)
    const index=current+(bounded.value?range.value.start:0)
    const destination=posterDestination(event.key,index,total.value,width/step)
    if (destination===undefined) {
      return
    }
    event.preventDefault()
    const request=++movement
    if (destination===index) {
      return
    }
    if (!bounded.value) {
      cards[destination]?.focus()
      return
    }
    const source=props.shelf.entries
    const unit=stride.value
    const left=target.scrollLeft
    const first=range.value.start
    if (!unit) {
      return
    }
    const next=posterWindow(total.value,destination*unit,target.clientWidth,unit)
    try {
      await directoryRange(source,next.start,next.end)
    } catch (error) {
      if (error!=='cancelled') {
        backgroundFailure('scan')
      }
      return
    }
    const valid=()=>request===movement && rail.value===target && target.isConnected && !page.playing &&
      source===props.shelf.entries && unit===stride.value && !anchor.locating.value
    if (!valid() || document.activeElement!==cards[current] || left!==target.scrollLeft || first!==range.value.start) {
      return
    }
    const offset=restore(destination)
    await nextTick()
    if (!valid() || document.activeElement!==document.body && document.activeElement!==cards[current]) {
      return
    }
    target.scrollLeft=offset
    const selected=target.querySelectorAll<HTMLElement>('.cover-card')[destination-range.value.start]
    selected?.focus({preventScroll:true})
    measureRail(target)
  }

  let observer:ResizeObserver|undefined
  onMounted(()=>{
    observer=new ResizeObserver(measure)
    if (rail.value) {
      observer.observe(rail.value)
      railWindows.set(rail.value,{capture,restore})
    }
    measure()
  })
  watchEffect(renderWindow)
  watch([bounded,total,()=>page.posterSize],()=>{
    if (!anchor.restoring) {
      measure()
    }
  },{flush:'post'})
  onBeforeUnmount(()=>{
    observer?.disconnect()
    if (rail.value) {
      railWindows.delete(rail.value)
    }
  })
  return {rail,bounded,entries,spacing,onScroll,onPageKey,total}
}
