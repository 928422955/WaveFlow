import { describe, expect, it } from 'vitest'
import { restoredEpisodes, selectionFor, subtitleFormat } from '@/shared/media/domain'
import { autoSubtitleCandidate, aggregateSubtitles, matchesSubtitleLanguage, searchLanguage, serverLanguage, subtitleDisplay, subtitleGroup, subtitleIdentity, subtitleLanguages, subtitleProfile, subtitleTerm, xunleiQuery } from '../model/subtitleSearch'

it('筛选优先认实际轨道格式，文件名只认最后一个扩展名',()=>{
  expect(subtitleFormat('电影.srt.AsS ')).toBe('ass')
  expect(subtitleFormat('电影.SRT')).toBe('srt')
  expect(subtitleFormat('简中.ass','subrip')).toBe('srt')
  expect(subtitleFormat('简中','ASS')).toBe('ass')
  for (const name of ['SRT字幕','电影.ass.zip','电影.vtt','电影.ssa','电影']) {
    expect(subtitleFormat(name)).toBe('other')
  }
})

it('个人评价不越过季集和版本约束，不合适的候选仍可手选但不会自动挂载',()=>{
  const item={id:'test',key:'film',name:'Harbour'}
  const source={name:'Harbour.chs.srt',release:'',language:'简体',durationMs:5400000,provider:'xunlei' as const}
  const bad={...source,id:1,vote:-1 as const}
  const good={...source,id:2,name:'Harbour.1080p.chs.srt',vote:1 as const}
  expect(aggregateSubtitles([bad,good],5400).map(hit=>hit.id)).toEqual([2,1])
  expect(autoSubtitleCandidate([bad],item,'zh',5400)).toBeUndefined()
  expect(autoSubtitleCandidate([bad,good],item,'zh',5400)?.id).toBe(2)
  expect(autoSubtitleCandidate([{...good,name:'Harbour.S01E03.srt'}],item,'zh',5400)).toBeUndefined()
})

it('帧率和剪辑冲突只允许手动选择，23.98 与 23.976 可匹配',()=>{
  const item={id:'demo',name:'Harbour',key:'video:1'}
  const profile=subtitleProfile('Director’s Cut · 1080p',23.976)
  const base={id:1,name:'Harbour.Directors.Cut.23.98fps.ass',language:'简体',provider:'xunlei' as const,release:'',durationMs:5399000}
  const wrong=[{...base,id:2,name:'Harbour.1080p.25fps.srt'}, {...base,id:3,name:'Harbour.1080p.srt',release:'Theatrical'}]
  expect(autoSubtitleCandidate(wrong,item,'zh',5400,undefined,profile)).toBeUndefined()
  expect(aggregateSubtitles([...wrong,base],5400,undefined,profile).map(hit=>hit.id)).toEqual([1,2,3])
  expect(autoSubtitleCandidate([...wrong,base],item,'zh',5400,undefined,profile)?.id).toBe(1)
})

it('同集同语种优先匹配发行介质和发布组，缺少标记不判错版',()=>{
  const item={id:null,name:'Harbour.S02E07.1080p.WEB-DL.H264-NTb.mkv',key:'file'}
  const base={id:1,name:'Harbour.S02E07.BluRay.ass',language:'简体',provider:'xunlei' as const,release:'',durationMs:1800000}
  const copies=[base,{...base,id:2,name:'Harbour.S02E07.WEB-DL.H264-FLUX.chs.ass'},
    {...base,id:3,name:'Harbour.S02E07.WEB-DL.H264-NTb.chs.ass',durationMs:1799000}]
  expect(autoSubtitleCandidate(copies,item,'zh',1800)?.id).toBe(3)
  expect(autoSubtitleCandidate([base],item,'zh',1800)?.id).toBe(1)
  expect(subtitleProfile('Blu-Ray.1080p.5.1.mkv').fps).toBeUndefined()
  expect(subtitleProfile('Movie.Blu-Ray.ass').group).toBeUndefined()
})

