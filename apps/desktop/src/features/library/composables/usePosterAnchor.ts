import { nextTick,ref,watch,type Ref } from 'vue'
import { directoryRange,directoryWindow } from '../model/directoryPages'
import type { Card } from '@/shared/media/domain'
import { backgroundFailure } from '@/features/settings/model/settings'
import { posterWindow } from '../model/posterWindow'
import type { Shelf } from '../model/cinema'
import { useCinema } from './cinemaContext'

interface PosterViewport {
  rail:Ref<HTMLElement|undefined>
  total:Ref<number>
  bounded:Ref<boolean>
  stride:Ref<number>
  range:Ref<{start:number;end:number}>
  track:Ref<{start:number;end:number}>
  entries:Ref<Card[]>
  position:(left:number)=>number
}

/** 刷新前捕获可见影片及实际横坐标；查询跨页位置时不得覆盖后续导航或用户滚动。 */
export function usePosterAnchor(props:{shelf:Shelf},viewport:PosterViewport) {
  const {props:page,measureRail}=useCinema()
  const {rail,total,bounded,stride,range,track,entries,position}=viewport
  const locating=ref(false)
  let anchoredLeft:number|undefined

  /** 末尾不是整张卡的步长；只在恢复旧偏移期间取消吸附，下一次滚动交还给浏览器。 */
  function releaseAnchor(target:HTMLElement) {
    if (anchoredLeft!==undefined) {
      target.style.removeProperty('scroll-snap-type')
      anchoredLeft=undefined
    }
  }

  /** 新的用户滚动优先，结束临时精确定位。 */
  function resumeSnap(target:HTMLElement) {
    if (anchoredLeft!==undefined && Math.abs(anchoredLeft-target.scrollLeft)>1) {
      releaseAnchor(target)
    }
  }

  let restoring=false
  watch([()=>props.shelf.entries,()=>page.source.id,()=>page.trail,()=>page.search,bounded],
    async ([current,id,path,term,windowed],[previous,oldId,oldPath,oldTerm,wasWindowed],onCleanup)=>{
      const target=rail.value
      if (!target || id!==oldId || path!==oldPath || term!==oldTerm || wasWindowed!==windowed) {
        if (target) {
          releaseAnchor(target)
        }
        range.value={start:0,end:24}
        track.value={start:0,end:24}
        return
      }
      if (!current.length || previous===current || !target.isConnected) {
        return
      }
      const cards=Array.from(target.querySelectorAll<HTMLElement>('.cover-card'))
      const focus=cards.find(card=>card===document.activeElement)
      const bounds=target.getBoundingClientRect()
      const anchor=focus??cards.find(card=>card.getBoundingClientRect().right>bounds.left)
      if (!anchor) {
        return
      }
      const anchorLeft=anchor.getBoundingClientRect().left
      const index=(windowed?range.value.start:0)+cards.indexOf(anchor)
      const card=entries.value[cards.indexOf(anchor)]
      if (!card) {
        return
      }
      let next=current.findIndex(item=>item.key===card.key)
      const paged=directoryWindow(current)
      const oldLeft=target.scrollLeft
      const globalLeft=track.value.start*stride.value+oldLeft
      const cinema=target.closest('.cinema')
      const top=cinema?.scrollTop
      let active=true
      restoring=true
      onCleanup(()=>{
        active=false
        restoring=false
        locating.value=false
      })
      if (paged && windowed && next<0) {
        locating.value=true
        try {
          next=await paged.locate(paged.query,card.artKey??card.key)
          if (!active || target.scrollLeft!==oldLeft) {
            return
          }
          const destination=next>=0?next:Math.min(index,total.value-1)
          const left=Math.max(0,globalLeft+(destination-index)*stride.value)
          const visible=posterWindow(total.value,left,target.clientWidth,stride.value)
          await directoryRange(current,visible.start,visible.end)
          if (!active || target.scrollLeft!==oldLeft) {
            return
          }
        } catch (error) {
          if (error!=='cancelled') {
            backgroundFailure('scan')
          }
          return
        } finally {
          if (active) {
            locating.value=false
            restoring=false
          }
        }
      }
      const destination=next>=0?next:Math.min(index,total.value-1)
      const left=windowed?position(Math.max(0,globalLeft+(destination-index)*stride.value)):oldLeft
      void nextTick(()=>{
        if (!active || rail.value!==target) {
          return
        }
        restoring=false
        target.scrollLeft=left
        const offset=windowed?range.value.start:0
        const replacement=target.querySelectorAll<HTMLElement>('.cover-card')[destination-offset]
        if (windowed && replacement) {
          const drift=replacement.getBoundingClientRect().left-anchorLeft
          if (Math.abs(drift)>1) {
            target.style.scrollSnapType='none'
            target.scrollLeft+=drift
            anchoredLeft=target.scrollLeft
          }
        }
        if (cinema && top!==undefined) {
          cinema.scrollTop=top
        }
        if (focus && (document.activeElement===document.body || document.activeElement===focus)) {
          if (!paged || next>=0 || !focus.isConnected) {
            replacement?.focus({preventScroll:true})
          }
        }
        measureRail(target)
      })
    })
  return {locating,releaseAnchor,resumeSnap,get restoring(){return restoring}}
}
