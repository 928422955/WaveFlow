import { describe, expect, it } from 'vitest'
import { restoredEpisodes, selectionFor } from './domain'
import { autoSubtitleCandidate, aggregateSubtitles, searchLanguage, serverLanguage, subtitleDisplay, subtitleGroup, subtitleIdentity, subtitleLanguages } from './subtitleSearch'

describe('subtitle language and provider scope',()=>{
  it('keeps episode context across next, search results and old resume records',()=>{
    const series={key:'series:demo',name:'示例剧',folder:true,detail:''}
    const season={key:'season:demo:three',name:'第三季',folder:true,detail:'#03'}
    const entries=[1,2].map(index=>({key:'video:'+index,name:'片名'+index,detail:'#0'+index,folder:false}))
    const first=selectionFor(entries[0],'nas',[series,season])
    const expected={query:'示例剧',episode:[3,2]}
    expect(subtitleIdentity(restoredEpisodes(first,entries)[1])).toEqual(expected)
    expect(subtitleIdentity(restoredEpisodes({...first,seriesName:undefined},entries)[1])).toEqual(expected)
    const feature={seriesName:series.name,seasonNumber:3,cover:false,backdrop:false,genres:[],rating:null,minutes:null,overview:'',tags:['',''] as [string,string]}
    const legacy={...first,seriesName:undefined,seasonNumber:undefined,name:'#01 · 片名1'}
    expect(subtitleIdentity(restoredEpisodes(legacy,[{...entries[1],feature}])[0])).toEqual(expected)
    expect(subtitleIdentity(legacy).query).toBe('')
    expect(subtitleIdentity({...first,name:'#02',episode:2})).toEqual(expected)
  })
  it('extracts a public title without sending the local directory',()=>{
    const item={id:null,key:'file',name:'C:\\private\\Example.Show.S02E07.1080p.mkv'}
    expect(subtitleIdentity(item)).toEqual({query:'Example Show',episode:[2,7]})
    expect(subtitleIdentity({...item,name:'Film.2014.mp4'}).query).toBe('Film.2014')
    expect(subtitleIdentity({...item,name:'S00E01.mkv'})).toEqual({query:'',episode:[0,1]})
  })
  it('uses explicit preferences first and never defaults to all',()=>{
    expect(searchLanguage('ja','zh-CN')).toBe('ja')
    expect(searchLanguage(null,'zh-TW')).toBe('zh-Hant')
    expect(searchLanguage('off','en')).toBe('en')
    expect(searchLanguage('','zh-CN')).toBe('zh')
    expect(serverLanguage('zh-Hant')).toBe('chi')
    expect(serverLanguage('all')).toBeUndefined()
  })
  it('distinguishes scripts, bilingual files and untagged files',()=>{
    expect(subtitleLanguages('zho','片名.cht.srt')).toEqual(['zh-Hant'])
    expect(subtitleLanguages('eng','sample.chs&eng.ass')).toEqual(['zh','en'])
    expect(subtitleLanguages('zhe','sample')).toEqual(['zh','zh-Hant','en'])
    expect(subtitleLanguages('zh-TW','sample')).toEqual(['zh-Hant'])
    expect(subtitleLanguages('简 繁 英','sample')).toEqual(['zh','zh-Hant','en'])
    expect(subtitleLanguages('简体中文','电影')).toEqual(['zh'])
    expect(subtitleLanguages('eng','中文片名.srt')).toEqual(['en'])
    expect(subtitleLanguages('','字幕侠.片名.srt')).toEqual([])
    expect(subtitleLanguages('','片名.日文.ass')).toEqual(['ja'])
  })
  it('ranks similar running times before release tags without excluding unknown or longer cuts',()=>{
    const item={name:'Episode.ass',id:1,language:'简体',release:'',provider:'xunlei' as const}
    const hits=[{...item,name:'FIX字幕侠.ass',durationMs:2700000},
      {...item,id:2,name:'unknown.ass'},
      {...item,id:3,name:'Original.ass',durationMs:1790000},
      {...item,id:4,provider:'remote' as const}]
    expect(aggregateSubtitles(hits,1800).map(hit=>hit.id)).toEqual([4,3,2,1])
    expect(aggregateSubtitles(hits,0).map(hit=>hit.id)).toEqual([4,1,2,3])
    expect(aggregateSubtitles([{...item,durationMs:2700000},{...item,id:2,durationMs:1790000}],1800)[0].id).toBe(2)
  })
  it('clarifies the version without losing season, channel count or the actual format',()=>{
    const hit={id:1,name:'[zmk.pw]Movie.S03E01.1080p.DTS.5.1.srt.ass',release:'',language:'简体',provider:'xunlei' as const}
    expect(subtitleDisplay(hit)).toEqual({title:'Movie S03E01 1080p DTS 5.1',format:'ASS'})
    expect(subtitleDisplay({...hit,provider:'remote'})).toEqual({title:hit.name,format:''})
  })
  it('keeps the distributor distinct from release marks and trusts explicit languages',()=>{
    const hit={id:1,name:'film.srt',language:'简体',release:'',provider:'xunlei' as const}
    const merged=aggregateSubtitles([hit,{...hit,id:2,name:'[zmk.pw]film.English.AAC.srt'},
      {...hit,id:3,name:'FIX字幕侠.ass',language:'简体&英语'},
      {...hit,id:4,name:'YYeTs.ass',language:'英语&繁体'},
      {...hit,id:5,name:'FILM.srt',language:'zho',provider:'open'}])
    expect(merged.map(item=>item.id)).toEqual([2,3,4,1])
    expect(merged.map(item=>subtitleGroup(item.name))).toEqual(['字幕库','字幕侠','人人影视',undefined])
    expect(merged.every(item=>item.provider==='xunlei')).toBe(true)
    expect(merged.map(item=>item.codes)).toEqual([['zh'],['zh','en'],['zh-Hant','en'],['zh']])
  })
  it('merges equal releases by language without turning a filename into a provider',()=>{
    const hit={id:10,name:'film.srt',release:'',language:'zho'}
    const merged=aggregateSubtitles([{...hit,provider:'open'}, {...hit,id:11,provider:'remote',service:'字幕侠'},
      {...hit,id:12,provider:'remote',service:'字幕库',language:'zh-CN'},
      {...hit,id:13,provider:'open',language:'eng'},{...hit,id:14,name:'字幕库 English.srt',provider:'open'}])
    expect(merged.map(item=>item.id)).toEqual([12,13,14])
    expect(merged[2].provider).toBe('open')
  })
})

