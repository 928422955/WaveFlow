import { expect,it } from 'vitest'
import { effectiveRoute } from '../model/liveEffects'
import { outputKey } from '@/shared/media/audioRoute'
import { presets } from '@/shared/media/equalizer'

it('auditions EQ without changing device preferences or replacing a custom curve',()=>{
  const target='wasapi/TV'
  const custom=[1,2,3,4,0,0,0,0,0,1]
  const stored=new Map([[outputKey(target,'eq'),JSON.stringify(custom)],[outputKey(target,'mode'),'bitstream']])
  const read=(key:string)=>stored.get(key)??null
  const options={preset:'cinema',gain:true,bypass:false}
  expect(effectiveRoute(target,read,'',options)).toMatchObject({eq:presets.cinema,replayGain:true,mode:'shared'})
  expect(effectiveRoute(target,read,'',{...options,bypass:true})).toMatchObject({eq:presets.flat,mode:'bitstream',replayGain:false})
  expect(effectiveRoute(target,read,'')).toMatchObject({eq:custom,replayGain:false})
})
