import { describe, expect, it } from 'vitest'
import { fileQueue } from '../files'
import { allowsShortcut, sourceLocation, checkpoint, clock, languageName, trackLanguage, trackTitle, subtitleRows, episodeGaps, episodeOrder, followingEpisode, groupMedia, localSeasons, matchSpecial, preferredSidecar, savedSidecar, preferredSubtitle, requestGate, resolveTrack, secondaryTrack, subtitlePreference, restoredEpisodes, selectionFor, visibleItems, type Track, type Item } from '../domain'

it('原盘入口显示电影名，混入非索引或错误目录时拒绝整个队列',()=>{
  const index='E:/海边/BDMV/index.bdmv'
  const playlist='E:/海边/BDMV/PLAYLIST/00008.mpls'
  expect(fileQueue([index,playlist,'E:/本地.ISO',index]).map(entry=>entry.name)).toEqual(['海边','海边','本地.ISO'])
  for (const invalid of ['E:/index.bdmv','E:/海边/BDMV/MovieObject.bdmv','E:/PLAYLIST/00008.mpls','E:/海边/BDMV/PLAYLIST/8.mpls']) {
    expect(fileQueue([index,invalid])).toEqual([])
  }
})

it('副字幕只认指定轨道，重封装、主副重复、关字幕和损坏记录不会误选',()=>{
  const primary:Track={id:1,kind:'sub',title:'简体',lang:'zho',codec:'ass',forced:false,selected:true}
  const secondary:Track={...primary,id:2,title:'English',lang:'eng',selected:false}
  const stored=JSON.stringify(subtitlePreference(secondary))
  const tracks=[primary,{...secondary,id:3}]
  expect(secondaryTrack(tracks,stored,1)).toBe(3)
  expect(secondaryTrack(tracks,stored,3)).toBeUndefined()
  expect(secondaryTrack(tracks,stored,0)).toBeUndefined()
  expect(secondaryTrack([primary],stored,1)).toBeUndefined()
  expect(secondaryTrack([...tracks,{...secondary,id:4}],stored,1)).toBeUndefined()
  expect(secondaryTrack(tracks,'{',1)).toBeUndefined()
  expect(secondaryTrack(tracks,null,1)).toBeUndefined()
})

it('历史记录明确为特别篇时，不因目标集的错误季号恢复自动连播',()=>{
  const title={id:'nas',key:'video:1',name:'归途',season:'season:show:extras',seasonNumber:0,episode:1}
  const entries:Item[]=[1,2].map(number=>({
    key:'video:'+number,folder:false,detail:'#'+number,name:'花絮'+number,
    feature:{seasonNumber:1,tags:['',''],overview:'',genres:[],rating:null,minutes:null,cover:false,backdrop:false}
  }))
  const queue=restoredEpisodes(title,entries)
  expect(queue).toHaveLength(2)
  expect(followingEpisode(queue,0)).toBeUndefined()
})

it('特别篇只按唯一非占位标题切源，拒绝混入正季条目',()=>{
  const original:Item={key:'local',name:'星海.SP03.归途.mkv',folder:false,detail:'S00E03'}
  const target:Item={key:'remote',name:'特別篇 ０１：归途',folder:false,detail:'#1'}
  const regular={...target,feature:{seasonNumber:1,overview:'',tags:['',''] as [string,string],genres:[],minutes:null,rating:null,cover:false,backdrop:false}}
  expect(matchSpecial(original,[target,regular])).toBe(target)
  expect(matchSpecial(original,[target,{...target,key:'duplicate'}])).toBeUndefined()
  expect(matchSpecial(original,[regular])).toBeUndefined()
  for (const name of ['SP01','第 2 集','Special 2','番外篇','02.mkv','S00E03','OVA 2','OAD01','Extra 1','SP-03']) {
    expect(matchSpecial({...original,name},[{...target,name}])).toBeUndefined()
  }
  expect(matchSpecial({...original,detail:'S02E03'},[target])).toBeUndefined()
  expect(matchSpecial(original,[{...target,detail:'S01E01'}])).toBeUndefined()
  expect(matchSpecial({...original,name:'星海.OVA01.归途.mkv'},[target])).toBe(target)
})

it('特别篇、番外和季号冲突的条目不自动连播',()=>{
  const entries=[1,2].map(episode=>({id:'nas',key:'video:'+episode,season:'season:show:extras',name:'Story',seasonNumber:0,episode}))
  expect(followingEpisode(entries,0)).toBeUndefined()
  expect(followingEpisode([entries[0],{...entries[1],seasonNumber:1}],0)).toBeUndefined()
  expect(followingEpisode([{...entries[0],seasonNumber:1},{...entries[1],seasonNumber:2}],0)).toBeUndefined()
})

