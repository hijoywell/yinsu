package com.yinsu.app.data.remote

import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** 认证失败（401/403），上层可据此提示重新配对 */
class ApiAuthException(message: String) : IOException(message)

/** 业务错误（非 2xx） */
class ApiException(val code: Int, message: String) : IOException(message)

@Singleton
class ApiClient @Inject constructor() {

    @PublishedApi
    internal val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }

    private val defaultClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /** 下载/上传用的长超时 client */
    private val transferClient: OkHttpClient = defaultClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(5, TimeUnit.MINUTES)
        .build()

    @Volatile
    var baseUrl: String = DEFAULT_BASE_URL

    @Volatile
    private var token: String = ""

    @Synchronized
    fun updateSession(baseUrl: String, token: String) {
        this.baseUrl = baseUrl.trimEnd('/')
        this.token = token
    }

    @Synchronized
    fun clearToken() {
        token = ""
    }

    @Synchronized
    internal fun sceneSession(expectedBaseUrl: String): DeviceSceneSession? {
        if (expectedBaseUrl.trimEnd('/') != baseUrl || token.isBlank()) return null
        return baseUrl.toHttpUrlOrNull()?.let { DeviceSceneSession(it, token) }
    }

    @Synchronized
    internal fun gallerySession(expectedBaseUrl: String): CloudGallerySession? {
        if (expectedBaseUrl.trimEnd('/') != baseUrl || token.isBlank()) return null
        return baseUrl.toHttpUrlOrNull()?.let { CloudGallerySession(it, token) }
    }

    @Synchronized
    internal fun galleryThumbnailAuthorization(url: okhttp3.HttpUrl): String? {
        if (token.isBlank()) return null
        val base = baseUrl.toHttpUrlOrNull() ?: return null
        return if (url.scheme == base.scheme && url.host == base.host && url.port == CLOUD_GALLERY_PORT) {
            "Bearer $token"
        } else null
    }

    fun hasToken(): Boolean = token.isNotEmpty()

    fun currentToken(): String = token

    val transferClientRef: OkHttpClient get() = transferClient

    // ---------- 基础请求 ----------

    private fun url(path: String): String {
        val b = baseUrl.trimEnd('/')
        return if (path.startsWith("http")) path else "$b$path"
    }

    private fun Request.Builder.auth(): Request.Builder {
        if (token.isNotEmpty()) header("Authorization", "Bearer $token")
        return this
    }

    private fun execute(request: Request, withAuth: Boolean = true): String {
        val client = defaultClient
        client.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (withAuth && (resp.code == 401 || resp.code == 403)) {
                throw ApiAuthException("认证失效，请重新配对")
            }
            if (!resp.isSuccessful) {
                throw ApiException(resp.code, parseError(body) ?: "HTTP ${resp.code}")
            }
            return body
        }
    }

    private fun parseError(body: String): String? = runCatching {
        json.decodeFromString<com.yinsu.app.data.remote.dto.ErrorDto>(body)
            .let { it.message ?: it.error }
    }.getOrNull()

    fun getRaw(path: String, query: Map<String, String> = emptyMap(), withAuth: Boolean = true): String {
        val u = url(path).toHttpUrlOrNull()?.let { b ->
            var builder = b.newBuilder()
            query.forEach { (k, v) -> builder = builder.addQueryParameter(k, v) }
            builder.build()
        } ?: throw IOException("bad url: $path")
        val req = Request.Builder().url(u).get().let { if (withAuth) it.auth() else it }.build()
        return execute(req, withAuth)
    }

    fun postRaw(
        path: String,
        jsonBody: String? = null,
        withAuth: Boolean = true,
    ): String {
        val body: RequestBody = (jsonBody ?: "").toRequestBody(JSON_MEDIA)
        val req = Request.Builder().url(url(path)).post(body)
            .let { if (withAuth) it.auth() else it }.build()
        return execute(req, withAuth)
    }

    fun postForm(
        path: String,
        query: Map<String, String>,
        formBody: RequestBody,
        withAuth: Boolean = true,
    ): String {
        val u = url(path).toHttpUrlOrNull()?.let { b ->
            var builder = b.newBuilder()
            query.forEach { (k, v) -> builder = builder.addQueryParameter(k, v) }
            builder.build()
        } ?: throw IOException("bad url: $path")
        val req = Request.Builder().url(u).post(formBody)
            .let { if (withAuth) it.auth() else it }.build()
        return execute(req, withAuth)
    }

    /** 上传等长耗时请求，使用 5 分钟读写超时的 transfer client。 */
    fun postFormTransfer(
        path: String,
        query: Map<String, String>,
        formBody: RequestBody,
        withAuth: Boolean = true,
    ): String {
        val u = url(path).toHttpUrlOrNull()?.let { b ->
            var builder = b.newBuilder()
            query.forEach { (k, v) -> builder = builder.addQueryParameter(k, v) }
            builder.build()
        } ?: throw IOException("bad url: $path")
        val req = Request.Builder().url(u).post(formBody)
            .let { if (withAuth) it.auth() else it }.build()
        transferClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (withAuth && (resp.code == 401 || resp.code == 403)) {
                throw ApiAuthException("认证失效，请重新配对")
            }
            if (!resp.isSuccessful) {
                throw ApiException(resp.code, parseError(body) ?: "HTTP ${resp.code}")
            }
            return body
        }
    }

    fun deleteRaw(path: String, query: Map<String, String>): String {
        val u = url(path).toHttpUrlOrNull()?.let { b ->
            var builder = b.newBuilder()
            query.forEach { (k, v) -> builder = builder.addQueryParameter(k, v) }
            builder.build()
        } ?: throw IOException("bad url: $path")
        val req = Request.Builder().url(u).delete().auth().build()
        return execute(req)
    }

    /** 探活，不抛异常 */
    fun health(baseUrlOverride: String? = null): Boolean = runCatching {
        val base = (baseUrlOverride ?: baseUrl).trimEnd('/')
        val req = Request.Builder().url("$base/health").get().build()
        val client = defaultClient.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
        client.newCall(req).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    fun decodeList(jsonStr: String): Map<String, kotlinx.serialization.json.JsonElement> =
        json.parseToJsonElement(jsonStr) as? kotlinx.serialization.json.JsonObject ?: emptyMap()

    inline fun <reified T> decode(body: String): T = try {
        json.decodeFromString<T>(body)
    } catch (e: kotlinx.serialization.SerializationException) {
        // 附带 body 片段，方便定位是板端返回了什么格式的数据
        val preview = if (body.length > 300) body.take(300) + "…(共 ${body.length} 字符)" else body
        throw kotlinx.serialization.SerializationException(
            "${e.message} | 响应内容: $preview",
            e,
        )
    }
    inline fun <reified T> encode(value: T): String =
        json.encodeToString(kotlinx.serialization.serializer<T>(), value)

    companion object {
        const val DEFAULT_HOST = "192.168.4.1"
        const val DEFAULT_PORT = 8080
        const val DEFAULT_BASE_URL = "http://$DEFAULT_HOST:$DEFAULT_PORT"
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
