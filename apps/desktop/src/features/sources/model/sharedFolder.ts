import type { Source, SourceKind } from '@/shared/media/domain'

export type ProviderKind=SourceKind|'smb'

/** Windows 共享由系统 SMB 客户端访问；既有 UNC 来源无需迁移或重新建立索引。 */
export function sourceProtocol(source:Pick<Source,'kind'|'endpoint'>):ProviderKind {
  return source.kind==='local' && /^\\\\[^\\?.][^\\]*\\[^\\]+/.test(source.endpoint)?'smb':source.kind
}

/** 只接受用户指定的服务器与共享名，不接受设备路径、登录信息或跨目录跳转。 */
export function sharedFolder(input:string) {
  const value=input.trim()
  const uri=/^smb:\/\//i.test(value)
  if (!uri && !value.startsWith('\\\\')) {
    return
  }
  const parts=value.slice(uri?6:2).replace(/[\\/]+$/,'').split(/[\\/]/)
  const server=parts.shift()
  if (!server || !/^[\p{L}\p{N}_-]+(?:\.[\p{L}\p{N}_-]+)*$/u.test(server) || !parts.length) {
    return
  }
  try {
    const names=uri?parts.map(segment=>decodeURIComponent(segment)):parts
    if (names.some(name=>!name || /[<>:"/\\|?*\u0000-\u001f]|[. ]$/.test(name))) {
      return
    }
    return '\\\\'+[server,...names].join('\\')
  } catch {
    return
  }
}
