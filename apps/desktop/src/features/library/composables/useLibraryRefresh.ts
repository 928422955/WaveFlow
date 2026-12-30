import { computed, ref, watch, type Ref } from 'vue'
import type { Source } from '@/shared/media/domain'

const interval=6*60*60*1000
const retry=30*60*1000
const grace=30000

/** 每个来源独立授权。待片库稳定再检查，不追补窗口隐藏或播放期间错过的轮次。 */
export function useLibraryRefresh(storage:Pick<Storage,'getItem'|'setItem'|'removeItem'>,
  source:Ref<Source|undefined>,available:Ref<boolean>,
  refresh:(target:Source,current:()=>boolean)=>Promise<boolean>,cancel:(target:Source)=>void) {
  const due=ref<number|null>(null)
  const key=computed(()=>JSON.stringify(['libraryRefresh',source.value?.id]))
  const inactive=ref(new Map<string,boolean>())

  watch(key,value=>{
    inactive.value.clear()
    const raw=storage.getItem(value)
    const time=Number(raw)
    due.value=raw!==null && raw!=='' && Number.isSafeInteger(time) && time>=0?time:null
  },{immediate:true,flush:'sync'})

  const automatic=computed({
    get:()=>due.value!==null,
    set:(enabled:boolean)=>{
      if (!source.value) {
        return
      }
      if (enabled) {
        storage.setItem(key.value,'0')
        due.value=0
        return
      }
      due.value=null
      storage.removeItem(key.value)
    }
  })

  /** 只保存未选中来源的授权，切换片库后再安排检查，不在设置页发起远端扫描。 */
  function preference(id:string,enabled?:boolean) {
    if (id===source.value?.id) {
      if (enabled!==undefined) {
        automatic.value=enabled
      }
      return automatic.value
    }
    const name=JSON.stringify(['libraryRefresh',id])
    if (enabled!==undefined) {
      if (enabled) {
        storage.setItem(name,'0')
      } else {
        storage.removeItem(name)
      }
      inactive.value.set(id,enabled)
    }
    return inactive.value.get(id)??(storage.getItem(name)!==null)
  }

  /** 手动检查同样推迟下次自动任务，不能替其他来源修改计划。 */
  function completed(id:string,success:boolean) {
    if (source.value?.id!==id || due.value===null) {
      return
    }
    due.value=Date.now()+(success?interval:retry)
    storage.setItem(key.value,String(due.value))
  }

  watch([source,available,due],([target,ready,next],_,onCleanup)=>{
    if (!target || !ready || next===null) {
      return
    }
    let active=true
    let running=false
    const delay=Math.min(interval,Math.max(grace,next-Date.now()))
    const timer=setTimeout(async()=>{
      running=true
      const success=await refresh(target,()=>active).catch(()=>false)
      running=false
      if (active) {
        completed(target.id,success)
      }
    },delay)
    onCleanup(()=>{
      active=false
      clearTimeout(timer)
      if (running) {
        cancel(target)
      }
    })
  },{immediate:true,flush:'sync'})

  return {automatic,completed,preference}
}
