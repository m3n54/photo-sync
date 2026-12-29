package com.m3n54.photosync.domain

sealed interface BackupAlbumTarget {
    data object MatchLocalFolder : BackupAlbumTarget

    data class CustomAlbum(val title: String) : BackupAlbumTarget {
        init {
            require(sanitizeAlbumTitle(title) != null) { "Nama album tidak boleh kosong." }
        }
    }

    data object LibraryOnly : BackupAlbumTarget

    companion object {
        const val MAX_ALBUM_TITLE_LENGTH = 120

        fun sanitizeAlbumTitle(raw: String?): String? {
            if (raw == null) return null
            val cleaned = raw
                .replace(Regex("[\\r\\n\\t]+"), " ")
                .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
                .trim()
                .take(MAX_ALBUM_TITLE_LENGTH)
                .trim()
            return cleaned.takeIf { it.isNotEmpty() }
        }

        fun customAlbumOrNull(raw: String?): CustomAlbum? =
            sanitizeAlbumTitle(raw)?.let { CustomAlbum(it) }
    }
}
