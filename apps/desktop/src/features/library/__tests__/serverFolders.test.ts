import { expect, it } from 'vitest'
import { collection } from '../model/collections'
import { bindDirectory, directorySlice } from '../model/directoryPages'
import { folderEvidence, folderHint, identifyShow, matchedEpisodes, seasonChoices } from '../model/seasonFolders'
import { selectionFor } from '@/shared/media/domain'
import type { Item } from '@/shared/media/domain'

const folder={name:'第 5 季 - 1080p WEB-DL HDR H265 DDP 5.1 Atmos',folder:true,key:'folder:wrong',detail:''}
const series={...folder,key:'series:show',name:'海岸'}
const local={...folder,key:'["movie","coast",2026]'}
const movie={...folder,key:'video:movie',folder:false}
const episodes=['海岸.S05E02.mkv','海岸.S05E01.mkv'].map((name,index)=>({...movie,name,key:'video:'+index}))

it('季号不等于剧名，必须有分集证据和唯一同库剧集',()=>{
  expect(folderHint(folder.name)?.season).toBe(5)
  expect(folderHint('S05E01')).toBeUndefined()
  expect(folderHint('Season 0')).toBeUndefined()
  expect(folderHint('资料')).toBeUndefined()
  expect(folderEvidence(folder,[movie])).toBeUndefined()
  expect(folderEvidence(folder,[{...movie,name:'S05E01'}])).toBeUndefined()
  const found=folderEvidence(folder,episodes)!
  expect(found.season).toBe(5)
  expect(identifyShow(found,[series])).toBe(series)
  expect(identifyShow(found,[series,{...series,key:'series:other'}])).toBeUndefined()
  expect(identifyShow(found,[{...series,name:'海岸线'}])).toBeUndefined()
  expect(folderEvidence(folder,[...episodes,{...movie,name:'海岸.S04E03'}])).toBeUndefined()
  expect(folderEvidence(folder,[...episodes,{...movie,name:'另一部.S05E03'}])).toBeUndefined()
  expect(folderEvidence(folder,[...episodes,{...movie,name:'番外.S05E03'}])).toBeUndefined()
  expect(folderEvidence(folder,[...episodes,folder])).toBeUndefined()
  expect(folderEvidence(folder,[...episodes,episodes[0]])).toBeUndefined()
})

it('服务端剧集标识可消解同名，但季号或标识冲突时不可自动匹配',()=>{
  const episode={...movie,detail:'#03',feature:{seriesName:series.name,seasonNumber:5,seasonKey:'season:show:s5'}} as Item
  const found=folderEvidence(folder,[episode])!
  expect(identifyShow(found,[series,{...series,key:'series:other'}])).toBe(series)
  expect(identifyShow(found,[{...series,key:'series:other'}])).toBeUndefined()
  expect(folderEvidence(folder,[{...episode,feature:{...episode.feature!,seasonNumber:4}}])).toBeUndefined()
  expect(folderEvidence(folder,[episode,{...episode,detail:'#04',feature:{...episode.feature!,seasonKey:'season:other:s5'}}])).toBeUndefined()
})

it('同剧不同季和画质共用选季，保留真实目录键且不把目录当服务端季连播',()=>{
  const remote={...series,key:'season:show:s1',detail:'#01'}
  const variants=[folder,{...folder,key:'folder:uhd',name:'海岸 S05 2160p'}]
  const choices=seasonChoices([remote],variants.map(item=>({folder:item,show:series,season:5})),series)
  expect(choices.map(entry=>entry.key)).toEqual([remote.key,folder.key,'folder:uhd'])
  expect(choices[1].name).toContain('1080p')
  expect(choices[2].name).toContain('2160p')
  expect(matchedEpisodes(episodes).map(item=>item.detail)).toEqual(['#01','#02'])
  expect(selectionFor(episodes[0],'src',[series,choices[1]]).season).toBeUndefined()
  expect(episodes[0].detail).toBe('')
})

it('未观看和资料库保留整剧与本地多版本电影，目录仅在文件夹入口可见',()=>{
  const rows=[folder,series,local,movie]
  expect(collection(rows,'unwatched',new Set([movie.key]))).toEqual([series,local])
  expect(collection(rows,'catalog')).toEqual([series,local,movie])
  expect(collection(rows,'folders')).toEqual([folder])
})

it('分页目录含普通文件夹或首屏全是剧时，无完播记录也走分类查询',async()=>{
  for (const entries of [[folder,movie],[series]]) {
    const queries:string[]=[]
    const page=(entries:Item[])=>({revision:'1',entries,offset:0,total:300})
    const root=bindDirectory('src','folder:home',page(entries),async query=>{
      queries.push(query.section??'')
      return page([movie])
    })
    expect(await directorySlice(root,{section:'unwatched',exclude:[]})).toEqual([movie])
    expect(queries).toEqual(['unwatched'])
  }
})
