import {createPinia} from 'pinia'
import {afterEach,beforeEach,expect,it,vi} from 'vitest'
import {useLists} from '../stores/listStore'
import type {Card} from '@/shared/media/domain'

const film:Card={key:'video:10',name:'Film',detail:'2026',folder:false}
const open=()=>useLists(createPinia())

beforeEach(()=>{
  const data=new Map<string,string>()
  vi.stubGlobal('localStorage',{getItem:(key:string)=>data.get(key),setItem:(key:string,value:string)=>data.set(key,value)})
})
afterEach(()=>{vi.unstubAllGlobals()})

it('recovers list order, chosen cover, and a dynamic rule across restarts',()=>{
  const store=open()
  store.offer({...film,selectedVersion:'hd'},'box')
  const id=store.create('Weekend')!
  store.offer(film,'home')
  store.add(store.lists[1])
  store.change(id,{cover:store.lists[1].items[1]})
  store.create('Short',{minutes:60,status:'new'})
  const saved=open().lists
  expect(saved[1].items.map(entry=>entry.id)).toEqual(['box','home'])
  expect(saved[1].cover?.id).toBe('home')
  expect(saved[2].rule).toEqual({minutes:60,status:'new'})
  store.reconcile(['box'],[])
  expect(open().lists[1].cover).toBeUndefined()
  expect(open().lists[1].items[0].version).toBe('hd')
})
it('only auto-removes the finished version from Watch Later if enabled',()=>{
  const store=open()
  for(const version of ['hd','direct']){
    store.offer({...film,selectedVersion:version},'box')
    store.add(store.lists[0])
  }
  const watched=[{...film,id:'box',finished:true,pinned:false,position:0,duration:20,version:'hd'}]
  store.reconcile(['box'],watched)
  expect(store.lists[0].items).toHaveLength(2)
  store.clear=true
  store.reconcile(['box'],watched)
  expect(open().lists[0].items.map(entry=>entry.version)).toEqual(['direct'])
})
it('keeps unsaved selection available if storage runs out',()=>{
  const store=open()
  store.offer(film,'box')
  vi.spyOn(localStorage,'setItem').mockImplementation(()=>{throw Error('quota')})
  store.add(store.lists[0])
  expect(store.error).toBe(true)
  expect(store.lists[0].items).toHaveLength(0)
  expect(store.prompt).toHaveLength(1)
})
