import { computed, ref, watch, type Ref } from 'vue'

const limit=50

/** 只保留当前片长内的整秒书签，不信任旧缓存的结构、数量或顺序。 */
export function bookmarkTimes(raw:string|null,duration:number):number[] {
  if (!raw || raw.length>4096 || !Number.isFinite(duration) || duration<=0) {
    return []
  }
  try {
    const values:unknown=JSON.parse(raw)
    if (Array.isArray(values)) {
      const valid=values.filter(time=>Number.isSafeInteger(time) && time>=0 && time<duration)
      return [...new Set<number>(valid)].sort((first,second)=>first-second).slice(0,limit)
    }
  } catch {
    return []
  }
  return []
}

/** 按当前版本加载一次，写入失败保留上次已保存的列表，不影响播放进度。 */
export function useBookmarks(key:Ref<string>,duration:Ref<number>,position:Ref<number>,storage:Pick<Storage,'getItem'|'setItem'|'removeItem'>) {
  const raw=ref<string|null>(null)
  const failed=ref(false)
  const times=computed(()=>bookmarkTimes(raw.value,duration.value))
  const second=computed(()=>Math.floor(position.value))
  const present=computed(()=>times.value.includes(second.value))
  const full=computed(()=>times.value.length>=limit)
  watch(key,current=>{
    raw.value=null
    failed.value=false
    try {
      raw.value=storage.getItem(current)
    } catch {
      failed.value=true
    }
  },{immediate:true,flush:'sync'})

  /** 新增取当前秒，删除只操作指定时间；最后一项移除后清理存储键。 */
  function update(remove?:number) {
    const time=second.value
    if (remove===undefined && (present.value || full.value || !Number.isSafeInteger(time) ||
      time<0 || !Number.isFinite(duration.value) || time>=duration.value)) {
      return
    }
    const next=remove===undefined?[...times.value,time]:times.value.filter(entry=>entry!==remove)
    try {
      const serialized=next.length?JSON.stringify(next):null
      if (serialized) {
        storage.setItem(key.value,serialized)
      } else {
        storage.removeItem(key.value)
      }
      raw.value=serialized
      failed.value=false
    } catch {
      failed.value=true
    }
  }
  return {times,present,full,failed,update}
}
