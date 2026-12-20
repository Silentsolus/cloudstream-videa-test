package com.lagradost.cloudstream3.extractors

import kotlin.math.abs

/** Pure metadata checks; no network, playback, or session state. */
internal object VideaMetadataValidation {
    private val titleSuffix = Regex(
        """\s*[-–:]\s*(a film|the movie|film|sorozat)\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val junkTerms = setOf(
        "filmzene", "zene", "soundtrack", "ost", "parodia", "focimdal",
        "trailer", "elozetes", "parbaj", "interju", "dan allami", "nagydij",
        "idomero", "szabadedzes", "futam", "sprintkvalifikacio", "boxutca",
        "forma1", "forma 1", "formula1", "formula 1", "gameplay", "vegigjatszas",
        "osszefoglalo"
    )
    private val movieCues = setOf(
        "film", "teljes", "mozi", "szinkron", "szinkronos", "magyarul", "felirat",
        "feliratos", "hd", "1080p", "720p"
    )
    private val stopWords = setOf(
        "egy", "nem", "mint", "hogy", "the", "and", "film", "teljes",
        "magyarul", "online", "szinkronos"
    )
    private val sequelNumbers = mapOf(
        "2" to 2, "ii" to 2, "3" to 3, "iii" to 3, "4" to 4, "iv" to 4,
        "5" to 5, "v" to 5, "6" to 6, "vi" to 6, "7" to 7, "vii" to 7,
        "8" to 8, "viii" to 8, "9" to 9, "ix" to 9
    )

    /**
     * Fold Hungarian and other common Latin accents without JVM-only APIs.
     * Also accepts decomposed Hungarian accents. Keep other letters and digits
     * rather than silently dropping them.
     */
    internal fun normalizeTitle(value: String): String = buildString(value.length) {
        for (character in value.lowercase()) {
            if (character in '\u0300'..'\u036f') continue
            val folded = when (character) {
                in "àáâãäåāăą" -> 'a'
                in "çćč" -> 'c'
                in "ďđ" -> 'd'
                in "èéêëēėęě" -> 'e'
                in "ìíîïīį" -> 'i'
                in "łľĺ" -> 'l'
                in "ñńň" -> 'n'
                in "òóôõöøōő" -> 'o'
                in "řŕ" -> 'r'
                in "śšş" -> 's'
                in "ťţ" -> 't'
                in "ùúûüūůű" -> 'u'
                in "ýÿ" -> 'y'
                in "źżž" -> 'z'
                else -> character
            }
            if (folded.isLetterOrDigit()) {
                append(folded)
            } else if (isNotEmpty() && last() != ' ') {
                append(' ')
            }
        }
    }.trim()

    private fun isJunkNormalized(normalized: String): Boolean {
        if (normalized.isEmpty()) return false
        val padded = " $normalized "
        return junkTerms.any { padded.contains(" $it ") }
    }

    internal fun isJunkTitle(title: String): Boolean = isJunkNormalized(normalizeTitle(title))

    internal fun isTitleMatch(
        targetTitle: String?,
        candidateTitle: String?,
        targetYear: String? = null,
        isSeries: Boolean = false
    ): Boolean {
        if (targetTitle.isNullOrBlank() || candidateTitle.isNullOrBlank()) return false

        val cleanedTarget = targetTitle.replace(titleSuffix, "").trim().ifEmpty { targetTitle }
        val target = normalizeTitle(cleanedTarget)
        val candidate = normalizeTitle(candidateTitle)
        if (target.isEmpty() || candidate.isEmpty()) return false

        // A known exact title may itself contain a term like "interjú".
        if (target == candidate) return true
        if (isJunkNormalized(candidate)) return false

        val targetTokens = target.split(' ').toSet()
        val candidateTokens = candidate.split(' ').toSet()
        val year = targetYear?.toIntOrNull()?.takeIf { it in 1900..2099 }

        if (!isSeries) {
            val targetSequels = targetTokens.mapNotNull { sequelNumbers[it] }.toSet()
            val candidateSequels = candidateTokens.mapNotNull { sequelNumbers[it] }.toSet()
            if (targetSequels != candidateSequels) return false

            if (year != null) {
                val candidateYears = candidateTokens.asSequence()
                    .filter { it.length == 4 && it !in targetTokens }
                    .mapNotNull { it.toIntOrNull() }
                    .filter { it in 1900..2099 }
                    .toList()
                if (candidateYears.isNotEmpty() && candidateYears.none { abs(it - year) <= 1 })
                    return false
            }

            if (target.length <= 3) {
                val exactPhrase = " $candidate ".contains(" $target ")
                val hasCue = candidateTokens.any { it in movieCues }
                val hasYear = year != null && year.toString() in candidateTokens
                return exactPhrase && (hasCue || hasYear)
            }
        }

        val matchingTarget = if (isSeries) targetTokens
        else targetTokens.map { sequelNumbers[it]?.toString() ?: it }.toSet()
        val matchingCandidate = if (isSeries) candidateTokens
        else candidateTokens.map { sequelNumbers[it]?.toString() ?: it }.toSet()
        val meaningful = matchingTarget.filter { it.length >= 2 && it !in stopWords }
        val words = meaningful.ifEmpty { matchingTarget.toList() }
        // Match whole normalized tokens rather than prefixes (Alien != Aliens).
        val matched = words.count { it in matchingCandidate }
        return if (words.size <= 2) matched == words.size
        else matched * 5 >= words.size * 3
    }

    internal fun isValidRuntime(durationSeconds: Long, runtimeMinutes: Int?): Boolean {
        if (durationSeconds <= 0 || runtimeMinutes == null || runtimeMinutes <= 0) return true

        val expected = runtimeMinutes * 60L
        // A ten-minute tolerance is excessive for a five-minute video.
        val tolerance = minOf(600L, expected / 5L)
        val palAdjusted = expected * 96L / 100L
        val minSeconds = maxOf(1L, palAdjusted - tolerance)
        val maxSeconds = expected + tolerance
        return durationSeconds in minSeconds..maxSeconds
    }
}
