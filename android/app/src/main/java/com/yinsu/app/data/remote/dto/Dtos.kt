package com.yinsu.app.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** GET /api/v1/device/connect_info —— 无鉴权，用于引导页自动填 PIN */
@Serializable
data class ConnectInfoDto(
    val ssid: String = "GreatProduct",
    @SerialName("ap_pass") val apPass: String = "",
    val host: String = "192.168.4.1",
    val port: Int = 8080,
    val gateway: String = "192.168.4.1",
    @SerialName("pairing_pin") val pairingPin: String? = null,
    @SerialName("default_pin") val defaultPin: String? = null,
    @SerialName("pin_required") val pinRequired: Boolean = true,
    @SerialName("storage_root") val storageRoot: String? = null,
)

/** GET /api/v1/device/info */
@Serializable
data class DeviceInfoDto(
    val version: String = "",
    @SerialName("ap_ssid") val apSsid: String = "",
    @SerialName("ap_gateway") val apGateway: String = "",
    @SerialName("storage_root") val storageRoot: String = "",
    @SerialName("storage_source") val storageSource: String = "emmc",
    val disk: DiskDto? = null,
    val wifi: WifiInfoDto? = null,
    @SerialName("pairing_required") val pairingRequired: Boolean = false,
    @SerialName("far_field_ready") val farFieldReady: Boolean = false,
)

@Serializable
data class DiskDto(
    @SerialName("total_bytes") val totalBytes: Long = 0,
    @SerialName("used_bytes") val usedBytes: Long = 0,
    @SerialName("free_bytes") val freeBytes: Long = 0,
)

@Serializable
data class WifiInfoDto(
    val mode: String = "",
    val ip: String = "",
    val ssid: String = "",
)

/** POST /api/v1/auth/pair */
@Serializable
data class PairRequest(val pin: String)

@Serializable
data class PairResponse(val token: String = "")

/** GET /api/v1/media */
@Serializable
data class MediaListDto(
    val items: List<MediaItemDto>,
    val total: Int,
    val offset: Int? = null,
    val limit: Int? = null,
)

@Serializable
data class MediaItemDto(
    val path: String = "",
    val name: String = "",
    val size: Long = 0,
    @SerialName("mod_time") val modTime: kotlinx.serialization.json.JsonElement? = null,
    val type: String = "",
    val width: Int? = null,
    val height: Int? = null,
    val duration: Double? = null,
)

/** GET /api/v1/files */
@Serializable
data class FileListDto(
    val entries: List<FileEntryDto> = emptyList(),
)

/**
 * 文件条目。
 *
 * mod_time 用 JsonElement 接收：板端可能返回数字、字符串、甚至缺字段，
 * 用具体类型（Long/String）会让整个列表解析失败。解析失败时降级为 null。
 *
 * size 同理：板端对目录可能返回非数字，用 coerceInputValues 兜底为 0。
 */
@Serializable
data class FileEntryDto(
    val path: String = "",
    val name: String = "",
    @SerialName("is_dir") val isDir: Boolean = false,
    val size: Long = 0,
    @SerialName("mod_time") val modTime: kotlinx.serialization.json.JsonElement? = null,
)

/** GET /api/v1/storage */
@Serializable
data class StorageDto(
    val current: String = "emmc",
    @SerialName("sd_available") val sdAvailable: Boolean = false,
    @SerialName("emmc_root") val emmcRoot: String = "",
    @SerialName("sd_root") val sdRoot: String = "",
    @SerialName("total_bytes") val totalBytes: Long = 0,
    @SerialName("used_bytes") val usedBytes: Long = 0,
)

/** GET /api/v1/wifi/status */
@Serializable
data class WifiStatusDto(
    val mode: String = "",
    val ip: String = "",
    val ssid: String = "",
)

/** GET /api/v1/record/status */
@Serializable
data class RecordStatusDto(
    val mode: String = "",
    val recording: Boolean = false,
    @SerialName("far_field_ready") val farFieldReady: Boolean = false,
    @SerialName("elapsed_ms") val elapsedMs: Long = 0,
    @SerialName("daemon_version") val daemonVersion: String? = null,
    @SerialName("far_field_bin") val farFieldBin: String? = null,
)

/** 通用错误 */
@Serializable
data class ErrorDto(
    val error: String? = null,
    val message: String? = null,
)
