import { invoke } from '@tauri-apps/api/core'
import { beforeEach, expect, it, vi } from 'vitest'
import { useXunleiSearch } from '../composables/useXunleiSearch'
import { aggregateSubtitles, type SubtitleHit } from '../model/subtitleSearch'

vi.mock('@tauri-apps/api/core',()=>({invoke:vi.fn()}))
const command=vi.mocked(invoke)
const copy={id:1,name:'Harbour.ass',language:'zh',release:''}
const usable={...copy,id:2}
beforeEach(()=>command.mockReset())

it('首批立即发布，预检完成前保持等待，正文确认损坏后重新选中同名副本',async()=>{
  let finish!:(value:unknown)=>void
  const updates:SubtitleHit[][]=[]
  const search=useXunleiSearch(3,(_,entries)=>updates.push(entries))
  command.mockResolvedValueOnce(['Harbour',[copy],true])
    .mockReturnValueOnce(new Promise(resolve=>{finish=resolve}))
  const pending=search.search('Harbour')
  await Promise.resolve()
  expect(updates[0]?.map(hit=>hit.id)).toEqual([1])
  expect(command).toHaveBeenLastCalledWith('checked_subtitles',{generation:3,request:search.request.value,inspect:true})
  finish([1,[copy,usable]])
  await pending
  expect(aggregateSubtitles(updates[1]).map(hit=>hit.id)).toEqual([1])
  command.mockResolvedValueOnce([2,[usable]])
  await search.refresh()
  expect(aggregateSubtitles(updates[2]).map(hit=>hit.id)).toEqual([2])
  expect(updates[2][0].provider).toBe('xunlei')
})

it('改词和关闭取消旧检查，迟到的结果不能覆盖正在显示的影片',async()=>{
  const publish=vi.fn()
  const search=useXunleiSearch(4,publish)
  let finish!:(value:unknown)=>void
  command.mockResolvedValueOnce(['first',[],true])
    .mockReturnValueOnce(new Promise(resolve=>{finish=resolve}))
    .mockResolvedValueOnce(undefined)
    .mockResolvedValueOnce(['second',[usable],false])
    .mockResolvedValueOnce(undefined)
  const pending=search.search('first')
  await Promise.resolve()
  const request=search.request.value
  await search.search('second')
  expect(command).toHaveBeenCalledWith('cancel_subtitle_search',{generation:4,request})
  search.cancel()
  finish([1,[copy]])
  await pending
  expect(publish.mock.calls.map(([title])=>title)).toEqual(['first','second'])
  expect(search.request.value).toBeUndefined()
})

it('预览剔除后的新快照不能被迟到的预检快照覆盖',async()=>{
  const publish=vi.fn()
  const search=useXunleiSearch(5,publish)
  let finish!:(value:unknown)=>void
  command.mockResolvedValueOnce(['first',[copy],true])
    .mockReturnValueOnce(new Promise(resolve=>{finish=resolve}))
    .mockResolvedValueOnce([2,[usable]])
  const pending=search.search('first')
  await Promise.resolve()
  await search.refresh()
  finish([1,[copy,usable]])
  await pending
  expect(publish.mock.calls.at(-1)?.[1]).toEqual([{...usable,provider:'xunlei'}])
})
