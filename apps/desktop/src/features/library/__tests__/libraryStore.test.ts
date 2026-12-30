import { createPinia } from 'pinia'
import { isReactive } from 'vue'
import { expect, it } from 'vitest'
import { useLibraryStore } from '../stores/libraryStore'
import { useHistoryStore } from '../stores/historyStore'
import { useSourceStore } from '@/features/sources/stores/sourceStore'

it('目录按批次替换，不为一万张卡片逐一建立代理',()=>{
  const pinia=createPinia()
  const library=useLibraryStore(pinia)
  const records=Array.from({length:10000},(_,index)=>({key:String(index),name:'Movie',folder:false,detail:''}))
  library.items=records
  expect(library.items).toBe(records)
  expect(isReactive(library.items[9999])).toBe(false)
  expect(useLibraryStore(pinia).items).toBe(records)
  expect(useLibraryStore(createPinia()).items).toHaveLength(0)
})

it('切换来源后按当前来源计算离线状态；不同应用实例不共享进度',()=>{
  const pinia=createPinia()
  const sources=useSourceStore(pinia)
  sources.active={id:'a',kind:'local',name:'A',endpoint:''}
  sources.offline.add('a')
  expect(sources.disconnected).toBe(true)
  sources.active={id:'b',kind:'local',name:'B',endpoint:''}
  expect(sources.disconnected).toBe(false)
  useHistoryStore(pinia).accountProgress.set('a',[])
  expect(useHistoryStore(createPinia()).accountProgress.has('a')).toBe(false)
})
