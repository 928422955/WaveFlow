import { expect, it } from 'vitest'
import { activeSegment, canSkipIntro, chapterSegments, customIntro, mergeSegments, type Segment } from '../model/segments'

it('按文件时长恢复自定义片头，只替换同类标记，清除时恢复服务器和章节',()=>{
  const saved=JSON.stringify({start:5,end:75,duration:1000})
  const remote:Segment[]=[{kind:'intro',start:0,end:60,community:true}]
  const chapters=[{time:0,title:'OP'},{time:65,title:'Main'},{time:900,title:'ED'},{time:950,title:'Bonus'}]
  const custom=customIntro(saved,1000.3)
  expect(mergeSegments(custom,remote,chapters).map(entry=>entry.end)).toEqual([75,950])
  expect(mergeSegments(undefined,remote,chapters).map(entry=>entry.end)).toEqual([60,950])
  expect(mergeSegments(undefined,[],chapters).map(entry=>entry.end)).toEqual([65,950])
  expect(customIntro(saved,940)).toBeUndefined()
  expect(customIntro('bad',1000)).toBeUndefined()
  expect(customIntro(JSON.stringify({start:5,end:3,duration:1000}),1000)).toBeUndefined()
})

it('仅在自然进入有效片头时允许自动跳过，手动回看、前情、片尾和迟到标记除外',()=>{
  const intro:Segment={kind:'intro',start:10,end:92,community:false}
  expect(canSkipIntro(intro,10.25,1200,-1)).toBe(true)
  const inferred={...intro,inferred:true}
  expect(canSkipIntro(inferred,10.25,1200,-1)).toBe(false)
  expect(mergeSegments(undefined,[inferred],[{time:0,title:'OP'},{time:32,title:'Main'}])[0]?.end).toBe(32)
  expect(canSkipIntro(intro,10.25,1200,10)).toBe(false)
  expect(canSkipIntro(intro,15,1200,-1)).toBe(false)
  expect(canSkipIntro(intro,10,100,-1)).toBe(false)
  expect(canSkipIntro({...intro,end:450},10,1200,-1)).toBe(false)
  for (const kind of ['recap','outro'] as const) {
    expect(canSkipIntro({...intro,kind},10,1200,-1)).toBe(false)
  }
})

it('offers skip only inside bounded named chapters',()=>{
  const segments=chapterSegments([{time:0,title:'Recap'},{time:12,title:'OP'},{time:40,title:'Intro to music'},{time:120,title:'Credits'}])
  expect(segments.map(entry=>entry.kind)).toEqual(['recap','intro'])
  expect(activeSegment(segments,12,200)?.end).toBe(40)
  expect(activeSegment(segments,15,35)).toBeUndefined()
  expect(activeSegment(segments,39.8,200)).toBeUndefined()
  expect(activeSegment(segments,40,200)).toBeUndefined()
})