describe('subtitle language and provider scope',()=>{
  it('中英双语只接受中、英同时命中，未标注不误算为中文',()=>{
    const groups=[['zh','en'],['zh-Hant','en'],['zh','zh-Hant'],['en'],[],['ja','en']]
    expect(groups.filter(codes=>matchesSubtitleLanguage(codes,'bilingual'))).toEqual(groups.slice(0,2))
    expect(groups.filter(codes=>matchesSubtitleLanguage(codes,'untagged'))).toEqual([[]])
    expect(groups.filter(codes=>matchesSubtitleLanguage(codes,'zh'))).toEqual([groups[0],groups[2]])
    expect(groups.every(codes=>matchesSubtitleLanguage(codes,'all'))).toBe(true)
    expect(serverLanguage('bilingual')).toBeUndefined()
    expect(serverLanguage('untagged')).toBeUndefined()
  })
  it('迅雷的电影查询保留年份，不向外传路径、压制参数或重复年份',()=>{
    const film={id:null,key:'file',name:'C:\\private\\Avengers.Doomsday.2026.2160p.WEB-DL.H265.mkv'}
    expect(xunleiQuery(film)).toBe('Avengers Doomsday 2026')
    expect(subtitleIdentity(film).query).toBe('Avengers Doomsday')
    expect(xunleiQuery({...film,name:'1917.2019.1080p.mkv'})).toBe('1917 2019')
    expect(xunleiQuery({...film,name:'Blade.Runner.2049.2017.2160p.mkv'})).toBe('Blade Runner 2049 2017')
    expect(xunleiQuery({...film,name:'Movie (2026).mkv'})).toBe('Movie (2026)')
    expect(xunleiQuery({...film,name:'C:\\Movies.2026\\Film.1080p.mkv'})).toBe('Film')
    expect(xunleiQuery({...film,name:'Show.S01E10.2026.1080p.mkv'})).toBe('Show')
    const movie=selectionFor({key:'video:movie',name:'Avengers Doomsday',folder:false,detail:'2026'},'library',[])
    expect(xunleiQuery(movie)).toBe('Avengers Doomsday 2026')
  })
  it('迅雷的英文语种名可用于中英双语筛选，简繁明确时不混用',()=>{
    const sample={name:'[zmk.pw]复仇者联盟5. Avengers Doomsday.ASS',release:'',provider:'xunlei' as const}
    const hits=['Chinese&English','Chinese (Simplified)&English','Traditional Chinese&English','English']
      .map((language,id)=>({...sample,language,id}))
    const entries=aggregateSubtitles(hits)
    expect(entries.filter(entry=>entry.codes.includes('zh')).map(entry=>entry.id)).toEqual([0,1])
    expect(entries.filter(entry=>entry.codes.includes('zh-Hant')).map(entry=>entry.id)).toEqual([0,2])
    expect(entries.every(entry=>entry.codes.includes('en'))).toBe(true)
    expect(subtitleLanguages('eng','Chinese Zodiac.ass')).toEqual(['en'])
  })
  it('电影查询剥离发行标签，保留片名数字，并排除明确不同年份的翻拍版',()=>{
    const item={id:null,key:'file',name:'C:\\private\\Harbour.2024.1080p.WEB-DL.H264-NTb.mkv'}
    expect(subtitleIdentity(item).query).toBe('Harbour')
    expect(subtitleIdentity({...item,name:'1917.2019.1080p.BluRay.mkv'}).query).toBe('1917')
    expect(subtitleIdentity({...item,name:'Blade.Runner.2049.2017.2160p.mkv'}).query).toBe('Blade Runner 2049')
    expect(subtitleIdentity({...item,name:'Example.2.2023.Directors.Cut.1080p.mkv'}).query).toBe('Example 2')
    const hit={id:1,provider:'xunlei' as const,name:'Harbour.1995.chs.srt',language:'简',release:'',durationMs:5400000}
    expect(autoSubtitleCandidate([hit],item,'zh',5400)).toBeUndefined()
    expect(autoSubtitleCandidate([{...hit,name:'Harbour.2024.chs.srt'}],item,'zh',5400)?.id).toBe(1)
  })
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
  it('文件名和手输季集提取相同的片名，不把分辨率当成季集',()=>{
    for (const name of ['Example.2x07','Example 第2季第7集','Example.S02E07']) {
      expect(subtitleIdentity({name:name+'.1080p.mkv',id:null,key:'file'})).toEqual({query:'Example',episode:[2,7]})
      expect(subtitleTerm(name)).toBe('Example')
    }
    expect(subtitleTerm('Example 1920x1080')).toBe('Example 1920x1080')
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
  it('跨来源排除错集，手动保留无标记文件和不同剪辑版',()=>{
    const base={id:1,name:'Example.S02E07.ass',release:'',language:'简体',provider:'xunlei' as const}
    const hits=[base,{...base,id:2,name:'[zmk.pw]Example S02E07.ass',durationMs:1795000},
      {...base,id:3,name:'Example.S02E08.ass',provider:'remote' as const},
      {...base,id:4,name:'Example.1x07.srt'},{...base,id:5,name:'第2季第8集.srt'},
      {...base,id:6,name:'Example.srt'},{...base,id:7,release:'Extended'}]
    expect(aggregateSubtitles(hits,1800,[2,7]).map(hit=>hit.id)).toEqual([2,6,7])
    expect(aggregateSubtitles(hits,1800,[2,8]).map(hit=>hit.id)).toEqual([3,5,6])
  })
  it('同名字幕选时长最接近的副本，不自动选合并集',()=>{
    const item={id:'media',key:'episode',name:'Example',seriesName:'Example',seasonNumber:1,episode:3}
    const base={id:1,name:'Example.S01E03.ass',release:'',language:'简体',provider:'xunlei' as const,durationMs:1790000}
    expect(autoSubtitleCandidate([base,{...base,id:2,durationMs:1799900}],item,'zh',1800)?.id).toBe(2)
    for (const name of ['Example.S01E03E04.ass','Example.S01E03-04.srt','Example.1x04.srt']) {
      expect(autoSubtitleCandidate([{...base,name}],item,'zh',1800)).toBeUndefined()
    }
  })
  it('中文季集、全角数字和 EP 标记共用同一查询与自动匹配规则',()=>{
    const item={id:null,key:'file',name:'雾港.第二季第十二集.1080p.mkv'}
    const hit={id:1,language:'简体',provider:'xunlei' as const,release:'',durationMs:1800000}
    for (const name of ['雾港.第二季第十二集','雾港.第２季第１２集','雾港.S02EP12','雾港.S2 EP 12','雾港.2x12']) {
      expect(subtitleIdentity({...item,name:name+'.mkv'})).toEqual({query:'雾港',episode:[2,12]})
      expect(subtitleTerm(name)).toBe('雾港')
      expect(autoSubtitleCandidate([{...hit,name:name+'.ass'}],item,'zh',1800)?.id).toBe(1)
    }
    expect(subtitleIdentity({...item,name:'第十二夜.1080p.mkv'})).toEqual({query:'第十二夜',episode:undefined})
  })
  it('不自动挂载连集字幕，过滤只在发行名标错的集号',()=>{
    const item={id:null,key:'file',name:'雾港.S02E12.mkv'}
    const hit={id:1,name:'雾港.S02E12.ass',language:'简体',provider:'xunlei' as const,release:'',durationMs:1800000}
    for (const name of ['雾港.2x12-13','雾港.S02E12&E13','雾港.S02E12~13','雾港.第2季第12集至第13集','雾港.第二季第十二集、第十三集']) {
      expect(autoSubtitleCandidate([{...hit,name:name+'.srt'}],item,'zh',1800)).toBeUndefined()
      expect(autoSubtitleCandidate([hit],{...item,name:name+'.mkv'},'zh',1800)).toBeUndefined()
    }
    expect(autoSubtitleCandidate([{...hit,name:'雾港.S02E12-1080p.ass'}],item,'zh',1800)?.id).toBe(1)
    expect(aggregateSubtitles([{...hit,name:'雾港.ass',release:'Show.S02E13'},hit],1800,[2,12]).map(entry=>entry.name)).toEqual([hit.name])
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
