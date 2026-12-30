import { defineStore } from 'pinia'
import { ref, watch } from 'vue'

/** 保存跨设置页与片库工具栏共用的海报尺寸。 */
export const useSettingsStore=defineStore('settings',()=>{
  const posterSizes=['compact','regular','large'] as const
  const posterSize=ref(posterSizes.find(size=>size===localStorage.getItem('posterSize'))??'regular')
  watch(posterSize,size=>localStorage.setItem('posterSize',size))

  return {posterSize,posterSizes}
})
