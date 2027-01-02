import type { Snapshot } from '@/shared/media/domain'

/** 将命令完成和解码器时钟确认分开，跨代请求不参与确认。 */
export class SeekClock {
  serial=0
  target?:number
  private sentAt?:number
  private pendingOrigin?:number
  origin?:number

  /** 每次提交立即接管时间轴，包括定位到零。 */
  begin(position:number,from?:number,kind?:'timeline'|'point') {
    const reversible=from!==undefined && (kind==='point' || (kind==='timeline' && Math.abs(position-from)>=30))
    this.pendingOrigin=reversible?this.pendingOrigin??this.origin??from:undefined
    this.origin=undefined
    this.target=position
    this.sentAt=undefined
    return ++this.serial
  }

  /** 使发送期间已发出的轮询失效。 */
  sent(serial:number,now:number) {
    if (serial===this.serial) {
      this.sentAt=now
      ++this.serial
    }
  }

  /** 切片与失败时释放预览，拒绝旧命令。 */
  reset() {
    this.origin=undefined
    this.pendingOrigin=undefined
    this.target=undefined
    this.sentAt=undefined
    ++this.serial
  }

  /** 停止时由内核提供稳定时钟；即使界面尚未轮询，也只接纳已发送且确实到达的目标。 */
  confirmExit(snap:Pick<Snapshot,'position'|'duration'|'paused'|'speed'|'ended'>,now:number) {
    if (this.target===undefined) {
      return true
    }
    if (this.sentAt===undefined) {
      return false
    }
    const age=now-this.sentAt
    const delta=snap.position-this.target
    const reached=delta>=-0.12 && delta<=0.12+(snap.paused?0:age*snap.speed/1000)
    const atEnd=snap.ended && this.target>=snap.duration-0.12
    if (!reached && !atEnd) {
      return false
    }
    const origin=this.pendingOrigin
    this.reset()
    this.origin=origin
    return true
  }

  needsRecovery(now:number) {
    return this.sentAt!==undefined && now-this.sentAt>=15000
  }

  accept(serial:number,snap:Pick<Snapshot,'loaded'|'seeking'|'position'|'duration'|'paused'|'speed'|'ended'|'network'> & {buffering?:boolean},now:number) {
    if (serial!==this.serial) {
      return false
    }
    if (this.target===undefined) {
      return true
    }
    if (!snap.network && this.sentAt!==undefined && now-this.sentAt>=8000) {
      this.reset()
      return true
    }
    return snap.loaded && !snap.seeking && !snap.buffering && this.confirmExit(snap,now)
  }
}
