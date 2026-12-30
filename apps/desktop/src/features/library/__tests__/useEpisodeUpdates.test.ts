import { describe, expect, it } from 'vitest'
import { useEpisodeUpdates } from '../composables/useEpisodeUpdates'
import type { Item } from '@/shared/media/domain'

const show='["show","coast",null]'
const season={key:'season:coast:first',name:'Season 1',folder:true,detail:'#01'}

/** 构造可跨会话复用的内存存储，不依赖浏览器环境。 */
function memory() {
  const data=new Map<string,string>()
  return {getItem:(key:string)=>data.get(key)??null,setItem:(key:string,value:string)=>data.set(key,value)}
}

/** 生成明确季集号的本地索引。 */
function entry(episode:number,season=1) {
  const item:Item={name:'Coast',key:season+':'+episode,detail:'#'+episode,folder:false}
  return {title:'Coast',year:null,season,episode,item}
}

describe('新增剧集',()=>{
  it('首扫不提醒，跳过不完整扫描，补集、新季和多个版本按季集去重',()=>{
    const storage=memory()
    const updates=useEpisodeUpdates(storage)
    updates.scan('disk',[entry(1),entry(3)],0)
    expect(updates.count('disk',show)).toBe(0)
    updates.scan('disk',[entry(1),entry(4)],1)
    expect(updates.count('disk',show)).toBe(0)
    const full=[entry(1),entry(2),entry(2),entry(3),entry(4),entry(1,2),entry(1,0),entry(0)]
    updates.scan('disk',full,0)
    expect(updates.count('disk',show)).toBe(3)
    const reopened=useEpisodeUpdates(storage)
    expect(reopened.pending('disk',show,1)).toEqual([2,4])
    reopened.read('disk',show,1)
    reopened.scan('disk',[],0)
    expect(reopened.count('disk',show)).toBe(0)
    reopened.scan('disk',full,0)
    expect(useEpisodeUpdates(storage).count('disk',show)).toBe(0)
  })
  it('远端按来源与季独立建基线，不接受错季和不明集号',()=>{
    const updates=useEpisodeUpdates(memory())
    const first=entry(1).item
    const second=entry(2).item
    updates.visit('nas',season,[first])
    updates.visit('nas',season,[first,{...second,detail:'2'}])
    updates.visit('nas',{...season,detail:'#00'},[first,second])
    expect(updates.count('nas','series:coast')).toBe(0)
    updates.visit('nas',season,[first,second])
    updates.visit('backup',season,[first,second])
    expect(updates.count('backup','series:coast')).toBe(0)
    expect(updates.pending('nas','series:coast',1)).toEqual([2])
    updates.read('nas','series:coast',1)
    updates.visit('nas',season,[first,second])
    expect(updates.count('nas','series:coast')).toBe(0)
  })
  it('重开后只检查访问过的明确远端季，新集计数不重复计算以前的未读',()=>{
    const storage=memory()
    const updates=useEpisodeUpdates(storage)
    const first=entry(1).item
    const second=entry(2).item
    expect(updates.visit('nas',season,[first])).toBe(0)
    expect(updates.visit('nas',season,[first,second])).toBe(1)
    updates.visit('nas',{...season,key:'season:coast:special',detail:'#00'},[first])
    updates.visit('nas',{...season,key:'season:coast:broken',detail:'#03'},[{...first,detail:''}])
    updates.scan('disk',[entry(1)],0)
    const restored=useEpisodeUpdates(storage)
    expect(restored.targets('nas')).toEqual([{key:season.key,detail:'#1'}])
    expect(restored.targets('disk')).toEqual([])
    expect(restored.targets('other')).toEqual([])
    expect(restored.visit('nas',season,[second,first])).toBe(0)
    expect(restored.visit('nas',season,[second,first,entry(3).item])).toBe(1)
    expect(restored.count('nas','series:coast')).toBe(2)
  })

  it('兼容没有目录键的旧基线，不能从损坏的记录发起任意目录请求',()=>{
    const storage=memory()
    storage.setItem(JSON.stringify(['episodeUpdates','nas']),JSON.stringify([
      ['series:coast',1,[1],[]],['series:coast',2,[1],[],'season:other:season2'],
      ['series:coast',3,[1],[],'folder:mine']
    ]))
    const updates=useEpisodeUpdates(storage)
    expect(updates.targets('nas')).toEqual([])
    expect(updates.visit('nas',season,[entry(1).item,entry(2).item])).toBe(1)
    expect(updates.targets('nas')).toHaveLength(1)
  })

  it('统一海报按季集去重，确认一份来源不会替另一份标为已读',()=>{
    const updates=useEpisodeUpdates(memory())
    const sources=[{id:'nas',item:{key:'series:coast'}},{id:'disk',item:{key:show}}]
    updates.visit('nas',season,[entry(1).item])
    updates.scan('disk',[entry(1)],0)
    updates.visit('nas',season,[entry(1).item,entry(2).item])
    updates.scan('disk',[entry(1),entry(2),entry(2,3)],0)
    expect(updates.total(sources)).toBe(2)
    updates.read('disk',show,1)
    expect(updates.total(sources)).toBe(2)
    expect(updates.firstSeason('disk',show)).toBe(3)
    updates.read('nas','series:coast',1)
    expect(updates.total(sources)).toBe(1)
    expect(updates.firstSeason('nas','series:coast')).toBeUndefined()
  })

  it('损坏的偏好与存储配额耗尽不阻断片库',()=>{
    const updates=useEpisodeUpdates({getItem:()=>'[{}]',setItem:()=>{throw Error('quota')}})
    updates.scan('disk',[entry(1)],0)
    updates.scan('disk',[entry(1),entry(2)],0)
    expect(updates.count('disk',show)).toBe(1)
  })
})
