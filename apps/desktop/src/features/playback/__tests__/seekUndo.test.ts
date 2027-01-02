import { effectScope, ref } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import { usePlaybackSeek } from '../composables/usePlaybackSeek'
import type { PlaybackState } from '../composables/usePlaybackState'
import { SeekClock } from '../model/seek'

function player() {
  vi.useFakeTimers()
  vi.stubGlobal('window',globalThis)
  const seekClock=ref(new SeekClock())
  const state=ref({loaded:true,duration:150,paused:true,position:10})
  const failure=ref('')
  const scope=effectScope()
  const action=vi.fn(async()=>{})
  const controls=scope.run(()=>usePlaybackSeek({
    state,seekClock,runtime:{seekQueue:Promise.resolve()},notice:ref(),resetAdvance:vi.fn(),
    undoIntro:ref(),resumeAt:ref(0),recoveryTimeline:ref(),currentPosition:ref(10),ready:ref(true),scrubbing:ref(),failure
  } as unknown as PlaybackState,{action}))!
  const confirm=(position:number)=>seekClock.value.accept(seekClock.value.serial,{
    ...state.value,position,seeking:false,ended:false,speed:1
  },performance.now())
  return {clock:seekClock.value,confirm,scope,action,failure,seek:controls.seek}
}

afterEach(()=>{
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

it('等待真正落点后才开始五秒倒计时，连续跳转刷新时限，系统定位不参与',async()=>{
  const {clock,confirm,seek,scope,action}=player()
  await seek(40,undefined,'timeline')
  vi.advanceTimersByTime(6000)
  expect(clock.origin).toBeUndefined()
  expect(confirm(40)).toBe(true)
  expect(clock.origin).toBe(10)
  vi.advanceTimersByTime(4900)
  await seek(42,undefined,'point',40)
  confirm(42)
  vi.advanceTimersByTime(4999)
  expect(clock.origin).toBe(10)
  vi.advanceTimersByTime(1)
  expect(clock.origin).toBeUndefined()
  await seek(100)
  confirm(100)
  expect(clock.origin).toBeUndefined()
  expect(action.mock.calls).toEqual([['seek',40],['seek',42],['seek',100]])
  scope.stop()
})

it('定位失败与会话销毁不遗留返回动作或定时器',async()=>{
  const {clock,confirm,seek,scope,action,failure}=player()
  action.mockImplementationOnce(async()=>{failure.value='error.playback'})
  await seek(20,undefined,'point')
  expect(clock.target).toBeUndefined()
  expect(clock.origin).toBeUndefined()
  failure.value=''
  await seek(60,undefined,'timeline')
  confirm(60)
  expect(vi.getTimerCount()).toBe(1)
  scope.stop()
  expect(vi.getTimerCount()).toBe(0)
})
