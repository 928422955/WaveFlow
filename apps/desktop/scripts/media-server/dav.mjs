import { serveVideo } from './fixtures.mjs'

/** 嵌套 WebDAV 测试目录可以暂停第二层响应，分别统计目录请求与视频读取。 */
export async function handleDav(request,response,path,fixture) {
  if (request.method==='GET' && path.endsWith('.mkv')) {
    fixture.davVideos++
    serveVideo(request,response)
    return
  }
  if (request.method!=='PROPFIND' || request.headers.depth!=='1') {
    response.writeHead(400).end()
    return
  }
  fixture.davFolders++
  const root=path==='/archive/'
  if (!root && fixture.delayDav) {
    response.once('close',()=>{
      if (!response.writableEnded) {
        fixture.davCancelled=(fixture.davCancelled??0)+1
      }
    })
    await new Promise(resolve=>{fixture.releaseDav=resolve})
  }
  const names=root?['Tide%20Line/']:['S01E02.mkv','S03E09.mkv','S01E01.mkv']
  if (!root && fixture.extraEpisode) {
    names.push('S01E03.mkv')
  }
  const entries=names.map(name=>'<d:response><d:href>'+path+name+'</d:href></d:response>')
  response.writeHead(207,{'Content-Type':'application/xml'}).end('<d:multistatus xmlns:d="DAV:">'+entries.join('')+'</d:multistatus>')
}
