package dev.voicebot.tv.ui

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import dev.voicebot.tv.Logx
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class ImageLoader {
    private val cache = object : LruCache<String, Bitmap>(CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val failed = LinkedHashSet<String>()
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
            val bitmap = fetch(url, width, height)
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

    private fun fetch(url: String, targetW: Int, targetH: Int): Bitmap? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4_000
            readTimeout = 6_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "voiceBot-tv/1.2.0")
        }
        return try {
            connection.connect()
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.i(Logx.TAG, "Poster HTTP $code ${url.take(180)}")
                return null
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
                        return null
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            decode(bytes, targetW, targetH)
        } catch (error: Exception) {
            Log.i(Logx.TAG, "Poster failed: ${error.javaClass.simpleName} ${url.take(180)}")
            null
        } finally {
            connection.disconnect()
        }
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
        private const val CACHE_KB = 8 * 1024
        private const val MAX_BYTES = 1_500_000
        private const val MAX_FAILURES = 64
    }
}
