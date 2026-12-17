package com.m3n54.photosync.data.remote

import android.content.ContentResolver
import android.net.Uri
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException

class ContentUriRequestBody(
    private val contentResolver: ContentResolver,
    private val uri: Uri,
    private val mimeType: String,
    private val offset: Long,
    private val length: Long,
    private val isCancelled: () -> Boolean = { false },
    private val onProgress: (chunkBytesWritten: Long) -> Unit = {}
) : RequestBody() {

    override fun contentType(): MediaType? = mimeType.toMediaTypeOrNull()

    override fun contentLength(): Long = length

    override fun isOneShot(): Boolean = true

    override fun writeTo(sink: BufferedSink) {
        val stream = contentResolver.openInputStream(uri)
            ?: throw IOException("Tidak dapat membuka stream file: $uri")
        stream.use { input ->
            var remainingToSkip = offset
            while (remainingToSkip > 0L) {
                val skipped = input.skip(remainingToSkip)
                if (skipped <= 0L) {
                    if (input.read() == -1) throw IOException("EOF sebelum offset $offset")
                    remainingToSkip -= 1L
                } else {
                    remainingToSkip -= skipped
                }
            }

            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var remaining = length
            var written = 0L
            while (remaining > 0L) {
                if (isCancelled()) throw IOException("Upload dibatalkan")
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read == -1) throw IOException("EOF tak terduga saat membaca chunk")
                sink.write(buffer, 0, read)
                remaining -= read
                written += read
                onProgress(written)
            }
        }
    }

    private companion object {
        const val DEFAULT_BUFFER_SIZE = 64 * 1024
    }
}
