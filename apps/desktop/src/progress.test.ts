import { expect, it } from 'vitest'
import type { Item, SavedTitle } from './domain'
import { mergeShelf, remoteWins } from './progress'

const local:SavedTitle={id:'nas',key:'video:1',name:'Movie',version:'cut',position:20,duration:100,pinned:false,updatedAt:100}
const remote={position:12,duration:100,finished:false,version:'cut',updated:new Date(110000).toISOString()}

const movie:Item={key:local.key,name:local.name,folder:false,detail:'',feature:{
  tags:['',''],overview:'',genres:[],rating:null,minutes:null,cover:false,backdrop:false,remote
}}

it('不跨原片版本，不让旧记录或无时间的记录复活本机完播状态',()=>{
  expect(remoteWins(remote,local,'other')).toBe(false)
  expect(remoteWins({...remote,version:null},undefined,'other',true)).toBe(false)
  expect(remoteWins(remote,{...local,finished:true,updatedAt:120},'cut')).toBe(false)
  expect(remoteWins({...remote,updated:null},local,'cut')).toBe(false)
  expect(remoteWins(remote,local,'cut')).toBe(true)
})

it('首页只合并本来源记录，保留收藏和另一版，远端片尾不显示为续播',()=>{
  const records=[local,{...local,version:'other'},{...local,id:'second'},{...local,pinned:true}]
  const merged=mergeShelf(records,'nas',[movie],[])
  expect(merged).toHaveLength(4)
  expect(merged[0].position).toBe(12)
  expect(local.position).toBe(20)
  const done={...movie,feature:{...movie.feature!,remote:{...remote,position:97}}}
  expect(mergeShelf([],'nas',[done],[])[0]).toMatchObject({finished:true,position:0})
  expect(mergeShelf([],'nas',[{...movie,folder:true}],[])).toHaveLength(0)
})
