package com.yinsu.app.data.ble

/**
 * BLE 透传协议（OM6626A ble_app_photovault）
 *
 * 帧格式（小端）：A5 5A | cmd | len | payload[len] | crc8
 *   crc8：poly 0x07，init 0xFF，覆盖 cmd..payload 最后一字节
 *   响应帧 cmd = 请求 cmd | 0x80
 *
 * 服务 0xFF01：写 0xFF02（手机→设备），通知 0xFF03（设备→手机）
 */
object BleProtocol {

    const val SYNC0 = 0xA5
    const val SYNC1 = 0x5A
    const val MAX_PAYLOAD = 96

    // 命令码
    const val CMD_WAKE_AP = 0x01
    const val CMD_KEEPALIVE = 0x02
    const val CMD_GET_STATUS = 0x03
    const val CMD_SET_SSID_PSK = 0x04
    const val CMD_GET_SSID_PSK = 0x05
    const val CMD_UNBIND = 0x06
    const val CMD_RESET_AP = 0x07
    const val CMD_ACTIVITY = 0x08
    const val CMD_BUSY_LEASE = 0x09
    const val CMD_ENTER_DFU = 0x7F

    // 状态码
    const val ST_OK = 0
    const val ST_REJECT = 1
    const val ST_BAD_PARAM = 2
    const val ST_STORAGE = 3

    fun crc8(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): Int {
        var crc = 0xFF
        for (i in from until to) {
            crc = crc xor (bytes[i].toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 0x80) != 0) {
                    ((crc shl 1) xor 0x07) and 0xFF
                } else {
                    (crc shl 1) and 0xFF
                }
            }
        }
        return crc and 0xFF
    }

    fun encode(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(payload.size <= MAX_PAYLOAD) { "payload too long" }
        val body = ByteArray(2 + payload.size)
        body[0] = cmd.toByte()
        body[1] = payload.size.toByte()
        payload.copyInto(body, 2)
        val frame = ByteArray(body.size + 3)
        frame[0] = SYNC0.toByte()
        frame[1] = SYNC1.toByte()
        body.copyInto(frame, 2)
        frame[frame.size - 1] = crc8(body).toByte()
        return frame
    }

    fun buildSsidPskPayload(ssid: String, psk: String): ByteArray {
        require(ssid.toByteArray().size <= 31) { "SSID 过长" }
        require(psk.toByteArray().size <= 63) { "PSK 过长" }
        val out = ByteArray(96)
        ssid.toByteArray().copyInto(out, 0)
        psk.toByteArray().copyInto(out, 32)
        return out
    }

    data class Status(
        val apState: Int,
        val bonded: Boolean,
        val connected: Boolean,
        val encrypted: Boolean,
        val connIntervalMs: Double,
        val latency: Int,
        val timeoutMs: Double,
        val rssi: Int?,
        val apAck: Boolean,
    )

    /** 解析通知帧，返回 (cmd, payload)；CRC 错返回 null */
    fun parseFrame(data: ByteArray): Pair<Int, ByteArray>? {
        if (data.size < 5) return null
        var i = 0
        while (i + 1 < data.size) {
            if (data[i] == SYNC0.toByte() && data[i + 1] == SYNC1.toByte()) break
            i++
        }
        if (i + 4 > data.size) return null
        val cmd = data[i + 2].toInt() and 0xFF
        val len = data[i + 3].toInt() and 0xFF
        val total = 4 + len + 1
        if (i + total > data.size) return null
        val crc = data[i + total - 1].toInt() and 0xFF
        if (crc8(data, i + 2, i + 4 + len) != crc) return null
        return cmd to data.copyOfRange(i + 4, i + 4 + len)
    }

    fun parseStatus(payload: ByteArray): Status? {
        if (payload.size < 13) return null
        val b = payload
        val interval = ((b[5].toInt() and 0xFF) shl 8 or (b[4].toInt() and 0xFF))
        val latency = ((b[7].toInt() and 0xFF) shl 8 or (b[6].toInt() and 0xFF))
        val timeout = ((b[9].toInt() and 0xFF) shl 8 or (b[8].toInt() and 0xFF))
        val rssiRaw = b[11].toInt() and 0xFF
        return Status(
            apState = b[1].toInt() and 0xFF,
            bonded = b[2].toInt() == 1,
            connected = b[3].toInt() == 1,
            encrypted = b[4].toInt() == 1,
            connIntervalMs = interval * 1.25,
            latency = latency,
            timeoutMs = timeout * 10.0,
            rssi = if (rssiRaw == 0x7F) null else if (rssiRaw >= 0x80) rssiRaw - 256 else rssiRaw,
            apAck = b[12].toInt() == 1,
        )
    }

    fun apStateText(state: Int): String = when (state) {
        0 -> "AP 关闭"
        1 -> "AP 启动中"
        2 -> "AP 在线"
        3 -> "AP 关机准备中"
        4 -> "AP 状态未确认"
        5 -> "AP 关机结果未确认"
        else -> "AP 未知($state)"
    }

    // GATT UUID
    val SERVICE_UUID: java.util.UUID =
        java.util.UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb")
    val WRITE_UUID: java.util.UUID =
        java.util.UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb")
    val NOTIFY_UUID: java.util.UUID =
        java.util.UUID.fromString("0000ff03-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: java.util.UUID =
        java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val DEVICE_NAME = "GreatProduct"
}
