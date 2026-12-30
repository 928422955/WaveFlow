/** 所有海报共用并发上限和字节预算，自选图片只参与调度，不缓存。 */
export function createArtworkLoader(limit=4,budget=32*1024*1024) {
  const waiting=new Map<()=>void,()=>boolean>()
  const cache=new Map<string,Blob>()
  const requests=new Map<string,Promise<Blob>>()
  let running=0
  let bytes=0

  /** 取消离屏的排队请求，不中断其他卡片共享的在途读取。 */
  function wait(signal:AbortSignal,visible:()=>boolean) {
    return new Promise<boolean>(resolve=>{
      /** 直接交接并发名额，避免新到的请求插队。 */
      function resume() {
        waiting.delete(resume)
        signal.removeEventListener('abort',cancel)
        resolve(true)
      }

      /** 离屏立即释放组件闭包，不等待网络响应。 */
      function cancel() {
        waiting.delete(resume)
        resolve(false)
      }

      waiting.set(resume,visible)
      signal.addEventListener('abort',cancel,{once:true})
    })
  }

  /** 按交接时的实际位置排序，同优先级保持先进先出。 */
  function nextRequest() {
    for (const [resume,visible] of waiting) {
      if (visible()) {
        return resume
      }
    }
    return waiting.keys().next().value
  }

  /** 磁盘只读和联网请求不混用失败结果，成功的图片可跨状态共享。 */
  function existing(token:string,request:string) {
    const blob=cache.get(token)
    if (!blob) {
      return requests.get(request)
    }
    cache.delete(token)
    cache.set(token,blob)
    return blob
  }

  /** 大于整个预算的单张图片只供当前卡片使用，不淘汰其他图片。 */
  function cacheArtwork(token:string,blob:Blob) {
    if (blob.size>budget || cache.has(token)) {
      return
    }
    while (bytes+blob.size>budget && cache.size) {
      const oldest=cache.keys().next().value!
      bytes-=cache.get(oldest)!.size
      cache.delete(oldest)
    }
    bytes+=blob.size
    cache.set(token,blob)
  }

  /** 排队结束时再次查缓存，避免重复解码同一张封面。 */
  return async function load(token:string|undefined,offline:boolean,signal:AbortSignal,read:()=>Promise<Blob>,visible:()=>boolean=()=>true) {
    if (signal.aborted) {
      return
    }
    const request=(offline?'local:':'online:')+token
    const hit=token && existing(token,request)
    if (hit) {
      return hit
    }
    if (running<limit) {
      running++
    } else {
      const reserved=await wait(signal,visible)
      if (!reserved) {
        return
      }
    }
    try {
      if (signal.aborted) {
        return
      }
      if (!token) {
        return await read()
      }
      const saved=existing(token,request)
      if (saved) {
        return saved
      }
      const task=read()
      requests.set(request,task)
      const blob=await task.finally(()=>requests.delete(request))
      cacheArtwork(token,blob)
      return blob
    } finally {
      const next=nextRequest()
      if (next) {
        next()
      } else {
        running--
      }
    }
  }
}
