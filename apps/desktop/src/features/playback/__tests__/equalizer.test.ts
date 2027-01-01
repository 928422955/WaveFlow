import { expect, it } from 'vitest'
import { audioRoute, outputKey } from '@/shared/media/audioRoute'
import { equalizerBands, presets } from '@/shared/media/equalizer'

it('isolates processing by endpoint without losing the preferred mode',()=>{
  const device='wasapi/tv'
  const saved=new Map([[outputKey(device,'mode'),'bitstream']])
  const read=(key:string)=>saved.get(key)??null
  saved.set(outputKey(device,'eq'),JSON.stringify(presets.cinema))
  expect(audioRoute(device,read,'').mode).toBe('shared')
  expect(audioRoute('auto',read,'').eq).toEqual(presets.flat)
  saved.delete(outputKey(device,'eq'))
  expect(audioRoute(device,read,'').mode).toBe('bitstream')
  saved.set(outputKey(device,'replayGain'),'true')
  expect(audioRoute(device,read,'')).toMatchObject({mode:'shared',replayGain:true})
})

it('rejects partial, out-of-range and non-integer curves',()=>{
  for (const raw of ['{','[3]',JSON.stringify(Array(10).fill(13)),JSON.stringify(Array(10).fill(0.5))]) {
    expect(equalizerBands(raw)).toEqual(presets.flat)
  }
})
