import { describe, expect, it } from 'vitest'
import { updateDelay, updateFailure } from '../model/updateSchedule'

describe('background updates',()=>{
  const now=50_000_000
  it('waits for startup and avoids tight loops after clock changes',()=>{
    for (const last of [0,NaN,now+1000,1]) {
      expect(updateDelay(last,false,now)).toBe(12000)
    }
  })
  it('waits six hours between successful checks and retries failures in fifteen minutes',()=>{
    expect(updateDelay(now-3600000,false,now)).toBe(5*3600000)
    expect(updateDelay(now,true,now)).toBe(15*60000)
  })
  it('reports signature failure separately and never echoes arbitrary error messages',()=>{
    expect(updateFailure('signature')).toBe('signature')
    expect(updateFailure('install')).toBe('failed')
    expect(updateFailure('private upstream response')).toBe('error')
  })
})
