import { ref } from 'vue'
import { expect, it, vi } from 'vitest'
import { playbackKey } from '@/shared/media/domain'
import { bookmarkTimes, useBookmarks } from '../composables/useBookmarks'

it('旧数组改名后保留时间、名称、版本与写入失败前的状态',()=>{
  const data=new Map([['film','[11,0,9]']])
  const key=ref('film')
  const storage={
    getItem:(id:string)=>data.get(id)??null,
    setItem:vi.fn((id:string,value:string)=>data.set(id,value)),
    removeItem:(id:string)=>data.delete(id)
  }
  const model=useBookmarks(key,ref(100),ref(19),storage)
  expect(data.get('film')).toBe('[11,0,9]')
  model.rename(0,'  开场  ')
  model.rename(9,'🙂'.repeat(70))
  model.update()
  key.value='another'
  expect(model.names.value.size).toBe(0)
  key.value='film'
  expect(model.times.value).toEqual([0,9,11,19])
  expect(model.names.value.get(0)).toBe('开场')
  expect(model.names.value.get(9)).toBe('🙂'.repeat(40))
  storage.setItem.mockImplementationOnce(()=>{throw new Error('quota')})
  expect(model.rename(0,'重命名')).toBe(false)
  expect(model.names.value.get(0)).toBe('开场')
  model.rename(0,' ')
  model.update(9)
  expect(model.names.value.size).toBe(0)
  expect(data.get('film')).toBe('[0,11,19]')
})

it('忽略破损数据、非整秒、越界值，排序去重并限制总量',()=>{
  for (const raw of [null,'{','{}','true','[]',' '.repeat(4097)]) {
    expect(bookmarkTimes(raw,100)).toEqual([])
  }
  expect(bookmarkTimes('[9,2,9,0,-1,3.5,"4",true,null,10]',10)).toEqual([0,2,9])
  expect(bookmarkTimes('[1]',Infinity)).toEqual([])
  expect(bookmarkTimes(JSON.stringify(Array.from({length:80},(_,index)=>index)),100)).toHaveLength(50)
})

it('来源、文件和剪辑分别恢复书签，写入或删除失败时不改变列表',()=>{
  const saved=new Map<string,string>()
  const storage={
    getItem:(key:string)=>saved.get(key)??null,
    setItem:vi.fn((key:string,value:string)=>saved.set(key,value)),
    removeItem:vi.fn((key:string)=>saved.delete(key))
  }
  const original=playbackKey('bookmarks','disk','film','A')
  const key=ref(original)
  const position=ref(9.2)
  const {times,update,failed}=useBookmarks(key,ref(100),position,storage)
  update()
  update()
  expect(storage.setItem).toHaveBeenCalledTimes(1)
  for (const other of [['disk','film','B'],['other','film','A'],['disk','episode','A']]) {
    key.value=playbackKey('bookmarks',other[0],other[1],other[2])
    expect(times.value).toEqual([])
  }
  key.value=original
  position.value=1
  storage.setItem.mockImplementationOnce(()=>{throw new Error('quota')})
  update()
  expect(failed.value).toBe(true)
  expect(times.value).toEqual([9])
  update()
  expect(failed.value).toBe(false)
  expect(times.value).toEqual([1,9])
  update(1)
  storage.removeItem.mockImplementationOnce(()=>{throw new Error('storage')})
  update(9)
  expect(times.value).toEqual([9])
  update(9)
  expect(saved.size).toBe(0)
})
