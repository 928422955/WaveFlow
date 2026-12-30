import { defineStore } from 'pinia'
import { computed, ref, watch } from 'vue'
import type { Source } from '@/shared/media/domain'

/** 共享当前来源和可用性，离线与登录失效分开处理。 */
export const useSourceStore=defineStore('source',()=>{
  const sources=ref<Source[]>([])
  const active=ref<Source>()
  const offline=ref(new Set<string>())
  const storage=globalThis.localStorage
  const expired=ref(new Set((storage?.getItem('expiredSources')??'').split(',').filter(Boolean)))
  watch(expired,ids=>{
    storage?.setItem('expiredSources',[...ids].join(','))
  },{deep:true,flush:'sync'})
  const needsLogin=computed(()=>!!active.value && expired.value.has(active.value.id))
  const disconnected=computed(()=>!!active.value && offline.value.has(active.value.id))

  return {sources,active,offline,expired,needsLogin,disconnected}
})
