package com.yinsu.app.data.remote

import com.yinsu.app.data.remote.dto.MediaListDto
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

internal const val CLOUD_GALLERY_PORT = 8081
internal const val CLOUD_GALLERY_THUMB_PATH = "/api/v1/album/media/thumb"
internal const val CLOUD_GALLERY_PAGE_SIZE = 60

internal enum class GalleryEndpoint(val listPath: String, val thumbPath: String) {
    Companion("/api/v1/album/media", CLOUD_GALLERY_THUMB_PATH),
    Legacy("/api/v1/media", "/api/v1/media/thumb"),
}

internal class CloudGallerySession(val stock: HttpUrl, token: String) {
    val authorization = "Bearer $token"
}

internal data class RemoteGalleryPage(
    val list: MediaListDto,
    val offset: Int,
    val endpoint: GalleryEndpoint,
    val base: HttpUrl,
) {
    fun thumbUrl(path: String): String = base.newBuilder()
        .encodedPath(endpoint.thumbPath).query(null).fragment(null)
        .addQueryParameter("path", path).build().toString()
}

@Singleton
class CloudGalleryApi internal constructor(
    private val api: ApiClient,
    private val companionPort: Int,
) {
    @Inject constructor(api: ApiClient) : this(api, CLOUD_GALLERY_PORT)

    private val companionClient = galleryClient(connectSeconds = 2, callSeconds = 4)
    // Stock can take ~14 s to list a gallery. Bound it without changing transfer/timeouts elsewhere.
    private val stockClient = galleryClient(connectSeconds = 3, callSeconds = 15)
    private val legacyUntil = ConcurrentHashMap<HttpUrl, Long>()

    internal suspend fun list(
        baseUrl: String,
        offset: Int,
        refresh: Boolean = false,
        endpoint: GalleryEndpoint? = null,
    ): RemoteGalleryPage {
        require(offset >= 0)
        require(offset == 0 || endpoint != null) { "Pagination must keep the first page's endpoint" }
        val session = api.gallerySession(baseUrl) ?: throw ApiAuthException("认证失效，请重新配对")
        if (endpoint != null) return getPage(session, endpoint, offset, refresh = false)

        if (!refresh && (legacyUntil[session.stock]?.minus(System.nanoTime()) ?: 0L) > 0L) {
            return getPage(session, GalleryEndpoint.Legacy, offset, refresh = false)
        }
        try {
            return getPage(session, GalleryEndpoint.Companion, offset, refresh).also {
                legacyUntil.remove(session.stock)
            }
        } catch (e: IOException) {
            if (!companionUnavailable(e)) throw e
        }
        return getPage(session, GalleryEndpoint.Legacy, offset, refresh = false).also {
            legacyUntil[session.stock] = System.nanoTime() + TimeUnit.MINUTES.toNanos(1)
        }
    }

    private suspend fun getPage(
        session: CloudGallerySession,
        endpoint: GalleryEndpoint,
        offset: Int,
        refresh: Boolean,
    ): RemoteGalleryPage {
        val base = if (endpoint == GalleryEndpoint.Companion) {
            session.stock.newBuilder().port(companionPort).build()
        } else session.stock
        val url = base.newBuilder().encodedPath(endpoint.listPath).query(null).fragment(null)
            .addQueryParameter("type", "all")
            .addQueryParameter("offset", offset.toString())
            .addQueryParameter("limit", CLOUD_GALLERY_PAGE_SIZE.toString())
            .apply { if (refresh) addQueryParameter("refresh", "1") }
            .build()
        val request = Request.Builder().url(url).header("Authorization", session.authorization).build()
        val client = if (endpoint == GalleryEndpoint.Companion) companionClient else stockClient
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching {
                        response.use {
                            when (it.code) {
                                401, 403 -> throw ApiAuthException("认证失效，请重新配对")
                                in 200..299 -> Unit
                                else -> throw ApiException(it.code, "相册请求失败 (HTTP ${it.code})")
                            }
                            val source = it.body?.source() ?: throw IOException("相册响应为空")
                            if (source.request(1024L * 1024 + 1)) throw IOException("相册响应过大")
                            val dto = try {
                                api.json.decodeFromString<MediaListDto>(source.readUtf8())
                            } catch (_: SerializationException) {
                                // A response body can contain private filenames. Do not include it in errors.
                                throw IOException("相册响应格式错误")
                            }
                            val returnedOffset = dto.offset ?: offset
                            val limit = dto.limit ?: CLOUD_GALLERY_PAGE_SIZE
                            if ((endpoint == GalleryEndpoint.Companion && (dto.offset == null || dto.limit == null)) ||
                                returnedOffset != offset || dto.total < 0 || limit <= 0 ||
                                dto.items.size > minOf(limit, CLOUD_GALLERY_PAGE_SIZE) ||
                                dto.items.any { !it.path.startsWith('/') } ||
                                (dto.items.isEmpty() && returnedOffset < dto.total)
                            ) throw IOException("相册分页响应无效")
                            RemoteGalleryPage(dto, returnedOffset, endpoint, base)
                        }
                    })
                }
            })
        }
    }
}

private fun galleryClient(connectSeconds: Long, callSeconds: Long) = OkHttpClient.Builder()
    .connectTimeout(connectSeconds, TimeUnit.SECONDS)
    .callTimeout(callSeconds, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()

// A timeout, "network unreachable", auth error, or 5xx is not evidence of old firmware.
internal fun companionUnavailable(error: IOException): Boolean =
    (error is ApiException && error.code == 404) || generateSequence<Throwable>(error) { it.cause }.any {
        it is ConnectException && it.message?.contains("refused", ignoreCase = true) == true
    }
