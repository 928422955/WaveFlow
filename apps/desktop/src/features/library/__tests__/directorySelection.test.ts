import { effectScope,nextTick,ref,shallowRef } from 'vue'
import { expect,it,vi } from 'vitest'
import type { Item } from '@/shared/media/domain'
import { bindDirectory,type DirectoryPage } from '../model/directoryPages'
import { useDirectorySelection,usePagedShelves } from '../composables/useDirectoryPages'

const film:Item={name:'Film',key:'video:1',folder:false,detail:''}

/** 将下一版目录停在本地查询中间，显式控制返回顺序。 */
function version(id:string,revision:string) {
  let finish!:(page:DirectoryPage)=>void
  const deferred=new Promise<DirectoryPage>(resolve=>{finish=resolve})
  const page={entries:[film],total:10000,revision,offset:0}
  const entries=bindDirectory(id,'folder:one',page,()=>deferred)
  return {entries,resolve:()=>finish({...page,entries:[{...film,name:revision}]})}
}

it('刷新同一筛选结果时保留上批可见项，不展示来自另一来源或过期搜索的内容',async()=>{
  const scope=effectScope()
  const first=version('a','first')
  const second=version('a','second')
  const other=version('b','other')
  const items=shallowRef(first.entries)
  const term=ref('film')
  const selected=scope.run(()=>useDirectorySelection(items,term,ref('rating'),ref('')))!
  first.resolve()
  await vi.waitFor(()=>expect(selected.value?.[0]?.name).toBe('first'))
  items.value=second.entries
  await nextTick()
  expect(selected.value?.[0]?.name).toBe('first')
  items.value=other.entries
  await nextTick()
  expect(selected.value).toEqual([])
  second.resolve()
  other.resolve()
  await vi.waitFor(()=>expect(selected.value?.[0]?.name).toBe('other'))
  term.value='changed'
  await nextTick()
  expect(selected.value).toEqual([])
  scope.stop()
})

it('同源后台核对时电影栏不卸载，切换来源则不能沿用旧栏目',async()=>{
  const scope=effectScope()
  const first=version('a','first')
  const second=version('a','second')
  const other=version('b','other')
  const items=shallowRef(first.entries)
  const rows=scope.run(()=>usePagedShelves(()=>[{label:'movies',entries:[],shape:'poster'}],
    ()=>items.value,ref(new Set<string>())))!
  first.resolve()
  await vi.waitFor(()=>expect(rows.value[0]?.entries[0]?.name).toBe('first'))
  items.value=second.entries
  await nextTick()
  expect(rows.value[0]?.entries[0]?.name).toBe('first')
  items.value=other.entries
  await nextTick()
  expect(rows.value).toEqual([])
  second.resolve()
  other.resolve()
  await vi.waitFor(()=>expect(rows.value[0]?.entries[0]?.name).toBe('other'))
  scope.stop()
})
