import { add,assert,by,mediaServer,page,setMediaServer,setStage,startMediaServer,until } from './runtime.mjs'

async function focus(times) {
  await page.evaluate(count=>{
    for (let index=0;index<count;index++) {
      window.dispatchEvent(new Event('focus'))
    }
  },times)
}

export async function detailFocus() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  await add('fn','Library',mediaServer.url+'/')
  await by('video').first().click()
  await by('detail-version').waitFor()
  const before=server.detailRequests
  const directories=server.directoryRequests
  setStage('detail-burst')
  let release
  server.detailBarrier=new Promise(resolve=>{release=resolve})
  try {
    server.filmSynopsis='回焦批次'
    await focus(1)
    await until(()=>server.detailRequests>before)
    await focus(4)
  } finally {
    server.detailBarrier=undefined
    release()
  }
  await by('synopsis').filter({hasText:'回焦批次'}).waitFor()
  assert.equal(server.detailRequests-before,1)
  setStage('detail-next-focus')
  server.filmSynopsis='下次回焦'
  await focus(1)
  await by('synopsis').filter({hasText:'下次回焦'}).waitFor()
  assert.equal(server.detailRequests-before,2)
  assert.equal(server.directoryRequests,directories)
  setStage('detail-history')
  await by('nav-back').click()
  await by('movie-detail').waitFor({state:'detached'})
  await by('nav-forward').click()
  await by('synopsis').filter({hasText:'下次回焦'}).waitFor()
  assert.equal(server.detailRequests-before,2)
  setStage('detail-manual-preemption')
  server.holdDetails=true
  await focus(1)
  await until(()=>server.detailRequests===before+3)
  server.holdDetails=false
  server.filmSynopsis='手动刷新'
  await by('source-menu').click()
  await by('refresh').click()
  await by('synopsis').filter({hasText:'手动刷新'}).waitFor()
  await until(()=>server.detailCancelled)
  assert.equal(server.detailRequests-before,4)
}
