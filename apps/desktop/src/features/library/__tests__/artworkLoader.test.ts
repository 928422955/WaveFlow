import { expect, it, vi } from 'vitest'
import { createArtworkLoader } from '../model/artworkLoader'

/** 可控的首个请求，用于模拟快速滚动和离线转联网。 */
function heldImage() {
  let release!:(image:Blob)=>void
  const task=new Promise<Blob>(resolve=>{release=resolve})
  return {task,release}
}

it('滚动离屏立即撤销等待项，不等前一张海报返回，重复封面只读一次',async()=>{
  const load=createArtworkLoader(1,32)
  const first=heldImage()
  const read=vi.fn(()=>first.task)
  const visible=new AbortController()
  const start=load('first',false,visible.signal,read)
  const shared=load('first',false,visible.signal,read)
  const skipped=vi.fn(async()=>new Blob(['skipped']))
  const previous=new AbortController()
  const stale=Array.from({length:200},(_,index)=>{
    const controller=new AbortController()
    const result=load(String(index),false,controller.signal,skipped)
    controller.abort()
    return result
  })
  expect((await Promise.all(stale)).every(value=>value===undefined)).toBe(true)
  const next=load('next',false,previous.signal,skipped)
  expect(skipped).not.toHaveBeenCalled()
  first.release(new Blob(['first']))
  const [original,copy]=await Promise.all([start,shared])
  expect(copy).toBe(original)
  expect(read).toHaveBeenCalledTimes(1)
  expect((await next)?.size).toBe(7)
  expect(skipped).toHaveBeenCalledTimes(1)
})

it('离线未命中不吞掉联网请求，超出预算的单张图片不挤掉小图',async()=>{
  const load=createArtworkLoader(2,4)
  const signal=new AbortController().signal
  const offline=load('same',true,signal,async()=>{throw new Error('offline')})
  const read=vi.fn(async()=>new Blob(['ok']))
  const online=load('same',false,signal,read)
  await expect(offline).rejects.toThrow('offline')
  const saved=await online
  expect(saved?.size).toBe(2)
  const large=vi.fn(async()=>new Blob(['large']))
  await load('large',false,signal,large)
  await load('large',false,signal,large)
  expect(large).toHaveBeenCalledTimes(2)
  expect(await load('same',true,signal,read)).toBe(saved)
  expect(read).toHaveBeenCalledTimes(1)
})

it('自选图跳过缓存；前一个请求失败后仍能继续调度',async()=>{
  const load=createArtworkLoader(1,8)
  const signal=new AbortController().signal
  const read=vi.fn(async()=>new Blob(['a']))
  const failed=load(undefined,false,signal,async()=>{throw new Error('missing')})
  const second=load(undefined,false,signal,read)
  await expect(failed).rejects.toThrow('missing')
  await second
  await load(undefined,false,signal,read)
  expect(read).toHaveBeenCalledTimes(2)
})

it('快速切源时，首屏图片先于预读图片；排队期间滚入视口也能提优先级',async()=>{
  const load=createArtworkLoader(1,32)
  const first=heldImage()
  const signal=new AbortController().signal
  const started=load('first',false,signal,()=>first.task)
  const order:string[]=[]
  let scrolled=false

  /** 用同一并发槽记录实际开始的顺序，避免依赖计时器。 */
  function enqueue(key:string,visible:()=>boolean) {
    return load(key,false,signal,async()=>{
      order.push(key)
      return new Blob([key])
    },visible)
  }

  const preload=enqueue('preload',()=>false)
  const promoted=enqueue('promoted',()=>scrolled)
  const visible=enqueue('visible',()=>true)
  scrolled=true
  first.release(new Blob(['first']))
  await Promise.all([started,preload,promoted,visible])
  expect(order).toEqual(['promoted','visible','preload'])
})
