const interval=6*60*60*1000
const retry=15*60*1000

/** 首次启动留出加载时间；时钟回拨、过期和异常缓存均重新安排检查。 */
export function updateDelay(last:number,failed:boolean,now=Date.now()) {
  const age=now-last
  if (!Number.isFinite(age) || age<0 || last<=0) {
    return 12000
  }
  return Math.max(12000,(failed?retry:interval)-age)
}

/** 更新失败只显示本地消息，绝不把网络响应或路径直接显示给用户。 */
export function updateFailure(error:unknown) {
  switch (error) {
    case 'download':
    case 'storage':
    case 'signature': return error
    case 'install': return 'failed'
    default: return 'error'
  }
}
