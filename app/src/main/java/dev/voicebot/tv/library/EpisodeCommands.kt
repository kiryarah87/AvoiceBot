package dev.voicebot.tv.library

/** «Есть новые серии?» opens the fresh-episode board. Other questions stay free. */
internal object EpisodeCommands {
    private val phrases = setOf(
        "есть новые серии",
        "есть новые серии из списка",
        "есть новые серии из моего списка",
        "есть новые серии в списке",
        "что нового вышло",
        "что нового вышло из моего списка",
        "что нового вышло из списка",
        "что нового",
        "что нового из списка",
        "что нового из моего списка",
        "новые серии",
        "вышли новые серии",
        "есть что новое",
        "есть что новое из списка",
        "новые серии в списке",
        "новые серии из списка",
        "новые серии из моего списка",
    )

    fun parse(raw: String): Boolean {
        return LibraryCommands.normalize(raw) in phrases
    }
}