it('重排后相隔多行的同一集不同剪辑仍阻止连播，不会误伤另一来源',()=>{
  const first={id:'nas',key:'video:1',name:'第一集',season:'season:show:s1',seasonNumber:1,episode:1}
  const second={...first,key:'video:2',episode:2}
  const third={...first,key:'video:3',episode:3}
  const alternate={...second,key:'video:2b'}
  expect(followingEpisode([first,second,third,alternate],0)).toBeUndefined()
  expect(followingEpisode([alternate,first,second,third],2)).toBeUndefined()
  expect(followingEpisode([first,second,{...alternate,id:'other'}],0)).toBe(second)
})

it('正季目录中标为番外的条目及父子季号不一致的条目不参与连播',()=>{
  const season={key:'season:show:s1',name:'第一季',detail:'#01',folder:true}
  const item={key:'video:a',name:'归途',detail:'#01',folder:false}
  const first=selectionFor(item,'local',[season])
  for (const name of ['番外篇：海风','特別篇 02','SP02 海风','S00E02 海风','电影.OVA02.海风.mkv','番外：夏日']) {
    const extra=selectionFor({...item,name,key:'video:b',detail:'#02'},'local',[season])
    expect(followingEpisode([first,extra],0)).toBeUndefined()
  }
  for (const name of ['Special Agent','Extra Time','Space','普通的一天']) {
    const regular=selectionFor({...item,name,key:'video:b',detail:'#02'},'local',[season])
    expect(followingEpisode([first,regular],0)).toBe(regular)
  }
  const mixed=[1,2].map(episode=>selectionFor({...item,key:'video:'+episode,detail:'#0'+episode,
    feature:{seasonNumber:2,tags:['',''],overview:'',genres:[],rating:null,minutes:null,cover:false,backdrop:false}},'local',[season]))
  expect(followingEpisode(mixed,0)).toBeUndefined()
})

it('缺集只计算同季内部空档，忽略重复文件，不推断首尾和特别篇',()=>{
  const season={name:'Season 2',key:'season:show:two',detail:'#02',folder:true}
  const items=['#09','#04','#04','#06'].map(detail=>({name:detail,key:detail,detail,folder:false}))
  expect(episodeGaps(items,season)).toEqual(['5','7–8'])
  expect(episodeGaps(items,{...season,detail:'#00'})).toEqual([])
  expect(episodeGaps([...items,{...items[0],detail:'SP'}],season)).toEqual([])
  const local=items.map(item=>({...item,detail:item.detail.replace('#','S02E')}))
  const group={...season,key:'season:.local:02',detail:'02'}
  expect(episodeGaps(local,group)).toEqual(['5','7–8'])
  expect(episodeGaps([...local,{...items[0],detail:'S01E07'}],group)).toEqual([])
})
import { interfaceLocale, messages } from '@/i18n/locale'

