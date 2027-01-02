import { computed, ref, watch, type Ref } from 'vue'

const limit=50

function cleanName(value:unknown) {
  return typeof value==='string'?Array.from(value.trim()).slice(0,40).join(''):''
}

/** 只保留当前片长内的整秒书签，不信任旧缓存的结构、数量或顺序。 */
function readMarks(raw:string|null,duration:number):{time:number;name:string}[] {
  if (!raw || raw.length>16384 || !Number.isFinite(duration) || duration<=0) {
    return []
  }
  try {
    const values:unknown=JSON.parse(raw)
    if (Array.isArray(values)) {
      const valid=new Map<number,string>()
      for (const entry of values) {
        const time=typeof entry==='number'?entry:entry?.time
        if (Number.isSafeInteger(time) && time>=0 && time<duration && !valid.has(time)) {
          valid.set(time,cleanName(entry?.name))
        }
      }
      return [...valid].sort(([first],[second])=>first-second).slice(0,limit).map(([time,name])=>({time,name}))
    }
  } catch {
    return []
  }
  return []
}

export function bookmarkTimes(raw:string|null,duration:number) {
  return readMarks(raw,duration).map(mark=>mark.time)
}

/** 按当前版本加载一次，写入失败保留上次已保存的列表，不影响播放进度。 */
export function useBookmarks(key:Ref<string>,duration:Ref<number>,position:Ref<number>,storage:Pick<Storage,'getItem'|'setItem'|'removeItem'>) {
  const raw=ref<string|null>(null)
  const failed=ref(false)
  const marks=computed(()=>readMarks(raw.value,duration.value))
  const times=computed(()=>marks.value.map(mark=>mark.time))
  const names=computed(()=>new Map(marks.value.filter(mark=>mark.name).map(mark=>[mark.time,mark.name])))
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
    persist(next,names.value)
  }

  function rename(time:number,value:string) {
    if (!times.value.includes(time)) {
      return false
    }
    const updated=new Map(names.value)
    updated.set(time,cleanName(value))
    return persist(times.value,updated)
  }

  function persist(next:number[],labels:Map<number,string>) {
    try {
      const serialized=next.length?JSON.stringify(next.map(time=>labels.get(time)?{time,name:labels.get(time)}:time)):null
      if (serialized) {
        storage.setItem(key.value,serialized)
      } else {
        storage.removeItem(key.value)
      }
      raw.value=serialized
      failed.value=false
      return true
    } catch {
      failed.value=true
      return false
    }
  }
  return {times,names,present,full,failed,update,rename}
}
