import { serveVideo } from './fixtures.mjs'

/** 仅为合成样片提供设备描述、内容目录、字幕和支持定位的媒体资源。 */
export async function handleDlna(request,response,path,fixture,poster) {
  const stats=fixture.dlna??={offsets:[],streams:0,images:0,captions:0,auth:false,ranged:false}
  stats.auth ||= !!(request.headers.authorization || request.headers.cookie || request.headers['x-emby-token'])
  const service='urn:schemas-upnp-org:service:ContentDirectory:1'
  switch (path) {
    case '/dlna/root.xml':
      response.end('<root><device><friendlyName>Living Room</friendlyName><serviceList><service><serviceType>'+service+'</serviceType><controlURL>browse</controlURL></service></serviceList></device></root>')
      return
    case '/dlna/cover.jpg':
      stats.images++
      response.writeHead(200,{'Content-Type':'image/jpeg'}).end(poster)
      return
    case '/dlna/movie':
      stats.streams++
      stats.ranged ||= !!request.headers.range
      serveVideo(request,response)
      return
    case '/dlna/film.srt':
      stats.captions++
      response.end('1\n00:00:00,300 --> 00:00:20,000\nHarbour\n')
      return
    case '/dlna/browse':
      break
    default:
      response.writeHead(404).end()
      return
  }
  if (request.method!=='POST' || request.headers.soapaction!=='"'+service+'#Browse"') {
    response.writeHead(400).end()
    return
  }
  let body=''
  for await (const chunk of request) {
    body+=chunk
  }
  const id=body.match(/<ObjectID>(.*?)<\/ObjectID>/)?.[1]
  const offset=Number(body.match(/<StartingIndex>(\d+)<\/StartingIndex>/)?.[1])
  const metadata=body.includes('<BrowseFlag>BrowseMetadata</BrowseFlag>')
  const first='<item id="film1"><dc:title>Wind &amp; Sea</dc:title><dc:date>2023-01-01</dc:date><upnp:longDescription>Harbour</upnp:longDescription><upnp:genre>Drama</upnp:genre><upnp:albumArtURI>cover.jpg</upnp:albumArtURI>'+
    '<res protocolInfo="http-get:*:video/x-matroska:*" duration="0:00:30.000">movie?temporary=1</res><res protocolInfo="http-get:*:application/x-subrip:*">film.srt</res></item>'
  let rows=[]
  let total=1
  if (metadata) {
    rows=id==='film1'?[first]:[]
  } else {
    switch (id) {
      case '0':
        rows=['<container id="A&amp;B"><dc:title>Films</dc:title></container>']
        break
      case 'A&amp;B':
        stats.offsets.push(offset)
        total=3
        rows=offset===0?[first,'<item id="music"><dc:title>Album</dc:title><res protocolInfo="http-get:*:audio/aac:*">album.aac</res></item>']:
          ['<item id="film2"><dc:title>Port</dc:title><res protocolInfo="http-get:*:video/mp4:*">movie</res></item>']
        break
      default:
        response.writeHead(400).end()
        return
    }
  }
  const update=stats.changePage && offset>0?5:4
  const xml='<DIDL-Lite xmlns:dc="dc" xmlns:upnp="upnp">'+rows.join('')+'</DIDL-Lite>'
  response.writeHead(200,{'Content-Type':'text/xml'}).end('<s:Envelope xmlns:s="soap"><s:Body><u:BrowseResponse xmlns:u="'+service+'"><Result>'+
    xml.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;')+'</Result><NumberReturned>'+rows.length+'</NumberReturned><TotalMatches>'+total+
    '</TotalMatches><UpdateID>'+update+'</UpdateID></u:BrowseResponse></s:Body></s:Envelope>')
}
