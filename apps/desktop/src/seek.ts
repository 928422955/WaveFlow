import type { Snapshot } from './domain'

/** 将命令完成和解码器时钟确认分开，跨代请求不参与确认。 */
export class SeekClock {
  serial=0
  target?:number
  private sentAt?:number

  /** 每次提交立即接管时间轴，包括定位到零。 */
  begin(position:number) {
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
    this.target=undefined
    this.sentAt=undefined
    ++this.serial
  }

  /** 仅接纳目标附近或正常向前播放的时钟；异常流超时后恢复真实位置。 */
  accept(serial:number,snap:Pick<Snapshot,'loaded'|'seeking'|'position'|'duration'|'paused'|'speed'|'ended'>,now:number) {
    if (serial!==this.serial) {
      return false
    }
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
    if (age<8000 && (!snap.loaded || snap.seeking || !(reached || atEnd))) {
      return false
    }
    this.reset()
    return true
  }
}
