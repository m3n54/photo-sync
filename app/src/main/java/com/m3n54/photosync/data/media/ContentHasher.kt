package com.m3n54.photosync.data.media

import android.content.ContentResolver
import android.net.Uri
import java.security.MessageDigest

object ContentHasher {
    private const val BUFFER_SIZE = 64 * 1024

    fun sha256(
        contentResolver: ContentResolver,
        uri: Uri,
        onChunkRead: () -> Unit = {}
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val stream = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Tidak dapat membuka file untuk verifikasi hash: $uri")
        stream.use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                onChunkRead()
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }
}
