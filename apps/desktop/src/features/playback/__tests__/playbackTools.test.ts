import { expect, it } from 'vitest'
import { canPrepareNext, chapterMatches, editQueue, orderedQueue, queueKey, queueMatches, queuePage, restoreQueue, serialValue, sleepElapsed } from '../model/playbackTools'

const items=['one','two','three','four'].map(key=>({key,name:key,id:null}))

it('弱网预取按倍速保留播放余量，跌破下限取消；片尾不再依赖缓存秒数',()=>{
  const snap={paused:false,buffering:false,seeking:false,ended:false,speed:2,cache:5,position:10}
  expect(canPrepareNext({...snap,position:0.04,cache:15},29.96,false)).toBe(false)
  expect(canPrepareNext({...snap,position:29.3},0.7,false)).toBe(false)
  expect(canPrepareNext({...snap,position:29.3,cache:0.2},0.7,true)).toBe(true)
  expect(canPrepareNext(snap,20,false)).toBe(false)
  expect(canPrepareNext({...snap,cache:6},20,false)).toBe(true)
  expect(canPrepareNext({...snap,cache:4,conserve:true},20,true)).toBe(false)
  expect(canPrepareNext(snap,20,true)).toBe(true)
  expect(canPrepareNext({...snap,cache:1},20,true)).toBe(false)
  expect(canPrepareNext({...snap,buffering:true},10,true)).toBe(false)
  expect(canPrepareNext({...snap,seeking:true},10,true)).toBe(false)
  expect(canPrepareNext({...snap,cache:0},0.1,false)).toBe(false)
  expect(canPrepareNext({...snap,cache:0},0.1,true)).toBe(true)
  expect(canPrepareNext({...snap,cache:0,paused:true,ended:true},0,false)).toBe(true)
  expect(canPrepareNext({...snap,ended:true,seeking:true},0,false)).toBe(false)
})

it('同步回调中的新目标也等待同一轮写入，提示只针对最终值',async()=>{
  const sent:number[]=[]
  const confirmed:number[]=[]
  let nested:Promise<void>|undefined
  const control=serialValue<number>(async value=>{
    sent.push(value)
    if (value===1) {
      nested=control.set(2)
    }
  },value=>confirmed.push(value))
  const first=control.set(1)
  expect(nested).toBe(first)
  await first
  expect(sent).toEqual([1,2])
  expect(confirmed).toEqual([2])
})

it('字幕偏移写入前后抵达的旧快照都不能覆盖按键值，下一次轮询再同步内核',async()=>{
  let release!:()=>void
  const held=new Promise<void>(resolve=>{release=resolve})
  const writes:number[]=[]
  const timing=serialValue<number>(async seconds=>{
    writes.push(seconds)
    await held
  })
  const before=timing.serial
  const first=timing.set(-0.1)
  const during=timing.serial
  expect(timing.read(before,0,-0.1)).toBe(-0.1)
  expect(timing.read(during,0,-0.1)).toBe(-0.1)
  void timing.set(-0.2)
  void timing.set(0)
  expect(writes).toEqual([-0.1])
  release()
  await first
  expect(writes).toEqual([-0.1,0])
  expect(timing.read(during,-0.1,0)).toBe(0)
  expect(timing.read(timing.serial,0.2,0)).toBe(0.2)
})

it('单次操作完成后仍拒绝写入期间发出的旧快照',async()=>{
  const timing=serialValue<number>(async()=>{})
  const write=timing.set(-0.1)
  const during=timing.serial
  await write
  expect(timing.read(during,0,-0.1)).toBe(-0.1)
  expect(timing.read(timing.serial,0,-0.1)).toBe(0)
})

