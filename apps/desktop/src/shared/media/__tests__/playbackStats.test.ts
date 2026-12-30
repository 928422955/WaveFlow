import { describe, expect, it } from 'vitest'
import { bufferRate, byteSize, streamRate } from '../playbackStats'

describe('playback telemetry',()=>{
  it('keeps byte throughput distinct from packet bitrate',()=>{
    expect(byteSize(0)).toBe('0 B')
    expect(byteSize(5_580_000)).toBe('5.58 MB')
    expect(streamRate(5_580_000)).toBe('5.58 Mbps')
    expect(streamRate(448_000)).toBe('448 Kbps')
    expect(streamRate(null)).toBe('')
  })
  it('measures buffered media seconds without counting jumps or idle gaps',()=>{
    const sample={end:10,time:1000,serial:1}
    const next={...sample,end:13,time:1750}
    expect(bufferRate(sample,next)).toBe(4)
    expect(bufferRate(sample,{...next,end:10})).toBe(0)
    expect(bufferRate(undefined,next)).toBeUndefined()
    expect(bufferRate(sample,{...next,serial:2})).toBeUndefined()
    expect(bufferRate(sample,{...next,end:null})).toBeUndefined()
    expect(bufferRate(sample,{...next,end:9})).toBeUndefined()
    expect(bufferRate(sample,{...next,time:8000})).toBeUndefined()
  })
})
