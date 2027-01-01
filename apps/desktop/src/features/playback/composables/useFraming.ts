import { ref,watch } from 'vue'
import { dragFrame,frameSize,initialFrame,zoomFrame,type Frame } from '../model/framing'
import { serialValue } from '../model/playbackTools'
import { playbackRequest } from '../services/playback'
import type { PlaybackState } from './usePlaybackState'

export function useFraming(model:PlaybackState) {
  const {runtime,viewport,state,aspect,ready,playbackId,adjustmentFailed}=model
  const frame=ref(initialFrame())
  let confirmed=initialFrame()
  let start:{id:number;left:number;top:number;value:Frame}|undefined
  let moved=false
  let revision=0
  let writer=createWriter()

  function createWriter() {
    const session=runtime.generation
    return serialValue(async ({generation,value}:{generation:number;value:Frame})=>{
      if (session===runtime.generation && generation===playbackId.value && !runtime.closing) {
        await playbackRequest('control',{generation,action:{type:'framing',value}})
        if (generation===playbackId.value && session===runtime.generation) {
          confirmed=value
        }
      }
    })
  }

  function reset(sameCut:boolean) {
    ++revision
    start=undefined
    moved=false
    if (!sameCut) {
      frame.value=initialFrame()
    }
    confirmed=initialFrame()
    writer=createWriter()
  }

  function update(value:Frame) {
    if (!ready.value || !playbackId.value || runtime.closing) {
      return
    }
    const request=++revision
    frame.value=value
    void writer.set({generation:playbackId.value,value}).then(()=>{
      if (request===revision) {
        adjustmentFailed.value=false
      }
    }).catch(()=>{
      if (request===revision) {
        frame.value=confirmed
        adjustmentFailed.value=true
      }
    })
  }

  function size(rect:DOMRect) {
    return frameSize(rect.width,rect.height,state.value?.width||rect.width,state.value?.height||rect.height,
      frame.value,aspect.value,state.value?.sourceRotation)
  }

  function zoom(value:number,event?:WheelEvent) {
    if (!viewport.value) {
      return
    }
    const rect=viewport.value.getBoundingClientRect()
    update(zoomFrame(frame.value,value,event?event.clientX-rect.left-rect.width/2:0,
      event?event.clientY-rect.top-rect.height/2:0,size(rect)))
  }

  function constrainFrame(rect:DOMRect) {
    const current=frame.value
    if (!ready.value || (!current.panX && !current.panY) || !rect.width || !rect.height) {
      return
    }
    const clamped=dragFrame(current,0,0,size(rect))
    if (clamped.panX!==current.panX || clamped.panY!==current.panY) {
      update(clamped)
    }
  }

  function begin(event:PointerEvent) {
    moved=false
    if (frame.value.zoom>1 && event.button===0 && viewport.value && !runtime.dismissOnly && !model.panel.value && !model.contextOpen.value) {
      start={id:event.pointerId,left:event.clientX,top:event.clientY,value:frame.value}
      viewport.value.setPointerCapture(event.pointerId)
    }
  }

  function move(event:PointerEvent) {
    if (!start || start.id!==event.pointerId || !viewport.value) {
      return
    }
    const deltaX=event.clientX-start.left
    const deltaY=event.clientY-start.top
    if (!moved && Math.hypot(deltaX,deltaY)<4) {
      return
    }
    moved=true
    window.clearTimeout(runtime.clickTimer)
    update(dragFrame(start.value,deltaX,deltaY,size(viewport.value.getBoundingClientRect())))
  }

  function finish(event:PointerEvent) {
    if (start?.id===event.pointerId) {
      start=undefined
    }
  }

  function wheel(event:WheelEvent) {
    if (event.deltaY) {
      zoom(frame.value.zoom*Math.pow(1.1,-Math.sign(event.deltaY)),event)
    }
  }

  watch(ready,loaded=>{
    const current=frame.value
    if (loaded && (current.zoom!==1 || current.rotate || current.cropX || current.cropY)) {
      update(current)
    }
  })
  watch(aspect,()=>{
    if (frame.value.panX || frame.value.panY) {
      update({...frame.value,panX:0,panY:0})
    }
  })
  return {frame,update,zoom,wheel,reset,begin,move,finish,constrainFrame,moved:()=>moved}
}
