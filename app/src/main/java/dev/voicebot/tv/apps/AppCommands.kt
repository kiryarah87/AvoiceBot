package dev.voicebot.tv.apps

data class KnownApp(
    val packageName: String,
    val label: String,
    val leanback: Boolean,
)

internal data class ScoredApp(
    val app: KnownApp,
    val score: Double,
    val video: Boolean,
)

internal sealed class CommandDecision {
    abstract val candidates: List<ScoredApp>

    data class Launch(
        val app: KnownApp,
        val score: Double,
        val query: String,
        override val candidates: List<ScoredApp>,
    ) : CommandDecision()

    data class Choices(
        val query: String,
        val missing: Boolean,
        override val candidates: List<ScoredApp>,
    ) : CommandDecision()

    data class Forward(
        val text: String,
        val reason: String,
        override val candidates: List<ScoredApp> = emptyList(),
    ) : CommandDecision()

    data class InApp(
        val app: KnownApp,
        val rawTitle: String,
        val normalizedTitle: String,
        val year: Int?,
        val bridgeText: String,
        val youtube: Boolean,
        override val candidates: List<ScoredApp>,
    ) : CommandDecision()
}

/**
 * Local voice commands. Anything this does not claim is left for the bridge.
 * [CommandDecision.Forward] means "send the original phrase".
 */
internal object AppCommands {
    const val LAUNCH = 0.86
    const val SUGGEST = 0.72
    const val GAP = 0.06
    private const val PREFIX_LIMIT = 3
    private const val FORM_CAP = 12

    private val delegatedResume = Regex("""^(?:продолж\p{L}*|досмотр\p{L}*)(?:\s|$)""")
    private val verbs = listOf(
        listOf("перейди", "в"),
        listOf("зайди", "в"),
        listOf("открыть"),
        listOf("открой"),
        listOf("запустить"),
        listOf("запусти"),
        listOf("включить"),
        listOf("включи"),
        listOf("найти"),
        listOf("найди"),
    )
    private val searchVerbs = setOf("найди", "найти")
    private val prepositions = setOf("в", "во", "на")
    private val types = setOf("фильм", "сериал", "мультфильм", "ролик", "кино", "видео")
    private val year = Regex("""(?:19|20)\d{2}""")
    private val genericTokens = setOf(
        "com", "org", "net", "ru", "android", "google", "app", "tv", "stable", "release",
    )

    fun decide(utterance: String, apps: List<KnownApp>, rules: List<AliasRule>): CommandDecision {
        val original = utterance.trim().replace(Regex("\\s+"), " ")
        if (original.isEmpty()) return CommandDecision.Forward(original, "empty")
        if (delegatedResume.containsMatchIn(original.lowercase())) {
            return CommandDecision.Forward(original, "resume-bridge")
        }
        val tokens = tokenize(original)
        parseDirected(original, tokens, apps, rules)?.let { return it }
        parseOpen(original, tokens, apps, rules)?.let { return it }
        return CommandDecision.Forward(original, "no-command")
    }

    private fun parseDirected(
        original: String,
        tokens: List<Tok>,
        apps: List<KnownApp>,
        rules: List<AliasRule>,
    ): CommandDecision? {
        val pre = tokens.indexOfLast { it.fold in prepositions }
        if (pre <= 0 || pre == tokens.lastIndex) return null
        val previous = tokens[pre - 1].fold
        if (previous == "перейди" || previous == "зайди") return null
        val after = tokens.subList(pre + 1, tokens.size)
        var before = tokens.subList(0, pre)
        stripVerb(before)?.let { before = it.second }
        if (before.firstOrNull()?.fold == "приложение") before = before.drop(1)
        if (before.firstOrNull()?.let { isTypeWord(it.fold) } == true) before = before.drop(1)
        if (before.isEmpty()) return null
        val appQuery = after.joinToString(" ") { it.fold }
        val ranked = rank(appQuery, apps, rules)
        val winner = preferred(ranked, appQuery, apps, rules)
        if (winner == null) {
            return CommandDecision.Forward(original, "target-unresolved", ranked.take(5))
        }
        val yearValue = before.mapNotNull { year.matchEntire(it.fold)?.value?.toIntOrNull() }.firstOrNull()
        val words = before.filter { year.matchEntire(it.fold) == null }
        if (words.isEmpty()) return null
        val rawTitle = before.joinToString(" ") { it.raw }
        val normalized = words.joinToString(" ") { TextFold.nominative(it.fold) }
        val youtube = winner.video
        val bridge = if (youtube) "$rawTitle на ютубе" else rawTitle
        return CommandDecision.InApp(
            app = winner.app,
            rawTitle = rawTitle,
            normalizedTitle = normalized,
            year = yearValue,
            bridgeText = bridge,
            youtube = youtube,
            candidates = ranked.take(5),
        )
    }

