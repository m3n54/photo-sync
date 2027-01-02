package com.m3n54.photosync.data.media

import android.content.ContentResolver
import android.net.Uri
import java.security.MessageDigest

object ContentHasher {
    const val BUFFER_SIZE = 64 * 1024
    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )

    fun sha256(
        contentResolver: ContentResolver,
        uri: Uri,
        onChunkRead: () -> Unit = {},
        buffer: ByteArray = ByteArray(BUFFER_SIZE)
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val stream = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Tidak dapat membuka file untuk verifikasi hash: $uri")
        stream.use { input ->
            while (true) {
                onChunkRead()
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    fun ByteArray.toHexString(): String {
        val chars = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }
}
