import { expect, it } from 'vitest'
import { SeekClock } from '../model/seek'

const paused={position:20,duration:120,seeking:false,ended:false,paused:true,speed:1,loaded:true}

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
