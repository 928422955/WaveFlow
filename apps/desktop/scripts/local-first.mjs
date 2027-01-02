import assert from 'node:assert/strict'
import { setTimeout as sleep } from 'node:timers/promises'

/** 固定目录响应，确保测试在放行前确实操作了缓存，而非刚好遇到快网。 */
function hold() {
  let release
  const ready=new Promise(resolve=>{release=resolve})
  return {ready,release}
}

/** 首次添加源只放行第一批，临时卡片可以查看，但不能冒充已完成目录。 */
export async function coldHome({page,by,add,until,server,checks}) {
  const entries=Array.from({length:10000},(_,index)=>({Id:index?'film'+index:'film',
    Type:'Movie',Name:'Movie '+index,Overview:'First page synopsis'}))
  const home={reads:0,entries,tail:hold()}
  server.fixture.home={fn:home}
  server.fixture.holdDetails=true
  const rail=page.locator('[data-rail=unwatched]')
  const count=page.locator('.shelf:has([data-rail=unwatched]) h2 small')
  const video=rail.locator('[data-testid=video]').first()
  await add('fn','New',server.url+'/')
  try {
    await until(()=>home.reads===2)
    await video.waitFor({timeout:2600})
    assert.match(await video.innerText(),/Movie 0\b/)
    assert.equal(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('directory_snapshot',{
      id:localStorage.getItem('lastSource'),key:'folder:library'
    })),null)
    await video.click()
    await by('movie-detail').waitFor()
    assert.match(await by('movie-detail').innerText(),/First page synopsis/)
    await by('nav-back').click()
    await video.waitFor()
    checks.push('interactive-before-second-page','no-partial-snapshot')
  } finally {
    home.tail.release()
  }
  await until(async()=>await count.textContent()==='10000')
  assert.equal(home.reads,14)
  checks.push('complete-after-history')
  await rail.evaluate(element=>{element.scrollLeft=element.scrollWidth})
  const selected=rail.locator('[data-card*="video:film9997"]')
  await selected.waitFor()
  for (const remove of [false,true]) {
    home.gate=hold()
    const reads=home.reads
    try {
      await by('source-menu').click()
      await by('refresh').click()
      await until(()=>home.reads>reads)
      await selected.focus()
      const before=await selected.evaluate(card=>card.getBoundingClientRect().left)
      if (remove) {
        home.entries=home.entries.filter(item=>item.Id!=='film9997')
      } else {
        home.entries[9997]={...home.entries[9997],Name:'Movie 4444 B'}
        home.entries.push({Id:'extra',Name:'Movie 12000',Type:'Movie'})
      }
      home.gate.release()
      await until(async()=>await count.textContent()===(remove?'10000':'10001'))
      const key=remove?'video:film4445':'video:film9997'
      const name=remove?'Movie 4445':'Movie 4444 B'
      await until(()=>page.evaluate(({key,name,before})=>{
        const card=document.activeElement
        return card.dataset.card?.includes(key) && card.innerText.includes(name) &&
          Math.abs(card.getBoundingClientRect().left-before)<2
      },{key,name,before}),3000).catch(async error=>{
        const state=await rail.evaluate(element=>{
          const card=document.activeElement
          const captions=element.querySelectorAll('.caption')
          return {focus:card.dataset.card,x:card.getBoundingClientRect().left,left:element.scrollLeft,
            start:captions[0]?.textContent,end:captions[captions.length-1]?.textContent}
        })
        checks.push({key,before,state})
        throw error
      })
      checks.push(remove?'paged-nearest-after-removal':'paged-move-from-tail')
    } finally {
      home.gate.release()
    }
  }
  const interrupted={entries:entries.slice(0,600),reads:0,tail:hold(),failTail:true}
  server.fixture.home.emby=interrupted
  await add('emby','Interrupted',server.url+'/emby')
  try {
    await until(()=>interrupted.reads===2)
    await video.waitFor()
    await video.click()
    await by('movie-detail').waitFor()
    await by('nav-back').click()
    await video.waitFor()
  } finally {
    interrupted.tail.release()
  }
  await by('retry-source').waitFor({timeout:4000})
  assert.equal(await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('directory_snapshot',{
    id:localStorage.getItem('lastSource'),key:'folder:library'
  })),null)
  interrupted.failTail=false
  await by('retry-source').click()
  await until(async()=>await count.textContent()==='600')
  checks.push('interrupted-preview-retry')
}

