package com.yinsu.app.data.remote.dto

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * 板端 mod_time 的各种形式（Go time.Time 序列化 / 模板拼接 / 自定义 MarshalJSON 混用）：
 *
 *  1500000000                       Unix 秒
 *  1500000000.123                   带小数的 Unix 秒
 *  1500000000000                    Unix 毫秒（★ 不能当秒处理）
 *  "1500000000"                     数字字符串
 *  "2017-08-04T09:00:16Z"           标准 ISO
 *  "2017-08-04T09:00:16.432000003Z" Go 默认格式，9 位纳秒（★ 主要崩溃点）
 *  "2026-11-18T14:01:05+08:00"      带时区偏移
 *  "2026-11-18 14:01:05"            RFC3339 的空格变体，无时区则按 UTC
 *
 * 任何无法识别的输入都返回 null，绝不抛异常——时间只用于展示和排序，
 * 不该因为它让整个文件列表加载失败。
 */
object TimeParser {

    /** 小于该值视为秒，大于视为毫秒（1e11 秒 ≈ 公元 5138 年，不会误判） */
    private const val MILLIS_THRESHOLD = 100_000_000_000L

    private val FRACTION = Regex("""(\.\d{1,9})\d*""")
    private val SPACE_SEPARATOR = Regex("""^(\d{4}-\d{2}-\d{2}) (\d{2}:\d{2}:\d{2})""")

    fun toEpochSeconds(v: JsonElement?): Long? {
        val prim = v as? JsonPrimitive ?: return null
        val raw = prim.content.trim()
        if (raw.isEmpty()) return null

        // 1) 纯数字（秒 / 毫秒，可能带小数）
        raw.toDoubleOrNull()?.let { return normalizeNumeric(it) }

        // 2) 字符串形式的 ISO 时间
        return parseIso(raw)
    }

    /**
     * 数值归一化到秒。毫秒值会降到秒，避免时间戳跑到公元 49xxx 年导致排序错乱。
     */
    private fun normalizeNumeric(value: Double): Long? {
        // Double.toLong() silently maps NaN to zero and saturates overflow.
        if (!value.isFinite() || value <= Long.MIN_VALUE.toDouble() || value >= Long.MAX_VALUE.toDouble()) {
            return null
        }
        val long = value.toLong()
        return if (long > MILLIS_THRESHOLD || long < -MILLIS_THRESHOLD) long / 1000 else long
    }

    private fun parseIso(text: String): Long? {
        // 先把纳秒尾巴截到毫秒精度，ISO_DATE_TIME 只认最多 9 位，
        // 但部分版本对 9 位后的处理不一致，统一截断更稳。
        val trimmed = text.replace(FRACTION) { m -> m.groupValues[1] }

        // 2.1) 标准带时区格式（Z / +08:00 / -05:00）
        runCatching { return OffsetDateTime.parse(trimmed, DateTimeFormatter.ISO_DATE_TIME).toEpochSecond() }
        runCatching {
            return Instant.from(DateTimeFormatter.ISO_DATE_TIME.parse(trimmed)).epochSecond
        }

        // 2.2) 空格分隔的变体，如 "2026-11-18 14:01:05"
        val spaced = SPACE_SEPARATOR.replace(trimmed) { m ->
            m.groupValues[1] + "T" + m.groupValues[2]
        }
        if (spaced != trimmed) {
            runCatching {
                return OffsetDateTime.parse(spaced, DateTimeFormatter.ISO_DATE_TIME).toEpochSecond()
            }
            runCatching {
                // 无时区信息：按板子的本地时区解释，板子默认 UTC
                val ldt = LocalDateTime.parse(spaced, DateTimeFormatter.ISO_DATE_TIME)
                return ldt.atOffset(ZoneOffset.UTC).toEpochSecond()
            }
            runCatching {
                val ldt = LocalDateTime.parse(spaced, DateTimeFormatter.ISO_DATE_TIME)
                return ldt.atZone(ZoneId.systemDefault()).toEpochSecond()
            }
        }

        // 2.3) 只有日期，"2026-11-18"
        runCatching {
            return java.time.LocalDate.parse(trimmed).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        }

        return null
    }
}
