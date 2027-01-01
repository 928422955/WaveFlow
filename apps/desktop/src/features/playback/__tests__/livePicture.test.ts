import { effectScope,nextTick,ref } from 'vue'
import { afterEach,beforeEach,expect,it,vi } from 'vitest'
import { useLivePicture } from '../composables/useLivePicture'
import type { PlaybackState } from '../composables/usePlaybackState'

const request=vi.hoisted(()=>vi.fn())
vi.mock('../services/playback',()=>({playbackRequest:request}))

function session() {
  const scope=effectScope()
  const runtime={generation:1,closing:false}
  const ready=ref(true)
  const playbackId=ref(42)
  const adjustmentFailed=ref(false)
  const state=ref({previewReverted:false})
  const picture=scope.run(()=>useLivePicture({runtime,ready,playbackId,adjustmentFailed,state} as unknown as PlaybackState))!
  return {picture,runtime,ready,playbackId,state,adjustmentFailed,scope}
}

beforeEach(()=>{
  request.mockReset()
  vi.useFakeTimers()
  vi.stubGlobal('window',globalThis)
})
afterEach(()=>{
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it('streams intermediate values during a long drag, flushes the last one, cancels on bypass',async()=>{
  const {picture,scope}=session()
  for (let sharpen=1;sharpen<=30;sharpen++) {
    picture.update({sharpen,ids:['one'],bypass:false},true)
    await vi.advanceTimersByTimeAsync(10)
  }
  expect(request.mock.calls.length).toBeGreaterThan(1)
  expect(request.mock.calls.length).toBeLessThan(8)
  await vi.advanceTimersByTimeAsync(75)
  expect(request).toHaveBeenLastCalledWith('live_picture',{generation:42,sharpen:30,ids:['one']})
  picture.update({sharpen:70,ids:['one'],bypass:false},true)
  picture.update({sharpen:70,ids:['one'],bypass:true})
  await vi.advanceTimersByTimeAsync(75)
  expect(request).toHaveBeenLastCalledWith('live_picture',{generation:42,sharpen:0,ids:[]})
  scope.stop()
})

it('discards late library replies before the replacement playback id arrives',async()=>{
  const {picture,runtime,scope}=session()
  let complete!:(entries:unknown[])=>void
  request.mockImplementationOnce(()=>new Promise(resolve=>{complete=resolve}))
  const loading=picture.load()
  runtime.generation++
  picture.reset(false)
  complete([{id:'stale',enabled:true}])
  await loading
  expect(picture.library.value).toEqual([])
  expect(request).toHaveBeenCalledTimes(1)
  scope.stop()
})

it('readbacks follow asynchronous shader rollback and persist only across a same-cut restart',async()=>{
  const {picture,state,ready,playbackId,runtime,adjustmentFailed,scope}=session()
  picture.update({sharpen:70,ids:['broken'],bypass:false})
  await vi.advanceTimersByTimeAsync(1)
  request.mockResolvedValueOnce([17,['prior']])
  state.value.previewReverted=true
  await nextTick()
  await vi.advanceTimersByTimeAsync(1)
  expect(picture.settings.value).toEqual({sharpen:17,ids:['prior'],bypass:false})
  expect(adjustmentFailed.value).toBe(true)
  runtime.generation++
  picture.reset(true)
  ready.value=false
  await nextTick()
  playbackId.value++
  ready.value=true
  await nextTick()
  expect(request).toHaveBeenLastCalledWith('live_picture',{generation:43,sharpen:17,ids:['prior']})
  picture.reset(false)
  expect(picture.settings.value).toBeUndefined()
  scope.stop()
})
