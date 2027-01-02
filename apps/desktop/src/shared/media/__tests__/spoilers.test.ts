import { expect, it } from 'vitest'
import { episodeMask, selectionMask } from '../spoilers'

const item={key:'video:1',name:'The culprit',detail:'#02',folder:false}
const saved={...item,id:'a',episode:2,seasonNumber:0,seriesName:'Show',position:12,duration:100,pinned:false}

it('特别篇、在看、重看与跨来源同键记录按真实身份判断',()=>{
  const done={...saved,finished:true}
  expect(selectionMask(saved,[done])).toBeUndefined()
  expect(selectionMask(saved,[saved,done])).toContain('S00E02')
  expect(selectionMask(saved,[{...done,id:'b'}])).toBe('Show · S00E02')
  expect(selectionMask(saved,[{...done,pinned:true}])).not.toContain('culprit')
  expect(episodeMask({...item,saved},saved)?.name).toBe('Show · S00E02')
  expect(episodeMask({...item,detail:'S02E09'})).toMatchObject({name:'S02E09'})
  expect(episodeMask({...item,detail:'2025'})).toBeUndefined()
  expect(episodeMask({...item,folder:true})).toBeUndefined()
  expect(episodeMask({...item,detail:''},undefined,{series:'Show',season:2,episode:5})?.name).toBe('Show · S02E05')
  expect(episodeMask({...item,detail:''},undefined,{series:'Show',season:2})).toBeUndefined()
  expect(episodeMask({...item,detail:'SP'},undefined,{series:'Show',season:0,episode:0})?.name).toBe('Show · S00E00')
})

it('原剧可用时仅用整剧封面，不复制单集剧照或简介',()=>{
  const parent={...item,key:'series:show',folder:true,name:'Show'}
  const raw={...item,artKey:'video:1',feature:{tags:['leak','still'] as [string,string],cover:true,backdrop:true,overview:'plot',genres:[],rating:null,minutes:20}}
  expect(episodeMask(raw,undefined,{parent,season:1})).toMatchObject({art:parent,name:'Show · S01E02'})
  expect(JSON.stringify(episodeMask(raw))).not.toMatch(/leak|still|plot|culprit|video:1/)
  expect(raw.feature.overview).toBe('plot')
})
