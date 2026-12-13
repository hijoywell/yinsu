package com.yinsu.app.data.remote

import com.yinsu.app.data.remote.dto.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 板端 REST 接口封装。
 * 板端服务：magdiskd / wireless-diskd，默认 http://192.168.4.1:8080
 */
@Singleton
class ApiService @Inject constructor(
    private val client: ApiClient,
) {

    // ---------- 设备 ----------

    suspend fun connectInfo(): ConnectInfoDto = withContext(Dispatchers.IO) {
        client.decode(client.getRaw("/api/v1/device/connect_info", withAuth = false))
    }

    suspend fun deviceInfo(): DeviceInfoDto = withContext(Dispatchers.IO) {
        client.decode(client.getRaw("/api/v1/device/info"))
    }

    suspend fun pair(pin: String): String = withContext(Dispatchers.IO) {
        val body = client.encode(PairRequest(pin))
        val resp: PairResponse = client.decode(client.postRaw("/api/v1/auth/pair", body, withAuth = false))
        resp.token
    }

    // ---------- 媒体 ----------

    suspend fun listMedia(
        type: String = "all",
        offset: Int = 0,
        limit: Int = 100,
    ): MediaListDto = withContext(Dispatchers.IO) {
        client.decode(
            client.getRaw(
                "/api/v1/media",
                mapOf("type" to type, "offset" to offset.toString(), "limit" to limit.toString()),
            ),
        )
    }

    fun thumbUrl(path: String, size: Int = 400): String =
        "${client.baseUrl}/api/v1/media/thumb?path=${encode(path)}&size=$size"

    fun videoPreviewUrl(path: String): String =
        "${client.baseUrl}/api/v1/media/video_preview?path=${encode(path)}"

    fun downloadUrl(path: String): String =
        "${client.baseUrl}/api/v1/files/download?path=${encode(path)}"

    fun authHeaders(): Map<String, String> {
        val tok = client.currentToken()
        return if (tok.isNotEmpty()) mapOf("Authorization" to "Bearer $tok") else emptyMap()
    }

    // ---------- 文件 ----------

    suspend fun listFiles(path: String): FileListDto = withContext(Dispatchers.IO) {
        val raw = client.getRaw("/api/v1/files", mapOf("path" to path))
        decodeFileListLeniently(raw)
    }

    /**
     * 逐条解析文件列表。
     *
     * 板端偶发返回非严格 JSON（例如 mod_time 缺引号、字段类型漂移），
     * 整包 decode 失败会让整个文件页崩成红字。这里改为逐条解析：
     * 单条坏掉就跳过，其余正常展示，并在日志里留下痕迹。
     */
    private fun decodeFileListLeniently(raw: String): FileListDto {
        // 先按标准格式整体解析，绝大多数情况走这条快路径
        runCatching { return client.decode<FileListDto>(raw) }
            .onFailure { android.util.Log.w("ApiService", "文件列表整体解析失败，降级逐条解析", it) }

        val root = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw) }.getOrNull()
            ?: throw kotlinx.serialization.SerializationException("文件列表响应不是合法 JSON")

        val array = (root as? kotlinx.serialization.json.JsonObject)
            ?.get("entries") as? kotlinx.serialization.json.JsonArray
            ?: throw kotlinx.serialization.SerializationException("文件列表响应缺少 entries 字段")

        val entries = buildList {
            var skipped = 0
            array.forEach { el ->
                runCatching {
                    client.decode<FileEntryDto>(el.toString())
                }.onSuccess {
                    add(it)
                }.onFailure {
                    skipped++
                    android.util.Log.w("ApiService", "跳过无法解析的文件条目: $el", it)
                }
            }
            if (skipped > 0) {
                android.util.Log.w("ApiService", "文件列表共 ${array.size} 条，跳过 $skipped 条")
            }
        }
        return FileListDto(entries = entries)
    }

    suspend fun mkdir(path: String) = withContext(Dispatchers.IO) {
        client.postRaw("/api/v1/files/mkdir", client.encode(mapOf("path" to path)))
        Unit
    }

    suspend fun deletePath(path: String) = withContext(Dispatchers.IO) {
        // The board reports unlink failures inside the body, with either status 200 or 5xx: the
        // photo library is mounted read-only, so "deleted" must never be assumed from HTTP alone.
        val body = try {
            client.deleteRaw("/api/v1/files", mapOf("path" to path))
        } catch (e: ApiException) {
            throw java.io.IOException(deleteFailureReason(e.message), e)
        }
        if (body.contains("\"error\"")) throw java.io.IOException(deleteFailureReason(body))
        Unit
    }

    private fun deleteFailureReason(raw: String?): String =
        if (raw != null && raw.contains("read-only", ignoreCase = true)) "设备相册为只读，无法删除" else "删除失败"

    // ---------- 存储 ----------

    suspend fun storageInfo(): StorageDto = withContext(Dispatchers.IO) {
        client.decode(client.getRaw("/api/v1/storage"))
    }

    suspend fun setStorage(target: String): StorageDto = withContext(Dispatchers.IO) {
        client.decode(client.postRaw("/api/v1/storage", client.encode(mapOf("target" to target))))
    }

    // ---------- WiFi ----------

    suspend fun wifiStatus(): WifiStatusDto = withContext(Dispatchers.IO) {
        client.decode(client.getRaw("/api/v1/wifi/status"))
    }

    suspend fun wifiJoinSta(ssid: String, psk: String) = withContext(Dispatchers.IO) {
        runCatching {
            client.postRaw("/api/v1/wifi/sta", client.encode(mapOf("ssid" to ssid, "psk" to psk)))
        }
        Unit
    }

    suspend fun wifiRestoreAp() = withContext(Dispatchers.IO) {
        runCatching { client.postRaw("/api/v1/wifi/ap") }
        Unit
    }

    // ---------- 录音 ----------

    suspend fun recordStatus(): RecordStatusDto = withContext(Dispatchers.IO) {
        client.decode(client.getRaw("/api/v1/record/status"))
    }

    suspend fun recordStart(
        mode: String = "far_field",
        channels: Int? = null,
        sampleRate: Int? = null,
        beamforming: Boolean? = null,
        denoise: Boolean? = null,
        doa: Boolean? = null,
        saveRaw: Boolean = false,
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val payload = buildMap<String, kotlinx.serialization.json.JsonElement> {
            put("mode", kotlinx.serialization.json.JsonPrimitive(mode))
            channels?.let { put("channels", kotlinx.serialization.json.JsonPrimitive(it)) }
            sampleRate?.let { put("sample_rate", kotlinx.serialization.json.JsonPrimitive(it)) }
            beamforming?.let { put("beamforming", kotlinx.serialization.json.JsonPrimitive(it)) }
            denoise?.let { put("denoise", kotlinx.serialization.json.JsonPrimitive(it)) }
            doa?.let { put("doa", kotlinx.serialization.json.JsonPrimitive(it)) }
            if (saveRaw) put("save_raw", kotlinx.serialization.json.JsonPrimitive(true))
        }
        val body = kotlinx.serialization.json.JsonObject(payload).toString()
        val raw = runCatching { client.postRaw("/api/v1/record/start", body) }.getOrDefault("")
        parseSimpleMap(raw)
    }

    suspend fun recordStop(): Map<String, String> = withContext(Dispatchers.IO) {
        val raw = runCatching { client.postRaw("/api/v1/record/stop") }.getOrDefault("")
        parseSimpleMap(raw)
    }

    // ---------- 工具 ----------

    private fun parseSimpleMap(raw: String): Map<String, String> = runCatching {
        val el = kotlinx.serialization.json.Json.parseToJsonElement(raw)
        (el as? kotlinx.serialization.json.JsonObject)?.entries?.associate { (k, v) ->
            k to (v as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        } ?: emptyMap()
    }.getOrDefault(emptyMap())

    private fun encode(s: String): String = "http://x/".toHttpUrl().newBuilder()
        .addQueryParameter("p", s).build().queryParameter("p").orEmpty()
}