    private fun parseOpen(
        original: String,
        tokens: List<Tok>,
        apps: List<KnownApp>,
        rules: List<AliasRule>,
    ): CommandDecision? {
        val stripped = stripVerb(tokens) ?: return null
        var body = stripped.second
        if (body.firstOrNull()?.fold == "приложение") body = body.drop(1)
        if (body.isEmpty()) return null
        forwardSearch(original, stripped.first, body, apps, rules)?.let { return it }
        var bestCount = 0
        var bestRanked: List<ScoredApp> = emptyList()
        val limit = minOf(PREFIX_LIMIT, body.size)
        for (count in limit downTo 1) {
            val head = body.take(count).joinToString(" ") { it.fold }
            val ranked = rank(head, apps, rules)
            val top = ranked.firstOrNull()?.score ?: 0.0
            val current = bestRanked.firstOrNull()?.score ?: -1.0
            if (top > current + 0.02) {
                bestCount = count
                bestRanked = ranked
            }
            if (top == 1.0) break
        }
        val top = bestRanked.firstOrNull() ?: return CommandDecision.Forward(original, "no-apps")
        val tail = body.drop(bestCount)
        val head = body.take(bestCount).joinToString(" ") { it.fold }
        val query = body.take(bestCount).joinToString(" ") { it.raw }
        val winner = preferred(bestRanked, head, apps, rules)
        if (tail.isNotEmpty()) {
            if (winner?.video == true) {
                return CommandDecision.Forward(original, "video-search", bestRanked.take(5))
            }
            return CommandDecision.Forward(original, "extra-words", bestRanked.take(5))
        }
        if (winner != null) {
            return CommandDecision.Launch(winner.app, winner.score, query, bestRanked.take(5))
        }
        if (top.score >= LAUNCH) {
            return CommandDecision.Choices(query, missing = false, candidates = bestRanked.take(3))
        }
        if (top.score >= SUGGEST) {
            return CommandDecision.Choices(query, missing = true, candidates = bestRanked.take(3))
        }
        return CommandDecision.Forward(original, "below-threshold", bestRanked.take(5))
    }

    private fun preferred(
        ranked: List<ScoredApp>,
        query: String,
        apps: List<KnownApp>,
        rules: List<AliasRule>,
    ): ScoredApp? {
        val alias = aliasHit(query, apps, rules)
        if (alias != null) {
            val chosen = ranked.firstOrNull { it.app.packageName == alias.app.packageName && it.score >= LAUNCH }
            val exactRival = ranked.any { it.app.packageName != alias.app.packageName && it.score >= 0.995 }
            if (chosen != null && !exactRival) return chosen
        }
        val qualified = ranked.filter { it.score >= LAUNCH }
        if (qualified.isEmpty()) return null
        if (qualified.size == 1 || qualified[0].score - qualified[1].score >= GAP) return qualified[0]
        return null
    }

    fun rank(query: String, apps: List<KnownApp>, rules: List<AliasRule>): List<ScoredApp> {
        val alias = aliasHit(query, apps, rules)
        val queryForms = cap(TextFold.forms(query))
        val known = shapes(apps)
        return apps.map { app ->
            val shape = known[app.packageName]
            val fuzzy = if (shape == null) 0.0 else fuzzyScore(queryForms, shape)
            val aliased = alias?.app?.packageName == app.packageName
            val video = isVideoPackage(app) || (aliased && alias?.video == true)
            ScoredApp(
                app = app,
                score = if (aliased) maxOf(fuzzy, 1.0) else fuzzy,
                video = video,
            )
        }.sortedByDescending { it.score }
    }

    private fun aliasHit(query: String, apps: List<KnownApp>, rules: List<AliasRule>): AliasHit? {
        val rule = rules.firstOrNull { candidate -> candidate.names.any { nameHit(query, it) } } ?: return null
        for (hint in rule.packages) {
            val matches = apps.filter { hintMatches(it, hint) }
            if (matches.isEmpty()) continue
            val app = matches.sortedWith(
                compareByDescending<KnownApp> { it.leanback }.thenBy { it.label.length },
            ).first()
            return AliasHit(app, rule.video || isVideoPackage(app))
        }
        return null
    }

    private fun nameHit(query: String, name: String): Boolean {
        val left = TextFold.forms(query)
        val right = TextFold.forms(name)
        return left.any { a ->
            right.any { b ->
                a == b || (kotlin.math.abs(a.length - b.length) <= 2 && Fuzzy.score(a, b) >= 0.92)
            }
        }
    }

    private fun hintMatches(app: KnownApp, hint: String): Boolean {
        val needle = hint.trim().lowercase()
        if (needle.isEmpty()) return false
        val pkg = app.packageName.lowercase()
        if (pkg == needle) return true
        val tokens = pkg.split('.', '_', '-').filter { it.isNotEmpty() }
        if (needle.length <= 3) {
            if (tokens.any { it == needle }) return true
            return TextFold.fold(app.label) == TextFold.fold(hint)
        }
        if (pkg.contains(needle) || tokens.any { it == needle || it.contains(needle) }) return true
        val label = TextFold.fold(app.label)
        val folded = TextFold.fold(hint)
        return label == folded || (folded.length >= 4 && label.contains(folded))
    }

