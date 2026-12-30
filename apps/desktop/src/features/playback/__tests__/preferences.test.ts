import { expect, it } from 'vitest'
import { preferenceKey, preferenceScopes, readPreference, restoreAudio } from '../model/preferences'
import { audioProfile, preferredSidecar, resolveTrack, subtitlePreference, type Track } from '@/shared/media/domain'

const show={id:'server',key:'video:1',name:'Episode 1',season:'season:demo:one',episode:1}
const main:Track={id:2,kind:'audio',lang:'eng',title:'English',channels:6,codec:'EAC3',selected:false,forced:false}

it('跨季沿用同剧偏好，改号后避开评论轨；切换失败回原轨且不覆盖偏好',async()=>{
  const next={...show,season:'season:demo:two',key:'video:10'}
  const key=preferenceKey(preferenceScopes(show),'series','audioProfile')
  expect(preferenceKey(preferenceScopes(next),'series','audioProfile')).toBe(key)
  const tracks=[{...main,title:'Commentary'},{...main,id:4,lang:'ja',selected:true},{...main,id:7}]
  const selected=resolveTrack(tracks,'audio',null,'follow',JSON.stringify(audioProfile(main)))
  expect(selected).toBe(7)
  const writes:number[]=[]
  await restoreAudio(selected,4,async id=>{
    writes.push(id)
    if (id===7) {
      throw new Error('unavailable')
    }
  })
  expect(writes).toEqual([7,4])
  await restoreAudio(undefined,4,async id=>{writes.push(id)})
  await restoreAudio(4,4,async id=>{writes.push(id)})
  await restoreAudio(7,4,async id=>{writes.push(id);throw 'cancelled'})
  expect(writes).toEqual([7,4,7])
})

it('内嵌字幕改号后保留手选，旧轨变为标牌时不能沿用编号',()=>{
  const english:Track={kind:'sub',lang:'eng',title:'English SDH',forced:false,selected:true,id:2,codec:'subrip'}
  const saved=JSON.stringify(subtitlePreference(english))
  const tracks=[{...english,forced:true},{...english,id:1,lang:'en',title:'English  SDH'}]
  expect(resolveTrack(tracks,'sub',saved,'zh')).toBe(1)
  expect(preferredSidecar([{lang:'chi',title:'简中',forced:false}],saved,tracks)).toBeUndefined()
  expect(resolveTrack(tracks.slice(0,1),'sub',saved,'zh')).toBeUndefined()
  expect(resolveTrack(tracks,'sub','2')).toBe(2)
  expect(resolveTrack(tracks,'sub','0')).toBe(0)
  expect(resolveTrack(tracks,'sub','{broken','en')).toBe(1)
})

it('字幕简繁、格式不混选，缺少标签时不猜测新的轨号',()=>{
  const sub:Track={kind:'sub',lang:'chi',title:'繁體',forced:false,selected:true,id:1,codec:'ass'}
  const saved=JSON.stringify(subtitlePreference(sub))
  const tracks=[{...sub,title:'简体'},{...sub,id:2,codec:'subrip'},{...sub,id:3,lang:'zho'}]
  expect(resolveTrack(tracks,'sub',saved,'zh')).toBe(3)
  const unknown={...sub,lang:'und',title:''}
  expect(resolveTrack([{...unknown,id:2}],'sub',JSON.stringify(subtitlePreference(unknown)))).toBeUndefined()
})

it('同剧按语言、用途和声道选轨，编号变化或存在评论轨时也不误选',()=>{
  const saved=JSON.stringify(audioProfile(main))
  const tracks=[{...main,id:1,title:'English Commentary'},{...main,channels:2,selected:true},
    {...main,id:3,codec:'aac'},{...main,id:4,lang:'en-US'}]
  expect(resolveTrack(tracks,'audio',null,'follow',saved)).toBe(4)
  expect(resolveTrack(tracks,'audio','2','follow',saved)).toBe(2)
  expect(resolveTrack(tracks,'audio',null,'en')).toBe(2)
  expect(resolveTrack(tracks.slice(0,1),'audio',null,'follow',saved)).toBeUndefined()
  expect(resolveTrack(tracks,'audio',null,'follow','broken')).toBeUndefined()
  expect(audioProfile({...main,lang:'und'})).toBeUndefined()
})

it('同一文件重封装后不直接沿用旧编号，特征完全相同时才按本文件编号消歧',()=>{
  const saved=JSON.stringify({...audioProfile(main),id:2})
  const changed=[{...main,title:'English Commentary'},{...main,id:3}]
  expect(resolveTrack(changed,'audio',saved)).toBe(3)
  expect(resolveTrack(changed.slice(0,1),'audio',saved)).toBeUndefined()
  expect(resolveTrack([{...main,id:1,selected:true},main],'audio',saved)).toBe(2)
  expect(resolveTrack([main],'audio','2')).toBe(2)
})

