export function initialFrame() {
  return {zoom:1,panX:0,panY:0,cropX:0,cropY:0,rotate:0}
}
export type Frame=ReturnType<typeof initialFrame>

export function frameSize(viewportWidth:number,viewportHeight:number,sourceWidth:number,sourceHeight:number,frame:Frame,aspect='fit',sourceRotation=0) {
  const override=({wide:16/9,classic:4/3,cinema:2.39} as Record<string,number>)[aspect]
  const source=(override || sourceWidth/sourceHeight)*(100-2*frame.cropX)/(100-2*frame.cropY)
  const ratio=(frame.rotate+sourceRotation)%180?1/source:source
  const height=(aspect==='fill'?Math.max:Math.min)(viewportWidth/ratio,viewportHeight)
  return {width:height*ratio,height,viewportWidth,viewportHeight}
}

type Size=ReturnType<typeof frameSize>
function clamp(value:number,span:number,viewport:number) {
  const limit=Math.max(0,(span-viewport)/(2*span))
  return limit?Math.min(limit,Math.max(-limit,value)):0
}
export function dragFrame(frame:Frame,deltaX:number,deltaY:number,size:Size):Frame {
  const width=frame.zoom*size.width
  const height=frame.zoom*size.height
  return {...frame,panX:clamp(frame.panX+deltaX/width,width,size.viewportWidth),
    panY:clamp(frame.panY+deltaY/height,height,size.viewportHeight)}
}
export function zoomFrame(frame:Frame,next:number,centerX:number,centerY:number,size:Size) {
  const zoom=Math.max(1,Math.min(4,next))
  if (zoom===1) {
    return {...frame,zoom,panX:0,panY:0}
  }
  const factor=1-zoom/frame.zoom
  return dragFrame({...frame,zoom},centerX*factor,centerY*factor,size)
}
