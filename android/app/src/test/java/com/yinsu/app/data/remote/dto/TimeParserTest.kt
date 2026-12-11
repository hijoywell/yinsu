package com.yinsu.app.data.remote.dto

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/**
 * TimeParser 单元测试。
 *
 * 背景：板端 /api/v1/files 返回的 mod_time 是 Go 的 time.Time 默认序列化格式，
 * 带纳秒尾巴（如 "2017-08-04T09:00:16.432000003Z"），
 * 真机上曾出现 "Unexpected symbol '-' in numeric literal at path: $.entries[0].mod_time" 报错。
 */
class TimeParserTest {

    private fun elem(raw: String) = Json.parseToJsonElement(raw)

    // ---------- 数字形式 ----------

    @Test
    fun `unix seconds as number`() {
        assertEquals(1_500_000_000L, TimeParser.toEpochSeconds(elem("1500000000")))
    }

    @Test
    fun `unix milliseconds as number is not truncated to wrong value`() {
        // 毫秒值不应被当成秒（否则日期会跑到几十万年后）
        assertEquals(1_500_000_000L, TimeParser.toEpochSeconds(elem("1500000000000")))
    }

    @Test
    fun `fractional seconds as number`() {
        assertEquals(1_500_000_000L, TimeParser.toEpochSeconds(elem("1500000000.123")))
    }

    @Test
    fun `non finite numeric strings return null`() {
        for (raw in listOf("NaN", "Infinity", "-Infinity", "+Infinity")) {
            assertNull(raw, TimeParser.toEpochSeconds(elem("\"$raw\"")))
        }
    }

    @Test
    fun `overflowing numbers do not saturate to dates`() {
        for (raw in listOf("1e300", "-1e300", "9223372036854775808", "-9223372036854775809")) {
            assertNull(raw, TimeParser.toEpochSeconds(elem(raw)))
            assertNull(raw, TimeParser.toEpochSeconds(elem("\"$raw\"")))
        }
    }

    @Test
    fun `signed unix seconds and milliseconds use the same threshold`() {
        for (sign in listOf(-1L, 1L)) {
            for (value in listOf(1_500_000_000L, 1_500_000_000_000L)) {
                assertEquals(sign * 1_500_000_000L, TimeParser.toEpochSeconds(elem("${sign * value}")))
                assertEquals(sign * 1_500_000_000L, TimeParser.toEpochSeconds(elem("\"${sign * value}\"")))
            }
            assertEquals(sign * 100_000_000_000L, TimeParser.toEpochSeconds(elem("${sign * 100_000_000_000L}")))
            assertEquals(sign * 100_000_000L, TimeParser.toEpochSeconds(elem("${sign * 100_000_000_001L}")))
        }
    }

    @Test
    fun `negative fractional seconds retain existing truncation`() {
        assertEquals(-1_500_000_000L, TimeParser.toEpochSeconds(elem("-1500000000.123")))
    }

    @Test
    fun `zero is valid but non timestamp JSON values are not`() {
        assertEquals(0L, TimeParser.toEpochSeconds(elem("0")))
        for (raw in listOf("true", "false", "[]", "{}", "null")) {
            assertNull(raw, TimeParser.toEpochSeconds(elem(raw)))
        }
    }

    // ---------- 字符串形式的 ISO 时间（本次修复重点） ----------

    @Test
    fun `iso with Z`() {
        val v = TimeParser.toEpochSeconds(elem("\"2017-08-04T09:00:16Z\""))
        assertEquals(Instant.parse("2017-08-04T09:00:16Z").epochSecond, v)
    }

    @Test
    fun `iso with nanoseconds and Z - the real board format`() {
        // 板端实际返回：9 位纳秒，ISO_DATE_TIME 无法直接解析
        val v = TimeParser.toEpochSeconds(elem("\"2017-08-04T09:00:16.432000003Z\""))
        assertEquals(Instant.parse("2017-08-04T09:00:16Z").epochSecond, v)
    }

    @Test
    fun `iso with nanoseconds and offset`() {
        val v = TimeParser.toEpochSeconds(elem("\"2026-11-18T14:01:05.123456789+08:00\""))
        assertEquals(Instant.parse("2026-11-18T06:01:05Z").epochSecond, v)
    }

    @Test
    fun `iso without nanos and offset`() {
        val v = TimeParser.toEpochSeconds(elem("\"2026-11-18T14:01:05+08:00\""))
        assertEquals(Instant.parse("2026-11-18T06:01:05Z").epochSecond, v)
    }

    @Test
    fun `iso with space instead of T`() {
        val v = TimeParser.toEpochSeconds(elem("\"2026-11-18 14:01:05\""))
        assertEquals(Instant.parse("2026-11-18T14:01:05Z").epochSecond, v)
    }

    @Test
    fun `numeric string`() {
        assertEquals(1_500_000_000L, TimeParser.toEpochSeconds(elem("\"1500000000\"")))
    }

    // ---------- 异常输入不应崩溃 ----------

    @Test
    fun `garbage string returns null`() {
        assertNull(TimeParser.toEpochSeconds(elem("\"not a time\"")))
    }

    @Test
    fun `empty string returns null`() {
        assertNull(TimeParser.toEpochSeconds(elem("\"\"")))
    }

    @Test
    fun `json null returns null`() {
        assertNull(TimeParser.toEpochSeconds(elem("null")))
    }

    @Test
    fun `json object returns null`() {
        assertNull(TimeParser.toEpochSeconds(elem("{}")))
    }
}
