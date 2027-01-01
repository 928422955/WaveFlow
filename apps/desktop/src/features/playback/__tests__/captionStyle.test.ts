import { expect, it } from 'vitest'
import { captionStyle, readCaptionStyle } from '@/shared/media/captionStyle'

it('maps subtitle language codes and retains the general fallback',()=>{
  const saved=JSON.stringify({fonts:{default:'Arial',zh:'Microsoft YaHei',ja:'Yu Gothic'},opacity:50})
  expect(captionStyle(saved,'chi').font).toBe('Microsoft YaHei')
  expect(captionStyle(saved,'zh-Hans').font).toBe('Microsoft YaHei')
  expect(captionStyle(saved,'jpn').font).toBe('Yu Gothic')
  expect(captionStyle(saved,'und').font).toBe('Arial')
  expect(captionStyle(saved,'eng').background).toBe('#80000000')
})

it('rejects invalid colors and limits style overrides',()=>{
  expect(readCaptionStyle('{')).toEqual(readCaptionStyle(null))
  const style=captionStyle('{"color":"invalid","outline":99,"force":"true"}','')
  expect(style).toMatchObject({color:'#ffffff',outline:1.65,force:false})
})
