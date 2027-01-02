import { expect,it } from 'vitest'
import { profileId, qualityGroups, qualityRate } from '../model/quality'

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
