import { expect, it } from 'vitest'
import type { Card, SearchHit } from '@/shared/media/domain'
import { directoryTitles } from '../model/collections'
import { arrangeHome, filmSets, homeLayout, relatedFilms, setMembers, orderedFilms, moveFilm } from '../model/discovery'
import { fileKey, groupMovies } from '../model/movieGroups'
import { libraryGroups, showProgress } from '../composables/useMovieLibrary'

/** 每部片名和年份独立，系列与类型均需显式设置。 */
function film(key:string,detail:string,filmSet?:string,genres:string[]=[]):Card {
  return {name:key,key,detail,folder:false,feature:{filmSet,genres,overview:'',cover:false,backdrop:false,rating:null,minutes:null,tags:['','']}}
}

it('片库按中文拼音、数字和稳定同名顺序排列，与分页返回一致',()=>{
  const names=['电影 10','中国','Film 10','重庆','长夜','阿飞','电影 2','北方','film 2','春天','Film 2','1']
  const items=names.map(name=>film(name,'2026'))
  expect(directoryTitles(items,'','title').map(item=>item.name)).toEqual([
    '1','阿飞','北方','重庆','春天','电影 2','电影 10','长夜','中国','film 2','Film 2','Film 10'
  ])
})

it('切回相同目录复用排序，搜索、改序和同长度刷新不串用旧列表',()=>{
  const items=[film('电影 10','2025'),film('电影 2','2024')]
  const titles=directoryTitles(items,'','title')
  expect(titles.map(item=>item.key)).toEqual(['电影 2','电影 10'])
  expect(directoryTitles(items,'10','title')).toEqual([items[0]])
  expect(directoryTitles([film('电影 3','2026'),items[1]],'','title')[1].key).toBe('电影 3')
  expect(directoryTitles(items,'','title')).toBe(titles)
  expect(directoryTitles(items,'','year')[0].key).toBe('电影 10')
  expect(directoryTitles(items,'','title')[0].key).toBe('电影 2')
  expect(items[0].key).toBe('电影 10')
})

it('电影和整剧同编号也不互串，整剧合并后保留各自的季与文件键',()=>{
  const showIds={tmdb:12,imdb:null}
  const item=film('series:123','2026')
  item.folder=true
  item.feature!.showIds=showIds
  const remote:SearchHit={id:'nas',item,parent:'folder:shows',series:null}
  const disk={id:'disk',item:film('Local.S01E01.mkv','S01E01'),series:'Local',parent:''}
  disk.item.feature!.showIds=showIds
  const movie=film('video:123','2026')
  movie.feature!.movieIds=showIds
  const unknown={...remote,id:'unknown',item:{...item,feature:undefined}}
  const groups=libraryGroups([remote,disk,{...remote,item:movie},unknown])
  expect(groups.map(group=>group.copies.length)).toEqual([2,1,1])
  expect(groups[0].copies[1].item).toMatchObject({artKey:disk.item.key,key:'["show","local",null]',folder:true})
  expect(groups[0].identities).toEqual(['tv-tmdb:12'])
  const saved={id:'nas',name:'S02E04',key:'video:ep4',season:'season:123:abc',position:8,duration:45,pinned:false}
  const progress=showProgress(new Map([['first',saved],['later',{...saved,id:'disk',season:'["show","local",null]:02'}]]))
  expect(progress.get(fileKey('nas',item.key))).toBe(saved)
  expect(progress.get(fileKey('disk',groups[0].copies[1].item.key))?.id).toBe('disk')
})

it('只有同一作品的两个文件不成系列，合集按发行年排序，未知年份最后',()=>{
  const opening=film('first','2020','海港')
  const sequel=film('second','2024','海港')
  const undated=film('bonus','','海港')
  const copy={...opening,sourceId:'mirror'}
  const hits=[opening,copy].map(item=>({id:item.sourceId??'disk',item,series:null,parent:''}))
  const work={copies:hits,identities:[],recommended:hits[0],pinned:false}
  const works=new Map(hits.map(hit=>[fileKey(hit.id,hit.item.key),work]))
  expect(filmSets([opening,copy],'disk',works)).toEqual([])
  const items=[undated,sequel,opening,film('first II','2022')]
  expect(filmSets(items,'disk',works)[0]).toMatchObject({artKey:'first',parts:3,setName:'海港'})
  expect(setMembers(items,'海港')).toEqual([opening,sequel,undated])
})

it('推荐优先同系列，过滤本人、同片镜像、无关片和目录',()=>{
  const opening=film('first','2020','海港',['剧情','历史'])
  const sequel=film('second','2024','海港')
  const similar=film('similar','2015',undefined,['剧情','历史'])
  const partial=film('partial','2014',undefined,['历史'])
  const copy={...opening,sourceId:'mirror'}
  opening.feature!.movieIds={imdb:null,tmdb:25}
  const [group]=groupMovies([opening,copy].map(item=>({id:item.sourceId??'disk',item,series:null,parent:''})))
  const work={...group,recommended:group.copies[0],pinned:false}
  const works=new Map(group.copies.map(hit=>[fileKey(hit.id,hit.item.key),work]))
  const items=[opening,copy,partial,similar,sequel,film('other','2023'),{...sequel,folder:true}]
  expect(relatedFilms(opening,items,'disk',works)).toEqual([sequel,similar,partial])
})

it('按作品保存系列顺序，新增影片追加，同名不同片与重复版本互不覆盖',()=>{
  const first=film('one','2020','海港')
  const second=film('two','2023','海港')
  second.feature!.movieIds={imdb:null,tmdb:25}
  const other=film('other','2018','群岛')
  const rows=orderedFilms([second,other,first],'海港','disk',new Map())
  expect(rows.map(row=>row.item)).toEqual([first,second])
  const saved=JSON.stringify(moveFilm(rows,1,-1))
  const copy={...second,key:'renamed',sourceId:'nas'}
  const prequel=film('prequel','2001','海港')
  const list=[prequel,copy,first]
  expect(orderedFilms(list,'海港','disk',new Map(),saved).map(row=>row.item)).toEqual([copy,first,prequel])
  expect(orderedFilms(list,'海港','disk',new Map(),'bad').map(row=>row.item)).toEqual([prequel,first,copy])
  expect(new Set(orderedFilms([copy,second],'海港','disk',new Map()).map(row=>row.key)).size).toBe(2)
  expect(moveFilm(rows,0,-1)).toBeUndefined()
})

it('只接受当前首页的有效栏目，损坏配置回退，全部隐藏不产生空首页',()=>{
  const layout=homeLayout(true,JSON.stringify({order:['shows','shows','bad','movies'],hidden:['movies','bad']}))
  expect(arrangeHome([{label:'movies'},{label:'favorites'},{label:'shows'}],layout)).toEqual([{label:'shows'},{label:'favorites'}])
  expect(homeLayout(false,'invalid')).toEqual(homeLayout(false))
  expect(homeLayout(true,JSON.stringify({order:[],hidden:layout.order}))).toEqual(homeLayout(true))
  expect(homeLayout(false,JSON.stringify(layout)).order).not.toContain('shows')
})
