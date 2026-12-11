package com.yinsu.app.data.remote

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class CloudGalleryApiTest {
    @Test
    fun companionUsesPairedBearerAndPinsEncodedThumbsToTheCompanion() = runBlocking {
        Loopback { 200 to legacyPage() }.use { stock ->
            Loopback { 200 to companionPage() }.use { companion ->
                val api = gallery(stock, companion.port)
                val page = api.list(stock.base, 0, refresh = true)
                assertEquals(GalleryEndpoint.Companion, page.endpoint)
                assertEquals(3, page.list.total)
                val item = page.list.items.single()
                assertEquals("photo", item.type)
                assertEquals("1790000000", item.modTime.toString())
                val request = companion.requests.single()
                assertEquals("Bearer fixture", request.auth)
                assertEquals("/api/v1/album/media", request.url.encodedPath)
                assertEquals("all", request.url.queryParameter("type"))
                assertEquals("60", request.url.queryParameter("limit"))
                assertEquals("0", request.url.queryParameter("offset"))
                assertEquals("1", request.url.queryParameter("refresh"))
                val thumb = page.thumbUrl(item.path).toHttpUrl()
                assertEquals(companion.port, thumb.port)
                assertEquals(CLOUD_GALLERY_THUMB_PATH, thumb.encodedPath)
                assertEquals("/photos/山水 + #?.jpg", thumb.queryParameter("path"))
                assertNull(thumb.queryParameter("size"))
                assertTrue(stock.requests.isEmpty())
            }
        }
    }

    @Test
    fun missingCompanionUsesStockAndPinsPaginationWithoutReprobing() = runBlocking {
        Loopback { 200 to legacyPage() }.use { stock ->
            val status = AtomicInteger(404)
            Loopback { status.get() to companionPage() }.use { companion ->
                val api = gallery(stock, companion.port)
                val first = api.list(stock.base, 0)
                assertEquals(GalleryEndpoint.Legacy, first.endpoint)
                val next = api.list(stock.base, 1, endpoint = first.endpoint)
                assertEquals(1, next.offset) // Older stock responses may omit offset/limit.
                assertEquals(GalleryEndpoint.Legacy, next.endpoint)
                assertEquals(1, companion.requests.size)
                assertEquals(listOf("0", "1"), stock.requests.map { it.url.queryParameter("offset") })
                assertTrue(stock.requests.all { it.auth == "Bearer fixture" && it.url.encodedPath == "/api/v1/media" })
                val thumb = next.thumbUrl(next.list.items.single().path).toHttpUrl()
                assertEquals(stock.port, thumb.port)
                assertEquals("/api/v1/media/thumb", thumb.encodedPath)

                // A manual refresh can discover updated firmware without disturbing an existing chain.
                status.set(200)
                assertEquals(GalleryEndpoint.Legacy, api.list(stock.base, 0).endpoint)
                assertEquals(GalleryEndpoint.Companion, api.list(stock.base, 0, refresh = true).endpoint)
                assertEquals(2, companion.requests.size)
            }
        }
    }

    @Test
    fun actualConnectionRefusalUsesStock() = runBlocking {
        Loopback { 200 to legacyPage() }.use { stock ->
            val closedPort = ServerSocket(0).use { it.localPort }
            assertEquals(GalleryEndpoint.Legacy, gallery(stock, closedPort).list(stock.base, 0).endpoint)
            assertEquals(1, stock.requests.size)
        }
    }

    @Test
    fun authServerErrorsAndNonAdvancingPagesAreNotFallbacks() = runBlocking {
        Loopback { 200 to legacyPage() }.use { stock ->
            val status = AtomicInteger(401)
            Loopback { status.get() to """{"items":[],"total":120,"offset":0,"limit":60}""" }.use { companion ->
                val api = gallery(stock, companion.port)
                assertTrue(runCatching { api.list(stock.base, 0) }.exceptionOrNull() is ApiAuthException)
                status.set(503)
                val serverError = runCatching { api.list(stock.base, 0) }.exceptionOrNull() as ApiException
                assertEquals(503, serverError.code)
                status.set(200)
                assertTrue(runCatching { api.list(stock.base, 0) }.exceptionOrNull() is IOException)
                // A later 404 does not switch an in-progress companion chain to the stock index.
                status.set(404)
                val append = runCatching { api.list(stock.base, 60, endpoint = GalleryEndpoint.Companion) }
                assertEquals(404, (append.exceptionOrNull() as ApiException).code)
                assertTrue(stock.requests.isEmpty())
            }
        }
    }

    @Test
    fun companionTimeoutCompletesWithoutStockFallback() = runBlocking {
        val release = CountDownLatch(1)
        Loopback { 200 to legacyPage() }.use { stock ->
            Loopback { release.await(); 200 to companionPage() }.use { companion ->
                try {
                    val result = runCatching { gallery(stock, companion.port).list(stock.base, 0) }
                    assertTrue(result.exceptionOrNull() is InterruptedIOException)
                    assertTrue(stock.requests.isEmpty())
                } finally {
                    release.countDown()
                }
            }
        }
    }

    private fun gallery(stock: Loopback, companionPort: Int): CloudGalleryApi {
        val client = ApiClient().apply { updateSession(stock.base, "fixture") }
        return CloudGalleryApi(client, companionPort)
    }

    private fun companionPage() = """{"items":[{"path":"/photos/山水 + #?.jpg","name":"山水 + #?.jpg","type":"photo","size":42,"mod_time":1790000000}],"total":3,"offset":0,"limit":60}"""
    private fun legacyPage() = """{"items":[{"path":"/videos/b.mp4","type":"video","size":42}],"total":3}"""

    private data class Incoming(val url: okhttp3.HttpUrl, val auth: String?)

    // Android's JVM test compiler exposes standard sockets, but not the JDK-specific HttpServer.
    private class Loopback(private val reply: () -> Pair<Int, String>) : AutoCloseable {
        private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newCachedThreadPool()
        val port: Int = server.localPort
        val base: String = "http://127.0.0.1:$port"
        val requests = CopyOnWriteArrayList<Incoming>()

        init {
            executor.execute {
                while (!server.isClosed) {
                    val client = try { server.accept() } catch (_: IOException) { break }
                    client.use {
                        try { handle(it) } catch (_: IOException) { /* The timeout fixture closes its socket. */ }
                    }
                }
            }
        }

        private fun handle(client: Socket) {
            client.soTimeout = 5_000
            val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
            val path = reader.readLine()?.split(' ', limit = 3)?.getOrNull(1) ?: return
            var auth: String? = null
            while (true) {
                val line = reader.readLine()?.takeIf { it.isNotEmpty() } ?: break
                if (line.substringBefore(':').equals("Authorization", ignoreCase = true)) {
                    auth = line.substringAfter(':').trim()
                }
            }
            requests += Incoming("$base$path".toHttpUrl(), auth)
            val (status, text) = reply()
            val body = text.toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 $status Fixture\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            client.getOutputStream().apply {
                write(headers.toByteArray(Charsets.US_ASCII))
                write(body)
                flush()
            }
        }

        override fun close() {
            server.close()
            executor.shutdownNow()
        }
    }
}
