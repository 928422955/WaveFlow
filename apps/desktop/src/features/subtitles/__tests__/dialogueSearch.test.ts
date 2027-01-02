import { expect, it } from 'vitest'
import { dialogueMatches, highlightDialogue } from '../model/dialogueSearch'

it('按原始行号检索，忽略大小写，标点按字面匹配',()=>{
  const lines=[{text:'Yes?'},{text:'no'},{text:'YES? Yes?'},{text:'<字幕>'}]
  expect(dialogueMatches(lines,' yes? ')).toEqual([0,2])
  expect(dialogueMatches(lines,'  ')).toEqual([])
  expect(dialogueMatches(lines,'不存在')).toEqual([])
  expect(highlightDialogue(lines[2].text,'yes?')).toEqual(['','YES?',' ','Yes?',''])
  expect(highlightDialogue(lines[3].text,'字幕')).toEqual(['<','字幕','>'])
})

it('长字幕命中末行不改变时码或原数组',()=>{
  const lines=Array.from({length:20000},(_,index)=>({text:'line '+index,start:index}))
  expect(dialogueMatches(lines,'line 19999')).toEqual([19999])
  expect(lines.at(-1)?.start).toBe(19999)
})
