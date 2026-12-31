import { describe,expect,it } from 'vitest'
import { QualityMonitor, profileId, qualityGroups, qualityRate, type QualitySample } from '../model/autoQuality'

const low={resolution:'360p',bitrate:600000}
const medium={resolution:'720p',bitrate:2000000}
const high={resolution:'1080p',bitrate:5000000}
const profiles=[high,low,medium]

it('同分辨率的等价码率只出现一次，保留首个服务端协议标识',()=>{
  const choices=[{resolution:'720',bitrate:3000000},{resolution:'720p',bitrate:3000000},...profiles]
  const group=qualityGroups(choices).find(entry=>entry.label==='720p')
  expect(group?.entries.map(profileId)).toEqual(['720:3000000','720p:2000000'])
  expect(choices).toHaveLength(5)
})

it('码率精简显示，同清晰度的相近档位仍可区分',()=>{
  const first={resolution:'4K',bitrate:15193345}
  const second={resolution:'4K',bitrate:15193000}
  expect(qualityRate(low)).toBe('600 kbps')
  expect(qualityRate(high)).toBe('5 Mbps')
  expect(qualityRate(first)).toBe('15.19 Mbps')
  expect(qualityRate(first,[first,second])).not.toBe(qualityRate(second,[first,second]))
  const alias={...second,resolution:'2160p'}
  expect(qualityRate(first,[first,alias])).not.toBe(qualityRate(alias,[first,alias]))
})

it('画质菜单按短边分辨率分组，兼容同一分辨率的多种写法',()=>{
  const original={resolution:'4k',bitrate:15920000}
  const reduced={resolution:'720',bitrate:3000000}
  const choices=[original,reduced,{resolution:'720p',bitrate:5000000},...profiles]
  expect(qualityGroups(choices).map(group=>[group.label,group.entries.map(entry=>entry.bitrate)])).toEqual([
    ['4K',[15920000]],
    ['1080p',[5000000]],
    ['720p',[5000000,3000000,2000000]],
    ['360p',[600000]]
  ])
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
  const recovered={cache:10,currentRate:low.bitrate,edge:360,bytesPerSecond:1500000,transcoding:true}
  it('连续恢复后仅升一档，原画、空闲、带宽不足及小屏不升档',()=>{
    const monitor=new QualityMonitor()
    expect(sample(monitor,0,14,recovered)).toEqual([])
    expect(sample(monitor,14,1,recovered)).toEqual([medium])
    expect(sample(monitor,15,20,{...recovered,currentRate:medium.bitrate,edge:720})).toEqual([high])
    for (const blocked of [{transcoding:false},{bytesPerSecond:0},{bytesPerSecond:500000,speed:2},{display:540}]) {
      expect(sample(new QualityMonitor(),0,20,{...recovered,...blocked})).toEqual([])
    }
  })
  it('弱网降档冷却后重新采样，播放中断和缓冲会重置回升条件',()=>{
    const monitor=new QualityMonitor()
    expect(sample(monitor,0,3)).toEqual([medium])
    expect(sample(monitor,3,40,recovered)).toEqual([])
    expect(sample(monitor,50,10,recovered)).toEqual([])
    expect(sample(monitor,60,1,{...recovered,buffering:true})).toEqual([])
    expect(sample(monitor,61,15,recovered)).toEqual([medium])
  })
  it('解码持续掉帧导致降档后不再自动升回过载分辨率',()=>{
    const monitor=new QualityMonitor()
    for (let index=0;index<5;index++) {
      sample(monitor,index,1,{...recovered,edge:720,currentRate:medium.bitrate,decoderDropped:index*8})
    }
    expect(sample(monitor,40,25,recovered)).toEqual([])
  })
  it('只从现有档位选取，按网速预留余量并考虑倍速和屏幕',()=>{
    expect(sample(new QualityMonitor(),0,6)).toEqual([medium])
    expect(sample(new QualityMonitor(),0,6,{speed:2})).toEqual([low])
    expect(sample(new QualityMonitor(),0,6,{display:600})).toEqual([low])
    expect(sample(new QualityMonitor(),0,6,{currentRate:500000})).toEqual([])
  })
  it('低缓存且连续带宽不足时提前降档，单次波动或读取空闲不算',()=>{
    const monitor=new QualityMonitor()
    expect(sample(monitor,0,3,{cache:4})).toEqual([])
    expect(sample(monitor,3,2,{cache:4,conserve:true})).toEqual([])
    expect(sample(monitor,5,4,{cache:4,conserve:true,bytesPerSecond:0})).toEqual([])
    expect(sample(monitor,9,3,{cache:4,conserve:true})).toEqual([medium])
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
