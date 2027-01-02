import { expect, it, vi } from 'vitest'
import { computed, shallowRef } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import type { SavedTitle, SearchHit, Source } from '@/shared/media/domain'
import { favoriteFor, fileKey, groupMovies, movieProgress, recommendCopy } from '../model/movieGroups'
import * as movieGroups from '../model/movieGroups'
import { displayShelf, libraryGroups, moviePosters, useMovieLibrary } from '../composables/useMovieLibrary'

vi.mock('@tauri-apps/api/core',()=>({invoke:vi.fn()}))

it('未拆分过作品时跳过逐部标识匹配，首次拆分与还原仍即时生效',()=>{
  const first=movie('first',null,42)
  const second=movie('second',null,42)
  let visits=0
  const work={
    copies:[first,second],pinned:false,recommended:first,
    get identities() {
      visits++
      return ['tmdb:42','imdb:tt1234567']
    }
  }
  vi.stubGlobal('localStorage',{setItem:vi.fn(),removeItem:vi.fn()})
  try {
    const posters=computed(()=>moviePosters([work],''))
    expect(posters.value).toHaveLength(1)
    expect(visits).toBe(0)
    movieGroups.separateMovie(work,true)
    expect(posters.value.map(item=>item.sourceId)).toEqual(['first','second'])
    movieGroups.separateMovie(work,false)
    expect(posters.value).toHaveLength(1)
    visits=0
    expect(moviePosters([work],'')).toHaveLength(1)
    expect(visits).toBe(0)
  } finally {
    movieGroups.separateMovie(work,false)
    vi.unstubAllGlobals()
  }
})

it('跨源复用条目不丢目录和文件归属，错误引用不得拼接成其他影片',()=>{
  const first=movie('a',null,42)
  const second={...movie('b',null,42),parent:'folder:two'}
  const different=movie('c',null,42)
  different.item.name='Another edition'
  const rows=libraryGroups([[first.id,first.parent,[first.item]],[second.id,second.parent,[0]],
    [different.id,different.parent,[different.item]]])
  expect(rows).toEqual(libraryGroups([first,second,different]))
  expect(()=>libraryGroups([['a','folder:one',[0]]])).toThrow()
})

it('目录分段传输与逐条传输的顺序、来源、跨目录副本和别名一致',()=>{
  const first=movie('first',null,42)
  const second=movie('second',null,42)
  const other={...movie('first',null,43),parent:'海报 "B"'}
  other.item.key='video:43'
  expect(libraryGroups([[first.id,first.parent,[first.item]],other,[second.id,second.parent,[second.item]]]))
    .toEqual(libraryGroups([first,other,second]))
})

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