/** 预热两个独立来源后重启桌面进程，检查恢复、竞态、刷新及鉴权失效。 */
export async function localFirst({page,by,add,until,server,checks,restartLibrary}) {
  const fixture=server.fixture
  const gates={fn:hold(),emby:hold()}
  const film={Id:'film',Type:'Movie',Name:'Harbour',ProductionYear:2026,Overview:'Cached synopsis',ImageTags:{Primary:'cover'}}
  const other={...film,Name:'Island'}
  fixture.home={fn:{entries:[film],reads:0},emby:{entries:[other],reads:0}}
  let videos=by('video')
  /** 按来源名切换，不能通过直接写页面状态跳过导航。 */
  async function select(name) {
    await by('source-menu').click()
    await by('source').filter({hasText:name}).click()
  }
  /** 读取真实卡片的归属和片名，发现串源立即失败。 */
  async function expectTitle(name) {
    await videos.first().waitFor({timeout:3000})
    await until(async()=>videos.first().evaluate((element,title)=>element.closest('.tile').innerText.includes(title),name),2500)
    assert(await videos.evaluateAll(rows=>rows.every(row=>JSON.parse(row.dataset.card)[1]===localStorage.getItem('lastSource'))))
  }
  await add('emby','Mirror',server.url+'/emby')
  await expectTitle('Island')
  await add('fn','Coast',server.url+'/')
  await expectTitle('Harbour')
  await until(()=>videos.first().locator('img').evaluate(image=>image.naturalWidth>0))
  fixture.home.fn.gate=gates.fn
  fixture.home.emby.gate=gates.emby
  fixture.holdDetails=true
  const start=performance.now()
  try {
    page=await restartLibrary()
    videos=by('video')
    await expectTitle('Harbour')
    await page.evaluate(()=>{
      const sample=window.homeFrames={empty:0,wrong:0,frames:0,gaps:[]}
      /** 只在回到片架时采样，详情页不应被算作空片架。 */
      function record() {
        if (window.homeFrames!==sample) {
          return
        }
        if (!document.querySelector('[data-testid=movie-detail]')) {
          sample.frames++
          const cards=document.querySelectorAll('[data-testid=video]')
          if (!cards.length) {
            sample.empty++
            if (sample.gaps.length<5) {
              sample.gaps.push({frame:sample.frames,home:!!document.querySelector('.sections'),
                cinema:!!document.querySelector('.cinema'),loading:!!document.querySelector('.empty'),
                rails:[...document.querySelectorAll('[data-rail]')].map(rail=>rail.dataset.rail)})
            }
          }
          if ([...cards].some(card=>JSON.parse(card.dataset.card)[1]!==localStorage.getItem('lastSource'))) {
            sample.wrong++
          }
        }
        requestAnimationFrame(record)
      }
      record()
    })
    await until(()=>fixture.home.fn.reads===2)
    assert.equal(await by('offline-source').count(),0)
    await videos.first().click()
    await by('movie-detail').waitFor()
    await until(()=>fixture.detailRequests>0)
    assert.match(await by('movie-detail').innerText(),/Cached synopsis/)
    await by('nav-back').click()
    await until(()=>fixture.detailCancelled,2000)
    await expectTitle('Harbour')
    await select('Mirror')
    await expectTitle('Island')
    await until(()=>fixture.home.emby.reads===2)
    await select('Coast')
    await expectTitle('Harbour')
    assert.equal(fixture.home.fn.reads,2)
    const interactiveMs=Math.round(performance.now()-start)
    assert(interactiveMs<8000)
    await sleep(8000-interactiveMs)
    checks.push({blockedMs:8000,interactiveMs})
    const stamp=Date.now()
    const watched={...film,RunTimeTicks:300000000,UserData:{PlaybackPositionTicks:90000000,Played:false,
      MediaSourceId:'stream-A',LastPlayedDate:new Date(stamp).toISOString()}}
    fixture.resumeShelf={reads:0,items:[watched]}
    await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
    await until(async()=>await by('continue').count()===1 && (await by('continue').innerText()).includes('00:21'))
    fixture.home.fn.entries=[{...watched,Name:'Harbour II',ImageTags:{Primary:'replacement'},
      UserData:{...watched.UserData,PlaybackPositionTicks:180000000,LastPlayedDate:new Date(stamp-60000).toISOString()}}]
    const image=videos.first().locator('.artwork img')
    await until(()=>image.evaluate(element=>element.naturalWidth>0))
    const previous=await image.getAttribute('src')
    await videos.first().focus()
    gates.fn.release()
    await expectTitle('Harbour II')
    await until(()=>fixture.failedReplacement)
    assert.equal(await image.getAttribute('src'),previous)
    assert(await videos.first().evaluate(element=>element===document.activeElement))
    gates.emby.release()
    await sleep(200)
    await expectTitle('Harbour II')
    assert.match(await by('continue').innerText(),/00:21/)
    const stats=await page.evaluate(()=>{
      const result=window.homeFrames
      delete window.homeFrames
      return result
    })
    checks.push(stats)
    assert.equal(stats.wrong,0)
    assert.equal(stats.empty,0)
    checks.push('cache-before-network','merged-refresh','late-source','cancel-details','retain-poster','keep-new-progress')
  } finally {
    gates.fn.release()
    gates.emby.release()
  }
  await checkRefreshAnchor(page,by,until,fixture.home.fn,checks)
  fixture.expired=true
  await by('source-menu').click()
  await by('refresh').click()
  await by('reconnect-alert').waitFor()
  assert.equal(await videos.count(),0)
  await page.reload()
  await by('reconnect-alert').waitFor()
  assert.equal(await videos.count(),0)
  checks.push('expired-no-restore')
}

