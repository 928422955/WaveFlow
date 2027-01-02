import { assert, by, checks } from './runtime.mjs'

export async function watchTimeline(name) {
  await by('seek').evaluate(input=>{
    const trace={peak:input.valueAsNumber,drop:0,frames:0}
    const sample=()=>{
      const current=input.valueAsNumber
      trace.peak=Math.max(trace.peak,current)
      trace.drop=Math.max(trace.drop,trace.peak-current)
      trace.frames++
      trace.frame=requestAnimationFrame(sample)
    }
    input.timelineTrace=trace
    sample()
  })
  return async()=>{
    const trace=await by('seek').evaluate(input=>{
      cancelAnimationFrame(input.timelineTrace.frame)
      const result=input.timelineTrace
      delete input.timelineTrace
      return result
    })
    checks.push({name,frames:trace.frames,peak:trace.peak,rewindMs:Math.round(1000*trace.drop)})
    assert(trace.frames>1 && trace.peak>0 && trace.drop<=0.15,name+': '+JSON.stringify(trace))
    return trace.peak
  }
}