it('只重算有变更的作品，撤销进度和收藏后恢复默认来源，不改写旧快照',async()=>{
  const hits=['first','second'].flatMap(id=>Array.from({length:200},(_,index)=>{
    const hit=movie(id,null,index+1)
    hit.item.key='video:'+index
    return hit
  }))
  const sources=shallowRef<Source[]>(['first','second'].map(id=>({id,name:id,kind:'emby',endpoint:''})))
  const active=shallowRef(sources.value[0])
  const saved=shallowRef<SavedTitle[]>([])
  const expired=shallowRef(new Set<string>())
  const library=useMovieLibrary(sources,active,saved,shallowRef(new Set<string>()),expired)
  vi.mocked(invoke).mockResolvedValueOnce(new TextEncoder().encode(JSON.stringify([hits,0,0])).buffer)
  await library.load()
  const initial=library.byFile.value
  const key=fileKey('first','video:0')
  const unrelated=fileKey('first','video:199')
  const priorOther=initial.get(unrelated)
  expect(priorOther).toBeDefined()
  const rank=vi.spyOn(movieGroups,'recommendCopy')
  try {
    const pin=favoriteFor(hits[200])
    saved.value=[pin,{...pin,pinned:false,duration:60,position:18,updatedAt:10}]
    const resumed=library.byFile.value
    expect(resumed.get(key)?.recommended.id).toBe('second')
    expect(resumed.get(key)?.pinned).toBe(true)
    expect(resumed.get(unrelated)).toBe(priorOther)
    expect(rank).toHaveBeenCalledTimes(1)
    saved.value=[]
    expect(library.byFile.value.get(key)?.recommended.id).toBe('first')
    expect(library.byFile.value.get(key)?.pinned).toBe(false)
    expect(resumed.get(key)?.pinned).toBe(true)
    expect(initial.get(key)?.recommended.id).toBe('first')
    rank.mockClear()
    active.value=sources.value[1]
    expect(library.byFile.value.get(unrelated)?.recommended.id).toBe('second')
    expect(rank).toHaveBeenCalledTimes(1)
    expect(library.byFile.value.get(fileKey('second','video:199'))).toBe(library.byFile.value.get(unrelated))
    expect(rank).toHaveBeenCalledTimes(1)
    expect(library.works.value).toHaveLength(200)
    expect(library.works.value[199]).toBe(library.byFile.value.get(unrelated))
    expect(rank).toHaveBeenCalledTimes(200)
    expired.value=new Set(['second'])
    expect(library.byFile.value.get(unrelated)?.recommended.id).toBe('first')
    expired.value=new Set()
    expect(library.byFile.value.get(unrelated)?.recommended.id).toBe('second')
    library.invalidate(true)
    expect(library.byFile.value.get(key)).toBeUndefined()
  } finally {
    rank.mockRestore()
  }
})

it('大库让出绘制帧后再检查请求，取消期间不发布半份索引',async()=>{
  const sources=shallowRef<Source[]>(['first','second'].map(id=>({id,name:id,kind:'emby',endpoint:''})))
  const library=useMovieLibrary(sources,shallowRef(sources.value[0]),shallowRef([]),
    shallowRef(new Set<string>()),shallowRef(new Set<string>()))
  const large=movie('first',null,123)
  large.item.name='a'.repeat(2*1024*1024)
  const replacement=movie('second',null,456)
  const encode=(hit:typeof large)=>new TextEncoder().encode(JSON.stringify([[hit],0,0])).buffer
  vi.mocked(invoke).mockResolvedValueOnce(encode(large)).mockResolvedValueOnce(encode(replacement))
  let release:FrameRequestCallback|undefined
  vi.stubGlobal('requestAnimationFrame',(callback:FrameRequestCallback)=>{release=callback})
  try {
    const pending=library.load()
    await vi.waitFor(()=>expect(release).toBeDefined())
    expect(library.works.value).toHaveLength(0)
    library.invalidate(true)
    await library.load()
    release!(0)
    await pending
    expect(library.works.value.map(work=>work.recommended)).toEqual([replacement])
  } finally {
    vi.unstubAllGlobals()
    vi.mocked(invoke).mockReset()
  }
})

it('同长度换库后迟到的旧响应不能覆盖新目录，旧索引仍指向原来的文件',async()=>{
  const sources=shallowRef<Source[]>(['first','second'].map(id=>({id,name:id,kind:'emby',endpoint:''})))
  const library=useMovieLibrary(sources,shallowRef(sources.value[0]),shallowRef([]),
    shallowRef(new Set<string>()),shallowRef(new Set<string>()))
  const original=movie('first',null,123)
  const replacement=movie('second',null,456)
  const before=new TextEncoder().encode(JSON.stringify([[original],0,0])).buffer
  const after=new TextEncoder().encode(JSON.stringify([[replacement],0,0])).buffer
  let finish!:(bytes:ArrayBuffer)=>void
  const delayed=new Promise<ArrayBuffer>(resolve=>{finish=resolve})
  vi.mocked(invoke).mockResolvedValueOnce(before).mockReturnValueOnce(delayed).mockResolvedValueOnce(after)
  await library.load()
  const prior=library.byFile.value
  library.invalidate()
  const pending=library.load()
  library.invalidate()
  await library.load()
  const latest=library.byFile.value
  finish(before)
  await pending
  expect(library.byFile.value).toBe(latest)
  expect(latest.get(fileKey(original.id,original.item.key))).toBeUndefined()
  expect(latest.get(fileKey(replacement.id,replacement.item.key))?.recommended).toEqual(replacement)
  expect(prior.get(fileKey(original.id,original.item.key))?.recommended).toEqual(original)
})

