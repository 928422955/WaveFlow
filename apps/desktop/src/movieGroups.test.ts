import { expect, it } from 'vitest'
import type { SearchHit } from './domain'
import { favoriteFor, fileKey, groupMovies, movieProgress, recommendCopy } from './movieGroups'
import { displayShelf, moviePosters } from './movieLibrary'

/** 构造不同来源中同名同年份的影片，确保名称和库内文件编号不会触发合并。 */
function movie(id:string,imdb:string|null=null,tmdb:number|null=null):SearchHit {
  return {id,parent:'folder:films',series:null,item:{name:'Harbour',key:'video:42',folder:false,detail:'2025',
    feature:{movieIds:{imdb,tmdb},overview:'',genres:[],rating:null,minutes:null,cover:false,backdrop:false,tags:['','']}}}
}

it('通过双编号记录合并两个库的别名，按原顺序保留所有文件',()=>{
  const first=movie('nas','tt1234567')
  const second=movie('local',null,123)
  second.item.name='港口'
  const both=movie('third','tt1234567',123)
  const unknown=movie('other')
  const groups=groupMovies([first,unknown,second,both])
  expect(groups.map(group=>group.copies)).toEqual([[first,second,both],[unknown]])
  expect(groups[0].identities).toEqual(['imdb:tt1234567','tmdb:123'])
})

it('冲突编号不能利用第三个来源间接串片，原结果顺序保持不变',()=>{
  const items=[movie('one','tt1234567',22),movie('other'),movie('two','tt1234567',99),movie('three',null,99)]
  for (const order of [items,[...items].reverse()]) {
    expect(groupMovies(order).map(group=>group.copies)).toEqual(order.map(hit=>[hit]))
  }
})

it('缺少标识、占位编号、同名剧集和特别篇均不并入电影',()=>{
  const first=movie('first','tt1234567',123)
  const show=movie('series','tt1234567',123)
  show.item.folder=true
  const hits=[first,show,{...first,id:'episode',parent:'season:one:two'},{...first,id:'local',series:'Harbour'},
    movie('unmatched'),movie('other'),movie('bad','tt0000000',0),movie('bad2','tt0000000',0)]
  expect(groupMovies(hits)).toHaveLength(hits.length)
})

it('推荐先排除不可用来源，再比较有效断点、最近更新时间和本机文件',()=>{
  const first=movie('first',null,123)
  const second=movie('second',null,123)
  const disk=movie('disk',null,123)
  const [group]=groupMovies([first,second,disk])
  const prior={...favoriteFor(first),pinned:false,version:'original',position:21,duration:60,updatedAt:40}
  const recent={...prior,id:second.id,version:'cut',updatedAt:50}
  const progress=movieProgress([prior,recent,{...prior,position:59,updatedAt:100},
    {...prior,position:0,finished:true,version:'cut',updatedAt:110},favoriteFor(disk)])
  const local=new Set(['disk'])
  expect(recommendCopy(group,progress,new Set(),local,'first')).toBe(second)
  expect(recommendCopy(group,progress,new Set(['second']),local)).toBe(first)
  expect(progress.get(fileKey(first.id,first.item.key))?.version).toBe('original')
  expect(recommendCopy(group,new Map(),new Set(),local,'second')).toBe(disk)
  expect(recommendCopy(group,new Map(),new Set(),new Set(),'second')).toBe(second)
})

it('旧收藏和新收藏合并展示，保留另一同名作品和每个原始版本的进度',()=>{
  const first=movie('first',null,123)
  const second=movie('second',null,123)
  const unrelated=movie('other',null,999)
  second.item.name='港口'
  const [group]=groupMovies([first,second])
  const work={...group,recommended:second,pinned:true}
  const index=new Map(group.copies.map(hit=>[fileKey(hit.id,hit.item.key),work]))
  const original={...favoriteFor(first),pinned:false,position:12,duration:60,version:'a'}
  const cut={...original,version:'b'}
  const legacy=[original,cut,favoriteFor(first),favoriteFor(unrelated)]
  expect(displayShelf(legacy,index)).toEqual([original,cut,favoriteFor(second),favoriteFor(unrelated)])
  expect(displayShelf([...legacy,favoriteFor(second)],index)).toEqual(displayShelf(legacy,index))
  const solo={...group,copies:[second],recommended:second,pinned:true}
  expect(moviePosters([solo],'港口')).toEqual([{...second.item,sourceId:second.id}])
  expect(moviePosters([solo],'unrelated')).toEqual([])
})
