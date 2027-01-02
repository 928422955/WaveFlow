import assert from 'node:assert/strict'
import { once } from 'node:events'
import { createServer } from 'node:http'

const broken=Buffer.from('efbfbdefbfbd5b0053006300720069007000','hex')
const valid=Buffer.from('[Script Info]\nScriptType: v4.00+\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\nDialogue: 0,0:00:00.10,0:00:04.00,Default,,0,0,0,,Harbour fixture\n')

/** 仅生成合成编号和官方格式的候选，实际下载由调试进程限定在本机回环。 */
function candidate(id,name,duration=0) {
  const cid=id.toString(16).padStart(13,'0').padEnd(40,'A')
  const ext=name.split('.').at(-1).toLowerCase()
  return {cid,name,ext,languages:[],duration,
    url:'https://subtitle.v.geilijiasu.com/'+cid.slice(0,2)+'/'+cid.slice(2,4)+'/'+cid+'.'+ext}
}

/** 第一轮同名一好一坏；后续分别覆盖正文损坏、可重试传输和取消在途检查。 */
function matches(term) {
  switch (term) {
    case 'Avengers Doomsday': return [candidate(17,'The.Avengers.2012.1080p.chs.srt',8147637)]
    case 'Avengers Doomsday 2026': return [
      {...candidate(18,'Avengers.Doomsday.2026.1080p.CAM.x264-DKS.zh-CN.ass',8139000),languages:['简体','英语']}
    ]
    case '复仇者联盟5': return [
      {...candidate(15,'[zmk.pw]复仇者联盟5. Avengers Doomsday.ASS',30000),ext:'ASS',languages:['Chinese','English']},
      {...candidate(16,'[zmk.pw]复仇者联盟5. Avengers Doomsday.English.ass',30000),languages:['English']},
      candidate(19,'复仇者联盟5：毁灭之日.精校注释.ass',8967000)
    ]
    case 'Header': return [candidate(1,'Header.chs.ass'),candidate(2,'Header.chs.ass')]
    case 'Body': return [candidate(3,'Body.chs.ass',30000),candidate(4,'Body.chs.ass',30000)]
    case 'Invalid': return [candidate(5,'Invalid.chs.ass',30000),candidate(6,'English.eng.ass',30000)]
    case 'Retry': return [candidate(7,'Retry.chs.ass')]
    case 'Cancel': return [candidate(8,'Cancel.chs.ass')]
    case 'Immediate': return [candidate(9,'Immediate.chs.ass',30000),candidate(10,'Pending.chs.ass')]
    case 'Broken': return [candidate(11,'Broken.chs.ass',30000)]
    case 'Mixed': return [candidate(12,'Mixed.chs.srt',30000),candidate(13,'Mixed.chs.ass',30000),candidate(14,'Mixed.eng.srt',30000)]
    case 'Many': return Array.from({length:27},(_,index)=>candidate(20+index,'Many.'+index+'.chs.ass'))
    default: return []
  }
}

/** 在同一台机器按文件编号记录请求，故意让部分 Range 等待关闭。 */
export async function subtitleServer() {
  const headers=[]
  const downloads=[]
  const cancelled=[]
  const queries=[]
  let release
  const server=createServer((request,response)=>{
    const target=new URL(request.url,'http://127.0.0.1')
    if (target.pathname==='/search') {
      queries.push(target.searchParams.get('name'))
      response.end(JSON.stringify({code:0,data:matches(target.searchParams.get('name'))}))
      return
    }
    const id=Number.parseInt(target.pathname.split('/').at(-1).slice(0,13),16)
    if (request.headers.range) {
      headers.push(id)
      if (id===8 || id===10) {
        response.on('close',()=>cancelled.push(id))
        return
      }
      if (id===7) {
        response.writeHead(503).end()
        return
      }
      const head=(id===1?broken:valid).subarray(0,18)
      response.writeHead(206,{'Content-Range':'bytes 0-17/512'})
      response.write(head.subarray(0,5))
      if (id===2) {
        release=()=>response.end(head.subarray(5))
        return
      }
      response.end(head.subarray(5))
      return
    }
    downloads.push(id)
    if (id===7 && downloads.filter(value=>value===7).length===1) {
      response.writeHead(503).end()
      return
    }
    response.end([3,5,11].includes(id)?Buffer.from('[Script Info]\n[Events]\ninvalid'):valid)
  })
  server.listen(0,'127.0.0.1')
  await once(server,'listening')
  return {port:server.address().port,headers,downloads,cancelled,
    queries,ready:()=>!!release,release:()=>release(),close:()=>{server.close();server.closeAllConnections()}}
}

