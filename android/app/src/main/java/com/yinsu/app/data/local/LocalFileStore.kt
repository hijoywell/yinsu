package com.yinsu.app.data.local

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.yinsu.app.domain.model.FileEntry
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

/** Browse primary shared storage read-only, or manage a user-selected SAF folder. */
@Singleton
class LocalFileStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val resolver: ContentResolver get() = context.contentResolver
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasSharedStorageAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    fun prefersSharedStorage(): Boolean = prefs.getBoolean(KEY_SHARED_STORAGE, true)

    fun preferSharedStorage() {
        prefs.edit().putBoolean(KEY_SHARED_STORAGE, true).apply()
    }

    @Suppress("DEPRECATION")
    private fun sharedDirectory(): File = Environment.getExternalStorageDirectory()

    fun sharedRootUri(): Uri? = if (hasSharedStorageAccess()) Uri.fromFile(sharedDirectory()) else null

    fun treeUri(): Uri? = prefs.getString(KEY_TREE_URI, null)
        ?.let(Uri::parse)

    fun grantedRootUri(): Uri? = treeUri()?.takeIf { tree ->
        resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
    }?.let { tree -> DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)) }

    /** Saves a readable folder grant; it may be read-only. */
    fun setTree(uri: Uri): Boolean {
        val readWrite = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val granted = runCatching {
            resolver.takePersistableUriPermission(uri, readWrite)
        }.isSuccess || runCatching {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.isSuccess
        if (granted) {
            val old = treeUri()
            if (old != null && old != uri) {
                runCatching {
                    resolver.releasePersistableUriPermission(old, readWrite)
                }.onFailure {
                    runCatching {
                        resolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
            }
            prefs.edit().putString(KEY_TREE_URI, uri.toString()).putBoolean(KEY_SHARED_STORAGE, false).apply()
        }
        return granted
    }

    fun clearTree() {
        treeUri()?.let { uri ->
            val readWrite = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { resolver.releasePersistableUriPermission(uri, readWrite) }
                .onFailure {
                    runCatching {
                        resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
        }
        prefs.edit().remove(KEY_TREE_URI).remove(KEY_SHARED_STORAGE).apply()
    }

    fun canWriteTree(): Boolean = treeUri()?.let { uri ->
        resolver.persistedUriPermissions.any {
            it.uri == uri && it.isWritePermission
        }
    } ?: false

    suspend fun rootName(uri: Uri): String = withContext(Dispatchers.IO) {
        if (uri.scheme == "file") "手机存储" else queryName(uri) ?: "本地文件夹"
    }

    suspend fun list(parent: Uri): List<FileEntry> = withContext(Dispatchers.IO) {
        if (parent.scheme == "file") {
            val entries = sharedFiles().list(sharedFile(parent)).map { child ->
                FileEntry(
                    path = Uri.fromFile(child).toString(),
                    name = child.name,
                    isDir = child.isDirectory,
                    size = if (child.isDirectory) 0L else child.length(),
                    modTime = child.lastModified().takeIf { it > 0L }?.div(1000L),
                )
            }
            return@withContext entries.sortedWith(filesOrder)
        }
        val tree = treeUri() ?: throw IOException("尚未选择本地文件夹")
        val parentId = DocumentsContract.getDocumentId(parent)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val projection = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )
        val out = mutableListOf<FileEntry>()
        resolver.query(childrenUri, projection, null, null, null)?.use { c ->
            val idCol = c.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
            val nameCol = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            val mimeCol = c.getColumnIndex(Document.COLUMN_MIME_TYPE)
            val sizeCol = c.getColumnIndex(Document.COLUMN_SIZE)
            val modCol = c.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
            if (idCol < 0 || nameCol < 0) return@use
            while (c.moveToNext()) {
                val docId = c.getString(idCol) ?: continue
                val name = c.getString(nameCol) ?: continue
                val mime = if (mimeCol >= 0) c.getString(mimeCol) else null
                val isDir = mime == Document.MIME_TYPE_DIR
                val size = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol) else -1L
                val lastModified = if (modCol >= 0 && !c.isNull(modCol)) {
                    c.getLong(modCol).takeIf { it > 0L }?.div(1000L)
                } else null
                out += FileEntry(
                    path = DocumentsContract.buildDocumentUriUsingTree(tree, docId).toString(),
                    name = name,
                    isDir = isDir,
                    size = size,
                    modTime = lastModified,
                )
            }
        }
        out.sortedWith(filesOrder)
    }

    suspend fun createFolder(parent: Uri, name: String): Uri = withContext(Dispatchers.IO) {
        createDocument(parent, name, Document.MIME_TYPE_DIR)
    }

    suspend fun createFile(parent: Uri, name: String, mimeType: String): Uri = withContext(Dispatchers.IO) {
        createDocument(parent, name, mimeType)
    }

    suspend fun delete(uri: Uri) = withContext(Dispatchers.IO) {
        requireDocumentUri(uri)
        val ok = DocumentsContract.deleteDocument(resolver, uri)
        if (!ok) throw IOException("删除失败")
    }

    fun openInput(uri: Uri): InputStream = if (uri.scheme == "file") {
        sharedFiles().open(sharedFile(uri))
    } else resolver.openInputStream(uri) ?: throw IOException("无法打开本地文件")

    fun openOutput(uri: Uri): OutputStream {
        requireDocumentUri(uri)
        return resolver.openOutputStream(uri, "w") ?: throw IOException("无法写入本地文件")
    }

    private fun sharedFiles(): SharedStorageFiles {
        if (!hasSharedStorageAccess()) throw SecurityException("所有文件访问权限未开启")
        return SharedStorageFiles(sharedDirectory())
    }

    private fun sharedFile(uri: Uri): File = File(uri.path ?: throw IOException("无法访问此路径"))

    private fun requireDocumentUri(uri: Uri) {
        if (uri.scheme != "content") throw SecurityException("手机存储仅供浏览。要编辑文件，请选择文件夹授权。")
    }

    private fun createDocument(parent: Uri, name: String, mimeType: String): Uri {
        requireDocumentUri(parent)
        return DocumentsContract.createDocument(resolver, parent, mimeType, name)
            ?: throw IOException("无法创建「$name」")
    }

    private fun queryName(uri: Uri): String? {
        return runCatching {
            resolver.query(
                uri,
                arrayOf(Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
        }.getOrNull()
    }

    private companion object {
        const val PREFS = "local_files"
        const val KEY_TREE_URI = "tree_uri"
        const val KEY_SHARED_STORAGE = "prefer_shared_storage"
        val filesOrder = compareByDescending<FileEntry> { it.isDir }.thenBy { it.name.lowercase() }
    }
}
