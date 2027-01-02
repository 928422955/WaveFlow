import { add, assert, by, mediaServer, page, setMediaServer, setStage, startMediaServer, until } from './runtime.mjs'

export async function seasonFolders() {
  setMediaServer(await startMediaServer())
  const server=mediaServer.fixture
  const folder=(Id,Name)=>({Id,Name,Type:'Folder',IsFolder:true})
  const episodes=prefix=>[2,1].map(number=>({Id:prefix+number,Type:'Video',Name:'海岸.S05E0'+number+'.mkv'}))
  const entries=[
    {Id:'show',Type:'Series',Name:'海岸',ProductionYear:2026},
    {Id:'film',Type:'Movie',Name:'潮线'},
    folder('hd','第 5 季 - 1080p WEB-DL HDR H265 DDP 5.1 Atmos'),
    folder('uhd','Season 5 - 2160p'),folder('misc','花絮')
  ]
  server.home={fn:{entries,reads:0}}
  server.seasonFolders={
    hd:{items:episodes('hd'),reads:0},uhd:{items:episodes('uhd'),reads:0},
    misc:{items:[{Id:'misc1',Type:'Video',Name:'访谈'}],reads:0}
  }
  await add('fn','Library',mediaServer.url+'/')
  const show=by('folder').filter({hasText:'海岸'})
  await show.waitFor()
  await by('tab-unwatched').click()
  await show.waitFor()
  assert.equal(await by('folder').count(),1)
  await by('tab-catalog').click()
  await show.waitFor()
  assert.equal(await by('folder').count(),1)
  await by('search').fill('1080p')
  await until(async()=>await by('folder').count()===0)
  await by('search').clear()
  await by('tab-folders').click()
  const hd=by('folder').filter({hasText:'1080p'})
  const misc=by('folder').filter({hasText:'花絮'})
  await hd.waitFor()
  await until(async()=>await by('folder-link').count()===2)
  assert.equal(server.seasonFolders.misc.reads,0)
  assert.equal(server.seasonFolders.hd.reads,1)
  await misc.click()
  await by('video').filter({hasText:'访谈'}).waitFor()
  await by('tab-shows').click()
  await show.click()
  await by('season').click()
  await by('season-folder:uhd').waitFor()
  await by('season-folder:hd').click()
  await by('episode-title').filter({hasText:'#01'}).waitFor()
  assert.equal(await by('video').count(),2)
  await by('season').click()
  await by('season-season:show:season1').click()
  await by('episode-title').filter({hasText:'Zulu'}).waitFor()
  setStage('folder-correction')
  await by('tab-folders').click()
  await misc.click({button:'right'})
  await by('folder-match').click()
  await by('folder-show').filter({hasText:'海岸'}).click()
  await by('folder-number').fill('4')
  await by('folder-save').click()
  await misc.filter({hasText:'海岸'}).waitFor()
  await page.reload()
  await show.waitFor()
  await by('tab-folders').click()
  await misc.filter({hasText:'海岸'}).waitFor()
  assert.equal(server.seasonFolders.misc.reads,1)
  await misc.click({button:'right'})
  await by('folder-reset').click()
  await until(async()=>await misc.filter({hasText:'海岸'}).count()===0)
  setStage('folder-retry')
  server.seasonFolders.hd.failed=true
  await hd.click({button:'right'})
  await by('folder-rescan').click()
  await by('folder-scan-error').waitFor()
  await hd.filter({hasText:'海岸'}).waitFor()
  server.seasonFolders.hd.failed=false
  server.seasonFolders.hd.items=[{Id:'unknown',Type:'Video',Name:'S05E01'}]
  await hd.click({button:'right'})
  await by('folder-rescan').click()
  await until(async()=>await hd.filter({hasText:'海岸'}).count()===0)
}
