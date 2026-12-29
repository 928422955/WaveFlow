export interface Quality {
  resolution:string
  bitrate:number
}

/** 只统一菜单文字，发给服务器的分辨率字段仍使用原值。 */
export function qualityName(entry:Quality) {
  const edge=shortEdge(entry.resolution)
  switch (edge) {
    case 4320: return '8K'
    case 2160: return '4K'
    default: return edge?edge+'p':entry.resolution
  }
}

/** 常用分辨率各留一档，优先不超过目标码率的最高档，其余留给自定义。 */
export function qualityRows(choices:Quality[],custom:boolean,current?:Quality) {
  const ordered=[...choices].sort((left,right)=>shortEdge(right.resolution)-shortEdge(left.resolution)||right.bitrate-left.bitrate)
  if (custom) {
    return ordered
  }
  const rows:Quality[]=[]
  for (const [edge,limit] of [[1080,6000000],[720,3000000],[540,2000000],[480,1500000],[360,600000]]) {
    const group=ordered.filter(entry=>shortEdge(entry.resolution)===edge)
    const picked=group.find(entry=>entry===current)??group.find(entry=>entry.bitrate<=limit)??group.at(-1)
    if (picked) {
      rows.push(picked)
    }
  }
  if (current && !rows.includes(current)) {
    rows.unshift(current)
  }
  return rows
}

/** 精确档位必须同时匹配服务端分辨率标识与码率。 */
export function profileId(entry:Quality) {
  return entry.resolution+':'+entry.bitrate
}

/** 按短边分辨率聚合码率档位，兼容“720”和“720p”等不同写法，组内按码率降序。 */
export function qualityGroups(choices:Quality[]) {
  const groups=new Map<number,{edge:number,resolution:string,label:string,entries:Quality[]}>()
  for (const entry of choices) {
    const edge=shortEdge(entry.resolution)
    const existing=groups.get(edge)
    if (existing) {
      existing.entries.push(entry)
      continue
    }
    groups.set(edge,{edge,resolution:entry.resolution,label:qualityName(entry),entries:[entry]})
  }
  return [...groups.values()]
    .map(group=>({...group,entries:[...group.entries].sort((left,right)=>right.bitrate-left.bitrate)}))
    .sort((left,right)=>right.edge-left.edge)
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
  transcoding?:boolean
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
  private ceiling=Infinity
  private healthy=0
  private samples=0
  private budget=Infinity

  /** 菜单、暂停或手动定位造成的采样间断不能计入连续恢复时间。 */
  private resetRecovery() {
    this.healthy=0
    this.samples=0
    this.budget=Infinity
  }

  /** 仅在转码时逐档回升，缓存读满后的空闲不算慢速，也不能作为带宽证据。 */
  private recover(now:number,profiles:Quality[],sample:QualitySample,throughput:number) {
    if (!sample.transcoding || sample.cache<6 || sample.currentRate<=0 ||
        this.network || this.decoder || (throughput>0 && throughput<sample.currentRate*1.25)) {
      this.resetRecovery()
      return
    }
    this.healthy++
    if (throughput>0) {
      this.samples++
      this.budget=Math.min(this.budget,throughput*0.7)
    }
    if (this.healthy<15) {
      return
    }
    const limit=Math.min(this.ceiling,sample.display)
    const next=this.samples>=3?profiles.filter(profile=>{
      const height=shortEdge(profile.resolution)
      return height>0 && height<=limit && height>=Math.min(sample.edge,limit) &&
        profile.bitrate>sample.currentRate && profile.bitrate<=this.budget
    }).sort((left,right)=>left.bitrate-right.bitrate)[0]:undefined
    this.resetRecovery()
    if (next) {
      this.cooldown=now+3000
    }
    return next
  }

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
      this.resetRecovery()
    }
    this.previous={time:now,dropped:sample.decoderDropped}
    const throughput=sample.bytesPerSecond*8/Math.max(0.1,sample.speed)
    const slow=sample.cache<1.5 && throughput>0 && throughput<sample.currentRate
    const dropping=prior && sample.decoderDropped-prior.dropped>=elapsed*0.004
    this.network=sample.buffering || slow?this.network+1:0
    this.decoder=dropping?this.decoder+1:0
    if (this.network<3 && this.decoder<3) {
      return this.recover(now,profiles,sample,throughput)
    }
    this.resetRecovery()
    if (this.decoder>=3) {
      this.ceiling=Math.min(this.ceiling,sample.edge-1)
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
