import type { Snapshot } from '@/shared/media/domain'

export interface PlaybackPoint {
  position:number
  paused:boolean
}

/** 断流期间的时间轴只保存用户意图，独立于已确认的播放断点。 */
export class RecoveryTimeline {
  /** 时长沿用最后一次成功打开的版本，重连后再按实际时长裁剪。 */
  constructor(readonly duration:number,public position:number,private changedAt:number,public paused=false) {}

  /** 松手后才更新时间戳，取消预览不参与多设备冲突判断。 */
  seek(position:number,now:number) {
    if (Number.isFinite(position)) {
      this.position=Math.min(this.duration,Math.max(0,position))
      this.changedAt=now
    }
  }

  /** 更晚的远端操作才覆盖本机落点，零秒也是有效目标。 */
  resolve(remote:number,updated?:number) {
    return updated!==undefined && updated>this.changedAt && Number.isFinite(remote) && remote>=0?remote:this.position
  }
}

/** 只对已确认的远程播放恢复；正常片尾、未播放的文件和本机坏文件不重开。 */
export class StreamRecovery {
  point?:PlaybackPoint
  private attempts=0
  private bufferingSince?:number
  private stableSince?:number

  /** 失败快照不能覆盖断点；长暂停不触发超时，连续稳定播放后才重置次数。 */
  observe(snap:Pick<Snapshot,'loaded'|'network'|'failed'|'ended'|'duration'|'position'|'paused'|'seeking'|'buffering'>,now:number,confirmedSeek=false) {
    if (!snap.network || !this.point && !snap.loaded) {
      return false
    }
    const interrupted=snap.ended && snap.position+3<snap.duration
    if (snap.loaded && !snap.failed && !snap.seeking && (snap.buffering || interrupted) &&
      snap.position>(this.point?.position??0) && snap.position<snap.duration) {
      this.point={position:snap.position,paused:this.point?.paused??snap.paused}
    }
    if (snap.failed || snap.ended) {
      this.stableSince=undefined
      return !!this.point && (snap.failed || interrupted)
    }
    if (snap.buffering && !snap.paused) {
      this.bufferingSince??=now
      this.stableSince=undefined
      return !!this.point && now-this.bufferingSince>=15000
    }
    this.bufferingSince=undefined
    if (!snap.loaded || snap.seeking || snap.buffering || !(snap.duration>0 && (snap.position>0 || confirmedSeek && snap.position===0))) {
      this.stableSince=undefined
      return false
    }
    const previous=this.point
    this.point={position:snap.position,paused:snap.paused}
    if (snap.paused) {
      this.stableSince=undefined
      return false
    }
    if (previous && snap.position<=previous.position) {
      this.stableSince=now
      return false
    }
    this.stableSince??=now
    if (now-this.stableSince>=30000) {
      this.attempts=0
    }
    return false
  }

  /** 每次中断最多三次重连，超过上限保留断点供手动重试。 */
  next() {
    this.bufferingSince=undefined
    this.stableSince=undefined
    return [500,1500,4000][this.attempts++]
  }
}
