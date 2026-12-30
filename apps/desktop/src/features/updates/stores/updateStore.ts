import { defineStore } from 'pinia'
import { ref } from 'vue'

export interface Release { version:string; notes:string }

/** 下载和安装状态独立于更新提示的挂载周期，不保存对话框和定时器。 */
export const useUpdateStore=defineStore('update',()=>{
  const release=ref<Release|null>(null)
  const current=ref('')
  const automatic=ref(localStorage.getItem('automaticUpdates')!=='off')
  const checking=ref(false)
  const installing=ref(false)
  const restored=ref(false)
  const result=ref('')
  const download=ref('')
  const installError=ref('')

  return {release,current,automatic,checking,installing,restored,result,download,installError}
})
