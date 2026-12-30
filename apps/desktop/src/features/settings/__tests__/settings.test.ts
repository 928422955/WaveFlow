import { describe, expect, it } from 'vitest'
import { availableOutput, seekSeconds, subtitleDirectory } from '../model/settings'
import { messages } from '@/i18n/locale'
import { defaults, playbackCommand, readShortcuts } from '../model/shortcuts'

describe('播放设置',()=>{
  it('新增目录和书签键不覆盖旧版已保存的 B/C 键',()=>{
    expect(playbackCommand(defaults,'KeyB')).toBe('addBookmark')
    expect(playbackCommand(defaults,'KeyC')).toBe('contents')
    const mapping=readShortcuts('{"mute":"B","stats":"C"}')
    expect(playbackCommand(mapping,'KeyB')).toBe('mute')
    expect(playbackCommand(mapping,'KeyC')).toBe('stats')
    expect(new Set(Object.values(mapping)).size).toBe(Object.keys(defaults).length)
    expect(readShortcuts(JSON.stringify(mapping))).toEqual(mapping)
  })
  it('自定义播放键不保留旧绑键；方向键不参与字母重映射',()=>{
    const mapping=readShortcuts('{"mute":"A"}')
    expect(playbackCommand(mapping,'KeyA')).toBe('mute')
    expect(playbackCommand(mapping,'KeyM')).toBeUndefined()
    expect(playbackCommand(mapping,'ArrowLeft')).toBe('ArrowLeft')
    expect(playbackCommand(mapping,'KeyS')).toBe('trackSettings')
    for (const raw of [null,'{}','{','null','{"mute":"F"}','{"mute":"ArrowUp"}']) {
      expect(readShortcuts(raw)).toEqual(defaults)
    }
  })
  it('外设断开时回退，重连优先原设备，不按显示名称误选',()=>{
    const devices:[string,string][]=[['usb-a','DAC'],['usb-b','DAC']]
    expect(availableOutput('usb-b',devices.slice(0,1))).toBe('auto')
    expect(availableOutput('usb-b',devices)).toBe('usb-b')
    expect(availableOutput('auto',devices)).toBe('auto')
    expect(availableOutput(null,devices)).toBe('auto')
  })
  it('允许前后方向使用不同步长，损坏值回退十秒',()=>{
    expect(seekSeconds('5')).toBe(5)
    expect(seekSeconds('30')).toBe(30)
    for (const value of [null,'0','-5','15.1','Infinity','100']) {
      expect(seekSeconds(value)).toBe(10)
    }
  })
  it('保留旧版用户的仅本地设置，只有明确选择在线时才允许联网',()=>{
    const values=new Map([['subtitleDirectory','subtitles']])
    const storage={getItem:(key:string)=>values.get(key)??null}
    expect(subtitleDirectory(storage)).toBe('subtitles')
    values.set('subtitleScope','invalid')
    expect(subtitleDirectory(storage)).toBe('subtitles')
    values.set('subtitleScope','online')
    expect(subtitleDirectory(storage)).toBe('')
    values.set('subtitleScope','local')
    expect(subtitleDirectory(storage)).toBe('subtitles')
  })

  it('三种界面语言具有一致的设置项',()=>{
    for (const dictionary of Object.values(messages)) {
      expect(Object.keys(dictionary.settings).sort()).toEqual(Object.keys(messages.en.settings).sort())
    }
  })
})
