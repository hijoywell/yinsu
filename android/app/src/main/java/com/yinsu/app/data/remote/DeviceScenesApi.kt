package com.yinsu.app.data.remote

import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

private const val DEVICE_SEARCH_TZ = "Asia/Shanghai"

internal class DeviceSceneSession(
    private val stock: HttpUrl,
    token: String,
) {
    val authorization = "Bearer $token"

    private fun url(origin: HttpUrl, endpoint: String, params: Map<String, String>): HttpUrl =
        origin.newBuilder().encodedPath(endpoint).query(null).fragment(null).apply {
            params.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()

    private val companion = stock.newBuilder().port(8081).build()

    fun countsUrl(): HttpUrl = url(companion, "/api/v1/album/scenes", emptyMap())

    fun pageUrl(label: String, offset: Int, limit: Int = 60): HttpUrl = url(
        companion, "/api/v1/album/scenes/photos",
        mapOf("label" to label, "offset" to offset.toString(), "limit" to limit.toString()),
    )

    fun searchUrl(): HttpUrl = url(companion, "/api/v1/album/search", mapOf("tz" to DEVICE_SEARCH_TZ))

    fun searchPageUrl(id: String, offset: Int, limit: Int = 60): HttpUrl = url(
        companion, "/api/v1/album/search/photos",
        mapOf("id" to id, "tz" to DEVICE_SEARCH_TZ, "offset" to offset.toString(), "limit" to limit.toString()),
    )

    fun avatarUrl(id: String): HttpUrl = url(companion, "/api/v1/album/search/avatar", mapOf("id" to id))

    fun thumbUrl(path: String): HttpUrl? = if (isDevicePhotoPath(path)) {
        url(companion, CLOUD_GALLERY_THUMB_PATH, mapOf("path" to path))
    } else null

    fun legacyThumbUrl(path: String): HttpUrl? = if (isDevicePhotoPath(path)) {
        url(companion, "/api/v1/album/scenes/thumb", mapOf("path" to path))
    } else null

    fun originalUrl(path: String): HttpUrl? = if (isDevicePhotoPath(path)) {
        url(stock, "/api/v1/files/download", mapOf("path" to path))
    } else null
}

internal fun isDevicePhotoPath(path: String): Boolean {
    if (!path.startsWith("/photos/")) return false
    val name = path.removePrefix("/photos/")
    return name.isNotEmpty() && !name.startsWith('.') && name.none { it == '/' || it == '\\' || it == '\u0000' }
}

@Serializable
internal data class DeviceScene(val label: String, val count: Int)

@Serializable
internal data class DevicePhoto(
    val path: String,
    val name: String,
    /** Older firmware omits these; the album page still works without them. */
    val size: Long = 0,
    @SerialName("mtime") val modTime: Long? = null,
    val width: Int = 0,
    val height: Int = 0,
)

@Serializable
internal data class DevicePhotoPage(val items: List<DevicePhoto>, val total: Int)

@Serializable
private data class DeviceSceneCounts(val scenes: List<DeviceScene>)

@Serializable
internal data class DeviceSearchAlbum(
    val id: String,
    val title: String,
    val count: Int,
    @SerialName("cover_path") val coverPath: String? = null,
    val avatar: Boolean = false,
    val aliases: List<String> = emptyList(),
)

@Serializable
internal data class DeviceSearchSection(
    val kind: String,
    val title: String,
    val unit: String,
    val albums: List<DeviceSearchAlbum>,
)

@Serializable
internal data class DeviceSearchOverview(
    val sections: List<DeviceSearchSection>,
    @SerialName("metadata_pending") val metadataPending: Boolean = false,
)

internal data class DeviceSearchSnapshot(val overview: DeviceSearchOverview, val legacyScenesOnly: Boolean = false)

internal class DeviceScenesApi(
    private val api: ApiClient,
    private val client: OkHttpClient,
) {
    @Inject constructor(api: ApiClient) : this(api, OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .callTimeout(7, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build())

    fun session(baseUrl: String) = api.sceneSession(baseUrl)

    suspend fun initialSearch(session: DeviceSceneSession): DeviceSearchSnapshot = try {
        DeviceSearchSnapshot(search(session))
    } catch (error: ApiException) {
        if (error.code != 404) throw error
        val scenes = getJson<DeviceSceneCounts>(session, session.countsUrl()).scenes
            .filter { it.count > 0 }.map { DeviceSearchAlbum(it.label, it.label, it.count) }
        DeviceSearchSnapshot(
            DeviceSearchOverview(listOf(DeviceSearchSection("scenes", "智能分类", "类", scenes))),
            legacyScenesOnly = true,
        )
    }

    suspend fun search(session: DeviceSceneSession): DeviceSearchOverview = getJson(session, session.searchUrl())

    suspend fun photos(
        session: DeviceSceneSession,
        id: String,
        offset: Int,
        legacyScenesOnly: Boolean,
        limit: Int = 60,
    ): DevicePhotoPage {
        val url = if (legacyScenesOnly) session.pageUrl(id, offset, limit) else session.searchPageUrl(id, offset, limit)
        return getJson(session, url)
    }

    private suspend inline fun <reified T> getJson(session: DeviceSceneSession, url: HttpUrl): T = get(session, url) { body ->
        try {
            api.json.decodeFromString<T>(body)
        } catch (_: SerializationException) {
            // A response body can contain private paths and album titles.
            throw IOException("Invalid device search response")
        }
    }

    private suspend fun <T> get(
        session: DeviceSceneSession,
        url: HttpUrl,
        decode: (String) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("Authorization", session.authorization).build()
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
                            401, 403 -> throw ApiAuthException("配对已失效")
                            in 200..299 -> {
                                val source = it.body?.source() ?: throw IOException("Empty device search response")
                                if (source.request(1024L * 1024 + 1)) throw IOException("Device search response too large")
                                decode(source.readUtf8())
                            }
                            else -> throw ApiException(it.code, "Device search request failed")
                        }
                    }
                })
            }
        })
    }
}