it('切换剪辑只传配音特征，目标剪辑自己的手动选轨优先',()=>{
  const tracks=[{...main,id:1,title:'陆配普通话',lang:'chi',selected:true},
    {...main,title:'台配导演解说',lang:'zho'},{...main,id:3,title:'台灣國語',lang:'chi'}]
  const previous=JSON.stringify(audioProfile({...main,title:'台配',lang:'chi'}))
  expect(resolveTrack(tracks,'audio',null,'original',null,previous)).toBe(3)
  expect(resolveTrack(tracks,'audio','1','original',null,previous)).toBe(1)
  expect(resolveTrack(tracks.slice(0,2),'audio',null,'original',null,previous)).toBeUndefined()
  expect(resolveTrack([{...main,lang:'und'}],'audio',null,'original',null,previous)).toBeUndefined()
})

it('同语种配音跨季区分台配、陆配及评论，旧版偏好也能按标题恢复',()=>{
  const wanted={...main,lang:'chi',title:'台配国语 5.1'}
  const tracks=[{...wanted,id:1,title:'陆配普通话',selected:true},{...wanted,title:'台配 · 導演講評'},
    {...wanted,id:3,title:'台灣國語',channels:2,codec:'aac'}]
  const saved=JSON.stringify(audioProfile(wanted))
  expect(resolveTrack(tracks,'audio',null,'follow',saved)).toBe(3)
  expect(resolveTrack(tracks.slice(0,2),'audio',null,'follow',saved)).toBeUndefined()
  expect(resolveTrack(tracks,'audio',null,'follow',JSON.stringify({language:'zh',role:'main',title:'台配'}))).toBe(3)
  expect(resolveTrack(tracks,'audio','1','follow',saved)).toBe(1)
  expect(resolveTrack([{...wanted,id:5,title:'国语'}],'audio',null,'follow',saved)).toBe(5)
})

it('跟随音轨只在剧级生效，区分粤语、普通话和口述音轨',()=>{
  const scopes=preferenceScopes(show)
  const values=new Map([['preferredAudio','follow']])
  const storage={getItem:(key:string)=>values.get(key)??null}
  expect(readPreference(storage,scopes,'preferredAudio')).toBeUndefined()
  values.set(preferenceKey(scopes,'series','preferredAudio'),'follow')
  expect(readPreference(storage,scopes,'preferredAudio')).toBe('follow')
  const saved=JSON.stringify(audioProfile({...main,lang:'yue',title:'粤语'}))
  const tracks=[{...main,lang:'zho',title:'国语'},{...main,id:3,lang:'chi',title:'粵語口述影像'},
    {...main,id:4,lang:'chi',title:'粵語'}]
  expect(resolveTrack(tracks,'audio',null,'follow',saved)).toBe(4)
})

it('直接打开的独立文件可覆盖全局偏好，不污染其他文件',()=>{
  const file={id:null,name:'Demo',key:'movie-one.mkv'}
  const first=preferenceScopes(file)
  const second=preferenceScopes({...file,key:'movie-two.mkv'})
  expect([...first.keys()]).toEqual(['global','file'])
  const values=new Map([['preferredSub','zh'],[preferenceKey(first,'file','preferredSub'),'off']])
  const storage={getItem:(key:string)=>values.get(key)??null}
  expect(readPreference(storage,first,'preferredSub')).toBe('off')
  expect(readPreference(storage,second,'preferredSub')).toBe('zh')
})

it('区分来源和剪辑，跨季共享语言，删除单级后向上回退',()=>{
  const first=preferenceScopes(show,'cut')
  const second=preferenceScopes({...show,key:'video:2',episode:2,season:'season:demo:two'})
  const values=new Map([['preferredAudio','en']])
  const storage={getItem:(key:string)=>values.get(key)??null}
  for (const [scope,value] of [['source','zh'],['series','ja'],['file','ko']] as const) {
    values.set(preferenceKey(first,scope,'preferredAudio'),value)
  }
  expect(readPreference(storage,first,'preferredAudio')).toBe('ko')
  expect(readPreference(storage,second,'preferredAudio')).toBe('ja')
  expect(readPreference(storage,preferenceScopes(show,'original'),'preferredAudio')).toBe('ja')
  expect(readPreference(storage,preferenceScopes({...show,id:'other'}),'preferredAudio')).toBe('en')
  values.delete(preferenceKey(first,'series','preferredAudio'))
  expect(readPreference(storage,second,'preferredAudio')).toBe('zh')
})

it('本地多季保持同一范围，非剧集不创建剧级记录，跳过错误倍速',()=>{
  const first=preferenceScopes({...show,season:'["show","demo",null]:01'})
  const second=preferenceScopes({...show,season:'["show","demo",null]:02'})
  expect(first.get('series')).toEqual(second.get('series'))
  expect(first.has('series')).toBe(true)
  expect(preferenceScopes({...show,episode:undefined}).has('series')).toBe(false)
  const values=new Map([['speed','1.25'],[preferenceKey(first,'file','speed'),'100']])
  expect(readPreference({getItem:key=>values.get(key)??null},first,'speed')).toBe('1.25')
})
