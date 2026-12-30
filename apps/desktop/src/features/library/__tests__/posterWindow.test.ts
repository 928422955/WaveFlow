import { expect, it } from 'vitest'
import { posterTrack, posterWindow } from '../model/posterWindow'

it('万张横排保留完整逻辑位置，但浏览器一次最多铺开 128 个卡位',()=>{
  const first=posterTrack(10000,{start:0,end:24},0)
  expect(first).toEqual({start:0,end:128})
  const middle=posterTrack(10000,{start:4996,end:5020},0)
  expect(middle.end-middle.start).toBe(128)
  expect(middle.start).toBeLessThan(4996)
  expect(middle.end).toBeGreaterThan(5020)
  expect(posterTrack(10000,{start:4997,end:5021},middle.start)).toEqual(middle)
  expect(posterTrack(10000,{start:9976,end:10000},middle.start)).toEqual({start:9872,end:10000})
  expect(posterTrack(40,{start:16,end:40},9872)).toEqual({start:0,end:40})
})

it('一万张海报的首页、横排中段和末尾都只挂载一个窗口',()=>{
  const first=posterWindow(10000,0,1200,150)
  expect(first).toEqual({start:0,end:24})
  const middle=posterWindow(10000,750000,1200,150)
  expect(middle.start).toBeLessThan(5000)
  expect(middle.end).toBeGreaterThan(5008)
  expect(middle.end-middle.start).toBe(24)
  expect(posterWindow(10000,1500000,1200,150)).toEqual({start:9976,end:10000})
})

it('还没测量、窗口变宽和切换短列表时索引都有效',()=>{
  expect(posterWindow(10000,100,0,0)).toEqual({start:0,end:24})
  expect(posterWindow(10000,0,3600,100).end).toBeGreaterThan(36)
  expect(posterWindow(2,10000,1200,100)).toEqual({start:0,end:2})
  expect(posterWindow(0,0,1200,100)).toEqual({start:0,end:0})
})
