package com.yinsu.app.ui.files

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 生成不重名的文件名："a.jpg" -> "a (1).jpg"，保留扩展名。 */
fun uniqueName(desired: String, existing: Collection<String>): String {
    val name = desired.ifBlank { "未命名" }
    if (name !in existing) return name
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var index = 1
    while (true) {
        val candidate = "$base ($index)$ext"
        if (candidate !in existing) return candidate
        index++
    }
}

/** 拼接远端路径，兼容根目录和末尾斜杠。 */
fun remoteChild(parent: String, name: String): String {
    val base = parent.trimEnd('/')
    return "$base/$name"
}

private val fileDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

fun formatFileTime(epochSeconds: Long?): String? = epochSeconds?.let {
    runCatching {
        Instant.ofEpochSecond(it)
            .atZone(ZoneId.systemDefault())
            .format(fileDateFormatter)
    }.getOrNull()
}
