import { describe,expect,it } from 'vitest'
import { QualityMonitor, qualityRate, type QualitySample } from './autoQuality'

const low={resolution:'360p',bitrate:600000}
const medium={resolution:'720p',bitrate:2000000}
const high={resolution:'1080p',bitrate:5000000}
const profiles=[high,low,medium]

it('码率精简显示，同清晰度的相近档位仍可区分',()=>{
  const first={resolution:'4K',bitrate:15193345}
  const second={resolution:'4K',bitrate:15193000}
  expect(qualityRate(low)).toBe('600 kbps')
  expect(qualityRate(high)).toBe('5 Mbps')
  expect(qualityRate(first)).toBe('15.19 Mbps')
  expect(qualityRate(first,[first,second])).not.toBe(qualityRate(second,[first,second]))
})

const slow:QualitySample={cache:0.7,buffering:false,bytesPerSecond:400000,currentRate:12000000,edge:2160,display:1080,speed:1,decoderDropped:0}

/** 模拟逐秒观测；记录真正触发过的切换，避免只检查末次结果。 */
function sample(monitor:QualityMonitor,first:number,count:number,values:Partial<QualitySample>={}) {
  const choices=[]
  for (let index=first;index<first+count;index++) {
    const result=monitor.next(index*1000,profiles,{...slow,...values})
    if (result) {
      choices.push(result)
    }
  }
  return choices
}

describe('自动画质',()=>{
  it('只从现有档位选取，按网速预留余量并考虑倍速和屏幕',()=>{
    expect(sample(new QualityMonitor(),0,6)).toEqual([medium])
    expect(sample(new QualityMonitor(),0,6,{speed:2})).toEqual([low])
    expect(sample(new QualityMonitor(),0,6,{display:600})).toEqual([low])
    expect(sample(new QualityMonitor(),0,6,{currentRate:500000})).toEqual([])
  })
  it('短时抖动、缓存充足、请求空闲或间断采样不触发转码',()=>{
    const monitor=new QualityMonitor()
    expect(sample(monitor,0,2)).toEqual([])
    expect(sample(monitor,8,2)).toEqual([])
    expect(sample(monitor,10,8,{cache:6})).toEqual([])
    expect(sample(monitor,18,8,{bytesPerSecond:0})).toEqual([])
    expect(sample(monitor,26,5,{bytesPerSecond:3000000})).toEqual([])
  })
  it('持续解码掉帧时优先降分辨率，切换后冷却避免反复重开',()=>{
    const monitor=new QualityMonitor()
    const choices=[]
    for (let index=0;index<9;index++) {
      choices.push(...sample(monitor,index,1,{decoderDropped:index*10,edge:1080,cache:10,bytesPerSecond:0}))
    }
    expect(choices).toEqual([medium])
    expect(sample(monitor,9,20)).toEqual([])
    expect(sample(monitor,45,6,{buffering:true,bytesPerSecond:0})).toEqual([low])
  })
})
