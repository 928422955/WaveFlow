import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { effectScope, ref } from 'vue'
import { useLibraryRefresh } from '../composables/useLibraryRefresh'
import type { Source } from '@/shared/media/domain'

beforeEach(()=>{vi.useFakeTimers()})
afterEach(()=>{vi.useRealTimers()})

/** 使用虚拟时钟、独立来源和可控任务，测试真实调度逻辑而不发网络请求。 */
function scheduler(keys=new Map<string,string>()) {
  const storage={
    getItem:(key:string)=>keys.get(key)??null,
    setItem:(key:string,value:string)=>keys.set(key,value),
    removeItem:(key:string)=>keys.delete(key)
  }
  const source=ref<Source>({id:'nas',kind:'emby',name:'Films',endpoint:''})
  const available=ref(true)
  const run=vi.fn(async(_source:Source,_current:()=>boolean)=>true)
  const cancel=vi.fn()
  const scope=effectScope()
  const controls=scope.run(()=>useLibraryRefresh(storage,source,available,run,cancel))!
  return {...controls,keys,source,available,run,cancel,scope}
}

it('修改其他来源的授权不会切换片库，也不会触发当前来源的后台检查',async()=>{
  const state=scheduler()
  state.preference('other',true)
  expect(state.preference('other')).toBe(true)
  expect(state.automatic.value).toBe(false)
  await vi.advanceTimersByTimeAsync(60000)
  expect(state.run).not.toHaveBeenCalled()
  state.source.value={...state.source.value,id:'other'}
  expect(state.automatic.value).toBe(true)
  await vi.advanceTimersByTimeAsync(30000)
  expect(state.run).toHaveBeenCalledTimes(1)
  state.preference('other',false)
  expect(state.automatic.value).toBe(false)
  state.scope.stop()
})

it('默认不联网，首次等待三十秒，成功后跨重启保留六小时间隔',async()=>{
  const first=scheduler()
  await vi.advanceTimersByTimeAsync(86400000)
  expect(first.run).not.toHaveBeenCalled()
  first.automatic.value=true
  await vi.advanceTimersByTimeAsync(29999)
  expect(first.run).not.toHaveBeenCalled()
  await vi.advanceTimersByTimeAsync(1)
  expect(first.run).toHaveBeenCalledTimes(1)
  first.scope.stop()
  const next=scheduler(first.keys)
  await vi.advanceTimersByTimeAsync(21599999)
  expect(next.run).not.toHaveBeenCalled()
  await vi.advanceTimersByTimeAsync(1)
  expect(next.run).toHaveBeenCalledTimes(1)
  next.scope.stop()
})

it('播放和切源取消在途工作，迟到结果不能提交，返回后仍只检查一次',async()=>{
  const state=scheduler()
  const original=state.source.value
  let finish!:(value:boolean)=>void
  state.run.mockImplementationOnce(()=>new Promise(resolve=>{finish=resolve}))
  state.automatic.value=true
  await vi.advanceTimersByTimeAsync(30000)
  const current=state.run.mock.calls[0][1]
  state.available.value=false
  expect(current()).toBe(false)
  expect(state.cancel).toHaveBeenCalledWith(original)
  finish(true)
  await vi.advanceTimersByTimeAsync(86400000)
  expect(state.run).toHaveBeenCalledTimes(1)
  state.source.value={...original,id:'other'}
  state.available.value=true
  expect(state.automatic.value).toBe(false)
  await vi.advanceTimersByTimeAsync(30000)
  expect(state.run).toHaveBeenCalledTimes(1)
  state.source.value=original
  await vi.advanceTimersByTimeAsync(30000)
  expect(state.run).toHaveBeenCalledTimes(2)
  state.scope.stop()
})

it('失败半小时后重试，手动检查重置周期，关闭后删除计划',async()=>{
  const state=scheduler()
  state.run.mockRejectedValueOnce(new Error('offline'))
  state.automatic.value=true
  await vi.advanceTimersByTimeAsync(30000+1799999)
  expect(state.run).toHaveBeenCalledTimes(1)
  await vi.advanceTimersByTimeAsync(1)
  expect(state.run).toHaveBeenCalledTimes(2)
  await vi.advanceTimersByTimeAsync(21000000)
  state.completed('nas',true)
  await vi.advanceTimersByTimeAsync(600000)
  expect(state.run).toHaveBeenCalledTimes(2)
  state.automatic.value=false
  expect(state.keys.size).toBe(0)
  await vi.advanceTimersByTimeAsync(86400000)
  expect(state.run).toHaveBeenCalledTimes(2)
  state.scope.stop()
})
