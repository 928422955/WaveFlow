import { defineStore } from 'pinia'
import { computed, ref, shallowRef } from 'vue'
import { groupMedia, type Card, type Indexed, type Item } from '@/shared/media/domain'
import type { SortMode } from '../model/collections'

/** 跨页面复用片库快照与筛选条件，目录和索引更新时替换整个数组。 */
export const useLibraryStore=defineStore('library',()=>{
  const trail=ref<Item[]>([])
  const singleLibrary=ref(false)
  const seasons=ref<Item[]>([])
  const items=shallowRef<Item[]>([])
  const search=ref('')
  const loading=ref(false)
  const failure=ref('')
  const section=ref('')
  const detail=ref<Card>()
  const detailLoading=ref(false)
  const smart=ref(false)
  const scanning=ref(false)
  const indexed=shallowRef<Indexed[]>([])
  const grouped=computed(()=>groupMedia(indexed.value))
  const unified=computed(()=>section.value.startsWith('unified'))
  const deferredSource=ref(false)
  const movieLoading=ref(false)
  const sortMode=ref<SortMode>('title')

  return {trail,singleLibrary,seasons,items,search,loading,failure,section,detail,detailLoading,
    smart,scanning,indexed,grouped,unified,deferredSource,movieLoading,sortMode}
})
