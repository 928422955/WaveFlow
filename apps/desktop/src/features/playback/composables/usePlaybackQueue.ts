import { computed, nextTick, ref, shallowRef, type Ref } from 'vue'
import { useI18n } from 'vue-i18n'
import type { SavedTitle, Selection } from '@/shared/media/domain'
import { hideSpoilers, selectionMask } from '@/shared/media/spoilers'
import type { Chapter } from '../model/segments'
import { chapterMatches, editQueue, orderedQueue, queueKey, queueMatches, queuePage, queuePageSize,
  restoreQueue, type QueueEdit, type Removal } from '../model/playbackTools'

/** 队列改动和撤销记录跨面板保留，搜索、分页和键盘操作不改动来源目录。 */
export function usePlaybackQueue(props:{queue:Selection[];item:Selection;account?:SavedTitle[]},chapters:Ref<Chapter[]>) {
  function displayName(entry:Selection) {
    return hideSpoilers.value?selectionMask(entry,props.account??[])??entry.name:entry.name
  }
  const {t}=useI18n()
  const queueFilter=ref('')
  const queueSearch=ref<HTMLInputElement>()
  const undoButton=ref<HTMLButtonElement>()
  const queueList=ref<HTMLElement>()
  const queueCursor=ref(0)
  const removals=ref<Removal[]>([])
  const queueEdit=shallowRef<QueueEdit>()
  const queue=computed(()=>orderedQueue(props.queue,queueEdit.value))
  const activeIndex=computed(()=>queue.value.findIndex(entry=>entry.id===props.item.id && entry.key===props.item.key))
  const matches=computed(()=>queueMatches(queue.value,queueFilter.value))
  const page=computed(()=>queuePage(queue.value,matches.value,queueCursor.value))
  const hasQueue=computed(()=>activeIndex.value>=0 && queue.value.length>1)
  const chapterRows=computed(()=>chapterMatches(chapters.value,queueFilter.value,number=>t('chapter',{number})))

  /** 翻页后只滚动目录，不触发播放器音量、章节或实际播放选择。 */
  async function focusQueue(position:number) {
    queueCursor.value=Math.max(0,Math.min(position,page.value.count-1))
    await nextTick()
    const entry=queueList.value?.querySelector<HTMLElement>('[data-position="'+queueCursor.value+'"]')
    if (!entry) {
      const fallback=queueSearch.value??undoButton.value
      fallback?.focus()
      return
    }
    entry.focus({preventScroll:true})
    entry.scrollIntoView({block:'nearest'})
  }

  /** 清空筛选并翻至当前项，不触发切片或定位。 */
  function locateCurrent() {
    queueFilter.value=''
    void focusQueue(activeIndex.value)
  }

  /** 仅移动章节焦点，确认后才真正跳转。 */
  function navigateChapters(event:KeyboardEvent,position:number) {
    if (event.isComposing || event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) {
      return
    }
    const last=chapterRows.value.length-1
    const targets:Record<string,number>={Home:0,End:last,ArrowUp:position-1,ArrowDown:position+1}
    if (!Object.hasOwn(targets,event.key)) {
      return
    }
    event.preventDefault()
    const index=Math.max(0,Math.min(last,targets[event.key]))
    queueList.value?.querySelectorAll<HTMLButtonElement>('[data-chapter]')[index]?.focus()
  }

  /** 从搜索框进入结果，不接管输入法候选、文本撤销和光标移动。 */
  function enterQueue(event:KeyboardEvent) {
    if (event.isComposing || event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) {
      return
    }
    if (event.key==='ArrowDown' || event.key==='Enter') {
      event.preventDefault()
      if (hasQueue.value && page.value.count) {
        void focusQueue(0)
        return
      }
      queueList.value?.querySelector<HTMLButtonElement>('[data-chapter]')?.focus()
    }
  }

  /** 只在条目获得焦点时接管方向键，输入框仍可移动光标。 */
  function navigateQueue(event:KeyboardEvent,position:number) {
    if (event.ctrlKey && !event.altKey && !event.metaKey && !event.shiftKey && event.code==='KeyZ' && removals.value.length) {
      event.preventDefault()
      if (!event.repeat) {
        undoRemoval()
      }
      return
    }
    if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) {
      return
    }
    if (event.key==='Delete') {
      event.preventDefault()
      const row=page.value.rows[position-page.value.start]
      if (row && !event.repeat) {
        changeQueue(row.index,0,position)
      }
      return
    }
    const targets:Record<string,number>={
      Home:0,End:page.value.count-1,ArrowUp:position-1,ArrowDown:position+1,
      PageUp:position-queuePageSize,PageDown:position+queuePageSize
    }
    if (Object.hasOwn(targets,event.key)) {
      event.preventDefault()
      void focusQueue(targets[event.key])
    }
  }

  /** 不改变当前播放项，删除后将焦点交给相邻结果。 */
  function changeQueue(index:number,offset:-1|0|1,position:number) {
    const edit=editQueue(queue.value,queueEdit.value?.removed,index,offset,activeIndex.value)
    if (!edit) {
      return
    }
    if (!offset) {
      removals.value=[...removals.value.slice(-19),{key:queueKey(queue.value[index]),index}]
    }
    queueEdit.value=edit
    if (queue.value.length<=12) {
      queueFilter.value=''
      position=index
    }
    void focusQueue(position+offset)
  }

  /** 恢复最近移除的条目，原来的筛选条件不再匹配时才清空。 */
  function undoRemoval() {
    const removal=removals.value.pop()
    if (!removal || !queueEdit.value) {
      return
    }
    queueEdit.value=restoreQueue(queue.value,queueEdit.value,removal)
    const index=queue.value.findIndex(entry=>queueKey(entry)===removal.key)
    if (index<0) {
      return
    }
    const position=matches.value?.indexOf(index)??index
    if (position<0) {
      queueFilter.value=''
      void focusQueue(index)
      return
    }
    void focusQueue(position)
  }

  /** 面板重新打开时回到正在播放的一集，不触发播放或定位。 */
  function revealCurrent() {
    queueCursor.value=activeIndex.value
    void nextTick(()=>queueList.value?.querySelector('[aria-pressed=true]')?.scrollIntoView({block:'nearest'}))
  }

  return {queue,activeIndex,hasQueue,chapters,queueFilter,queueSearch,queueList,queueCursor,undoButton,removals,displayName,
    page,chapterRows,focusQueue,locateCurrent,navigateChapters,enterQueue,navigateQueue,changeQueue,undoRemoval,revealCurrent}
}
