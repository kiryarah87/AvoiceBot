package dev.voicebot.tv.apps

internal data class AliasRule(
    val names: List<String>,
    val packages: List<String>,
    val video: Boolean,
)

/** Built-in spoken names, plus the same line format the settings screen edits. */
internal object AliasTable {
    fun resolve(stored: String?): List<AliasRule> {
        val text = stored?.trim().orEmpty()
        if (text.isEmpty()) return defaults()
        val parsed = parse(text)
        return parsed.ifEmpty { defaults() }
    }

    fun defaults(): List<AliasRule> = parse(defaultText())

    fun defaultText(): String = """
        ютуб, youtube, ютубе = org.smarttube.stable, com.google.android.youtube.tv, com.google.android.youtube video
        кинопоиск, кинопоиске = kinopoisk
        вк видео, вквидео, вк, vk = com.vk.tv, vk.video, vk
        лампа, lampa, лампе, лампу = top.rootu.lampa, lampa
        нум, num, нуме = ru.yourok.num, num
        зона, zona, зоне, зону = mobi.zona, zona
        сина, seena, сине = com.seena.app, seena, sina
        лмд, lmd = lmd
        кинотренд = kinotrend
        настройки = com.android.tv.settings, com.android.settings
        плеер, vlc, плеере = org.videolan.vlc, vlc
    """.trimIndent()

    fun parse(text: String): List<AliasRule> {
        val rules = mutableListOf<AliasRule>()
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val names = trimmed.substring(0, eq).split(',').map { TextFold.fold(it) }.filter { it.isNotEmpty() }
            val right = trimmed.substring(eq + 1).split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val packages = mutableListOf<String>()
            var video = false
            for (piece in right) {
                val parts = piece.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val kept = parts.filterNot { it.equals("video", ignoreCase = true) }
                if (kept.size != parts.size) video = true
                if (kept.isNotEmpty()) packages += kept.joinToString(" ")
            }
            if (names.isEmpty() || packages.isEmpty()) continue
            rules += AliasRule(names, packages, video)
        }
        return rules
    }
}
