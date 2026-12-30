import { expect,it } from 'vitest'
import { sharedFolder, sourceProtocol } from '../model/sharedFolder'

it('SMB 与 UNC 指向同一共享，不重复解码文件名',()=>{
  const endpoint='\\\\nas.local\\Movies\\我的 片库'
  expect(sharedFolder('smb://nas.local/Movies/我的%20片库/')).toBe(endpoint)
  expect(sharedFolder(endpoint)).toBe(endpoint)
  expect(sharedFolder('\\\\NAS\\影片\\100%')).toBe('\\\\NAS\\影片\\100%')
  expect(sourceProtocol({kind:'local',endpoint})).toBe('smb')
  expect(sourceProtocol({kind:'local',endpoint:'C:\\Movies'})).toBe('local')
})

it('拒绝含凭据、设备、空共享名及越界路径的地址',()=>{
  for (const input of ['smb://host','smb://user@nas/share','\\\\?\\C:\\Movies','\\\\.\\device','smb://nas/share/%2e%2e','smb://nas/share/%2F','smb://nas/share/a:b','smb://host/%GG','smb://host//share']) {
    expect(sharedFolder(input)).toBeUndefined()
  }
})
