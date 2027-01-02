import { assert, by, checks, dropEvent, execFileSync, fixture, page, resolve, sandbox, setStage, snapshot,
  until, verifyPanelScroll } from './runtime.mjs'
import { stableLoopPoint } from './queue.mjs'

async function openFile(file) {
  await dropEvent('drop',[file])
  await until(async()=> (await snapshot()).position>0.15)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
}

async function bounded(panel) {
  const metrics=await panel.evaluate(element=>{
    const heading=element.querySelector('.panel-head')
    return [heading,element].map(node=>node.scrollWidth-node.clientWidth)
  })
  assert(metrics.every(overflow=>overflow<=1),JSON.stringify(metrics))
}

export async function reviewLayout() {
  const file=resolve(sandbox,'A very long episode name for the review layout and keyboard focus test.mkv')
  execFileSync('ffmpeg',['-v','error','-f','lavfi','-i','color=s=320x180:r=15:d=65','-c:v','libx264','-preset','ultrafast',file],{windowsHide:true})
  const view=await page.context().newCDPSession(page)
  await openFile(file)
  await page.keyboard.press('b')
  await by('back').click()
  await by('add').waitFor()
  await page.evaluate(()=>{
    const key=Object.keys(localStorage).find(name=>name.startsWith('["bookmarks",'))
    if (!key) {
      throw new Error('Missing file bookmark')
    }
    localStorage.setItem(key,JSON.stringify(Array.from({length:50},(_,time)=>({time,name:'长书签'.repeat(12)}))))
  })
  for (const locale of ['zh-CN','zh-TW','en']) {
    await page.evaluate(value=>localStorage.setItem('locale',value),locale)
    await page.reload()
    await by('add').waitFor()
    await openFile(file)
    if (locale==='zh-CN') {
      setStage('review-seek-drag')
      await stableLoopPoint(2)
      const bar=await by('seek').boundingBox()
      const before=(await snapshot()).position
      await page.mouse.click(bar.x+bar.width*0.8,bar.y+bar.height/2)
      await by('undo-seek').waitFor()
      assert((await snapshot()).position>45)
      setStage('review-second-seek')
      await page.mouse.click(bar.x+bar.width*0.2,bar.y+bar.height/2)
      await until(async()=>Math.abs((await snapshot()).position-13)<1)
      setStage('review-undo-first')
      await by('undo-seek').click()
      await until(async()=>Math.abs((await snapshot()).position-before)<0.12)
      assert((await snapshot()).paused)
      await by('undo-seek').waitFor({state:'detached'})
      checks.push('review-seek-drag')
    }
    setStage('bookmark-layout-'+locale)
    await by('contents').click()
    await by('bookmark-jump').first().waitFor()
    assert.equal(await by('bookmark-jump').count(),50)
    const sizes=[[860,480,1.25],[1280,720,1.5]]
    for (const [width,height,deviceScaleFactor] of sizes) {
      await view.send('Emulation.setDeviceMetricsOverride',{width,height,deviceScaleFactor,mobile:false})
      await verifyPanelScroll(by('contents-panel'),'.track-scroll')
      await bounded(by('contents-panel'))
      await by('bookmark-rename').first().click()
      assert(await by('bookmark-name').evaluate(input=>input===document.activeElement))
      await by('bookmark-name').press('Escape')
      assert(await by('bookmark-rename').first().evaluate(button=>button===document.activeElement))
    }
    await page.keyboard.press('Escape')
    await by('contents-panel').waitFor({state:'detached'})
    checks.push('bookmark-layout-'+locale)
    setStage('search-layout-'+locale)
    await dropEvent('drop',[fixture+'en.srt'])
    await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.selected))
    await by('tracks').click()
    await by('sub-style').click()
    await by('dialogue').click()
    await by('find-dialogue').click()
    await by('dialogue-query').fill('WaveFlow')
    for (const [width,height,deviceScaleFactor] of sizes) {
      await view.send('Emulation.setDeviceMetricsOverride',{width,height,deviceScaleFactor,mobile:false})
      await verifyPanelScroll(by('track-panel'),'.panel-scroll')
      await bounded(by('track-panel'))
    }
    await by('dialogue-query').press('Escape')
    assert(await by('find-dialogue').evaluate(button=>button===document.activeElement))
    await by('tracks').click()
    await by('back').click()
    await by('add').waitFor()
    checks.push('search-layout-'+locale)
  }
  await view.detach()
}
