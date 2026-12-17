package dev.voicebot.tv.ui

import dev.voicebot.tv.data.DurableFile
import dev.voicebot.tv.data.StorageTrim
import java.io.File
import java.security.MessageDigest

/**
 * Poster bytes on disk. [maxBytes] is the hard cap; the oldest files are removed first.
 * Reads and writes stay off the main thread because [ImageLoader] calls them from its executor.
 */
internal class PosterDisk(
    private val dir: File,
    private val maxBytes: Long = StorageTrim.DISK_MAX_BYTES,
) {
    private val lock = Any()

    fun read(url: String): ByteArray? {
        synchronized(lock) {
            val file = File(dir, key(url))
            if (!file.isFile) return null
            val length = file.length()
            if (length <= 0L || length > MAX_FILE) return null
            return try {
                val bytes = file.readBytes()
                file.setLastModified(System.currentTimeMillis())
                bytes
            } catch (_: Exception) {
                null
            }
        }
    }

    fun write(url: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > MAX_FILE) return
        synchronized(lock) {
            if (!dir.isDirectory && !dir.mkdirs()) return
            val dest = File(dir, key(url))
            try {
                DurableFile.write(dest, bytes)
            } catch (_: Exception) {
                return
            }
            dest.setLastModified(System.currentTimeMillis())
            trimToCap()
        }
    }

    private fun trimToCap() {
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        val drop = StorageTrim.overCapNames(
            files.map { StorageTrim.CacheEntry(it.name, it.length(), it.lastModified()) },
            maxBytes,
        )
        for (name in drop) File(dir, name).delete()
    }

    private fun key(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    private companion object {
        const val MAX_FILE = 1_500_000
    }
}
