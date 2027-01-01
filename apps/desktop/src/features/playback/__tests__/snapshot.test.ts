import { expect, it } from 'vitest'
import type { Snapshot, Track } from '@/shared/media/domain'
import { mergeSnapshot, type SnapshotReply } from '../model/snapshot'

const track:Track={id:1,kind:'audio',title:'Main',lang:'zh',selected:true,forced:false}

function base():Snapshot {
  return {
    revision:4,
    loaded:true,
    position:10,
    cache:8,
    tracks:[track],
    sourceFps:24,
    signal:{fps:24} as Snapshot['signal'],
    cursor:[12,18]
  } as Snapshot
}

it('完整响应替换旧快照并保留修订号',()=>{
  const previous={...base(),position:99,staleOpening:true}
  const full:SnapshotReply={revision:5,loaded:true,position:1,tracks:[{...track,id:2}],cursor:null}
  const next=mergeSnapshot(previous,full)
  expect(next).toEqual(full)
  expect(next.revision).toBe(5)
  expect(next.staleOpening).toBeUndefined()
})

it('增量响应只覆盖变化字段并保持轨道引用稳定',()=>{
  const previous=base()
  const tracks=previous.tracks
  const next=mergeSnapshot(previous,{revision:5,baseRevision:4,position:10.5})
  expect(next.position).toBe(10.5)
  expect(next.cache).toBe(8)
  expect(next.tracks).toBe(tracks)
  expect(next.revision).toBe(5)
  expect(next.signal).toBe(previous.signal)
})

it('增量中的空值清除已消失的可选项但保留合法空值',()=>{
  const next=mergeSnapshot(base(),{
    revision:5,
    baseRevision:4,
    sourceFps:null,
    signal:null,
    cursor:null
  })
  expect(next.sourceFps).toBeUndefined()
  expect(next.signal).toBeUndefined()
  expect(next.cursor).toBeNull()
})
