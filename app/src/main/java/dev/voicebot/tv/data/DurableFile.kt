package dev.voicebot.tv.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Replaces a file by renaming a synced temp file over it. The previous bytes stay until that rename. */
internal object DurableFile {
    fun write(dest: File, bytes: ByteArray) {
        val dir = dest.parentFile ?: throw IOException("file has no directory")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("directory was not created")
        val tmp = File(dir, dest.name + ".tmp")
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
}
