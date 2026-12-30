import { expect, it } from 'vitest'
import { directoryReads, reconcileDirectory } from '../model/directoryRefresh'
import { bindDirectory,directoryRange,directorySlice,takeProgress } from '../model/directoryPages'
import type { Item } from '@/shared/media/domain'

const film:Item={key:'video:a',name:'A',folder:false,detail:''}
const second={...film,key:'video:b',name:'B'}

it('展开超过八页再追加，不重复查已挂载的条目；横跳到尾部只请求覆盖窗口的页',async()=>{
  const offsets:number[]=[]
  const page=(offset:number)=>({revision:'a',offset,total:10000,
    entries:Array.from({length:Math.min(128,10000-offset)},(_,index)=>({...film,key:'video:'+(offset+index)}))})
  const source=bindDirectory('source','folder:a',page(0),async({offset})=>{
    offsets.push(offset)
    return page(offset)
  })
  const expanded=await directoryRange(source,0,1200)
  expect(expanded).toHaveLength(1200)
  offsets.length=0
  const more=await directoryRange(source,0,1320,expanded)
  expect(more.length).toBe(1320)
  expect(more[1200].key).toBe('video:1200')
  expect(offsets).toEqual([1280])
  const tail=await directoryRange(source,9976,10000)
  expect(tail[0].key).toBe('video:9976')
  expect(tail.at(-1)?.key).toBe('video:9999')
  expect(offsets).toEqual([1280,9856,9984])
  expect(Array.isArray(directoryRange(source,9976,10000))).toBe(true)
})

it('相同首页不等于相同目录，按修订去重，拒绝旧游标混入新目录',async()=>{
  let calls=0
  const first={revision:'a',entries:[film],total:10000,offset:0}
  const items=bindDirectory('source','folder:a',{...first,progress:[second]},async({offset})=>{
    calls++
    return {...first,entries:[second],offset,revision:offset===128?'a':'b'}
  })
  expect(takeProgress(items)).toEqual([second])
  expect(takeProgress(items)).toBeUndefined()
  expect(directorySlice(items,{section:'unwatched',exclude:[]})).toBe(items)
  const next=directorySlice(items,{},128)
  expect(directorySlice(items,{},128)).toBe(next)
  expect(await next).toEqual([second])
  expect(directorySlice(items,{},128)).toBe(await next)
  expect(calls).toBe(1)
  await expect(directorySlice(items,{},256)).rejects.toBe('cancelled')
  const changed=bindDirectory('source','folder:a',{...first,revision:'b',entries:[film]})
  expect(reconcileDirectory(items,changed)).toBe(changed)
  const other=bindDirectory('other','folder:a',{...first,entries:[film]})
  expect(reconcileDirectory(items,other)).toBe(other)
  expect(reconcileDirectory(items,[film])).not.toBe(items)
})

it('切源期间同目录复用请求，不同来源和手动刷新各自独立，旧结果不能覆盖新结果',async()=>{
  let finish!:(items:Item[])=>void
  const gate=new Promise<Item[]>(resolve=>{finish=resolve})
  let calls=0
  const reads=directoryReads(async()=>{
    calls++
    return calls===1?gate:[second]
  })
  const pending=reads('a','folder:one')
  const shared=reads('a','folder:one')
  expect(calls).toBe(1)
  expect(await reads('b','folder:one')).toEqual([second])
  expect(await reads('a','folder:one',true)).toEqual([second])
  finish([film])
  await expect(pending).rejects.toBe('cancelled')
  await expect(shared).rejects.toBe('cancelled')
  expect(calls).toBe(3)
})

it('内容相同复用原数组，排序变化、下架、改名只替换变化的对象',()=>{
  const original=[film,second]
  expect(reconcileDirectory(original,structuredClone(original))).toBe(original)
  const updated=reconcileDirectory(original,[{...second},{...film,name:'New'}])
  expect(updated[0]).toBe(second)
  expect(updated[1]).not.toBe(film)
  expect(reconcileDirectory(updated,[{...second}])).toEqual([second])
})
