package dev.voicebot.tv.library

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * library.json is replaced by renaming a synced temp file over it.
 * The previous file stays in place until that rename, so a kill cannot leave an empty list.
 */
internal object LibraryFiles {
    fun load(dest: File): LibrarySnapshot {
        if (dest.isFile) {
            val text = read(dest)
            val decoded = text?.let { LibraryCodec.decodeOrNull(it) }
            if (decoded != null) return decoded
            if (text != null) quarantine(dest)
        }
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        if (!dest.isFile && tmp.isFile) {
            val text = read(tmp) ?: return LibrarySnapshot()
            val decoded = LibraryCodec.decodeOrNull(text) ?: return LibrarySnapshot()
            if (decoded.items.isNotEmpty() || decoded.history.isNotEmpty()) {
                if (!tmp.renameTo(dest)) commit(dest, text)
                return decoded
            }
        }
        return LibrarySnapshot()
    }

    fun commit(dest: File, payload: String) {
        val dir = dest.parentFile ?: throw IOException("library file has no directory")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("library directory was not created")
        val tmp = File(dir, dest.name + ".tmp")
        val bytes = payload.toByteArray(Charsets.UTF_8)
        writeSynced(tmp, bytes)
        if (!tmp.renameTo(dest)) {
            writeSynced(dest, bytes)
            tmp.delete()
        }
    }

    private fun writeSynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { out ->
            out.write(bytes)
            try {
                out.fd.sync()
            } catch (_: Exception) {
            }
        }
    }

    private fun read(file: File): String? {
        return try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun quarantine(dest: File) {
        val bad = File(dest.parentFile, dest.name + ".bad")
        try {
            dest.copyTo(bad, overwrite = true)
            dest.delete()
        } catch (_: Exception) {
        }
    }
}
