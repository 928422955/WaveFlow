import { expect,it } from 'vitest'
import { dragFrame,frameSize,initialFrame,zoomFrame } from '../model/framing'

it('anchors the pointer to the same part of the picture and clamps at each edge',()=>{
  const size=frameSize(1000,800,16,9,initialFrame())
  expect(size).toEqual({width:1000,height:562.5,viewportWidth:1000,viewportHeight:800})
  const zoom=zoomFrame(initialFrame(),2,250,-50,size)
  expect(zoom.panX).toBeCloseTo(-0.125)
  expect(zoom.panY).toBeCloseTo(50/1125)
  const far=dragFrame(zoom,9000,9000,size)
  expect(far.panX).toBeCloseTo(0.25)
  expect(far.panY).toBeCloseTo(162.5/1125)
  expect(zoomFrame(far,1,0,0,size)).toEqual(initialFrame())
})

it('rotates after crop and preserves relative framing across resolution changes',()=>{
  const value={...initialFrame(),rotate:90,cropX:5,cropY:10}
  const size=frameSize(800,800,1920,1080,value)
  expect(size).toEqual(frameSize(800,800,1280,720,value))
  expect(size.width).toBeCloseTo(400)
  expect(size.height).toBeCloseTo(800)
  expect(frameSize(800,800,1280,720,value,'fit',270).height).toBeCloseTo(400)
})

it('recenters fill mode at 100% and keeps the drag within the resized viewport',()=>{
  const size=frameSize(800,800,1920,1080,initialFrame(),'fill')
  const full=dragFrame({...initialFrame(),zoom:2},5000,100,size)
  expect(full.panX).toBeGreaterThan(0.25)
  expect(zoomFrame(full,1,-350,0,size)).toEqual(initialFrame())
  const resized=dragFrame(full,0,0,frameSize(1600,900,1920,1080,full,'fill'))
  expect(resized.panX).toBeCloseTo(0.25)
})
