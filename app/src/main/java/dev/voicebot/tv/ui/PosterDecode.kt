package dev.voicebot.tv.ui

/** Power-of-two sample so a decoded poster is about the view size, not the file size. */
internal object PosterDecode {
    fun sampleSize(width: Int, height: Int, targetW: Int, targetH: Int): Int {
        if (width <= 0 || height <= 0) return 1
        val tw = targetW.coerceAtLeast(1)
        val th = targetH.coerceAtLeast(1)
        var sample = 1
        while (sample < 64 && width / (sample * 2) >= tw && height / (sample * 2) >= th) {
            sample *= 2
        }
        return sample
    }
}