describe('player',()=>{
  it('shows the local folder or network host without credentials or stream parameters',()=>{
    expect(sourceLocation({kind:'fn',endpoint:'https://visitor@example.org:5666/v/?private=1'})).toBe('example.org:5666')
    expect(sourceLocation({kind:'http',endpoint:'invalid'})).toBe('')
    expect(sourceLocation({kind:'local',endpoint:'D:/Movies'})).toBe('D:/Movies')
  })
  it('formats bibliographic and unknown language tags without losing track variants',()=>{
    const names=new Intl.DisplayNames(['en'],{type:'language'})
    expect(['eng','bul','fre','ger','ita','rum','spa','tur'].map(code=>languageName(code,names))).toEqual(
      ['English','Bulgarian','French','German','Italian','Romanian','Spanish','Turkish'])
    expect(languageName('zh_Hant',names)).toContain('Traditional')
    expect(languageName('und',names)).toBe('')
    expect(trackLanguage({lang:'por',title:'Brazilian',forced:false},names)).toMatch(/Brazil/)
    expect(trackLanguage({lang:'por',title:'Director commentary',forced:false},names)).toBe('Portuguese')
    expect(languageName('中英双语',names)).toBe('中英双语')
  })
  it('同为中文的粤语、简体和繁体字幕按实际轨道名区分，首选简体不误选第一条粤语',()=>{
    const tracks:Track[]=['Cantonese','Mandarin Simplified','Mandarin Traditional'].map((title,index)=>({
      id:index+1,kind:'sub',lang:'zh',title,forced:false,selected:index===0
    }))
    const names=new Intl.DisplayNames('zh-CN',{type:'language'})
    expect(tracks.map(track=>trackLanguage(track,names))).toEqual(['粤语','简体中文','繁体中文'])
    const versions=[{...tracks[0],codec:'subrip'},{...tracks[1],codec:'subrip'},{...tracks[1],id:4,codec:'hdmv_pgs_subtitle'}]
    expect(subtitleRows(versions,names).map(entry=>entry.format)).toEqual([undefined,'SRT','PGS'])
    expect(subtitleRows([{...tracks[1],codec:'pgssub'}],names)[0].format).toBe('PGS')
    expect(subtitleRows([{...tracks[1],codec:'dvd_subtitle'}],names)[0].format).toBe('VobSub')
    expect(trackTitle({...tracks[1],lang:'chs'},names)).toBe('简体中文')
    expect(trackTitle({...tracks[2],title:'Mandarin Traditional · 导演评论'},names)).toBe('Mandarin Traditional · 导演评论')
    expect(trackTitle({...tracks[1],title:'中英双语 · 字幕组'},names)).toBe('中英双语 · 字幕组')
    expect(trackTitle({...tracks[1],title:'Traditional songs',lang:'en'},names)).toBe('Traditional songs')
    expect(preferredSubtitle(tracks,'zh')?.id).toBe(2)
    expect(preferredSubtitle(tracks,'zh-Hant')?.id).toBe(3)
    expect(resolveTrack(tracks,'sub','1','zh')).toBe(1)
    expect(trackLanguage({...tracks[1],title:'Chinese (Simplified)'},new Intl.DisplayNames('zh-TW',{type:'language'}))).toBe('簡體中文')
    expect(trackLanguage(tracks[0],new Intl.DisplayNames('en',{type:'language'}))).toBe('Cantonese')
  })
  it('keeps the UI locale, next-title preferences and per-file choices independent',()=>{
    expect(['zh-HK','zh-Hant-TW','zh-TW','zh-Hans','en-US'].map(interfaceLocale)).toEqual(['zh-TW','zh-TW','zh-TW','zh-CN','en'])
    const base:Track={id:1,kind:'audio',title:'',lang:'eng',forced:false,selected:true}
    const tracks:Track[]=[base,{...base,id:2,lang:'jpn'},{...base,kind:'sub',lang:'chs'},{...base,kind:'sub',lang:'zh-Hant',id:2}]
    expect(resolveTrack(tracks,'audio',null,'ja')).toBe(2)
    expect(resolveTrack(tracks,'audio','1','ja')).toBe(1)
    expect(resolveTrack(tracks,'sub',null,'zh-Hant')).toBe(2)
    expect(resolveTrack(tracks,'sub',null,'off')).toBe(0)
    expect(resolveTrack(tracks,'sub','1','off')).toBe(1)
    expect(preferredSidecar([base],null,tracks,'en')).toBe(0)
    expect(preferredSidecar([base],null,tracks,'off')).toBeUndefined()
  })
  it('restores the same server subtitle across reordering, never guesses an ambiguous match',()=>{
    const english={title:'Dialogue',lang:'eng',forced:false}
    const forced={...english,forced:true}
    const saved=JSON.stringify(english)
    expect(savedSidecar([forced,english],saved)).toBe(1)
    expect(savedSidecar([english,forced],saved)).toBe(0)
    expect(savedSidecar([english],JSON.stringify({forced:false,lang:'eng',title:'Dialogue'}))).toBe(0)
    expect(savedSidecar([english,english],saved)).toBeUndefined()
    expect(savedSidecar([forced],saved)).toBeUndefined()
    expect(savedSidecar([english],'bad')).toBeUndefined()
  })
  it('uses a full server track only when no explicit choice overrides it',()=>{
    const entries=[{title:'简体',lang:'zho',forced:false}]
    expect(preferredSidecar(entries,null,[])).toBe(0)
    expect(preferredSidecar(entries,'0',[])).toBeUndefined()
    expect(preferredSidecar(entries,null,[{...entries[0],kind:'sub',id:1,selected:true}])).toBeUndefined()
  })
  it('distinguishes full Chinese subtitles from signs and forced tracks',()=>{
    const base:Track={id:1,kind:'sub',lang:'zho',title:'',forced:true,selected:true}
    const forced=[base,{...base,id:2,forced:false,title:'简体 · 标牌'}]
    expect(preferredSubtitle(forced)).toBeUndefined()
    expect(resolveTrack(forced,'sub','0')).toBe(0)
    expect(resolveTrack(forced,'sub','1')).toBe(1)
    expect(resolveTrack(forced,'audio','1')).toBeUndefined()
    expect(preferredSubtitle([...forced,{...base,id:3,forced:false,title:'繁體'},{...base,id:4,forced:false,title:'简体'}])?.id).toBe(4)
  })
  it('formats invalid, minute and hour positions',()=>{
    expect([NaN,-3,60.4,3601,360000].map(clock)).toEqual(['00:00','00:00','01:00','01:00:01','100:00:00'])
  })
  it('does not resume a completed video or accidental play',()=>{
    expect([0,3,5,19.9,96,100].map(value=>checkpoint(value,100))).toEqual([0,0,5,19,0,0])
    expect(checkpoint(55,0)).toBe(0)
  })
  it('leaves input and browser commands alone',()=>{
    expect(allowsShortcut('SELECT',false)).toBe(false)
    expect(allowsShortcut('DIV',true)).toBe(false)
    expect(allowsShortcut('BODY',false)).toBe(true)
  })
})
describe('library',()=>{
  it('keeps special, missing and unnumbered local seasons distinct',()=>{
    const entries=['S03E10','S00E01','S01E02','E03','S01E01','S03E02'].map(detail=>({detail,name:detail,key:detail,folder:false}))
    const split=localSeasons(entries)
    expect(split.options.map(season=>season.detail)).toEqual(['00','01','03','other'])
    expect(split.first.detail).toBe('01')
    const series={...entries[0],key:'["show","test",null]',name:'Test',folder:true}
    const queue=episodeOrder(split.groups.get(split.first.key)!).map(item=>selectionFor(item,'local',[series,split.first]))
    expect(followingEpisode(queue,0)?.episode).toBe(2)
    expect(queue[0].season).toBe(series.key+':01')
  })
  it('同名剧和季不重复显示，保留实际季号供字幕匹配',()=>{
    const series={key:'series:abc',folder:true,name:'示例',detail:'2024'}
    const season={...series,key:'season:abc:opaque',detail:'#03'}
    const episode={key:'video:1',name:'归途',folder:false,detail:'#10'}
    expect(selectionFor(episode,'demo',[series,season])).toMatchObject({name:'示例 · #10 · 归途',seasonNumber:3,episode:10})
  })
  it('orders named episodes, never auto-plays across unrelated seasons, gaps or alternate cuts',()=>{
    const trail=[{key:'season:demo:01',folder:true,name:'Season 1',detail:'#01'}]
    const items=['#10','#02','#01'].map((detail,index)=>({name:'ABC'[index],key:String(index),detail,folder:false}))
    const queue=episodeOrder(items).map(item=>selectionFor(item,'demo',trail))
    expect(queue.map(entry=>entry.episode)).toEqual([1,2,10])
    expect(followingEpisode(queue,0)?.episode).toBe(2)
    expect(followingEpisode(queue,1)).toBeUndefined()
    expect(followingEpisode([...queue.slice(0,2),queue[1]],0)).toBeUndefined()
    expect(followingEpisode([queue[0],{...queue[1],season:'other'}],0)).toBeUndefined()
    expect(followingEpisode(items.map(item=>selectionFor(item,'demo',[])),0)).toBeUndefined()
  })
  it('groups seasons and versions without merging different release years',()=>{
    const entries=[1,3,null,null,null].map((season,index)=>({
      title:'Example',season,episode:null,year:index===4?2023:2021,
      item:{key:String(index),name:'file'+index,folder:false,detail:''}
    }))
    const {listing,groups}=groupMedia(entries)
    expect(listing).toHaveLength(3)
    expect(groups.get(listing[0].key)?.map(entry=>entry.key)).toEqual(['0','1'])
    expect(listing.map(item=>item.parts)).toEqual([2,2,undefined])
    expect(listing[2].folder).toBe(false)
  })
  it('keeps the newest browse response',()=>{
    const begin=requestGate()
    const slow=begin()
    const fast=begin()
    expect(slow()).toBe(false)
    expect(fast()).toBe(true)
  })
  it('filters and orders episodes numerically',()=>{
    const items=['EP10','ep2','other','EP0'].map(name=>({key:name,name,folder:name==='EP0',detail:''}))
    expect(visibleItems(items,'Ep').map(item=>item.name)).toEqual(['EP0','ep2','EP10'])
  })
  it('maintains matching translation keys',()=>{
    for (const language of Object.values(messages)) {
      expect(Object.keys(language).sort()).toEqual(Object.keys(messages.en).sort())
      expect(Object.keys(language.error).sort()).toEqual(Object.keys(messages.en.error).sort())
    }
  })
})

it('crosses only into a unique first episode of the next regular season of the same show',()=>{
  const last={name:'Show',id:'library',key:'e9',seasonNumber:1,episode:9,season:'season:show:one'}
  const next={...last,key:'e10',seasonNumber:2,episode:1,season:'season:show:two'}
  expect(followingEpisode([last,next],0)).toBe(next)
  expect(followingEpisode([last,next,next],0)).toBeUndefined()
  for (const wrong of [{season:'season:other:two'},{seasonNumber:3},{episode:2},{id:'other'}]) {
    expect(followingEpisode([last,{...next,...wrong}],0)).toBeUndefined()
  }
  expect(followingEpisode([{...last,season:'["show","test"]:01'},{...next,season:'["show","test"]:02'}],0)?.episode).toBe(1)
})
