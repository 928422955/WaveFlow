import { expect, it } from 'vitest'
import { activeSegment, chapterSegments } from './segments'

it('offers skip only inside bounded named chapters',()=>{
  const segments=chapterSegments([{time:0,title:'Recap'},{time:12,title:'OP'},{time:40,title:'Intro to music'},{time:120,title:'Credits'}])
  expect(segments.map(entry=>entry.kind)).toEqual(['recap','intro'])
  expect(activeSegment(segments,12,200)?.end).toBe(40)
  expect(activeSegment(segments,15,35)).toBeUndefined()
  expect(activeSegment(segments,39.8,200)).toBeUndefined()
  expect(activeSegment(segments,40,200)).toBeUndefined()
})
