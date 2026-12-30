import { nextTick, shallowRef, type Ref } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import type { Card, Credit, Item } from '@/shared/media/domain'

interface FilmographyContext {
  source:Ref<string>
  currentKey:()=>string|undefined
  reveal:()=>void
  resetLimit:()=>void
}

/** 人物作品按当前来源查询；保留已加载的作品供片库历史恢复。 */
export function useFilmography(context:FilmographyContext) {
  const filmography=shallowRef<{person:Credit,status:'loading'|'ready'|'failed',items:Card[]}>()

  /** 同一人可能同时担任导演和演员，切换时按职务区分。 */
  function isFeatured(person:Credit) {
    const active=filmography.value?.person
    return !!person.id && active?.id===person.id && active.director===person.director
  }

  /** 只向当前影片所属服务器查询。切片、返回或改选人物后忽略迟到的响应。 */
  async function featurePerson(person:Credit) {
    const key=context.currentKey()
    if (!person.id || key===undefined) {
      return
    }
    if (isFeatured(person) && filmography.value?.status!=='failed') {
      filmography.value=undefined
      return
    }
    const id=context.source.value
    const pending={person,status:'loading' as const,items:[]}
    filmography.value=pending
    context.resetLimit()
    try {
      const entries=await invoke<Item[]>('person_titles',{id,person:person.id,director:person.director})
      if (filmography.value!==pending) {
        return
      }
      const items=entries.filter(item=>item.key!==key).map(item=>({...item,sourceId:id}))
      filmography.value={person,status:'ready',items}
    } catch {
      if (filmography.value!==pending) {
        return
      }
      filmography.value={person,status:'failed',items:[]}
    }
    await nextTick()
    if (isFeatured(person)) {
      context.reveal()
    }
  }

  return {filmography,isFeatured,featurePerson}
}