it('requires matching title, episode, language and duration before auto-attachment',()=>{
  const item={id:'server',key:'video:2',name:'Episode',seriesName:'Harbour',seasonNumber:2,episode:7}
  const hit={id:1,provider:'xunlei' as const,name:'Harbour.S02E07.chs.srt',language:'简',release:'',durationMs:1794000}
  const wrong=[{...hit,name:'Harbour.S02E08.srt'},{...hit,name:'Harbour.S01E07.srt'},{...hit,name:'Another.S02E07.srt'},
    {...hit,durationMs:undefined},{...hit,durationMs:2300000},{...hit,language:'eng'},{...hit,name:'Harbour.S02E07.S02E08.srt'}]
  expect(autoSubtitleCandidate(wrong,item,'zh',1800)).toBeUndefined()
  expect(autoSubtitleCandidate([hit],{...item,seriesName:'港口'},'zh',1800,'Harbour')?.id).toBe(hit.id)
  expect(autoSubtitleCandidate([{...hit,name:'HarbourTown.S02E07.srt'}],item,'zh',1800)).toBeUndefined()
  expect(autoSubtitleCandidate([...wrong,hit],item,'zh',1800)?.name).toBe(hit.name)
  expect(autoSubtitleCandidate([hit],item,'off',1800)).toBeUndefined()
  expect(autoSubtitleCandidate([hit],item,'zh',0)).toBeUndefined()
  expect(autoSubtitleCandidate([{...hit,name:'Harbour.2.2020.srt'}],{...item,episode:undefined,name:'Harbour'},'zh',1800)).toBeUndefined()
})
