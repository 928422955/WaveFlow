import { effectScope, ref } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import type { Snapshot } from '@/shared/media/domain'
import { usePlaybackQuality } from '../composables/usePlaybackQuality'
import type { PlaybackState } from '../composables/usePlaybackState'
import { playbackRequest } from '../services/playback'

vi.mock('../services/playback',()=>({playbackRequest:vi.fn()}))

const low={resolution:'360p',bitrate:600000}
const medium={resolution:'480p',bitrate:1500000}

function player() {
  const snapshot={
    loaded:true,position:120,duration:900,paused:false,subEnabled:false,
    tracks:[{id:3,external:true,selected:true,calibrated:true},{id:8,external:true}],
    secondarySubtitle:8,cache:12,speed:1,decoderDropped:0,width:640,height:360,
    signal:{bytesPerSecond:1500000}
  } as Snapshot
  const model={
    runtime:{},panel:ref(),state:ref(snapshot),ready:ref(true),
    scrubbing:ref(),seekClock:ref({}),playbackId:ref(42),version:ref('cut-A'),
    qualityStatus:ref('ready'),renditions:ref([low,medium]),rendition:ref(low),
    currentPosition:ref(120),stereo:ref(true),sdr:ref(true)
  } as unknown as PlaybackState
  const start=vi.fn().mockResolvedValue(undefined)
  const scope=effectScope()
  const controls=scope.run(()=>usePlaybackQuality(model,{start,remember:vi.fn()}))!
  return {model,start,scope,controls}
}

afterEach(()=>{
  vi.resetAllMocks()
})

it('弱网和旧版自动选项都不触发转码，手动切档沿用剪辑、时钟和双字幕隐藏状态',async()=>{
  const {model,start,scope,controls}=player()
  model.state.value!.buffering=true
  model.state.value!.cache=0
  controls.chooseQuality('auto')
  expect(playbackRequest).not.toHaveBeenCalled()
  expect(start).not.toHaveBeenCalled()
  controls.chooseQuality('480p:1500000')
  await Promise.resolve()
  expect(playbackRequest).toHaveBeenCalledExactlyOnceWith('prepare_quality',{generation:42,quality:medium,stereo:true,sdr:true})
  expect(start).toHaveBeenCalledExactlyOnceWith('cut-A',expect.objectContaining({position:120,paused:false,subHidden:true}),medium)
  scope.stop()
})

it('重复选择原画或不存在的档位不会重开，协商期间换集不能切回上集',async()=>{
  const {model,start,scope,controls}=player()
  model.rendition.value=undefined
  controls.chooseQuality('direct')
  controls.chooseQuality('360p:1')
  expect(playbackRequest).not.toHaveBeenCalled()
  expect(start).not.toHaveBeenCalled()
  controls.chooseQuality('360p:600000')
  expect(playbackRequest).toHaveBeenCalledTimes(1)
  model.playbackId.value=43
  await Promise.resolve()
  expect(start).not.toHaveBeenCalled()
  scope.stop()
})
