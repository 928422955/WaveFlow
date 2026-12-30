import type { Card } from '@/shared/media/domain'

/** 缓存跟随当前卡片和历史快照，页面销毁后不再持有图片或失效请求。 */
export function createLogoReader(read:(id:string,key:string,cachedOnly:boolean)=>Promise<ArrayBuffer>) {
  const snapshots=new WeakMap<object,{token:string,result:Promise<Blob|undefined>}>()

  /** 同一快照只查一次，缺图沿用文字；重新打开、换源或恢复联网后允许重试。 */
  return function logo(item:Pick<Card,'key'|'artKey'>,id:string,cachedOnly:boolean) {
    const key=item.artKey??item.key
    const token=JSON.stringify([id,key,cachedOnly])
    const saved=snapshots.get(item)
    if (saved?.token===token) {
      return saved.result
    }
    const result=read(id,key,cachedOnly).then(bytes=>new Blob([bytes])).catch(()=>undefined)
    snapshots.set(item,{token,result})
    return result
  }
}
