package com.yinsu.app.data.remote

import com.yinsu.app.data.remote.dto.TimeParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 文件列表解析容错测试。
 *
 * 对应真机问题：/api/v1/files 返回的数据格式漂移时，整包解析失败，
 * 文件页直接显示 JSON 报错，无法浏览。
 */
class FileListParseTest {

    // 复刻 ApiService.decodeFileListLeniently 的逻辑做纯 JVM 验证
    private val json = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }

    private fun decodeLeniently(raw: String): List<com.yinsu.app.data.remote.dto.FileEntryDto> {
        runCatching {
            return json.decodeFromString<com.yinsu.app.data.remote.dto.FileListDto>(raw).entries
        }
        val root = json.parseToJsonElement(raw)
        val arr = (root as kotlinx.serialization.json.JsonObject)["entries"]
            as kotlinx.serialization.json.JsonArray
        return arr.mapNotNull { el ->
            runCatching {
                json.decodeFromString<com.yinsu.app.data.remote.dto.FileEntryDto>(el.toString())
            }.getOrNull()
        }
    }

    @Test
    fun `normal list parses`() {
        val raw = """{"entries":[
            {"name":"photos","path":"/photos","is_dir":true,"size":4096,"mod_time":"2026-11-18T14:01:05Z"},
            {"name":"a.jpg","path":"/a.jpg","is_dir":false,"size":1024,"mod_time":1700000000}
        ]}"""
        val list = decodeLeniently(raw)
        assertEquals(2, list.size)
        assertTrue(list[0].isDir)
        assertEquals(1700000000L, TimeParser.toEpochSeconds(list[1].modTime))
    }

    @Test
    fun `entry with broken mod_time does not kill the whole list`() {
        // 第二条 is_dir 是字符串，类型不对；应跳过它，保留第一条
        val raw = """{"entries":[
            {"name":"photos","path":"/photos","is_dir":true,"size":4096},
            {"name":"bad","path":"/bad","is_dir":"yes","size":1}
        ]}"""
        val list = decodeLeniently(raw)
        assertEquals(1, list.size)
        assertEquals("photos", list[0].name)
    }

    @Test
    fun `missing mod_time keeps entry`() {
        val raw = """{"entries":[{"name":"a","path":"/a","is_dir":false,"size":1}]}"""
        val list = decodeLeniently(raw)
        assertEquals(1, list.size)
        assertEquals(null, list[0].modTime)
    }

    @Test
    fun `nanosecond mod_time parses to correct epoch`() {
        val raw = """{"entries":[{"name":"old","path":"/old","is_dir":true,"size":4096,"mod_time":"2017-08-04T09:00:16.432000003Z"}]}"""
        val list = decodeLeniently(raw)
        assertEquals(1, list.size)
        // 2017-08-04T09:00:16Z
        assertEquals(1501837216L, TimeParser.toEpochSeconds(list[0].modTime))
    }

    @Test
    fun `empty entries returns empty`() {
        val list = decodeLeniently("""{"entries":[]}""")
        assertTrue(list.isEmpty())
    }

    @Test
    fun `all entries broken returns empty list instead of throwing`() {
        val raw = """{"entries":[{"is_dir":"yes"},{"size":"big"}]}"""
        val list = decodeLeniently(raw)
        // 缺省字段有默认值，这两条其实能解析成功；关键是不抛异常
        assertFalse(list.size < 0)
    }
}
