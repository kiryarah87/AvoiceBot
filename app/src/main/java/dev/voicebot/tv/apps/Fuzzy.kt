package dev.voicebot.tv.apps

internal object Fuzzy {
    fun score(left: String, right: String): Double {
        if (left == right) return 1.0
        if (left.isEmpty() || right.isEmpty()) return 0.0
        val jw = jaroWinkler(left, right)
        val lev = 1.0 - levenshtein(left, right).toDouble() / maxOf(left.length, right.length)
        return maxOf(jw, lev)
    }

    fun levenshtein(left: String, right: String): Int {
        if (left == right) return 0
        if (left.isEmpty()) return right.length
        if (right.isEmpty()) return left.length
        var prev = IntArray(right.length + 1) { it }
        var curr = IntArray(right.length + 1)
        for (i in left.indices) {
            curr[0] = i + 1
            for (j in right.indices) {
                val cost = if (left[i] == right[j]) 0 else 1
                curr[j + 1] = minOf(curr[j] + 1, prev[j + 1] + 1, prev[j] + cost)
            }
            val swap = prev
            prev = curr
            curr = swap
        }
        return prev[right.length]
    }

    fun jaroWinkler(left: String, right: String): Double {
        val jaro = jaro(left, right)
        var prefix = 0
        val limit = minOf(4, left.length, right.length)
        while (prefix < limit && left[prefix] == right[prefix]) prefix += 1
        return jaro + prefix * 0.1 * (1.0 - jaro)
    }

    private fun jaro(left: String, right: String): Double {
        if (left == right) return 1.0
        val matchDistance = maxOf(left.length, right.length) / 2 - 1
        val leftMatches = BooleanArray(left.length)
        val rightMatches = BooleanArray(right.length)
        var matches = 0
        for (i in left.indices) {
            val start = maxOf(0, i - matchDistance)
            val end = minOf(i + matchDistance + 1, right.length)
            for (j in start until end) {
                if (rightMatches[j] || left[i] != right[j]) continue
                leftMatches[i] = true
                rightMatches[j] = true
                matches += 1
                break
            }
        }
        if (matches == 0) return 0.0
        var transpositions = 0
        var k = 0
        for (i in left.indices) {
            if (!leftMatches[i]) continue
            while (!rightMatches[k]) k += 1
            if (left[i] != right[k]) transpositions += 1
            k += 1
        }
        val matched = matches.toDouble()
        return (matched / left.length + matched / right.length + (matched - transpositions / 2.0) / matched) / 3.0
    }
}
