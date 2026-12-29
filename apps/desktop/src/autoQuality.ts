export interface Quality {
  resolution:string
  bitrate:number
}

/** 菜单优先显示短码率，同分辨率舍入后重名时改用精确的 kbps 区分。 */
export function qualityRate(entry:Quality,options:Quality[]=[]) {
  const hundredths=Math.round(entry.bitrate/10_000)
  if (entry.bitrate<1_000_000 || options.some(other=>other.resolution===entry.resolution &&
      other.bitrate!==entry.bitrate && Math.round(other.bitrate/10_000)===hundredths)) {
    return entry.bitrate/1000+' kbps'
  }
  return hundredths/100+' Mbps'
}

export interface QualitySample {
  cache:number
  buffering:boolean
  bytesPerSecond:number
  currentRate:number
  edge:number
  display:number
  speed:number
  decoderDropped:number
}

/** 只解释服务端提供的短边标识，不从文件标题推断档位。 */
function shortEdge(label:string) {
  switch (label.toLowerCase()) {
    case '4k': return 2160
    case '8k': return 4320
    default: return Number(label.replace(/p$/i,''))
  }
}

export class QualityMonitor {
  private previous?:{time:number,dropped:number}
  private network=0
  private decoder=0
  private cooldown=0

  /** 每秒采样；仅在连续三次带宽不足或解码掉帧时降档，避免短时波动导致反复重开。 */
  next(now:number,profiles:Quality[],sample:QualitySample) {
    if (now<this.cooldown) {
      return
    }
    const prior=this.previous
    const elapsed=prior?now-prior.time:Infinity
    if (elapsed<900) {
      return
    }
    if (elapsed>2000) {
      this.network=0
      this.decoder=0
    }
    this.previous={time:now,dropped:sample.decoderDropped}
    const throughput=sample.bytesPerSecond*8/Math.max(0.1,sample.speed)
    const slow=sample.cache<1.5 && throughput>0 && throughput<sample.currentRate
    const dropping=prior && sample.decoderDropped-prior.dropped>=elapsed*0.004
    this.network=sample.buffering || slow?this.network+1:0
    this.decoder=dropping?this.decoder+1:0
    if (this.network<3 && this.decoder<3) {
      return
    }
    const edge=Math.min(sample.display,sample.edge-(this.decoder>=3?1:0))
    const eligible=profiles.filter(profile=>{
      const height=shortEdge(profile.resolution)
      return height>0 && height<=edge && profile.bitrate>0 &&
        (sample.currentRate>0?profile.bitrate<sample.currentRate:height<sample.edge)
    }).sort((left,right)=>left.bitrate-right.bitrate)
    const budget=this.network>=3?throughput*0.8:Infinity
    const target=eligible.filter(profile=>profile.bitrate<=budget).at(-1)??eligible[0]
    if (target) {
      this.cooldown=now+30000
    }
    return target
  }
}