it('连续布尔和零值控制保留最新目标，不被空值回退逻辑吞掉',async()=>{
  let release!:()=>void
  const held=new Promise<void>(resolve=>{release=resolve})
  const writes:boolean[]=[]
  const control=serialValue<boolean>(async value=>{
    writes.push(value)
    await held
  })
  const first=control.set(true)
  const during=control.serial
  expect(control.read(during,false,true)).toBe(true)
  void control.set(false)
  release()
  await first
  expect(writes).toEqual([true,false])
  expect(control.read(during,false,false)).toBe(false)
  const volume=serialValue<number>(async()=>{})
  const write=volume.set(0)
  expect(volume.read(volume.serial,50,50)).toBe(0)
  await write
})

it('拖动等待最后一次暂停真正提交，不在队列忙时提前定位',async()=>{
  const release:Array<()=>void>=[]
  const events:string[]=[]
  const pause=serialValue<boolean>(async value=>{
    events.push(String(value))
    await new Promise<void>(resolve=>{release.push(resolve)})
  })
  const first=pause.set(false)
  const second=pause.set(true).then(()=>{events.push('seek')})
  await Promise.resolve()
  expect(events).toEqual(['false'])
  release[0]()
  await Promise.resolve()
  await Promise.resolve()
  expect(events).toEqual(['false','true'])
  release[1]()
  await Promise.all([first,second])
  expect(events).toEqual(['false','true','seek'])
})

it('旧目标失败后仍提交最新目标，最后一次失败让等待者收到错误并释放队列',async()=>{
  const writes:number[]=[]
  const queue=serialValue<number>(async value=>{
    writes.push(value)
    if (value===20 || value===40) {
      throw new Error('failed')
    }
  })
  await Promise.all([queue.set(20),queue.set(30)])
  expect(writes).toEqual([20,30])
  const failed=await Promise.allSettled([queue.set(35),queue.set(40)])
  expect(failed.map(result=>result.status)).toEqual(['rejected','rejected'])
  expect(queue.read(queue.serial,35,40)).toBe(35)
  await queue.set(0)
  expect(writes).toEqual([20,30,35,40,0])
})

it('章节按片名或时间搜索，返回原章号而非过滤后的位置',()=>{
  const chapters=[{time:0,title:'序幕'},{time:3670,title:'The Harbour'},{time:3800,title:''}]
  const fallback=(number:number)=>'第 '+number+' 章'
  expect(chapterMatches(chapters,'  HARBOUR ',fallback)[0].index).toBe(1)
  expect(chapterMatches(chapters,'０１：０１：１０',fallback)[0].index).toBe(1)
  expect(chapterMatches(chapters,'第 3 章',fallback)[0].index).toBe(2)
  expect(chapterMatches(chapters,'幕',fallback)[0].index).toBe(0)
  expect(chapterMatches([], 'intro',fallback)).toEqual([])
})

it('长队列的末页、过滤后的原始下标和空结果都能正确定位',()=>{
  const queue=Array.from({length:245},(_,index)=>({key:String(index),name:index%2?'Film':'Other',id:null}))
  const last=queuePage(queue,queueMatches(queue,' FILM '),200)
  expect(last.count).toBe(122)
  expect(last.rows.map(row=>row.index)).toEqual([241,243])
  expect(queuePage(queue,queueMatches(queue,''),244).rows.at(-1)?.entry).toBe(queue[244])
  expect(queuePage(queue,queueMatches(queue,'none'),200)).toEqual({count:0,start:0,rows:[]})
})

it('撤销移除保留后续调序与新加入的剧集，重复撤销不复制条目',()=>{
  const edit=editQueue(items,undefined,1,0,0)!
  const after=orderedQueue(items,edit)
  const moved=editQueue(after,edit.removed,2,-1,0)!
  const expanded=[...items,{key:'next',name:'next',id:null}]
  const removal={key:queueKey(items[1]),index:1}
  const restored=restoreQueue(orderedQueue(expanded,moved),moved,removal)
  const result=orderedQueue(expanded,restored)
  expect(result.map(entry=>entry.key)).toEqual(['one','two','four','three','next'])
  expect(restoreQueue(result,restored,removal)).toEqual(restored)
})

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
