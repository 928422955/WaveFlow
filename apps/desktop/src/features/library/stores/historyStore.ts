import { defineStore } from 'pinia'
import { computed, ref, shallowReactive, shallowRef } from 'vue'
import type { Item, SavedTitle } from '@/shared/media/domain'
import { mergeShelf } from '@/shared/media/progress'

/** 按来源合并账号进度；历史批次整体替换，避免逐条深度代理。 */
export const useHistoryStore=defineStore('history',()=>{
  const saved=shallowRef<SavedTitle[]>([])
  const accountProgress=shallowReactive(new Map<string,Item[]>())
  const shelfReady=ref(false)
  const accountShelf=computed(()=>{
    let records=saved.value
    for (const [id,entries] of accountProgress) {
      records=mergeShelf(records,id,entries,[])
    }
    return records
  })

  return {saved,accountProgress,shelfReady,accountShelf}
})
