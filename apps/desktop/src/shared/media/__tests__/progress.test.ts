import { expect, it } from 'vitest'
import type { Item, SavedTitle } from '../domain'
import { mergeShelf, playbackPosition, progressBatch, rememberProgress, remoteWins } from '../progress'

const local:SavedTitle={id:'nas',key:'video:1',name:'Movie',version:'cut',position:20,duration:100,pinned:false,updatedAt:100}
const remote={position:12,duration:100,finished:false,version:'cut',updated:new Date(110000).toISOString()}

it('起播详情缺失或落后时沿用最近的同版账户断点，不回传不可靠的位置',()=>{
  const cache={...local,remoteOnly:true,position:8,updatedAt:110.25}
  expect(playbackPosition(local,cache,undefined,'cut',true)).toMatchObject({position:8,unavailable:true,remoteUpdated:110250})
  expect(playbackPosition(local,cache,remote,'cut',true)).toMatchObject({position:8,unavailable:true})
  const simultaneous={...remote,updated:new Date(110250).toISOString()}
  expect(playbackPosition(local,cache,simultaneous,'cut',true)).toMatchObject({position:8,unavailable:true})
  expect(playbackPosition(local,cache,{...simultaneous,position:8},'cut',true)).toMatchObject({position:8,unavailable:false})
  expect(playbackPosition(local,{...cache,finished:true,position:0},remote,'cut',true).position).toBe(0)
  expect(playbackPosition({...local,updatedAt:113},cache,undefined,'cut',true).position).toBe(20)
  expect(playbackPosition(local,{...cache,version:'other'},undefined,'cut',true).position).toBe(20)
  expect(playbackPosition(local,cache,{...remote,updated:new Date(111000).toISOString()},'cut',true).position).toBe(12)
})

const movie:Item={key:local.key,name:local.name,folder:false,detail:'',feature:{
  tags:['',''],overview:'',genres:[],rating:null,minutes:null,cover:false,backdrop:false,remote
}}

it('离线完播不复活旧断点；其他端重新观看后只采用同版较新位置',()=>{
  const finished={...local,finished:true,position:99,updatedAt:115}
  const stale={...local,remoteOnly:true,updatedAt:110}
  expect(playbackPosition(finished,stale,undefined,'cut',true,68).position).toBe(0)
  expect(playbackPosition(finished,stale,remote,'cut',true).position).toBe(0)
  const rewatch={...remote,position:8,updated:new Date(120500).toISOString()}
  const latest={...movie,feature:{...movie.feature!,remote:rewatch}}
  const [cached]=mergeShelf([finished],'nas',[latest],[])
  expect(cached).toMatchObject({position:8,finished:false,remoteOnly:true})
  expect(playbackPosition(finished,cached,remote,'cut',true)).toMatchObject({position:8,unavailable:true})
  expect(playbackPosition(finished,cached,rewatch,'cut',true)).toMatchObject({position:8,unavailable:false})
  expect(playbackPosition(finished,stale,{...rewatch,version:'other'},'cut',true).position).toBe(0)
  const offline={...local,position:6,updatedAt:125}
  expect(playbackPosition(offline,cached,rewatch,'cut',true).position).toBe(6)
})

it('详情未标完播但已到片尾时，起播与片架都从开头重看，未知时长不误判',()=>{
  const tail={...remote,position:96}
  expect(playbackPosition(local,undefined,tail,'cut',true).position).toBe(0)
  expect(playbackPosition(local,undefined,{...tail,duration:0},'cut',true).position).toBe(0)
  expect(playbackPosition(undefined,undefined,{...tail,duration:0},'cut',true).position).toBe(96)
  expect(playbackPosition(local,undefined,{...tail,position:95},'cut',true).position).toBe(95)
})

