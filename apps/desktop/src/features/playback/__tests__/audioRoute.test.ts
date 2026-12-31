import { expect, test } from 'vitest'
import { audioRoute, outputKey } from '@/shared/media/audioRoute'

test('耳机声场不覆盖其他端点的音效',()=>{
  const saved=new Map([[outputKey('wasapi/headset','soundProfile'),'headphones']])
  const read=(key:string)=>saved.get(key)??null
  expect(audioRoute('wasapi/headset',read,'film').profile).toBe('headphones')
  expect(audioRoute('wasapi/tv',read,'film').profile).toBe('original')
})

test('旧版默认设置不泄露到显式端点，拔出再接回恢复原设备',()=>{
  const values=new Map([['nightMode','true'],['stereo','true'],['soundProfile','bass'],['film','0.2']])
  const read=(key:string)=>values.get(key)??null
  const hdmi='wasapi/receiver'
  values.set(outputKey(hdmi,'mode'),'bitstream')
  values.set(outputKey(hdmi,'channels'),'7.1')
  values.set(outputKey(hdmi,'delay'),'0.3')
  expect(audioRoute('auto',read,'film')).toMatchObject({channels:'stereo',night:true,profile:'bass',delay:0.2})
  expect(audioRoute(hdmi,read,'film')).toMatchObject({mode:'bitstream',channels:'7.1',delay:0.3,night:false,profile:'original'})
  expect(audioRoute('wasapi/headphones',read,'film')).toMatchObject({mode:'shared',channels:'auto',delay:0})
  expect(audioRoute(hdmi,read,'film').mode).toBe('bitstream')
})

test('系统默认设备不能继承透传，损坏偏好使用安全值',()=>{
  expect(audioRoute('auto',()=> 'bitstream','film')).toMatchObject({mode:'shared',channels:'auto',delay:0,profile:'original'})
})
