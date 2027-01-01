import { provide, ref, watch, type InjectionKey } from 'vue'
import { useI18n } from 'vue-i18n'
import { invoke } from '@tauri-apps/api/core'

export const trayKey:InjectionKey<ReturnType<typeof provideTray>>=Symbol('desktopTray')

export function provideTray() {
  const {t,locale}=useI18n()
  const enabled=ref(localStorage.getItem('desktopTray')==='true')
  const failed=ref(false)
  const pending=ref(false)
  let revision=0

  async function change(value:boolean) {
    const request=++revision
    pending.value=true
    failed.value=false
    try {
      await invoke('desktop_tray',{enabled:value,labels:[t('trayShow'),t('trayToggle'),t('trayExit')]})
      if (request===revision) {
        enabled.value=value
        localStorage.setItem('desktopTray',String(value))
      }
    } catch {
      if (request===revision) {
        enabled.value=false
        failed.value=true
      }
    } finally {
      if (request===revision) {
        pending.value=false
      }
    }
  }

  watch(locale,()=>{
    if (enabled.value && !pending.value) {
      void change(true)
    }
  },{immediate:true})
  const tray={enabled,failed,pending,change}
  provide(trayKey,tray)
  return tray
}
