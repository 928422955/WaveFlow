import { expect, it } from 'vitest'
import { nearEnd, snapshotInterval } from '../model/polling'

const steady={loaded:true,opening:false,waiting:false,hidden:false,nearEnd:false}

it('开片和定位保持快速轮询，未加载时最短间隔',()=>{
  expect(snapshotInterval({...steady,loaded:false})).toBe(16)
  expect(snapshotInterval({...steady,opening:true})).toBe(16)
  expect(snapshotInterval({...steady,waiting:true})).toBe(50)
  expect(snapshotInterval({...steady,waiting:true,hidden:true})).toBe(50)
})

it('控制栏收起后只在远离片尾时降频',()=>{
  expect(snapshotInterval(steady)).toBe(250)
  expect(snapshotInterval({...steady,hidden:true})).toBe(1000)
  expect(snapshotInterval({...steady,hidden:true,nearEnd:true})).toBe(250)
})

it('缺失时长按片尾处理，保留最后三十秒的快速采样',()=>{
  expect(nearEnd({duration:0,position:10})).toBe(true)
  expect(nearEnd({duration:120,position:89.9})).toBe(false)
  expect(nearEnd({duration:120,position:90})).toBe(true)
  expect(nearEnd({duration:120,position:119})).toBe(true)
})
