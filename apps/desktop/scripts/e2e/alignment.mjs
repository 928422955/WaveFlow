import { createServer } from 'node:http'
import { add,assert,by,checks,dropEvent,execFileSync,mkdirSync,readFileSync,resolve,sandbox,setStage,snapshot,until,writeFileSync } from './runtime.mjs'

function alignmentFixture() {
  const folder=resolve(sandbox,'alignment')
  mkdirSync(folder)
  const drift=process.env.WAVEFLOW_ALIGN==='drift'
  const duration=drift?540:180
  const pcm=Buffer.alloc(duration*4000*2)
  const lines=[]
  const time=ms=>new Date(ms).toISOString().slice(11,23).replace('.',',')
  let seed=127
  function next(limit) {
    seed=(Math.imul(seed,1664525)+1013904223)>>>0
    return (seed>>>8)%limit
  }
  for (let start=8000;start<(duration-10)*1000;) {
    const end=start+1000+next(1300)
    for (let index=start*4;index<end*4;index++) {
      pcm.writeInt16LE(next(5000)-2500,index*2)
    }
    const stamp=value=>time(drift?(value-700)/1.003:value-1600)
    lines.push([lines.length+1,stamp(start)+' --> '+stamp(end),'Line '+lines.length].join('\n'))
    start=end+700+next(2100)
  }
  const captions=resolve(sandbox,'timing.en.srt')
  writeFileSync(captions,lines.join('\n\n')+'\n')
  execFileSync('ffmpeg',['-v','error','-f','lavfi','-i','color=gray:s=320x180:r=10:d='+duration,
    '-f','s16le','-ar','4000','-ac','1','-i','pipe:0','-c:v','libx264','-preset','ultrafast',
    '-ar','48000','-c:a','flac',resolve(folder,'Test 01.mkv')],{input:pcm})
  return {folder,captions}
}

export async function verifyAlignment() {
  const {folder,captions}=alignmentFixture()
  if(process.env.WAVEFLOW_ALIGN!=='stream'){
    await exercise(folder,captions,false)
    return
  }
  const movie=readFileSync(resolve(folder,'Test 01.mkv'))
  const server=createServer((request,response)=>{
    const range=/^bytes=(\d+)-(\d*)$/.exec(request.headers.range??'')
    const start=Number(range?.[1]||0)
    const end=Math.min(Number(range?.[2]||movie.length-1),movie.length-1)
    response.setHeader('Accept-Ranges','bytes')
    response.setHeader('Content-Type','video/x-matroska')
    if(range){
      response.statusCode=206
      response.setHeader('Content-Range','bytes '+start+'-'+end+'/'+movie.length)
    }
    response.end(movie.subarray(start,end+1))
  })
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve))
  const links=resolve(sandbox,'stream')
  mkdirSync(links)
  writeFileSync(resolve(links,'Range.strm'),'http://127.0.0.1:'+server.address().port+'/film.mkv')
  try {await exercise(links,captions,true)}
  finally {server.closeAllConnections();server.close()}
}

async function exercise(folder,captions,network){
  const original=readFileSync(captions,'utf8')
  await add('local','Alignment',folder)
  await by('video').first().click()
  await until(async()=> (await snapshot()).position>0.5)
  await by('toggle').click()
  await until(async()=> (await snapshot()).paused)
  await dropEvent('drop',[captions])
  await until(async()=> (await snapshot()).tracks.some(track=>track.kind==='sub' && track.external && track.selected))
  const before=await snapshot()
  await by('tracks').click()
  await by('sub-style').click()
  await by('dialogue').click()
  setStage('alignment-offer')
  await by('cue-0').waitFor()
  assert(before.duration>=135 && Boolean(before.network)===network && before.avsync!=null && Math.abs(before.avsync)<=0.1)
  await by('auto-align').click()
  setStage('alignment-suggestion')
  if (process.env.WAVEFLOW_ALIGN==='drift') {
    await by('confirm-drift').waitFor()
    const time=async()=>Number(await by('cue-0').getAttribute('data-start'))
    const initial=await time()
    assert(!(await snapshot()).tracks.some(track=>track.calibrated))
    await by('confirm-drift').click()
    await until(async()=>Math.abs(await time()-8)<0.16)
    assert.equal((await snapshot()).subDelay,0)
    await by('undo-align').click()
    await until(async()=>await time()===initial)
    assert.equal(readFileSync(captions,'utf8'),original)
    assert.equal((await snapshot()).position,before.position)
    checks.push('drift-preview-confirm-undo')
    await by('tracks').click()
    await by('back').click()
    return
  }
  await by('confirm-offset').waitFor()
  assert.equal((await snapshot()).subDelay,0)
  await by('syncCut').click()
  assert.equal(await by('confirm-offset').count(),0)
  await by('syncAll').click()
  setStage('alignment-confirm')
  await by('auto-align').click()
  await by('confirm-offset').click()
  await until(async()=> (await snapshot()).subDelay===1.6)
  setStage('alignment-undo')
  await by('undo-align').click()
  await until(async()=> (await snapshot()).subDelay===0)
  const after=await snapshot()
  assert(after.paused)
  assert.equal(after.position,before.position)
  assert.equal(readFileSync(captions,'utf8'),original)
  checks.push('offset-preview-confirm-undo')
  await by('tracks').click()
  await by('back').click()
}
