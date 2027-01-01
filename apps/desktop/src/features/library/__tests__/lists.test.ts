import { expect,it } from 'vitest'
import { append,move,entryKey,sequence,prune,compactEntry, type Entry } from '../model/lists'

const base:Entry={id:'a',item:{name:'Film',key:'file',detail:'',folder:false}}
const copy={...base,id:'b'}
const edit={...base,version:'extended'}
it('retains episode identity without serializing cast, variants or progress',()=>{
  const entry=compactEntry({...base,item:{...base.item,detail:'#4',versions:[],backs:[base.item],
    feature:{seasonKey:'season:show:s1',seriesName:'Show',seasonNumber:1,genres:[],overview:'Biography',cover:false,backdrop:false,
      rating:null,minutes:41,tags:['cover',''],credits:[],remote:{finished:true,position:0,duration:1}}}})
  expect(JSON.stringify(entry)).not.toMatch(/Biography|remote|versions|backs|credits/)
  expect(sequence([entry],new Set(),false)[0]).toMatchObject({season:'season:show:s1',episode:4,seriesName:'Show',seasonNumber:1})
})
it('keeps the original order after shuffling and never queues a folder',()=>{
  const items=[base,edit,copy,{...base,item:{...base.item,folder:true}}]
  expect(sequence(items,new Set(),true)).toHaveLength(3)
  expect(items[0]).toBe(base)
})
it('deduplicates within one file version, preserves copies, and supports reordering',()=>{
  const items=append([base],[base,copy,edit])
  expect(items).toHaveLength(3)
  expect(move(items,2,0)).toEqual([edit,base,copy])
  expect(sequence(items,new Set(['b']),false).map(item=>item.version)).toEqual([undefined,'extended'])
})
it('only removes a completed version or a deleted source',()=>{
  expect(prune([base,copy,edit],new Set(['a']),new Set([entryKey(edit)]))).toEqual([base])
})
