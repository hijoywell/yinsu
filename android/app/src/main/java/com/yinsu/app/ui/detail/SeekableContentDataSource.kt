package com.yinsu.app.ui.detail

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.EOFException
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * 基于 ParcelFileDescriptor + FileChannel 的 64 位可随机定位 DataSource。
 * 解决系统自带 ContentDataSource 在 >2GB/4GB 大文件及 MKV 尾部索引跳转时抛出
 * ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE 的问题。
 */
@UnstableApi
internal class SeekableContentDataSource(
    private val context: Context,
) : BaseDataSource(/* isNetwork = */ false) {

    private var uri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null
    private var fis: FileInputStream? = null
    private var channel: FileChannel? = null
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        val targetUri = dataSpec.uri
        uri = targetUri
        transferInitializing(dataSpec)

        if (targetUri.scheme != ContentResolver.SCHEME_CONTENT) {
            throw IOException("Unsupported scheme: ${targetUri.scheme}")
        }

        val descriptor = context.contentResolver.openFileDescriptor(targetUri, "r")
            ?: throw IOException("Could not open file descriptor for $targetUri")
        pfd = descriptor

        val input = FileInputStream(descriptor.fileDescriptor)
        fis = input
        val ch = input.channel
        channel = ch

        val fileSize = ch.size()
        if (dataSpec.position > fileSize) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        ch.position(dataSpec.position)

        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, (fileSize - dataSpec.position).coerceAtLeast(0L))
        } else {
            (fileSize - dataSpec.position).coerceAtLeast(0L)
        }

        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val ch = channel ?: return C.RESULT_END_OF_INPUT

        val toRead = minOf(length.toLong(), bytesRemaining).toInt()
        val bb = ByteBuffer.wrap(buffer, offset, toRead)
        val read = try {
            ch.read(bb)
        } catch (e: EOFException) {
            -1
        }
        if (read <= 0) {
            if (bytesRemaining > 0L) return C.RESULT_END_OF_INPUT
            return C.RESULT_END_OF_INPUT
        }
        bytesRemaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try {
            channel?.close()
        } finally {
            channel = null
            try {
                fis?.close()
            } finally {
                fis = null
                try {
                    pfd?.close()
                } finally {
                    pfd = null
                    if (opened) {
                        opened = false
                        transferEnded()
                    }
                }
            }
        }
    }

    class Factory(private val context: Context) : DataSource.Factory {
        override fun createDataSource(): DataSource = SeekableContentDataSource(context.applicationContext)
    }
}
