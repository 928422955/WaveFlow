import {createServer} from 'node:http'
import {add,assert,by,checks,fixture,page,readFileSync,resolve,setStage,sleep,until} from './runtime.mjs'

export async function posterStream(){
  const movie=readFileSync(resolve(fixture,'WaveFlow 01.mkv'))
  let reads=0
  const server=createServer((request,response)=>{
    if(request.method==='PROPFIND'){
      response.writeHead(207,{'Content-Type':'application/xml'})
      response.end('<D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/Test.mkv</D:href></D:response></D:multistatus>')
      return
    }
    if(request.url!=='/dav/Test.mkv'){
      response.writeHead(404).end()
      return
    }
    reads++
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
  try {
    await add('dav','Preview','http://127.0.0.1:'+server.address().port+'/dav/')
    setStage('no-background-fetch')
    await by('video').first().hover()
    await sleep(1650)
    assert.equal(reads,0)
    await by('my-lists').hover()
    await page.evaluate(()=>localStorage.setItem('poster.network','on'))
    setStage('range-preview')
    await by('video').first().hover()
    await by('poster-clip').waitFor()
    await until(async()=>await by('poster-clip').evaluate(image=>image.naturalWidth>0))
    assert(reads>0)
    await by('my-lists').hover()
    await by('poster-clip').waitFor({state:'detached'})
    assert.equal((await page.evaluate(()=>window.__TAURI_INTERNALS__.invoke('personal_shelf'))).length,0)
    checks.push('network-preview-opt-in-no-history')
  }finally{
    server.closeAllConnections()
    server.close()
  }
}