/** 对刷新前正在浏览的卡片采样，检查插入时原地保持、删除时就近补位。 */
async function checkRefreshAnchor(page,by,until,home,checks) {
  const rail=page.locator('[data-rail=unwatched]')
  const count=page.locator('.shelf:has([data-rail=unwatched]) h2 small')
  const movies=Array.from({length:72},(_,index)=>({Id:'m'+index,Type:'Movie',Name:'Movie '+index}))
  /** 走真实菜单发出请求，随后恢复键盘浏览，等待服务端明确收到请求。 */
  async function refresh() {
    const before=home.reads
    await by('source-menu').click()
    await by('refresh').click()
    await until(()=>home.reads>before)
  }
  home.entries=movies
  await refresh()
  await until(async()=>await count.textContent()==='72')
  await rail.evaluate(element=>{
    const [first,second]=element.querySelectorAll('.tile')
    element.scrollLeft=(second.getBoundingClientRect().left-first.getBoundingClientRect().left)*40
  })
  const selected=rail.locator('[data-card*="video:m42"]')
  await selected.waitFor()
  for (const remove of [false,true]) {
    home.gate=hold()
    await refresh()
    await selected.focus()
    const before=await selected.evaluate(card=>({
      left:card.getBoundingClientRect().left,top:card.closest('.cinema').scrollTop
    }))
    const inserted=movies.slice(0,4).map((entry,index)=>({...entry,Name:'A '+index,Id:'new'+index}))
    home.entries=[...inserted,...movies.filter(entry=>!remove || entry.Id!=='m42')]
    home.gate.release()
    await until(async()=>await count.textContent()===(remove?'75':'76'))
    const result=await page.evaluate(async()=>{
      await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))
      const card=document.activeElement
      return {id:card.dataset.card,left:card.getBoundingClientRect().left,top:card.closest('.cinema')?.scrollTop}
    })
    checks.push({remove,before,result})
    assert(result.id?.includes(remove?'video:m43':'video:m42'))
    assert(Math.abs(result.left-before.left)<2)
    assert.equal(result.top,before.top)
  }
}

