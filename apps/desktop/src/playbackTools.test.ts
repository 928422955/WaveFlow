import { expect, it } from 'vitest'
import { editQueue, orderedQueue, sleepElapsed } from './playbackTools'

const items=['one','two','three','four'].map(key=>({key,name:key,id:null}))

it('会话内移动和移除后仍可追加下一季，不修改原片库',()=>{
  const queue=items.slice(0,3)
  const moved=editQueue(queue,undefined,2,-1,0)
  const ordered=orderedQueue(queue,moved)
  expect(ordered).toEqual([items[0],items[2],items[1]])
  const edited=editQueue(ordered,moved?.removed,2,0,0)
  expect(orderedQueue(items,edited)).toEqual([items[0],items[2],items[3]])
  expect(queue).toEqual(items.slice(0,3))
  expect(editQueue(queue,undefined,0,0,0)).toBeUndefined()
  expect(editQueue(queue,undefined,2,1,0)).toBeUndefined()
})

it('不同来源共享内部编号时，删除和调序只作用于指定片源',()=>{
  const queue=['disk','nas','backup'].map(id=>({id,key:'video:1',name:id}))
  const edited=editQueue(queue,undefined,2,-1,0)
  expect(orderedQueue(queue,edited)).toEqual([queue[0],queue[2],queue[1]])
  expect(orderedQueue(queue,editQueue(queue,undefined,1,0,0))).toEqual([queue[0],queue[2]])
})

it('定时跨集保留，片尾停止不受分钟数影响',()=>{
  expect(sleepElapsed('off',0,900000,true)).toBe(false)
  expect(sleepElapsed('end',0,900000,false)).toBe(false)
  expect(sleepElapsed('end',0,100,true)).toBe(true)
  expect(sleepElapsed('15',900000,899999,true)).toBe(false)
  expect(sleepElapsed('15',900000,900000,false)).toBe(true)
})