/** 在离屏播放器核对加载态、取消、原轨保护和真实副本缓存，禁止靠截图推断。 */
export async function verifyFiltering({by,page,until,snapshot,server,checks}) {
  const panel=by('online-panel')
  const rows=page.locator('[data-provider="xunlei"]')
  const idle=()=>until(async()=>await panel.getAttribute('aria-busy')==='false')
  const tracks=async()=> (await snapshot()).tracks.filter(track=>track.kind==='sub' && track.selected).map(track=>track.id)
  /** 走实际搜索表单，不向桌面命令传递任何下载地址。 */
  async function search(term) {
    await by('subtitle-query').fill(term)
    await by('search-subs').click()
  }

  await by('tracks').click()
  await by('find-subs').click()
  await rows.first().waitFor()
  assert.equal(await by('subtitle-query').inputValue(),'Avengers Doomsday 2026')
  assert.match(await rows.first().getAttribute('title'),/Doomsday\.2026/)
  await search('Avengers Doomsday')
  await idle()
  assert.match(await rows.first().getAttribute('title'),/Avengers\.2012/)
  checks.push('subtitle-year-and-manual-query')
  await search('Immediate')
  await until(()=>server.headers.includes(10))
  assert.equal(await panel.getAttribute('aria-busy'),'true')
  assert.equal(await rows.first().getAttribute('title'),'Immediate.chs.ass')
  await search('Header')
  await until(()=>server.ready() && server.cancelled.includes(10))
  assert.equal(await panel.getAttribute('aria-busy'),'true')
  assert.equal(await rows.count(),0)
  assert.equal(await panel.locator('[role=status] svg').count(),1)
  server.release()
  await idle()
  assert.equal(await rows.count(),1)
  assert.deepEqual(server.downloads,[])
  await by('preview-sub').first().click()
  await by('cue-0').waitFor()
  assert.deepEqual(server.downloads,[2])
  await by('dialogue-back').click()
  await search('Header')
  await idle()
  assert.deepEqual(server.headers.filter(id=>id===1 || id===2).sort(),[1,2])
  checks.push('subtitle-head-and-cancel')

  const before=await tracks()
  await search('Mixed')
  await idle()
  assert.equal(await rows.count(),2)
  for (const format of ['srt','ass']) {
    await by('sub-format').click()
    await by('sub-format-'+format).click()
    assert.equal(await rows.count(),1)
    assert.equal(await rows.first().getAttribute('title'),'Mixed.chs.'+format)
  }
  await by('sub-language').click()
  await by('sub-language-en').click()
  await by('no-format').waitFor()
  assert.equal(await rows.count(),0)
  await by('sub-format').click()
  await by('sub-format-all').click()
  assert.equal(await rows.first().getAttribute('title'),'Mixed.eng.srt')
  await by('sub-language').click()
  await by('sub-language-zh').click()
  assert.deepEqual(server.downloads,[2])
  assert.deepEqual(await tracks(),before)
  checks.push('subtitle-language-format')
  await search('复仇者联盟5')
  await idle()
  assert.equal(await rows.count(),1)
  assert.equal(await rows.first().getAttribute('title'),'[zmk.pw]复仇者联盟5. Avengers Doomsday.ASS')
  assert.match(await rows.first().innerText(),/字幕库/)
  assert.equal(await rows.first().getAttribute('data-languages'),'zh zh-Hant en')
  checks.push('subtitle-bilingual-ass')
  const reads=server.queries.length
  await by('sub-language').click()
  await by('sub-language-bilingual').click()
  assert.equal(await rows.count(),1)
  assert.match(await rows.first().getAttribute('title'),/Doomsday.ASS/)
  await by('sub-language').click()
  await by('sub-language-untagged').click()
  assert.equal(await rows.count(),1)
  assert.match(await rows.first().getAttribute('title'),/精校注释/)
  await by('sub-format').click()
  await by('sub-format-srt').click()
  await by('no-format').waitFor()
  await by('sub-format').click()
  await by('sub-format-all').click()
  await by('sub-language').click()
  await by('sub-language-zh').click()
  assert.equal(await rows.count(),1)
  assert.equal(server.queries.length,reads)
  assert.deepEqual(server.downloads,[2])
  checks.push('subtitle-bilingual-untagged')
  await search('Many')
  await idle()
  assert.equal(server.headers.filter(id=>id>=20).length,24)
  await panel.locator('.sub-more').click()
  assert.equal(await rows.count(),27)
  assert.deepEqual(server.downloads,[2])
  await search('Broken')
  await idle()
  await by('preview-sub').first().click()
  await panel.getByRole('alert').waitFor()
  assert.equal(await rows.count(),0)
  assert.deepEqual(await tracks(),before)
  checks.push('subtitle-budget-and-preview-failure')

  await search('Retry')
  await idle()
  await rows.first().click()
  await panel.getByRole('alert').waitFor()
  assert.equal(await rows.count(),1)
  assert.deepEqual(await tracks(),before)
  await by('preview-sub').first().click()
  await by('cue-0').waitFor()
  await by('dialogue-back').click()
  assert.deepEqual(server.downloads.slice(-2),[7,7])
  checks.push('subtitle-retry')

  await search('Invalid')
  await idle()
  await rows.first().click()
  await panel.getByRole('alert').waitFor()
  assert.deepEqual(await tracks(),before)
  await until(async()=>await by('sub-language').getAttribute('data-value')==='all')
  assert.equal(await rows.first().getAttribute('title'),'English.eng.ass')
  await search('Cancel')
  await until(()=>server.headers.includes(8))
  await by('back-subs').click()
  await until(()=>server.cancelled.includes(8))
  await by('find-subs').click()
  await search('Invalid')
  await idle()
  assert.equal(await page.locator('[title="Invalid.chs.ass"]').count(),0)
  checks.push('subtitle-invalid-keep-track')

  await search('Body')
  await idle()
  await by('preview-sub').first().click()
  await by('cue-0').waitFor()
  assert.deepEqual(server.downloads.slice(-2),[3,4])
  assert.deepEqual(await tracks(),before)
  await by('apply-preview').click()
  await panel.waitFor({state:'detached'})
  await until(async()=> (await snapshot()).tracks.some(track=>track.selected && track.title==='Body.chs.ass'))
  const saved=await page.evaluate(()=>Object.values(localStorage).some(value=>{
    try {
      const row=JSON.parse(value)
      return row?.provider==='xunlei' && row.id===4 && row.name==='Body.chs.ass'
    } catch {
      return false
    }
  }))
  assert(saved)
  assert.deepEqual(server.downloads,[2,11,7,7,5,3,4])
  checks.push('subtitle-preview-copy')

  await by('back').click()
  await by('player').waitFor({state:'detached'})
  await by('video').first().click()
  await until(async()=> (await snapshot()).tracks.some(track=>track.selected && track.title==='Body.chs.ass'))
  await by('tracks').click()
  await by('find-subs').click()
  await search('Invalid')
  await idle()
  assert.equal(await page.locator('[title="Invalid.chs.ass"]').count(),1)
  assert.deepEqual(server.downloads,[2,11,7,7,5,3,4])
  checks.push('subtitle-new-session')
}
