/** 将字节数按十进制缩放，与传输速度和磁盘容量的单位保持一致。 */
export function byteSize(bytes:number) {
  const units=['B','KB','MB','GB','TB']
  let value=bytes
  let index=0
  while (value>=1000 && index<units.length-1) {
    value/=1000
    index++
  }
  return (index===0?Math.round(value):value.toFixed(2))+' '+units[index]
}

/** 音视频包码率以比特计，不能用下载速度代替。 */
export function streamRate(bits:number|null) {
  if (!bits || bits<0) {
    return ''
  }
  return bits>=1_000_000?(bits/1_000_000).toFixed(2)+' Mbps':Math.round(bits/1000)+' Kbps'
}

/** 以缓存尾部时间戳的增量测预读倍速，跳转、时间轴回退及长时间未采样时不外推。 */
export function bufferRate(previous:BufferSample|undefined,current:BufferSample) {
  if (!previous || current.end===null || previous.end===null || current.serial!==previous.serial) {
    return
  }
  const elapsed=(current.time-previous.time)/1000
  if (elapsed<0.25 || elapsed>4 || current.end<previous.end) {
    return
  }
  return (current.end-previous.end)/elapsed
}

export interface BufferSample {
  end:number|null
  time:number
  serial:number
}
