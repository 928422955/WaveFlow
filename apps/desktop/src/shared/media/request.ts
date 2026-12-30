/** 只有最后一次浏览请求可以覆盖当前列表，允许离线来源延迟返回。 */
export function requestGate() {
  let revision = 0
  return () => {
    const current = ++revision
    return () => revision === current
  }
}
