import { type SourceKind, type Source } from './types'

/** 原生媒体库共用片库、详情与服务器进度，不影响文件类来源。 */
export function isMediaServer(kind:SourceKind|undefined) {
  return kind==='fn' || kind==='jellyfin' || kind==='emby'
}

/** 本地来源显示目录，网络来源只显示主机和端口，不带账号和请求参数。 */
export function sourceLocation(source:Pick<Source,'kind'|'endpoint'>) {
  if (source.kind==='local') {
    return source.endpoint
  }
  try {
    return new URL(source.endpoint).host
  } catch {
    return ''
  }
}
