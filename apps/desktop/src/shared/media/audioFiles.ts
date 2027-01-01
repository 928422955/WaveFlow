export const audioExtensions=['aac','m4a','ac3','dts','flac']

export function isAudioPath(path:string) {
  const dot=path.lastIndexOf('.')
  return dot>0 && audioExtensions.includes(path.slice(dot+1).toLowerCase())
}
