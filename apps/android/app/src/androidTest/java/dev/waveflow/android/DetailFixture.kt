package dev.waveflow.android

import java.net.InetAddress
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer

internal fun startDetailFixture(server: MockWebServer, app: WaveFlowApp) {
    val art = app.resources.openRawResource(R.drawable.caption_preview).use { it.readBytes() }
    val movie = """{"Id":"film","Type":"Movie","Name":"Sunrise","RunTimeTicks":600000000,
        "ImageTags":{"Primary":"cover"},"BackdropImageTags":["wide"],"Overview":"A day at sea.",
        "MediaSources":[{"Id":"main","Name":"Original","RunTimeTicks":600000000}]}"""
    val series = """{"Id":"show","Type":"Series","Name":"Harbor","IsFolder":true,
        "ImageTags":{"Primary":"cover"},"BackdropImageTags":["wide"],"Overview":"A journey home."}"""
    val episodes = (1..12).joinToString(",") { number ->
        """{"Id":"part$number","Type":"Episode","Name":"Chapter $number","IndexNumber":$number,
            "ParentIndexNumber":1,"RunTimeTicks":600000000,"ImageTags":{"Primary":"cover"}}"""
    }
    server.dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = requireNotNull(request.requestUrl)
            val path = url.encodedPath
            val body = when {
                path == "/Users/AuthenticateByName" -> """{"User":{"Id":"viewer"},"AccessToken":"fixture"}"""
                path == "/Users/viewer/Views" -> """{"Items":[{"Id":"shelf","Type":"CollectionFolder","Name":"Cinema"}]}"""
                path == "/Users/viewer/Items/Resume" -> """{"Items":[]}"""
                path == "/Users/viewer/Items" -> {
                    val items = when (url.queryParameter("IncludeItemTypes")) {
                        "Movie" -> movie
                        "Series" -> series
                        else -> "$movie,$series"
                    }
                    """{"Items":[$items]}"""
                }
                path == "/Shows/show/Seasons" -> """{"Items":[{"Id":"one","Type":"Season","Name":"Season 1","IndexNumber":1}]}"""
                path == "/Shows/show/Episodes" -> """{"Items":[$episodes]}"""
                path == "/Users/viewer/Items/show" -> series
                path == "/Users/viewer/Items/film" || path == "/Items/film/PlaybackInfo" -> movie
                path.endsWith("/Images") -> "[]"
                "/Images/" in path -> return MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(art))
                else -> return MockResponse().setResponseCode(404)
            }
            return MockResponse().setBody(body)
        }
    }
    server.start(InetAddress.getByName("127.0.0.1"), 0)
}
