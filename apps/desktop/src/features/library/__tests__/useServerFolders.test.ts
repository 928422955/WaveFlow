import { invoke } from '@tauri-apps/api/core'
import { effectScope, nextTick, ref, shallowRef } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import { useServerFolders } from '../composables/useServerFolders'
import type { DesktopWorkspace } from '@/desktop/useDesktopWorkspace'
import type { Item } from '@/shared/media/domain'

vi.mock('@tauri-apps/api/core',()=>({invoke:vi.fn()}))

const parent={key:'folder:library',name:'Coast',folder:true,detail:''}
const folder={...parent,key:'folder:season',name:'Season 5'}
const show={...parent,key:'series:coast',name:'Coast'}
const episode={key:'video:1',name:'Coast.S05E01',folder:false,detail:''}
const scopes:ReturnType<typeof effectScope>[]=[]

function setup() {
  vi.useFakeTimers()
  vi.stubGlobal('window',globalThis)
  const data=new Map<string,string>()
  vi.stubGlobal('localStorage',{getItem:(key:string)=>data.get(key),setItem:(key:string,value:string)=>data.set(key,value)})
  const scope=effectScope()
  scopes.push(scope)
  const active=ref({id:'first',name:'First',endpoint:'',kind:'fn' as const})
  const items=shallowRef([folder,show])
  const foreground=ref(false)
  const workspace={active,items,foreground,trail:ref([parent]),section:ref('folders'),disconnected:ref(false),
    needsLogin:ref(false),directoryCache:new Map(),seasons:ref([]),loading:ref(false),unified:ref(false)}
  const folders=scope.run(()=>useServerFolders(workspace as unknown as DesktopWorkspace))!
  return {folders,active,items,foreground}
}

afterEach(()=>{
  for (const scope of scopes.splice(0)) {
    scope.stop()
  }
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.resetAllMocks()
})

it('切源复用同名目录时，前一个来源的迟到响应不能关联到新库',async()=>{
  const {folders,active,items}=setup()
  let release!:(entries:Item[])=>void
  vi.mocked(invoke).mockReturnValueOnce(new Promise(resolve=>{release=resolve})).mockResolvedValueOnce([])
  await vi.advanceTimersByTimeAsync(350)
  active.value={...active.value,id:'second'}
  items.value=[folder,show]
  await nextTick()
  release([episode])
  await vi.advanceTimersByTimeAsync(350)
  expect(folders.links.size).toBe(0)
  expect(invoke).toHaveBeenLastCalledWith('inspect_season_folder',{id:'second',key:folder.key})
})

it('播放时暂停探测，手动纠正优先于在途响应，普通目录不发请求',async()=>{
  const {folders,items,foreground}=setup()
  const other={...show,key:'series:other',name:'Other'}
  items.value=[parent,folder,show,other]
  let release!:(entries:Item[])=>void
  vi.mocked(invoke).mockReturnValueOnce(new Promise(resolve=>{release=resolve}))
  foreground.value=true
  await vi.advanceTimersByTimeAsync(500)
  expect(invoke).not.toHaveBeenCalled()
  foreground.value=false
  await vi.advanceTimersByTimeAsync(350)
  expect(folders.save(folder,other,7)).toBe(true)
  release([episode])
  await vi.advanceTimersByTimeAsync(500)
  expect(folders.links.get(folder.key)?.show.key).toBe(other.key)
  expect(invoke).toHaveBeenCalledTimes(1)
})

it('仅有季号的目录可用父目录剧名和内部集号核对，但不接受混季',async()=>{
  const {folders,items}=setup()
  items.value=[folder,{...show,name:parent.name}]
  vi.mocked(invoke).mockResolvedValueOnce([{...episode,name:'S05E01'}])
  await vi.advanceTimersByTimeAsync(350)
  expect(folders.links.get(folder.key)?.show.name).toBe(parent.name)
  vi.mocked(invoke).mockResolvedValueOnce([{...episode,name:'S06E01'}])
  await folders.inspect(folder,true)
  expect(folders.links.size).toBe(0)
})
