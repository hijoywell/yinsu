package com.yinsu.app.data.local

import java.io.File
import java.io.IOException

/** Read-only view of primary shared storage, independent of the storage permission. */
internal class SharedStorageFiles(root: File) {
    private val requestedRoot = root.absoluteFile.toPath()
    private val rootPath = root.canonicalFile.toPath()

    fun list(parent: File): List<File> {
        val directory = checkedFile(parent)
        return (directory.listFiles() ?: throw IOException("无法读取此目录"))
            .mapNotNull { child -> runCatching { checkedFile(child) }.getOrNull() }
            .filter { it.isDirectory || it.isFile }
    }

    fun open(file: File) = checkedFile(file).let {
        if (!it.isFile) throw IOException("无法打开本地文件")
        it.inputStream()
    }

    private fun checkedFile(file: File): File {
        val requested = file.absoluteFile.toPath()
        val path = if (requested.startsWith(requestedRoot)) {
            rootPath.resolve(requestedRoot.relativize(requested))
        } else requested
        if (!path.startsWith(rootPath) || path != path.normalize() || path != file.canonicalFile.toPath()) {
            throw IOException("无法访问此路径")
        }
        if (path != rootPath) {
            val parts = rootPath.relativize(path)
            if (parts.any { it.toString().startsWith('.') } ||
                (parts.nameCount >= 2 && parts.getName(0).toString() == "Android" &&
                    parts.getName(1).toString() in setOf("data", "obb"))
            ) throw IOException("无法访问此路径")
        }
        return path.toFile()
    }
}
