import { expect, it } from 'vitest'
import { SeekClock } from '../model/seek'

const paused={position:20,duration:120,seeking:false,ended:false,paused:true,speed:1,loaded:true}

it('网络跳转缓冲八秒以上不回弹，不接受仍在定位或旧位置的读数',()=>{
  const clock=new SeekClock()
  clock.sent(clock.begin(74),0)
  const stale={...paused,paused:false,network:true,buffering:true}
  expect(clock.accept(clock.serial,stale,8200)).toBe(false)
  expect(clock.accept(clock.serial,{...stale,buffering:false,seeking:true},9000)).toBe(false)
  expect(clock.accept(clock.serial,{...stale,buffering:false},10100)).toBe(false)
  expect(clock.target).toBe(74)
  expect(clock.needsRecovery(14999)).toBe(false)
  expect(clock.needsRecovery(15000)).toBe(true)
  expect(clock.accept(clock.serial,{...stale,position:74.01,buffering:false},10500)).toBe(true)
  expect(clock.needsRecovery(16000)).toBe(false)
})

it('缓冲时即使短暂报告了跳转目标也不提前解锁',()=>{
  const clock=new SeekClock()
  clock.sent(clock.begin(20),0)
  const buffering={...paused,network:true,buffering:true}
  expect(clock.accept(clock.serial,buffering,120)).toBe(false)
  expect(clock.target).toBe(20)
  expect(clock.accept(clock.serial,paused,300)).toBe(true)
})

it('只在确认跳转后允许返回，连续操作保留首次位置，超时和换片作废',()=>{
  const clock=new SeekClock()
  clock.sent(clock.begin(20,0,'timeline'),0)
  clock.accept(clock.serial,paused,10)
  expect(clock.origin).toBeUndefined()
  clock.sent(clock.begin(60,20,'timeline'),20)
  expect(clock.origin).toBeUndefined()
  clock.sent(clock.begin(80,60,'point'),30)
  expect(clock.accept(clock.serial,{...paused,position:80},100)).toBe(true)
  expect(clock.origin).toBe(20)
  clock.sent(clock.begin(81,80,'point'),200)
  clock.accept(clock.serial,{...paused,position:81},220)
  expect(clock.origin).toBe(20)
  clock.reset()
  expect(clock.origin).toBeUndefined()
  clock.sent(clock.begin(20,0,'point'),300)
  clock.accept(clock.serial,paused,8400)
  expect(clock.origin).toBeUndefined()
  clock.sent(clock.begin(20,0,'point'),8500)
  clock.accept(clock.serial,paused,8510)
  expect(clock.origin).toBe(0)
  clock.begin(0)
  expect(clock.origin).toBeUndefined()
})

it('退出时接受刚定位完成的稳定时钟，不接受未发送、旧位置或超时的错误落点',()=>{
  const clock=new SeekClock()
  const serial=clock.begin(20)
  expect(clock.confirmExit(paused,0)).toBe(false)
  clock.sent(serial,10)
  expect(clock.confirmExit({...paused,position:15},25)).toBe(false)
  expect(clock.confirmExit({...paused,position:34},9500)).toBe(false)
  expect(clock.confirmExit(paused,100)).toBe(true)
  expect(clock.target).toBeUndefined()
  clock.sent(clock.begin(44),300)
  expect(clock.confirmExit({...paused,paused:false,speed:2,position:44.4},510)).toBe(true)
})

it('等待最新定位后的时钟，丢弃旧轮询和中间位置',()=>{
  const clock=new SeekClock()
  const abandoned=clock.begin(20)
  const current=clock.begin(60)
  clock.sent(abandoned,0)
  expect(clock.accept(current,paused,1)).toBe(false)
  clock.sent(current,10)
  const target={...paused,position:60}
  expect(clock.accept(current,target,15)).toBe(false)
  expect(clock.accept(clock.serial,paused,50)).toBe(false)
  expect(clock.accept(clock.serial,{...target,seeking:true},60)).toBe(false)
  expect(clock.target).toBe(60)
  expect(clock.accept(clock.serial,target,100)).toBe(true)
  expect(clock.target).toBeUndefined()
})

it('允许倍速前进、定位到零与片尾，并在异常时钟下解除锁定',()=>{
  const clock=new SeekClock()
  clock.sent(clock.begin(0),0)
  expect(clock.accept(clock.serial,{...paused,paused:false,speed:2,position:0.5},250)).toBe(true)
  clock.sent(clock.begin(120),0)
  expect(clock.accept(clock.serial,{...paused,ended:true,position:119.8},30)).toBe(true)
  clock.sent(clock.begin(100),0)
  expect(clock.accept(clock.serial,paused,8001)).toBe(true)
  const old=clock.begin(40)
  clock.reset()
  clock.sent(old,10)
  expect(clock.accept(old,paused,100)).toBe(false)
})
