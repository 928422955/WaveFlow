import { expect, it } from 'vitest'
import { detailVersion, offerCopies, recommendVersion } from '../model/versionChoice'

const original={id:'a',title:'Original',active:true,width:3840,height:2160}
const dubbed={id:'b',title:'Dubbed',active:false,width:1920,height:1080,info:{
  audio:['普通话 AAC'],subtitles:['简体中文'],filename:null,container:null,range:null,bitDepth:null,fps:null,added:null
}}
const choices=[original,dubbed]
const screen={width:1920,height:1080}
const prefs={audio:'zh',subtitle:'zh'}

it('仅在原来源离线且存在可用副本时引导选源',()=>{
  const copies=[{id:'home'},{id:'office'}]
  expect(offerCopies('home',copies,new Set(['home']))).toBe(true)
  expect(offerCopies('home',copies,new Set(['office']))).toBe(false)
  expect(offerCopies('home',copies,new Set(['home','office']))).toBe(false)
  expect(offerCopies('home',undefined,new Set(['home']))).toBe(false)
})

it('手选高于断点，断点高于首个版本；下架不替换断点',()=>{
  expect(detailVersion(choices,'b','a')).toBe('b')
  expect(detailVersion(choices,undefined,'b')).toBe('b')
  expect(detailVersion([original],undefined,'b')).toBe('b')
  expect(detailVersion(choices)).toBe('a')
})

it('按语言和屏幕推荐可用版本，信息不足不猜测',()=>{
  const rows=choices.map(version=>({version,...prefs,offline:false}))
  expect(recommendVersion(rows,screen)).toMatchObject({index:1,reason:'tracks'})
  expect(recommendVersion([rows[0],{...rows[1],offline:true}],screen)?.index).toBe(0)
  expect(recommendVersion(rows.map(row=>({...row,subtitle:'off',audio:'original'})),screen)?.index).toBe(1)
  expect(recommendVersion([{...prefs,offline:true}, {...prefs,offline:false}],screen)).toBeUndefined()
})