it('近期记录常驻，三轮覆盖其余断点，重名版本仅查一次，不拉收藏或其他来源',()=>{
  const entries=Array.from({length:45},(_,index)=>({...local,key:'video:'+index}))
  const records=[{...local,id:'other',key:'video:other'},{...local,pinned:true,key:'video:favorite'},local,...entries]
  const visited=new Set<string>()
  let cursor=0
  for (let round=0;round<3;round++) {
    const batch=progressBatch(records,'nas',cursor)
    expect(new Set(batch.keys).size).toBe(24)
    expect(batch.keys[0]).toBe(local.key)
    for (const key of batch.keys) {
      visited.add(key)
    }
    cursor=batch.next
  }
  expect(visited).toEqual(new Set(entries.map(entry=>entry.key)))
  expect(progressBatch(records,'nas',cursor,true).keys).toHaveLength(45)
  expect(progressBatch(records,'other',cursor).keys).toEqual(['video:other'])
})

it('当前季优先补查未在本机播放的选集，保留近期记录和轮转预算',()=>{
  const season=Array.from({length:250},(_,index)=>({...movie,key:'video:episode'+index}))
  const history=Array.from({length:36},(_,index)=>({...local,key:'video:film'+index}))
  const visited=new Set<string>()
  let cursor=0
  for (let round=0;round<4;round++) {
    const batch=progressBatch(history,'nas',cursor,false,season,season[230].key)
    expect(batch.keys).toHaveLength(24)
    expect(batch.keys[0]).toBe(season[230].key)
    expect(batch.keys).toContain(history[11].key)
    for (const key of batch.keys) {
      visited.add(key)
    }
    cursor=batch.next
  }
  expect(history.every(entry=>visited.has(entry.key))).toBe(true)
  const manual=progressBatch(history,'nas',0,true,season,season[230].key)
  expect(manual.keys).toHaveLength(200)
  expect(manual.keys[0]).toBe(season[230].key)
  expect(manual.keys).toContain(history[35].key)
  const mixed=[{...movie,folder:true},{...movie,key:'local'},movie,movie]
  expect(progressBatch([], 'nas',0,false,mixed).keys).toEqual([movie.key])
})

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

it('原片详情缺少标题、时长时保留已有的同季队列信息',()=>{
  const episode={...local,season:'season:show:one',episode:2,seriesName:'Show',artKey:'series:show'}
  const detail={...movie,name:'',feature:{...movie.feature!,remote:{...remote,duration:0}}}
  expect(mergeShelf([episode],'nas',[detail],[])[0]).toMatchObject({
    name:'Movie',duration:100,position:12,season:episode.season,episode:2,seriesName:'Show',artKey:'series:show'
  })
  expect(mergeShelf([],'nas',[detail],[])).toEqual([])
})

it('列表缺少版本时不生成重复卡片，也不把同一个断点套给两个版本',()=>{
  const unknown={...movie,feature:{...movie.feature!,remote:{...remote,version:null}}}
  expect(mergeShelf([local],'nas',[unknown],[])).toMatchObject([{position:12,version:'cut'}])
  const records=[local,{...local,version:'second'}]
  expect(mergeShelf(records,'nas',[unknown],[])).toEqual(records)
  expect(mergeShelf([],'nas',[unknown,movie],[])).toHaveLength(1)
})

it('重复同步、过时的断点和无进度目录不重建片架',()=>{
  const cache=[movie]
  const rows=mergeShelf([local],'nas',cache,[])
  expect(rememberProgress(cache,[{...movie}])).toBe(cache)
  expect(rememberProgress(cache,[])).toBe(cache)
  expect(mergeShelf(rows,'nas',cache,[])).toBe(rows)
  expect(mergeShelf(rows,'nas',[{...movie,feature:undefined}],[])).toBe(rows)
})

it('较新的主动回退优先于旧目录和空响应，本机写入后不再显示旧的远端进度',()=>{
  const newer={...movie,feature:{...movie.feature!,remote:{...remote,position:7,updated:new Date(110150).toISOString()}}}
  const cache=rememberProgress(rememberProgress([movie],[newer]),[])
  const rows=mergeShelf([local],'nas',cache,[])
  expect(mergeShelf(rows,'nas',[movie],[])).toMatchObject([{position:7}])
  expect(mergeShelf([{...local,updatedAt:111}],'nas',cache,[])).toMatchObject([{position:20}])
  expect(rememberProgress(cache,[movie])).toBe(cache)
})
