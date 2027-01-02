import { expect, it } from 'vitest'
import { RecoveryTimeline, StreamRecovery } from '../model/recovery'

const playing={network:true,loaded:true,failed:false,ended:false,seeking:false,buffering:false,paused:false,duration:120,position:48}

it('缓冲期间仍在前进的播放时钟用于断流重开，不退回缓冲前',()=>{
  const recovery=new StreamRecovery()
  recovery.observe(playing,0)
  recovery.observe({...playing,position:49.25,buffering:true},500)
  expect(recovery.observe({...playing,position:0,buffering:true},15500)).toBe(true)
  expect(recovery.point?.position).toBe(49.25)
})

it('提前结束按本次实际播放到的位置重开，不能用早一轮的断点',()=>{
  const recovery=new StreamRecovery()
  recovery.observe(playing,0)
  expect(recovery.observe({...playing,position:48.82,ended:true},1000)).toBe(true)
  expect(recovery.point).toEqual({position:48.82,paused:false})
})

it('重看回到零后立刻断网，不能拿上一次播放的断点',()=>{
  const recovery=new StreamRecovery()
  recovery.observe(playing,0)
  recovery.observe({...playing,position:0},100,true)
  expect(recovery.observe({...playing,failed:true,position:0},150)).toBe(true)
  expect(recovery.point?.position).toBe(0)
})

it('重连暂停只影响恢复后的播放状态，不改动定位目标或远端进度的优先级',()=>{
  const timeline=new RecoveryTimeline(120,48,1000,true)
  timeline.seek(15,2000)
  expect(timeline.paused).toBe(true)
  timeline.paused=false
  expect(timeline.resolve(9,1900)).toBe(15)
  expect(timeline.resolve(9,2100)).toBe(9)
  expect(timeline.paused).toBe(false)
})

it('重连时用户最后一次定位优先于旧进度，只有更晚的远端变化可替换目标',()=>{
  const timeline=new RecoveryTimeline(120,48,1000)
  expect(timeline.resolve(36,1100)).toBe(36)
  timeline.seek(72,1200)
  timeline.seek(17,1300)
  expect(timeline.resolve(36,1250)).toBe(17)
  expect(timeline.resolve(36,1300)).toBe(17)
  expect(timeline.resolve(80,1400)).toBe(80)
  expect(timeline.resolve(0,1500)).toBe(0)
  expect(timeline.resolve(36)).toBe(17)
})

it('重连定位允许回到零，拒绝非法数值，不提前改写稳定断点',()=>{
  const recovery=new StreamRecovery()
  recovery.observe(playing,0)
  const timeline=new RecoveryTimeline(120,recovery.point!.position,1000)
  timeline.seek(150,1100)
  expect(timeline.position).toBe(120)
  timeline.seek(-1,1200)
  timeline.seek(NaN,1400)
  expect(timeline.position).toBe(0)
  expect(timeline.resolve(22,1300)).toBe(22)
  expect(recovery.point?.position).toBe(48)
})

it('网络失败保留最后的稳定断点，暂停时不触发缓冲超时',()=>{
  const recovery=new StreamRecovery()
  expect(recovery.observe({...playing,paused:true},0)).toBe(false)
  expect(recovery.observe({...playing,buffering:true,paused:true},50000)).toBe(false)
  expect(recovery.observe({...playing,loaded:false,failed:true,position:0},51000)).toBe(true)
  expect(recovery.point).toEqual({position:48,paused:true})
  expect(recovery.observe({...playing,ended:true,position:0},52000)).toBe(true)
  expect(recovery.observe({...playing,ended:true,position:120},53000)).toBe(false)
  expect(recovery.observe({...playing,failed:true,network:false},54000)).toBe(false)
})

it('暂停缓冲、等待定位和播放时钟停滞不能算连续稳定播放',()=>{
  for (const change of [{paused:true,buffering:true},{seeking:true},{position:48},{loaded:false}]) {
    const recovery=new StreamRecovery()
    expect(recovery.next()).toBe(500)
    recovery.observe(playing,0)
    recovery.observe({...playing,...change},29000)
    recovery.observe({...playing,position:49},31000)
    expect(recovery.next()).toBe(1500)
  }
})

it('连续缓冲十五秒才重试，三次到顶，稳定播放后恢复额度',()=>{
  const recovery=new StreamRecovery()
  recovery.observe(playing,0)
  expect(recovery.observe({...playing,buffering:true},1000)).toBe(false)
  expect(recovery.observe({...playing,buffering:true},15999)).toBe(false)
  expect(recovery.observe({...playing,buffering:true},16000)).toBe(true)
  expect([recovery.next(),recovery.next(),recovery.next(),recovery.next()]).toEqual([500,1500,4000,undefined])
  recovery.observe(playing,17000)
  recovery.observe({...playing,position:78},47000)
  expect(recovery.next()).toBe(500)
})

it('反复重开后只播到同一断点，不会因总耗时超过三十秒而无限重开',()=>{
  const recovery=new StreamRecovery()
  recovery.observe(playing,0)
  const delays=[]
  for (let cycle=0;cycle<4;cycle++) {
    const now=cycle*20000+1000
    recovery.observe({...playing,buffering:true,position:0},now)
    expect(recovery.observe({...playing,buffering:true,position:0},now+15000)).toBe(true)
    delays.push(recovery.next())
    recovery.observe(playing,now+16000,true)
  }
  expect(delays).toEqual([500,1500,4000,undefined])
  expect(recovery.point?.position).toBe(48)
})
