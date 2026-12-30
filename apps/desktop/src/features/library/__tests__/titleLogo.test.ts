import { expect, it, vi } from 'vitest'
import { createLogoReader } from '../model/titleLogo'

it('详情前进复用同一快照的在途请求和空结果，重新打开可重试',async()=>{
  const read=vi.fn().mockRejectedValueOnce('missing').mockResolvedValue(new ArrayBuffer(4))
  const logo=createLogoReader(read)
  const card={key:'video:1'}
  const first=logo(card,'one',false)
  expect(logo(card,'one',false)).toBe(first)
  expect(await first).toBeUndefined()
  expect(await logo(card,'one',false)).toBeUndefined()
  expect(read).toHaveBeenCalledTimes(1)
  expect((await logo({...card},'one',false))?.size).toBe(4)
})

it('同名影片隔离来源、离线读取和替换后的封面标识',async()=>{
  const read=vi.fn().mockResolvedValue(new ArrayBuffer(6))
  const logo=createLogoReader(read)
  const card={key:'video:1',artKey:'video:2'}
  await logo(card,'one',true)
  await logo(card,'one',false)
  await logo(card,'two',false)
  card.artKey='video:3'
  await logo(card,'two',false)
  expect(read.mock.calls).toEqual([
    ['one','video:2',true],['one','video:2',false],['two','video:2',false],['two','video:3',false]
  ])
})
