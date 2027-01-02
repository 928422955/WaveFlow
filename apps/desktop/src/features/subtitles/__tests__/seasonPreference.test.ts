import { describe, expect, it } from 'vitest'
import { aggregateSubtitles, autoSubtitleCandidate, type SubtitleHit } from '../model/subtitleSearch'
import { learnChoice, seasonRank } from '../model/seasonPreference'

const series={id:'local',key:'video:1',name:'Sea',seriesName:'Sea',season:'season:abc:1',seasonNumber:1,episode:1}
const next={...series,key:'video:2',episode:2}
function hit(id:number,name:string):SubtitleHit {
  return {id,name,release:'',language:'zh',provider:'xunlei',durationMs:1200000}
}
const rows=[hit(1,'Sea.S01E02.YYeTs.srt'),hit(2,'Sea.S01E02.字幕侠.srt'),hit(3,'Sea.S01E02.字幕侠.ass')]
const chosen=hit(4,'Sea.S01E01.字幕侠.ass')
function memory() {
  let value:string|null=null
  const store={getItem:()=>value,setItem:(_key:string,record:string)=>{value=record}}
  learnChoice(store,series,chosen)
  return store
}

describe('同季字幕排序',()=>{
  it('只提升当前集、同组同语种的匹配，缺组保持原顺序',()=>{
    const rank=seasonRank(memory(),next,1200)
    const order=(entries:SubtitleHit[])=>aggregateSubtitles(entries,1200,[1,2],undefined,rank).map(row=>row.id)
    expect(order(rows)).toEqual([3,2,1])
    expect(order([rows[0],hit(5,'Sea.S01E02.YYeTs.ass')])).toEqual([1,5])
    expect(order([rows[0],{...rows[2],language:'en'},chosen])).toEqual([1,3])
    expect(order([rows[0],{...rows[2],vote:-1}])).toEqual([1,3])
    expect(order([rows[0],hit(6,'Sea.S01E02-E03.字幕侠.ass')])).toEqual([1,6])
    expect(autoSubtitleCandidate(rows,next,'zh',1200,undefined,undefined,rank)?.id).toBe(3)
    expect(autoSubtitleCandidate([chosen,{...rows[2],durationMs:35000}],next,'zh',1200,undefined,undefined,rank)).toBeUndefined()
  })

  it('同名剧、来源、季、特别篇和身份不明时隔离',()=>{
    for (const fields of [{id:'other'},{season:'season:def:1'},{seasonNumber:2},{seasonNumber:0},{autoplayBlocked:true},{season:undefined}]) {
      expect(seasonRank(memory(),{...next,...fields},1200)).toBeUndefined()
    }
  })

  it('双语偏好不能提升只有英文或标记冲突的结果',()=>{
    const store=memory()
    learnChoice(store,series,{...chosen,language:'简英双语'})
    const rank=seasonRank(store,next,1200)!
    expect(rank({...rows[2],codes:['en'],fit:0})).toBe(0)
    expect(rank({...rows[2],codes:['zh','en'],fit:-1})).toBe(0)
    expect(rank({...rows[2],codes:['en','zh'],fit:0})).toBeGreaterThan(0)
    expect(rank({...rows[2],codes:['zh','en'],fit:0,durationMs:60000})).toBe(0)
  })
})
