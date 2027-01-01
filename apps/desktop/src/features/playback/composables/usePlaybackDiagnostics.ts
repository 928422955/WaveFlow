import { ref, type Ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { clock, trackLanguage, type Snapshot } from '@/shared/media/domain'
import { bufferRate, byteSize, streamRate, type BufferSample } from '@/shared/media/playbackStats'

/** 隔离原生 OSD 的采样与排版，重置或定位之后不沿用旧的速率样本。 */
export function usePlaybackDiagnostics(names:Ref<Intl.DisplayNames>,seekSerial:()=>number) {
  const {t}=useI18n()
  const detailed=ref(false)
  let lastDiagnostic=0
  let lastBuffer:BufferSample|undefined

  /** 统计面板不需要每次播放轮询都读取完整信号。 */
  function diagnosticsDue() {
    return performance.now()-lastDiagnostic>=750
  }

  /** 窗口或显示模式切换后立即重新采样。 */
  function resetDiagnostics() {
    lastDiagnostic=-Infinity
    lastBuffer=undefined
  }

  /** 不将未报告的色阶猜成全范围，保留播放器实际反馈。 */
  function colorRange(levels?:string) {
    switch (levels) {
      case 'full': return t('rangeFull')
      case 'limited': return t('rangeLimited')
      default: return ''
    }
  }

  /** 只在查看信息时格式化原生 OSD；分开显示源帧率、解码估计值和显示器刷新率。 */
  function diagnosticRows(snap:Snapshot,signal:NonNullable<Snapshot['signal']>) {
    lastDiagnostic=performance.now()
    const rows:[string,string][]=[]
    const sample={time:lastDiagnostic,end:snap.seeking?null:signal.cacheEnd,serial:seekSerial()}
    const rate=bufferRate(lastBuffer,sample)
    lastBuffer=sample
    const audioTrack=snap.tracks.find(track=>track.kind==='audio' && track.selected)
    const speedLabel=signal.network?'fetchRate':'readRate'
    const speed=signal.bytesPerSecond===null?'':byteSize(signal.bytesPerSecond)+'/s'
    const buffered=signal.cacheSeconds===null?'':signal.cacheSeconds.toFixed(1)+' s'
    const fill=rate===undefined?'':rate.toFixed(1)+'×'
    if (!detailed.value) {
      const frameRate=signal.fps?Number(signal.fps.toFixed(3))+' fps':''
      const mapped=signal.dynamicRange && ['srgb','bt.1886','gamma2.2'].includes(signal.targetTransfer)
      const range=mapped?signal.dynamicRange+' → SDR':signal.dynamicRange
      const primary=[snap.width+' × '+snap.height,frameRate,snap.codec.toUpperCase(),range].filter(Boolean).join('  ·  ')
      const sound=[audioTrack?.codec?.toUpperCase(),signal.speakers,signal.sampleRate && signal.sampleRate/1000+' kHz'].filter(Boolean).join('  ·  ')
      const timing=[snap.decoder==='no'?t('soft'):snap.decoder,t('frameLoss')+' '+(snap.decoderDropped+snap.dropped),
        snap.avsync===null?'':'A/V '+Math.round(snap.avsync*1000)+' ms'].filter(Boolean).join('  ·  ')
      const transferLine=signal.network?[speed && t(speedLabel)+' '+speed,buffered && t('buffer')+' '+buffered,fill].filter(Boolean).join('  ·  '):''
      return [primary,sound,timing,transferLine].filter(Boolean).map((line):[string,string]=>['',line])
    }
    /** 略去无有效数据的诊断行，避免占用画面。 */
    const add=(key:string,...fields:(string|number|null|undefined)[])=>{
      const value=fields.filter(Boolean).join(' · ')
      if (value) {
        rows.push([t(key),value])
      }
    }
    rows.push([t('stats'),''])
    add('playMode',t(signal.transcoding?'transcoding':'directQuality'),signal.container.toUpperCase(),signal.fileSize && byteSize(signal.fileSize))
    add(speedLabel,speed)
    if (signal.network || signal.cacheEnd!==null) {
      add('bufferSpeed',fill)
      const usage=signal.forwardBytes!=null && signal.bufferBytes?
        Math.round(signal.forwardBytes/1048576)+' / '+Math.round(signal.bufferBytes/1048576)+' MiB':''
      add('buffer',buffered,usage,signal.cacheEnd!==null && signal.cacheEnd>=0?clock(signal.cacheEnd):'')
      if (signal.network && signal.stalls!=null) {
        add('stallCount',String(signal.stalls))
      }
    }
    if (signal.startup?.frameMs!=null) {
      const startup=signal.startup
      add('frameReady',startup.frameMs+' ms',startup.firstByteMs!=null?'TTFB '+startup.firstByteMs+' ms':'')
    }
    rows.push([t('video'),''])
    add('resolution',snap.width+' × '+snap.height,snap.codec.toUpperCase())
    add('bitrate',streamRate(signal.videoBitrate))
    add('rate',signal.fps && Number(signal.fps.toFixed(3))+' fps',signal.displayHz && signal.displayHz.toFixed(2)+' Hz')
    add('fpsEstimate',signal.estimatedFps && signal.estimatedFps.toFixed(2)+' fps')
    add('signal',signal.dynamicRange,signal.primaries,signal.transfer,signal.pixelFormat,colorRange(signal.inputLevels))
    const display=signal.displayHdr==null?'':signal.displayHdr?'Windows HDR':'Windows SDR'
    add('targetColor',signal.targetPrimaries,signal.sdrShader?'sRGB':signal.targetTransfer,colorRange(signal.outputLevels),display)
    add('decode',snap.decoder==='no'?t('soft'):snap.decoder,snap.renderer,signal.deinterlacing?t('deinterlace'):'')
    if (signal.deband || signal.upscaler==='ewa_lanczossharp') {
      add('pictureProcessing',signal.deband?t('reduceBanding'):'',signal.upscaler==='ewa_lanczossharp'?'EWA LanczosSharp':'')
    }
    add('frameLoss',snap.decoderDropped+' / '+snap.dropped)
    if (signal.sharpen || signal.shaderCount || signal.shaderFailed) {
      add('shaders',signal.sharpen?t('sharpness')+' '+signal.sharpen+'%':'',signal.shaderFailed?t('shaderStopped'):signal.shaderCount?'GLSL × '+signal.shaderCount:'')
    }
    if (audioTrack) {
      rows.push([t('audio'),''])
      add('audioInput',audioTrack.codec?.toUpperCase(),signal.audioChannels,signal.audioRate && signal.audioRate/1000+' kHz')
      add('bitrate',streamRate(signal.audioBitrate))
      add('output',signal.audioOutput,signal.outputFormat?.startsWith('spdif-')?signal.outputFormat:signal.speakers,signal.sampleRate && signal.sampleRate/1000+' kHz',signal.nightMode?t('nightMode'):'')
      add('sync',snap.avsync===null?'—':Math.round(snap.avsync*1000)+' ms')
    }
    for (const track of snap.tracks.filter(entry=>entry.kind==='sub' && entry.selected)) {
      add('subtitle',track.codec,trackLanguage(track,names.value))
    }
    return rows
  }

  return {detailed,diagnosticsDue,resetDiagnostics,diagnosticRows}
}
