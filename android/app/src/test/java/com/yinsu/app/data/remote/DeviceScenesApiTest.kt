package com.yinsu.app.data.remote

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class DeviceScenesApiTest {
    @Test fun mediaUrlsTargetThePairedHostAndPreservePathEncoding() {
        val api = ApiClient()
        val base = "http://192.168.42.1:18080"
        api.updateSession(base, "fixture")
        val session = requireNotNull(api.sceneSession(base))
        val photo = "/photos/山水 + #?.jpg"
        assertEquals(8081, session.countsUrl().port)
        assertEquals("192.168.42.1", session.countsUrl().host)
        val page = session.pageUrl("风景", 60)
        assertEquals("/api/v1/album/scenes/photos", page.encodedPath)
        assertEquals("风景", page.queryParameter("label"))
        assertEquals("60", page.queryParameter("offset"))
        val overview = session.searchUrl()
        assertEquals(8081, overview.port)
        assertEquals("/api/v1/album/search", overview.encodedPath)
        assertEquals("tz=Asia%2FShanghai", overview.encodedQuery)
        val id = "person:数字 + #?"
        val searchPage = session.searchPageUrl(id, 60)
        assertEquals(8081, searchPage.port)
        assertEquals("/api/v1/album/search/photos", searchPage.encodedPath)
        assertEquals(id, searchPage.queryParameter("id"))
        assertEquals("Asia/Shanghai", searchPage.queryParameter("tz"))
        assertEquals("60", searchPage.queryParameter("offset"))
        assertEquals("60", searchPage.queryParameter("limit"))
        val avatar = session.avatarUrl(id)
        assertEquals(8081, avatar.port)
        assertEquals("/api/v1/album/search/avatar", avatar.encodedPath)
        assertEquals(id, avatar.queryParameter("id"))
        assertEquals(setOf("id"), avatar.queryParameterNames)
        val thumb = requireNotNull(session.thumbUrl(photo))
        assertEquals(8081, thumb.port)
        assertEquals("/api/v1/album/media/thumb", thumb.encodedPath)
        assertEquals(photo, thumb.queryParameter("path"))
        val legacyThumb = requireNotNull(session.legacyThumbUrl(photo))
        assertEquals("/api/v1/album/scenes/thumb", legacyThumb.encodedPath)
        assertEquals(photo, legacyThumb.queryParameter("path"))
        val original = requireNotNull(session.originalUrl(photo))
        assertEquals(18080, original.port)
        assertEquals("/api/v1/files/download", original.encodedPath)
        assertEquals(photo, original.queryParameter("path"))
        assertEquals("Bearer fixture", session.authorization)
    }

    @Test fun mediaPathsAndSessionAreBoundToTheDeclaredDevice() {
        val api = ApiClient()
        val base = "http://192.168.4.1:8080"
        api.updateSession(base, "fixture")
        assertNull(api.sceneSession("http://192.168.42.1:8080"))
        val session = requireNotNull(api.sceneSession(base))
        for (bad in listOf("/photos/../album.db", "/photos/.hidden", "/photos/nested/a.jpg", "/photos/a\\b.jpg", "/photos/", "http://test/photos/a.jpg")) {
            assertNull(session.thumbUrl(bad))
            assertNull(session.legacyThumbUrl(bad))
            assertNull(session.originalUrl(bad))
        }
        api.clearToken()
        assertNull(api.sceneSession(base))
    }

    @Test fun overviewAndPagingUseThePairedContractWithNoExtraRequests() = runBlocking {
        val fixture = Fixture { url ->
            when (url.encodedPath) {
                "/api/v1/album/search" -> 200 to """{
                    "sections":[
                        {"kind":"people","title":"人物","unit":"位","albums":[{"id":"person:1","title":"人物 1","count":100,"cover_path":"/photos/山水.jpg","avatar":true,"aliases":["家人"]}]},
                        {"kind":"scenes","title":"智能分类","unit":"类","albums":[]},
                        {"kind":"places","title":"地点","unit":"处","albums":[]},
                        {"kind":"times","title":"时间","unit":"组","albums":[]}
                    ],"metadata_pending":true
                }"""
                "/api/v1/album/search/photos" -> 200 to pageJson
                else -> error("Unexpected fixture route: ${url.encodedPath}")
            }
        }
        val initial = fixture.api.initialSearch(fixture.session)
        assertFalse(initial.legacyScenesOnly)
        assertTrue(initial.overview.metadataPending)
        assertEquals(listOf("people", "scenes", "places", "times"), initial.overview.sections.map { it.kind })
        assertTrue(initial.overview.sections.drop(1).all { it.albums.isEmpty() })
        val album = initial.overview.sections.first().albums.single()
        assertEquals(DeviceSearchAlbum("person:1", "人物 1", 100, "/photos/山水.jpg", true, listOf("家人")), album)
        assertEquals(1, fixture.requests.size)

        val page = fixture.api.photos(fixture.session, album.id, 60, legacyScenesOnly = false)
        assertEquals(437, page.total)
        assertEquals(listOf(DevicePhoto("/photos/山水.jpg", "山水.jpg", 42, 1790000000, 320, 240)), page.items)
        assertEquals("person:1", fixture.requests.last().first.queryParameter("id"))
        assertEquals("60", fixture.requests.last().first.queryParameter("offset"))
        assertTrue(fixture.requests.all { (url, auth) -> url.port == 8081 && auth == "Bearer fixture" })
    }

    @Test fun onlyAnInitialSearch404AllowsLegacySceneLabelsAndPaging() = runBlocking {
        val fixture = Fixture { url ->
            when (url.encodedPath) {
                "/api/v1/album/search" -> 404 to ""
                "/api/v1/album/scenes" -> 200 to """{"scenes":[{"label":"风景 + 海","count":437},{"label":"空","count":0}]}"""
                "/api/v1/album/scenes/photos" -> 200 to pageJson
                else -> error("Unexpected fixture route: ${url.encodedPath}")
            }
        }
        val initial = fixture.api.initialSearch(fixture.session)
        assertTrue(initial.legacyScenesOnly)
        assertFalse(initial.overview.metadataPending)
        val album = initial.overview.sections.single().albums.single()
        assertEquals("风景 + 海", album.id)
        fixture.api.photos(fixture.session, album.id, 0, legacyScenesOnly = true)
        assertEquals(listOf("/api/v1/album/search", "/api/v1/album/scenes", "/api/v1/album/scenes/photos"),
            fixture.requests.map { it.first.encodedPath })
        assertEquals("风景 + 海", fixture.requests.last().first.queryParameter("label"))
        assertNull(fixture.requests.last().first.queryParameter("id"))

        // Polling an already-loaded board must not switch it to the old firmware contract.
        val refreshFailure = runCatching { fixture.api.search(fixture.session) }.exceptionOrNull() as ApiException
        assertEquals(404, refreshFailure.code)
        assertEquals(4, fixture.requests.size)
        Unit
    }

    @Test fun authenticationAndServiceFailuresDoNotMasqueradeAsLegacyFirmware() = runBlocking {
        for (status in listOf(401, 403, 503)) {
            val fixture = Fixture { status to "" }
            val failure = runCatching { fixture.api.initialSearch(fixture.session) }.exceptionOrNull()
            if (status == 503) assertEquals(status, (failure as ApiException).code)
            else assertTrue(failure is ApiAuthException)
            assertEquals(listOf("/api/v1/album/search"), fixture.requests.map { it.first.encodedPath })
        }
    }

    private class Fixture(reply: (HttpUrl) -> Pair<Int, String>) {
        private val base = "http://192.168.42.1:8080"
        val requests = CopyOnWriteArrayList<Pair<HttpUrl, String?>>()
        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url to request.header("Authorization")
            val (code, json) = reply(request.url)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                .body(json.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val api = DeviceScenesApi(ApiClient().apply { updateSession(base, "fixture") }, client)
        val session = requireNotNull(api.session(base))
    }

    private companion object {
        const val pageJson = """{"items":[{"path":"/photos/山水.jpg","name":"山水.jpg","size":42,"mtime":1790000000,"width":320,"height":240}],"total":437}"""
    }
}