it('剧集断点更新整剧推荐，完播或移除断点后回到默认来源',async()=>{
  const sources=shallowRef<Source[]>(['first','second'].map(id=>({id,name:id,kind:'emby',endpoint:''})))
  const hits=sources.value.map(source=>{
    const hit=movie(source.id)
    hit.item.key='series:show'
    hit.item.folder=true
    hit.item.feature!.showIds={tmdb:321,imdb:null}
    return hit
  })
  const saved=shallowRef<SavedTitle[]>([])
  const library=useMovieLibrary(sources,shallowRef(sources.value[0]),saved,shallowRef(new Set<string>()),shallowRef(new Set<string>()))
  vi.mocked(invoke).mockResolvedValueOnce(new TextEncoder().encode(JSON.stringify([hits,0,0])).buffer)
  await library.load()
  const key=fileKey('first','series:show')
  const episode={...favoriteFor(hits[1]),key:'video:ep1',season:'season:show:1',pinned:false,duration:100,position:28}
  expect(library.byFile.value.get(key)?.recommended.id).toBe('first')
  saved.value=[episode]
  expect(library.byFile.value.get(key)?.recommended.id).toBe('second')
  saved.value=[{...episode,finished:true}]
  expect(library.byFile.value.get(key)?.recommended.id).toBe('first')
  saved.value=[episode]
  expect(library.byFile.value.get(key)?.recommended.id).toBe('second')
  saved.value=[]
  expect(library.byFile.value.get(key)?.recommended.id).toBe('first')
})

it('单片进度更新复用统一片库索引，换推荐片源只替换对应作品',async()=>{
  const first=movie('first',null,123)
  const second=movie('second',null,123)
  const other=movie('first',null,456)
  other.item.key='video:99'
  const data=new TextEncoder().encode(JSON.stringify([[first,second,other],0,0]))
  vi.mocked(invoke).mockResolvedValueOnce(data.buffer)
  const sources=shallowRef<Source[]>(['first','second'].map(id=>({id,name:id,kind:'emby',endpoint:''})))
  const saved=shallowRef<SavedTitle[]>([])
  const offline=shallowRef(new Set<string>())
  const library=useMovieLibrary(sources,shallowRef(sources.value[0]),saved,offline,shallowRef(new Set<string>()))
  await library.load()
  const works=library.works.value
  const index=library.byFile.value
  const unchanged=index.get(fileKey('first','video:99'))
  expect(unchanged).toBeDefined()
  const entry={...favoriteFor(first),pinned:false,position:18,duration:60,updatedAt:100}
  saved.value=[entry]
  expect(library.byFile.value).toBe(index)
  saved.value=[{...entry,position:9}]
  expect(library.progress.value.get(fileKey(first.id,first.item.key))?.position).toBe(9)
  expect(library.works.value).toBe(works)
  expect(library.byFile.value).toBe(index)
  saved.value=[{...entry,id:second.id,updatedAt:120}]
  const key=fileKey(first.id,first.item.key)
  expect(library.byFile.value.get(key)?.recommended.id).toBe(second.id)
  expect(library.byFile.value.get(fileKey('first','video:99'))).toBe(unchanged)
  offline.value=new Set([second.id])
  expect(library.byFile.value.get(key)?.recommended.id).toBe(first.id)
  saved.value=[favoriteFor(second)]
  expect(library.byFile.value.get(key)?.pinned).toBe(true)
  expect(library.byFile.value.get(fileKey('first','video:99'))).toBe(unchanged)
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
