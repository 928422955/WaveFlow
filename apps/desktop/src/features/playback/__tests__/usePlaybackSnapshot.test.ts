import { effect, isProxy, ref, stop } from 'vue'
import { expect, it } from 'vitest'
import type { Snapshot, Track } from '@/shared/media/domain'
import { usePlaybackSnapshot } from '../composables/usePlaybackSnapshot'

const audio:Track={id:1,kind:'audio',title:'Stereo',lang:'en',selected:true,forced:false}
const subtitle:Track={...audio,kind:'sub',title:'English',external:true}

/** 模拟每次 IPC 都返回全新的轨道对象。 */
function sample(position:number):Snapshot {
  return {position,paused:false,cache:12,tracks:[{...audio},{...subtitle}],cursor:null} as Snapshot
}

it('连续 240 次时钟更新不触发轨道和暂停状态重算，切轨和新会话仍可更新',()=>{
  const {state,publish,reset}=usePlaybackSnapshot()
  const baseline=ref(sample(0))
  let baselineMenus=0
  const original=effect(()=>{void baseline.value.tracks;baselineMenus++})
  publish(sample(0))
  const tracks=state.value!.tracks
  const counts={clock:0,tracks:0,paused:0}
  const clock=effect(()=>{void state.value?.position;counts.clock++})
  const menu=effect(()=>{void state.value?.tracks;counts.tracks++})
  const pause=effect(()=>{void state.value?.paused;counts.paused++})
  for (let index=1;index<=240;index++) {
    const snapshot=sample(index/4)
    baseline.value=snapshot
    publish(snapshot)
  }
  expect(counts).toEqual({clock:241,tracks:1,paused:1})
  expect(baselineMenus).toBe(241)
  stop(original)
  expect(state.value?.tracks).toBe(tracks)
  expect(isProxy(tracks[0])).toBe(false)
  const next=sample(60)
  next.tracks[1].calibrated=true
  next.paused=true
  publish(next)
  expect(counts).toEqual({clock:241,tracks:2,paused:2})
  expect(state.value?.tracks[1].calibrated).toBe(true)
  reset()
  publish(sample(0))
  expect(state.value?.tracks).not.toBe(tracks)
  expect(state.value?.tracks[1].calibrated).toBeUndefined()
  stop(clock)
  stop(menu)
  stop(pause)
})

it('省略的可选字段不会把旧的副字幕、诊断和错误状态留在新快照里',()=>{
  const {state,publish}=usePlaybackSnapshot()
  publish({...sample(0),audioRevision:9,secondarySubtitle:2,syncFailed:true,network:true,
    staleOpening:true,signal:{fps:24} as Snapshot['signal']})
  publish(sample(1))
  for (const field of ['audioRevision','secondarySubtitle','syncFailed','network','staleOpening','signal'] as const) {
    expect(state.value?.[field]).toBeUndefined()
  }
})
