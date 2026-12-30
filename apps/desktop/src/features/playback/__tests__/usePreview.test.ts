import { invoke } from '@tauri-apps/api/core'
import { effectScope, nextTick, ref } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import { previewSecond, usePreview } from '../composables/usePreview'

vi.mock('@tauri-apps/api/core',()=>({invoke:vi.fn()}))

const request=vi.mocked(invoke)
const decode=vi.fn()
let scope:ReturnType<typeof effectScope>|undefined

/** 模拟独立解码器和图片加载，测试结束时销毁整个预览会话。 */
function setup() {
  vi.useFakeTimers()
  vi.stubGlobal('Image',class { decode=decode })
  const session=ref(1)
  const time=ref<number>()
  scope=effectScope()
  const preview=scope.run(()=>usePreview(session,time))!
  const revoked=vi.spyOn(URL,'revokeObjectURL')
  request.mockResolvedValue(new ArrayBuffer(8))
  return {session,time,revoked,...preview}
}

afterEach(()=>{
  scope?.stop()
  scope=undefined
  vi.restoreAllMocks()
  vi.resetAllMocks()
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it('片尾只读取存在的整秒，不请求空的最后一帧',()=>{
  expect(previewSecond(undefined,30)).toBeUndefined()
  expect(previewSecond(0,0)).toBeUndefined()
  expect(previewSecond(9.9,30)).toBe(9)
  expect(previewSecond(30,30.02)).toBe(29)
  expect(previewSecond(0.1,0.1)).toBe(0)
})

it('连续划过每秒都更新目标，未解码完时保留上一张，最终落到最新位置',async()=>{
  const {time,frame,pending}=setup()
  for (let second=0;second<6;second++) {
    time.value=second
    await vi.advanceTimersByTimeAsync(20)
  }
  expect(request).toHaveBeenCalledTimes(1)
  expect(request).toHaveBeenLastCalledWith('preview_frame',{generation:1,position:5})
  const first=frame.value
  expect(first).toBeTruthy()
  let finish!:()=>void
  decode.mockReturnValueOnce(new Promise<void>(resolve=>{ finish=resolve }))
  time.value=6
  await vi.advanceTimersByTimeAsync(110)
  time.value=12
  await vi.advanceTimersByTimeAsync(250)
  expect(frame.value).toBe(first)
  expect(pending.value).toBe(true)
  expect(request).toHaveBeenCalledTimes(2)
  finish()
  await vi.advanceTimersByTimeAsync(10)
  expect(request).toHaveBeenLastCalledWith('preview_frame',{generation:1,position:12})
  expect(pending.value).toBe(false)
  expect(frame.value).not.toBe(first)
  time.value=5
  await nextTick()
  expect(frame.value).toBe(first)
  expect(request).toHaveBeenCalledTimes(3)
})

it('停在同一位置遇到损坏图片自动重试，持续失败时停止取帧',async()=>{
  const {time,frame,pending,revoked}=setup()
  decode.mockRejectedValueOnce(new Error('invalid image'))
  time.value=3
  await vi.advanceTimersByTimeAsync(500)
  expect(revoked).toHaveBeenCalledTimes(1)
  expect(frame.value).toBeTruthy()
  expect(pending.value).toBe(false)
  request.mockRejectedValue(new Error('offline'))
  time.value=9
  await vi.advanceTimersByTimeAsync(6000)
  expect(request).toHaveBeenCalledTimes(4)
  expect(frame.value).toBe('')
  expect(pending.value).toBe(false)
})

it('切集后即使悬停秒数相同也重新取帧，丢弃未完成的旧图',async()=>{
  const {session,time,frame,revoked}=setup()
  let finish!:()=>void
  decode.mockReturnValueOnce(new Promise<void>(resolve=>{ finish=resolve }))
  time.value=8
  await vi.advanceTimersByTimeAsync(120)
  session.value++
  await vi.advanceTimersByTimeAsync(120)
  expect(request).toHaveBeenLastCalledWith('preview_frame',{generation:2,position:8})
  const latest=frame.value
  expect(latest).toBeTruthy()
  finish()
  await vi.advanceTimersByTimeAsync(10)
  expect(frame.value).toBe(latest)
  expect(revoked).toHaveBeenCalledTimes(1)
  time.value=undefined
  await nextTick()
  expect(frame.value).toBe('')
})