/** 同一目录由一万条增长到十万条，再缩到含长简介的九百条。每次重启桌面进程并挂起下一次目录读取。 */
export async function largeHome({by,add,until,server,checks,restartLibrary}) {
  const home={reads:0}
  server.fixture.home={fn:home}
  const count=()=>by('video').first().locator('xpath=ancestor::section[1]').locator('h2 small')
  for (const [total,size] of [[10000,0],[100000,0],[900,10000]]) {
    const Overview='x'.repeat(size)
    home.entries=Array.from({length:total},(_,index)=>({
      Id:'film'+index,Type:'Movie',Name:'Film '+(total-1-index),Overview,ProductionYear:2026
    }))
    if (total===10000) {
      await add('fn','Large',server.url+'/')
    } else {
      await by('source-menu').click()
      await by('refresh').click()
    }
    await until(async()=>await count().count() && (await count().textContent())===String(total),60000)
    const before=home.reads
    home.gate=hold()
    try {
      const page=await restartLibrary()
      const rail=page.locator('[data-rail=unwatched]')
      const cards=rail.locator('.tile')
      await cards.first().waitFor({timeout:4000})
      await until(()=>home.reads>before)
      assert.equal(await count().textContent(),String(total))
      assert.match(await cards.first().innerText(),/Film 0\b/)
      const mounted=await cards.count()
      assert.equal(mounted,24)
      const first=await page.evaluate(async()=>{
        const id=localStorage.getItem('lastSource')
        const page=await window.__TAURI_INTERNALS__.invoke('directory_snapshot',{id,key:'folder:library'})
        return {rows:page.entries?.length,bytes:new TextEncoder().encode(JSON.stringify(page)).length,total:page.total}
      })
      assert.equal(first.rows,128)
      assert.equal(first.total,total)
      const focused=rail.locator('.cover-card:focus')
      await rail.locator('.cover-card').first().focus()
      await page.keyboard.press('End')
      await until(async()=>await focused.count()===1 && (await focused.innerText()).includes('Film '+(total-1)),3500)
      assert.equal(await cards.count(),24)
      assert(await rail.evaluate(element=>element.scrollWidth-element.clientWidth-element.scrollLeft<2))
      await page.keyboard.press('PageUp')
      await until(async()=>await focused.count()===1 && !(await focused.innerText()).includes('Film '+(total-1)),2500)
      await page.keyboard.press('PageDown')
      await until(async()=>await focused.count()===1 && (await focused.innerText()).includes('Film '+(total-1)),2500)
      await page.keyboard.press('Home')
      await until(async()=>await focused.count()===1 && (await focused.innerText()).includes('Film 0'),3500)
      assert(await rail.evaluate(element=>element.scrollLeft<1))
      assert.equal(await cards.count(),24)
      checks.push('keyboard-rail-'+total)
      await rail.evaluate(element=>{element.scrollLeft=element.scrollWidth})
      const last='Film '+(total-1)
      await until(async()=> (await cards.last().innerText()).includes(last))
      await by('tab-movies').click()
      await by('nav-back').click()
      await until(async()=> (await cards.last().innerText()).includes(last))
      assert(await rail.evaluate(element=>element.scrollWidth-element.clientWidth-element.scrollLeft<2))
      assert.equal(home.reads-before,1)
      checks.push({...first,mounted,duplicates:home.reads-before-1})
    } finally {
      home.gate.release()
    }
  }
}
