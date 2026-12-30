import { effectScope, ref } from 'vue'
import { expect, it } from 'vitest'
import { createDesktopRouter } from './index'
import { usePageHistory } from './pageHistory'

/** 用空页面验证内存导航，不挂载 WebView，也不加载播放器或媒体服务。 */
async function setup() {
  const page={render:()=>null}
  const router=createDesktopRouter({library:page,detail:page,player:page,settings:page})
  await router.replace('/')
  const state=ref('首页')
  const scope=effectScope()
  const history=scope.run(()=>usePageHistory(router,()=>state.value,value=>{state.value=value}))!
  return {router,state,history,scope}
}

it('片库、设置和播放使用真实路由；设置和播放不额外增加片库历史',async()=>{
  const {router,state,history,scope}=await setup()
  expect(router.currentRoute.value.name).toBe('library')
  await history.push()
  state.value='详情'
  await history.replace('settings','updates')
  expect(router.currentRoute.value.params.section).toBe('updates')
  expect(router.currentRoute.value.matched[0].components?.settings).toBeDefined()
  await history.replace('library')
  await history.replace('player')
  expect(router.currentRoute.value.name).toBe('player')
  await history.replace('library')
  await history.travel(-1)
  expect(state.value).toBe('首页')
  await history.replace('settings','sources')
  await history.replace('library')
  await history.replace('player')
  await history.replace('library')
  await history.travel(1)
  expect(state.value).toBe('详情')
  expect(router.currentRoute.value.path).toBe('/library/1')
  scope.stop()
})

it('跳过失效来源，新分支清掉前进历史，快照数量有上限',async()=>{
  const {history,state,scope}=await setup()
  await history.push()
  state.value='失效来源'
  await history.push()
  state.value='详情'
  history.retain(value=>value!=='失效来源')
  await history.travel(-1)
  expect(state.value).toBe('首页')
  await history.replace('settings','general')
  await history.replace('library')
  await history.travel(1)
  expect(state.value).toBe('详情')
  await history.travel(-1)
  expect(state.value).toBe('首页')
  await history.push()
  state.value='新分支'
  expect(history.future.value).toHaveLength(0)
  for (let index=0;index<30;index++) {
    await history.push()
    state.value=String(index)
  }
  expect(history.past.value).toHaveLength(24)
  scope.stop()
})

it('详情经过设置和播放器仍保留前进后退记录，路由不携带影片标识',async()=>{
  const page={render:()=>null}
  const router=createDesktopRouter({library:page,detail:page,player:page,settings:page})
  await router.replace('/')
  const scope=effectScope()
  const item=ref('')
  const history=scope.run(()=>usePageHistory(router,()=>item.value,value=>{item.value=value},Boolean))!
  await history.push('detail')
  item.value='private-file'
  expect(router.currentRoute.value.path).toBe('/library/1/detail')
  await history.replace('settings','general')
  expect(router.currentRoute.value.name).toBe('detailSettings')
  await history.replace('library')
  expect(router.currentRoute.value.name).toBe('detail')
  await history.replace('player')
  await history.replace('library')
  expect(router.currentRoute.value.name).toBe('detail')
  await history.travel(-1)
  expect(item.value).toBe('')
  await history.replace('settings','updates')
  await history.replace('library')
  await history.travel(1)
  expect(router.currentRoute.value.name).toBe('detail')
  expect(item.value).toBe('private-file')
  expect(router.currentRoute.value.fullPath).not.toContain(item.value)
  scope.stop()
})
