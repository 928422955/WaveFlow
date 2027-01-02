export function posterDestination(key:string,current:number,total:number,columns:number) {
  if (current<0 || current>=total) {
    return
  }
  const step=Math.max(1,Math.floor(columns))
  switch (key) {
    case 'Home': return 0
    case 'End': return total-1
    case 'PageUp': return Math.max(0,current-step)
    case 'PageDown': return Math.min(total-1,current+step)
  }
}

/** 横排只铺设一段滚动区域；靠近边缘再平移，避免每滚一格都打断平滑滚动。 */
export function posterTrack(total:number,range:{start:number,end:number},previous:number) {
  const size=Math.max(128,range.end-range.start+64)
  const limit=Math.max(0,total-size)
  const keep=range.start>=previous+16 && range.end<=previous+size-16
  const start=Math.min(limit,Math.max(0,keep?previous:range.start-Math.floor((size-range.end+range.start)/2)))
  return {start,end:Math.min(total,start+size)}
}

/** 横排按实际卡片步长定位；左右各预留四张，超宽窗口至少覆盖整个视口。 */
export function posterWindow(total:number,left:number,width:number,stride:number) {
  const visible=stride>0?Math.ceil(width/stride):0
  const size=Math.max(24,visible+8)
  const first=stride>0?Math.floor(left/stride):0
  const start=Math.max(0,Math.min(first-4,total-size))
  return {start,end:Math.min(start+size,total)}
}
