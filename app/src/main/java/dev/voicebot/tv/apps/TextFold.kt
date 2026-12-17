package dev.voicebot.tv.apps

/** Lowercase, ё→е, punctuation stripped, plus Cyrillic↔Latin and a few case endings. */
internal object TextFold {
    private val cyrToLat = mapOf(
        'а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d", 'е' to "e", 'ё' to "e",
        'ж' to "zh", 'з' to "z", 'и' to "i", 'й' to "i", 'к' to "k", 'л' to "l", 'м' to "m",
        'н' to "n", 'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t", 'у' to "u",
        'ф' to "f", 'х' to "h", 'ц' to "c", 'ч' to "ch", 'ш' to "sh", 'щ' to "sch",
        'ъ' to "", 'ы' to "y", 'ь' to "", 'э' to "e", 'ю' to "yu", 'я' to "ya",
    )

    fun fold(raw: String): String {
        val lower = raw.lowercase().replace('ё', 'е')
        val kept = buildString(lower.length) {
            for (char in lower) {
                when {
                    char.isLetterOrDigit() -> append(char)
                    char.isWhitespace() || char == '-' -> append(' ')
                }
            }
        }
        return kept.trim().replace(Regex(" +"), " ")
    }

    fun toLatin(folded: String): String {
        return buildString {
            for (char in folded) append(cyrToLat[char] ?: char)
        }
    }

    fun toCyrillic(folded: String): String {
        val out = StringBuilder()
        var index = 0
        val text = folded.lowercase()
        while (index < text.length) {
            val rest = text.substring(index)
            val pair = when {
                rest.startsWith("sch") -> "щ" to 3
                rest.startsWith("sh") -> "ш" to 2
                rest.startsWith("ch") -> "ч" to 2
                rest.startsWith("zh") -> "ж" to 2
                rest.startsWith("yu") -> "ю" to 2
                rest.startsWith("ya") -> "я" to 2
                rest.startsWith("ts") -> "ц" to 2
                rest.startsWith("kh") -> "х" to 2
                else -> null
            }
            if (pair != null) {
                out.append(pair.first)
                index += pair.second
                continue
            }
            out.append(
                when (text[index]) {
                    'a' -> "а"
                    'b' -> "б"
                    'c' -> "к"
                    'd' -> "д"
                    'e' -> "е"
                    'f' -> "ф"
                    'g' -> "г"
                    'h' -> "х"
                    'i' -> "и"
                    'j' -> "й"
                    'k' -> "к"
                    'l' -> "л"
                    'm' -> "м"
                    'n' -> "н"
                    'o' -> "о"
                    'p' -> "п"
                    'q' -> "к"
                    'r' -> "р"
                    's' -> "с"
                    't' -> "т"
                    'u' -> "у"
                    'v' -> "в"
                    'w' -> "в"
                    'x' -> "кс"
                    'y' -> "и"
                    'z' -> "з"
                    else -> text[index].toString()
                },
            )
            index += 1
        }
        return out.toString()
    }

    /** Case-ending guesses. The original folded word stays in the list. */
    fun wordVariants(folded: String): List<String> {
        val word = folded.trim()
        if (word.isEmpty()) return emptyList()
        val out = linkedSetOf(word)
        if (word.length >= 4) {
            when {
                word.endsWith("у") -> out += word.dropLast(1) + "а"
                word.endsWith("ю") -> out += word.dropLast(1) + "я"
                word.endsWith("е") -> {
                    val stem = word.dropLast(1)
                    out += stem
                    out += stem + "а"
                    out += stem + "я"
                }
                word.endsWith("ой") || word.endsWith("ей") || word.endsWith("ом") || word.endsWith("ем") ||
                    word.endsWith("ах") || word.endsWith("ях") || word.endsWith("ов") || word.endsWith("ев") ||
                    word.endsWith("их") || word.endsWith("ых") -> out += word.dropLast(2)
                word.endsWith("и") || word.endsWith("ы") || word.endsWith("а") || word.endsWith("я") ->
                    out += word.dropLast(1)
            }
        }
        return out.toList()
    }

    /** Nominative-leaning form used as the title we match cards against. */
    fun nominative(folded: String): String {
        if (folded.length < 4) return folded
        return when {
            folded.endsWith("у") -> folded.dropLast(1) + "а"
            folded.endsWith("ю") -> folded.dropLast(1) + "я"
            else -> folded
        }
    }

    fun forms(text: String): Set<String> {
        val folded = fold(text)
        if (folded.isEmpty()) return emptySet()
        val out = linkedSetOf(folded, toLatin(folded), toCyrillic(folded))
        val tokens = folded.split(' ')
        val head = tokens.dropLast(1)
        for (variant in wordVariants(tokens.last())) {
            val joined = (head + variant).joinToString(" ")
            out += joined
            out += toLatin(joined)
            out += toCyrillic(joined)
        }
        return out.filter { it.isNotBlank() }.toSet()
    }
}