    /**
     * A YouTube phrase such as «найди на ютубе …» is a bridge search.
     * Resolving it from the alias word avoids scoring every installed app.
     */
    private fun forwardSearch(
        original: String,
        verb: String,
        body: List<Tok>,
        apps: List<KnownApp>,
        rules: List<AliasRule>,
    ): CommandDecision.Forward? {
        val window = body.take(PREFIX_LIMIT)
        for (tok in window) {
            val rule = ruleFor(tok.fold, rules) ?: continue
            if (!marksVideo(rule) || body.size == 1) continue
            val app = firstInstalled(rule, apps)
            val scored = if (app == null) emptyList() else listOf(ScoredApp(app, 1.0, true))
            return CommandDecision.Forward(original, "video-search", scored)
        }
        if (verb in searchVerbs && window.none { ruleFor(it.fold, rules) != null }) {
            return CommandDecision.Forward(original, "search")
        }
        return null
    }

    private fun marksVideo(rule: AliasRule): Boolean {
        if (rule.video) return true
        if (rule.names.any { "ютуб" in it || "youtube" in it }) return true
        return rule.packages.any { hint ->
            val text = hint.lowercase()
            "youtube" in text || "smarttube" in text
        }
    }

    private fun ruleFor(word: String, rules: List<AliasRule>): AliasRule? {
        return rules.firstOrNull { rule -> rule.names.any { nameHit(word, it) } }
    }

    private fun firstInstalled(rule: AliasRule, apps: List<KnownApp>): KnownApp? {
        for (hint in rule.packages) {
            val matches = apps.filter { hintMatches(it, hint) }
            if (matches.isEmpty()) continue
            return matches.sortedWith(
                compareByDescending<KnownApp> { it.leanback }.thenBy { it.label.length },
            ).first()
        }
        return null
    }

    private fun fuzzyScore(left: Set<String>, shape: AppShape): Double {
        var best = 0.0
        for (a in left) {
            for (b in shape.label) {
                if (!worthScoring(a, b, best)) continue
                val score = Fuzzy.score(a, b)
                if (score > best) best = score
                if (best == 1.0) return 1.0
            }
        }
        for (forms in shape.tokens) {
            for (a in left) {
                for (b in forms) {
                    if (!worthScoring(a, b, best)) continue
                    val score = Fuzzy.score(a, b)
                    val capped = if (score == 1.0) 0.90 else score * 0.85
                    if (capped > best) best = capped
                }
            }
        }
        return best
    }

    /** Levenshtein cannot beat a length gap, so a long search prefix skips short app labels. */
    private fun worthScoring(left: String, right: String, best: Double): Boolean {
        if (left == right) return true
        val max = maxOf(left.length, right.length)
        if (max == 0) return false
        val upper = 1.0 - kotlin.math.abs(left.length - right.length).toDouble() / max
        return upper >= SUGGEST && upper > best
    }

    private fun shapes(apps: List<KnownApp>): Map<String, AppShape> {
        val stamp = buildString {
            for (app in apps) {
                append(app.packageName)
                append('\t')
                append(app.label)
                append('\n')
            }
        }
        if (stamp == formStamp) return formCache
        val built = HashMap<String, AppShape>(apps.size)
        for (app in apps) {
            val tokens = app.packageName.split('.', '_', '-').mapNotNull { token ->
                if (token.length < 2 || token.lowercase() in genericTokens) null
                else cap(TextFold.forms(token))
            }
            built[app.packageName] = AppShape(cap(TextFold.forms(app.label)), tokens)
        }
        formStamp = stamp
        formCache = built
        return built
    }

    private fun cap(forms: Set<String>): Set<String> {
        if (forms.size <= FORM_CAP) return forms
        return forms.take(FORM_CAP).toCollection(linkedSetOf())
    }

    private fun isVideoPackage(app: KnownApp): Boolean {
        val pkg = app.packageName.lowercase()
        val label = TextFold.fold(app.label)
        return "youtube" in pkg || "smarttube" in pkg || "ютуб" in label || "youtube" in label
    }

    private fun isTypeWord(fold: String): Boolean {
        if (fold in types) return true
        if (fold.length >= 5 && fold.last() in setOf('а', 'я', 'у', 'е') && fold.dropLast(1) in types) return true
        return false
    }

    private fun stripVerb(tokens: List<Tok>): Pair<String, List<Tok>>? {
        for (verb in verbs) {
            if (tokens.size >= verb.size && tokens.take(verb.size).map { it.fold } == verb) {
                return verb.joinToString(" ") to tokens.drop(verb.size)
            }
        }
        return null
    }

    private fun tokenize(raw: String): List<Tok> {
        return raw.split(Regex("\\s+")).mapNotNull { piece ->
            val folded = TextFold.fold(piece)
            if (folded.isEmpty()) null else Tok(piece.trim('"', '\'', '«', '»', '.', ',', '!', '?'), folded)
        }
    }

    private data class Tok(val raw: String, val fold: String)
    private data class AliasHit(val app: KnownApp, val video: Boolean)
    private data class AppShape(val label: Set<String>, val tokens: List<Set<String>>)

    private var formStamp: String = ""
    private var formCache: Map<String, AppShape> = emptyMap()
}
