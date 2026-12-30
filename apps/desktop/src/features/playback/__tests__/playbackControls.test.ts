import { expect, it } from 'vitest'
import type { Snapshot } from '@/shared/media/domain'
import { createPlaybackControls } from '../model/playbackControls'
import { StreamRecovery } from '../model/recovery'

/** 仅填入控制队列和断流恢复实际读取的原生字段。 */
function sample():Snapshot {
  return {loaded:true,network:true,duration:90,position:23,paused:false,speed:1,muted:false,
    volume:65,subEnabled:true,subDelay:0,audioDelay:0} as Snapshot
}

it('旧轮询先校正暂停意图，再交给重连断点，未操作的字段仍跟随内核',async()=>{
  const controls=createPlaybackControls(async()=>{})
  const before=controls.capture()
  await Promise.all([controls.queues.pause.set(true),controls.queues.volume.set(0),controls.queues.subEnabled.set(false)])
  const snapshot=sample()
  snapshot.speed=1.5
  controls.reconcile(before,snapshot,{...sample(),paused:true,volume:0,subEnabled:false})
  const recovery=new StreamRecovery()
  recovery.observe(snapshot,100)
  expect(recovery.point).toEqual({position:23,paused:true})
  expect(snapshot).toMatchObject({volume:0,subEnabled:false,speed:1.5})
  const current=sample()
  controls.reconcile(controls.capture(),current,snapshot)
  expect(current).toMatchObject({paused:false,volume:65,subEnabled:true})
})

it('不同属性独立提交，音频及字幕延迟不会串值',async()=>{
  let release!:()=>void
  const held=new Promise<void>(resolve=>{release=resolve})
  const controls=createPlaybackControls(async type=>{
    if (type==='audioDelay') {
      await held
    }
  })
  const adjusting=controls.queues.audioDelay.set(-0.3)
  await controls.queues.delay.set(0.5)
  const current=sample()
  current.subDelay=0.5
  controls.reconcile(controls.capture(),current)
  expect(current).toMatchObject({audioDelay:-0.3,subDelay:0.5})
  release()
  await adjusting
})
