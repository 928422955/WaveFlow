import { effectScope, ref } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import type { Snapshot } from '@/shared/media/domain'
import { usePlaybackQuality } from '../composables/usePlaybackQuality'
import type { PlaybackState } from '../composables/usePlaybackState'
import { QualityMonitor } from '../model/autoQuality'
import { playbackRequest } from '../services/playback'

vi.mock('../services/playback',()=>({playbackRequest:vi.fn()}))

const low={resolution:'360p',bitrate:600000}
const medium={resolution:'480p',bitrate:1500000}

/** 用连续的健康采样触发真实回升策略，只模拟播放快照和原生协商边界。 */
function recovery() {
  const primary={path:'primary.srt',name:'primary'}
  const secondary={path:'secondary.srt',name:'secondary'}
  const files=new Map([[3,primary],[8,secondary]])
  const storage=new Map([['assrt',JSON.stringify(primary)],['secondaryFile',JSON.stringify(secondary)]])
  vi.stubGlobal('localStorage',{getItem:(key:string)=>storage.get(key)??null})
  vi.stubGlobal('screen',{width:1920,height:1080})
  vi.stubGlobal('window',{devicePixelRatio:1})
  const snapshot={
    loaded:true,position:120,duration:900,paused:false,subEnabled:false,
    tracks:[{id:3,external:true,selected:true,calibrated:true},{id:8,external:true}],
    secondarySubtitle:8,cache:12,speed:1,decoderDropped:0,width:640,height:360,
    signal:{bytesPerSecond:1500000}
  } as Snapshot
  const model={
    runtime:{qualityMonitor:new QualityMonitor(),nextQualitySample:0},
    panel:ref(),state:ref(snapshot),ready:ref(true),automaticQuality:ref(true),
    matching:ref(false),applying:ref(false),scrubbing:ref(),seekClock:ref({}),
    selectedSub:ref(3),primarySubtitle:ref(snapshot.tracks[0]),mountedSubs:ref({}),externalSubs:files,
    progressKey:(field:string)=>field,playbackId:ref(42),version:ref('cut-A'),
    qualityStatus:ref('ready'),renditions:ref([low,medium]),rendition:ref(low),
    currentPosition:ref(120),stereo:ref(true),sdr:ref(true)
  } as unknown as PlaybackState
  const start=vi.fn().mockResolvedValue(undefined)
  const scope=effectScope()
  const controls=scope.run(()=>usePlaybackQuality(model,{start,remember:vi.fn()}))!
  /** 同一条时间线只采样一次完整恢复窗口。 */
  function sample() {
    for (let second=0;second<15;second++) {
      controls.monitorQuality(snapshot,second*1000)
    }
    scope.stop()
  }
  return {model,storage,start,sample}
}

afterEach(()=>{
  vi.unstubAllGlobals()
  vi.resetAllMocks()
})

it('可恢复的校准双字幕允许自动回升，沿用原剪辑、时钟和隐藏状态',async()=>{
  const {start,sample}=recovery()
  sample()
  await Promise.resolve()
  expect(playbackRequest).toHaveBeenCalledWith('prepare_quality',expect.objectContaining({generation:42,quality:medium,automatic:true}))
  expect(start).toHaveBeenCalledExactlyOnceWith('cut-A',expect.objectContaining({position:120,paused:false,subHidden:true}),medium)
})

it('副轨缺失不重开，协商期间换集也不能切回上集',async()=>{
  const missing=recovery()
  missing.storage.delete('secondaryFile')
  missing.sample()
  expect(playbackRequest).not.toHaveBeenCalled()
  const late=recovery()
  late.sample()
  expect(playbackRequest).toHaveBeenCalledTimes(1)
  late.model.playbackId.value=43
  await Promise.resolve()
  expect(late.start).not.toHaveBeenCalled()
})
