package dev.voicebot.tv.ui

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import dev.voicebot.tv.Logx
import dev.voicebot.tv.data.StorageTrim
import dev.voicebot.tv.transport.HttpTransport
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class ImageLoader(cacheDir: File? = null) {
    private val disk = cacheDir?.let { PosterDisk(File(it, StorageTrim.POSTER_DIR), DISK_MAX_BYTES) }
    private val cache = object : LruCache<String, Bitmap>(CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val failed = LinkedHashSet<String>()
    private val deadHosts = ConcurrentHashMap.newKeySet<String>()
    private val loggedHosts = ConcurrentHashMap.newKeySet<String>()
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "voicebot-image").apply { isDaemon = true }
    }

    fun load(rawUrl: String, targetW: Int, targetH: Int, callback: (Bitmap?) -> Unit) {
        val url = PosterUrls.resolve(rawUrl, maxOf(targetW, targetH))
        if (url == null) {
            if (rawUrl.isNotBlank()) Log.i(Logx.TAG, "Poster skipped: ${rawUrl.take(160)}")
            callback(null)
            return
        }
        if (url in failed) {
            callback(null)
            return
        }
        cache.get(url)?.let {
            callback(it)
            return
        }
        val width = targetW.coerceAtLeast(1)
        val height = targetH.coerceAtLeast(1)
        executor.execute {
            val bitmap = fetchCandidates(url, width, height)
            main.post {
                if (bitmap != null) cache.put(url, bitmap) else rememberFailure(url)
                callback(bitmap)
            }
        }
    }

    fun clear(recycle: Boolean) {
        val snapshot = cache.snapshot()
        cache.evictAll()
        failed.clear()
        if (!recycle) return
        snapshot.values.forEach { bitmap ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /** Drops cache files older than 14 days and pins the poster directory to [DISK_MAX_BYTES]. */
    fun sweepDisk(cacheDir: File, now: Long): Long {
        return StorageTrim.sweepCache(cacheDir, now, CACHE_AGE_MS, StorageTrim.POSTER_DIR, DISK_MAX_BYTES)
    }

    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        ) {
            cache.evictAll()
            Log.i(Logx.TAG, "Poster cache cleared on trim level=$level")
        }
    }

    private fun rememberFailure(url: String) {
        if (failed.size >= MAX_FAILURES) failed.remove(failed.first())
        failed.add(url)
    }

    private fun fetchCandidates(url: String, targetW: Int, targetH: Int): Bitmap? {
        val candidates = PosterMirrors.candidates(url).filter { hostOf(it) !in deadHosts }
        if (candidates.isEmpty()) return null
        for (candidate in candidates) {
            when (val result = fetch(candidate, targetW, targetH)) {
                is PosterFetch.Image -> {
                    val host = hostOf(candidate)
                    if (host.isNotEmpty() && loggedHosts.add(host)) {
                        Log.i(Logx.TAG, "Poster host $host")
                    }
                    return result.bitmap
                }
                is PosterFetch.Http -> Unit
                is PosterFetch.Down -> {
                    val host = hostOf(candidate)
                    if (host.isNotEmpty()) deadHosts.add(host)
                }
            }
        }
        return null
    }

    private fun fetch(url: String, targetW: Int, targetH: Int): PosterFetch {
        disk?.read(url)?.let { cached ->
            val bitmap = decode(cached, targetW, targetH)
            if (bitmap != null) return PosterFetch.Image(bitmap)
        }
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 1_500
            readTimeout = 2_500
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", HttpTransport.USER_AGENT)
        }
        return try {
            connection.connect()
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.i(Logx.TAG, "Poster HTTP $code ${url.take(180)}")
                return PosterFetch.Http
            }
            val bytes = connection.inputStream.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8_192)
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_BYTES) {
                        Log.i(Logx.TAG, "Poster too large ${url.take(180)}")
                        return PosterFetch.Http
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            try {
                disk?.write(url, bytes)
            } catch (_: Exception) {
            }
            val bitmap = decode(bytes, targetW, targetH) ?: return PosterFetch.Http
            PosterFetch.Image(bitmap)
        } catch (error: Exception) {
            Log.i(Logx.TAG, "Poster failed: ${error.javaClass.simpleName} ${url.take(180)}")
            val down = error is java.net.ConnectException ||
                error is java.net.SocketTimeoutException ||
                error is java.net.UnknownHostException ||
                error is java.net.NoRouteToHostException
            if (down) PosterFetch.Down else PosterFetch.Http
        } finally {
            connection.disconnect()
        }
    }

    private fun hostOf(url: String): String {
        return try {
            URI(url).host?.lowercase().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private sealed class PosterFetch {
        class Image(val bitmap: Bitmap) : PosterFetch()
        data object Http : PosterFetch()
        data object Down : PosterFetch()
    }

    private fun decode(bytes: ByteArray, targetW: Int, targetH: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = PosterDecode.sampleSize(bounds.outWidth, bounds.outHeight, targetW, targetH)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
            inDither = true
            inScaled = false
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    companion object {
        const val DISK_MAX_BYTES = StorageTrim.DISK_MAX_BYTES
        private const val CACHE_AGE_MS = StorageTrim.CACHE_AGE_MS
        private const val CACHE_KB = 8 * 1024
        private const val MAX_BYTES = 1_500_000
        private const val MAX_FAILURES = 64
    }
}
