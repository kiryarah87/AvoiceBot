package dev.voicebot.tv.ui

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Application icons decoded off the main thread.
 * [PackageManager.getApplicationIcon] opens another APK and is slow enough,
 * on this box, to stall the result panel when a card asks for it during bind.
 */
internal class AppIcons(context: Context) {
    private val manager = context.applicationContext.packageManager
    private val main = Handler(Looper.getMainLooper())
    private val cache = ConcurrentHashMap<String, Bitmap>()
    private val missing = ConcurrentHashMap.newKeySet<String>()
    private val waiters = HashMap<String, MutableList<(Bitmap?) -> Unit>>()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voicebot-icons").apply { isDaemon = true }
    }

    fun peek(packageName: String): Bitmap? = cache[packageName]

    fun load(packageName: String, callback: (Bitmap?) -> Unit) {
        cache[packageName]?.let {
            callback(it)
            return
        }
        if (packageName in missing) {
            callback(null)
            return
        }
        val start = synchronized(waiters) {
            val list = waiters.getOrPut(packageName) { mutableListOf() }
            val first = list.isEmpty()
            list += callback
            first
        }
        if (!start) return
        executor.execute {
            val bitmap = decode(packageName)
            val callbacks = synchronized(waiters) { waiters.remove(packageName).orEmpty() }
            if (bitmap != null) cache[packageName] = bitmap else missing.add(packageName)
            main.post {
                callbacks.forEach { it(bitmap) }
            }
        }
    }

    private fun decode(packageName: String): Bitmap? {
        return try {
            val drawable = manager.getApplicationIcon(packageName)
            val width = drawable.intrinsicWidth.coerceIn(1, 192)
            val height = drawable.intrinsicHeight.coerceIn(1, 192)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, width, height)
            drawable.draw(canvas)
            bitmap
        } catch (_: Exception) {
            null
        }
    }
}
