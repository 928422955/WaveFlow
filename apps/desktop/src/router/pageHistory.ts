import { computed, shallowReactive, ref } from 'vue'
import type { Router } from 'vue-router'
import type { Section } from '@/features/settings/model/settings'

/** 路由负责前进后退，缓存仅保存可恢复的片库快照，失效的来源按实际距离跳过。 */
export function usePageHistory<Page>(router:Router,capture:()=>Page|undefined,restore:(page:Page)=>void|Promise<void>,
  isDetail:(page:Page)=>boolean=()=>false) {
  const snapshots=shallowReactive(new Map<number,Page>())
  const position=ref(Number(router.currentRoute.value.params.entry??0))
  const keys=computed(()=>[...snapshots.keys()].sort((left,right)=>left-right))
  const behind=computed(()=>keys.value.filter(key=>key<position.value))
  const ahead=computed(()=>keys.value.filter(key=>key>position.value))
  const past=computed(()=>behind.value.map(key=>snapshots.get(key)!))
  const future=computed(()=>ahead.value.map(key=>snapshots.get(key)!))
  let end=position.value
  let pending=Promise.resolve()

  /** 同一事件循环内的连跳按提交顺序落到内存历史，避免中间一页被取消。 */
  function schedule(move:()=>Promise<void>) {
    const result=pending.then(move)
    pending=result.catch(()=>{})
    return result
  }

  /** 当前目录作为上一页保留；新分支丢弃前进记录，最多保留 24 页。 */
  function push(name:'library'|'detail'='library') {
    const page=capture()
    if (page===undefined) {
      return schedule(async()=>{
        await router.replace({name,params:{entry:position.value}})
      })
    }
    return schedule(async()=>{
      const entry=position.value+1
      if (await router.push({name,params:{entry}})) {
        return
      }
      for (const key of ahead.value) {
        snapshots.delete(key)
      }
      snapshots.set(position.value,page)
      position.value=entry
      end=entry
      for (const key of behind.value.slice(0,-24)) {
        snapshots.delete(key)
      }
    })
  }

  /** 临时页面替换当前记录，返回时不把播放器或设置混入片库前进栈。 */
  function replace(target:'library'|'player'|'settings',section?:Section,detail?:boolean) {
    const current=detail===undefined && target!=='player'?capture():undefined
    const selected=detail??(current!==undefined && isDetail(current))
    const name=selected && target!=='player'?(target==='settings'?'detailSettings':'detail'):target
    return schedule(async()=>{
      const entry=position.value
      const params=target==='settings'?{entry,section:section??'general'}:{entry}
      if (router.currentRoute.value.name===name && (target!=='settings' || router.currentRoute.value.params.section===params.section)) {
        return
      }
      if (!await router.replace({name,params})) {
        end=entry
      }
    })
  }

  /** 内存路由 replace 会裁掉前进记录，按需重建下一条有效记录，跳过已删除的来源。 */
  async function moveTo(entry:number) {
    const page=snapshots.get(entry)
    const name=page!==undefined && isDetail(page)?'detail':'library'
    if (entry>end) {
      const next=position.value+1
      if (await router.push({name,params:{entry:next}})) {
        return
      }
      end=next
      return next
    }
    return new Promise<number|undefined>(resolve=>{
      const stop=router.afterEach((to,_,failure)=>{
        stop()
        resolve(!failure && (to.name==='library' || to.name==='detail') && Number(to.params.entry)===entry?entry:undefined)
      })
      router.go(entry-position.value)
    })
  }

  /** 仅在路由确认后恢复列表、滚动和焦点，不对目标来源重新发请求。 */
  function travel(direction:number) {
    return schedule(async()=>{
      if (router.currentRoute.value.name!=='library' && router.currentRoute.value.name!=='detail') {
        return
      }
      const entry=direction<0?behind.value.at(-1):ahead.value[0]
      if (entry===undefined) {
        return
      }
      const from=position.value
      const current=capture()
      const arrived=await moveTo(entry)
      if (arrived===undefined) {
        return
      }
      const page=snapshots.get(entry)
      if (page!==undefined) {
        const name=isDetail(page)?'detail':'library'
        if (router.currentRoute.value.name!==name) {
          await router.replace({name,params:{entry:arrived}})
          end=arrived
        }
      }
      snapshots.delete(entry)
      if (current!==undefined) {
        snapshots.set(from,current)
      }
      position.value=arrived
      if (page!==undefined) {
        await restore(page)
      }
    })
  }

  /** 来源移除或重建后保留其他来源的快照和历史位置。 */
  function retain(keep:(page:Page)=>boolean) {
    for (const [key,page] of snapshots) {
      if (!keep(page)) {
        snapshots.delete(key)
      }
    }
  }

  return {past,future,push,replace,travel,retain}
}
