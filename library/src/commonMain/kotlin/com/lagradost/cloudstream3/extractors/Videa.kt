// Adapted for CloudStream - taken from https://github.com/vargalex/ResolveURL/blob/fix/videa-resolver-add-cookie/script.module.resolveurl/lib/resolveurl/plugins/videa.py
// Enhanced with metadata validation and F-code support from JS reference implementation
package com.lagradost.cloudstream3.extractors

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.parser.Parser
import com.fleeksoft.ksoup.nodes.Element
import com.lagradost.api.Log
import com.lagradost.cloudstream3.APIHolder.unixTime
import com.lagradost.cloudstream3.app
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.cancellation.CancellationException
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.base64DecodeArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

data class VideaVideoData(
    val videoTitle: String,
    val duration: Long,
    val uploadYear: Int?,
    val sources: List<VideaSource>
)

data class VideaSource(
    val name: String,
    val height: Int,
    val url: String,
    val width: String = ""
)

/**
 * Optional, request-scoped notification of an official watch page when embedding is denied.
 * Never launches a browser or submits a media link from the extractor itself.
 */
class VideaWatchPageHandoff(val offer: (String) -> Unit) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<VideaWatchPageHandoff>

    private val flightLock = Mutex()
    private val inFlight = mutableMapOf<Pair<String, String?>, CompletableDeferred<String?>>()

    internal suspend fun sharedMetadata(
        url: String,
        referer: String?,
        fetch: suspend () -> String?
    ): String? {
        val key = url to referer
        val registration = flightLock.withLock {
            val current = inFlight[key]
            if (current != null) {
                current to false
            } else if (inFlight.size < 16) {
                val created = CompletableDeferred<String?>()
                inFlight[key] = created
                created to true
            } else {
                null
            }
        } ?: return fetch()

        val (flight, owner) = registration
        if (!owner) {
            Log.i("Videa", "Reusing in-flight metadata request")
            return flight.await()
        }

        try {
            return fetch().also { flight.complete(it) }
        } catch (e: CancellationException) {
            flight.cancel(e)
            throw e
        } catch (e: Throwable) {
            flight.completeExceptionally(e)
            throw e
        } finally {
            withContext(NonCancellable) {
                flightLock.withLock {
                    if (inFlight[key] === flight) inFlight.remove(key)
                    Unit
                }
            }
        }
    }
}

/**
 * Extractor for Videa.hu video hosting service
 * Handles Videa metadata for permitted playback.
 */
class Videa : ExtractorApi() {
    private data class MetadataRequest(val url: String, val decodingState: String)

    override val name = "Videa"
    override val mainUrl = "https://videa.hu"
    override val requiresReferer = false

    private val videaSecret = "xHb0ZvME5q8CBcoQi6AngerDu3FGO9fkUlwPmLVY_RTzj2hJIS4NasXWKy1td7p"

    private val denial = Regex("""=\s*["']noembed["']""", RegexOption.IGNORE_CASE)
    private val watchPage = Regex("""https://(?:www\.)?videa\.hu/videok/[^\s<>"'\\]+""")
    private val junkTitleRegex = Regex(
        """(filmzene|zene|soundtrack|ost|paródia|parodia|főcímdal|focimdal|trailer|előzetes|
            |elozetes|párbaj|parbaj|interjú|interju|dán állami|nagydíj|nagydij|időmérő|idomero|
            |szabadedzés|szabadedzes|futam|sprintkvalifikáció|boxutca|forma-?1|formula-?1|gameplay|
            |végigjátszás|vegigjatszas|összefoglaló|osszefoglalo)""".trimMargin(), RegexOption.IGNORE_CASE
    )

    companion object {
        private val streamCache = ConcurrentHashMap<String, Pair<Long, VideaVideoData?>>()
        private const val CACHE_TTL_MS = 15 * 60 * 1000L // 15 minutes
        private const val MAX_CACHE_SIZE = 80
        private val inflightRequests = ConcurrentHashMap<String, CompletableDeferred<VideaVideoData?>>()
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val handoff = coroutineContext[VideaWatchPageHandoff]
            val xml = (if (handoff == null) {
                fetchTimedMetadata(url)
            } else {
                handoff.sharedMetadata(url, referer) { fetchTimedMetadata(url) }
            }) ?: return
            parseVideoSources(xml, callback)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val category = e::class.simpleName ?: "unknown"
            Log.i(name, "Videa request failed: $category")
        }
    }

    private suspend fun fetchTimedMetadata(url: String): String? {
        val result = withTimeoutOrNull(18_000L) { fetchMetadata(url).orEmpty() }
        if (result == null) {
            Log.i(name, "Videa metadata request timed out")
            return null
        }
        return result.takeIf { it.isNotEmpty() }
    }

    private suspend fun fetchMetadata(url: String): String? {
        val request = getXmlUrl(url) ?: return null
        val response = app.get(request.url)
        val body = response.body
        val rawBytes = try {
            if (response.code !in 200..299) {
                Log.i(name, "Metadata request rejected: HTTP ${response.code}")
                return null
            }
            if (response.size?.let { it > 5_000_000 } == true) return null
            body.bytes()
        } finally {
            body.close()
        }
        if (rawBytes.isEmpty() || rawBytes.size > 5_000_000) return null

        val isXml = rawBytes.size >= 5 &&
                rawBytes[0] == 0x3C.toByte() &&
                rawBytes[1] == 0x3F.toByte() &&
                rawBytes[2] == 0x78.toByte() &&
                rawBytes[3] == 0x6D.toByte() &&
                rawBytes[4] == 0x6C.toByte()

        return if (isXml) {
            rawBytes.decodeToString()
        } else {
            val xsHeader = response.headers["X-Videa-Xs"] ?: run {
                Log.i(name, "Metadata response missing required field")
                return null
            }
            if (request.decodingState.isEmpty() || xsHeader.isBlank()) return null
            rc4DecryptBytes(rawBytes, request.decodingState + xsHeader)
        }
    }

    private suspend fun getXmlUrl(url: String): MetadataRequest? {
        if (!url.startsWith("$mainUrl/") && !url.startsWith("https://www.videa.hu/")) {
            Log.i(name, "Unsupported Videa page URL")
            return null
        }
        val directPlayer = url.startsWith("$mainUrl/player?") ||
                url.startsWith("https://www.videa.hu/player?")
        val playerUrl = if (directPlayer) {
            Log.i(name, "Using supplied player URL without duplicate fetch")
            url
        } else {
            val response = app.get(url)
            if (response.code !in 200..299 ||
                response.size?.let { it > 5_000_000 } == true) {
                Log.i(name, "Watch page request rejected: HTTP ${response.code}")
                response.body.close()
                return null
            }
            val html = response.text
            val iframeMatch = """<iframe.*?src="(/player\?[^\"]+)"""".toRegex().find(html)
            if (iframeMatch == null) {
                Log.i(name, "Videa watch page has no supported player iframe")
                return null
            }
            "$mainUrl${iframeMatch.groupValues[1]}"
        }

        val playerResponse = app.get(playerUrl)
        if (playerResponse.code !in 200..299 ||
            playerResponse.size?.let { it > 5_000_000 } == true) {
            Log.i(name, "Player page request rejected")
            playerResponse.body.close()
            return null
        }
        val playerHtml = playerResponse.text

        val nonceMatch = """_xt\s*=\s*"([^"]+)""".toRegex().find(playerHtml) ?: return null
        val (s, t, key) = generateTokens(nonceMatch.groupValues[1])

        val videoParam = when {
            "f=" in playerUrl -> "f=" + playerUrl.substringAfter("f=").substringBefore("&")
            "v=" in playerUrl -> "v=" + playerUrl.substringAfter("v=").substringBefore("&")
            else -> return null
        }

        return MetadataRequest("$mainUrl/player/xml?platform=desktop&$videoParam&_s=$s&_t=$t", key)
    }

    private fun generateTokens(nonce: String): Triple<String, String, String> {
        val lo = nonce.take(32)
        val s = nonce.substring(32)
        var result = ""

        for (i in 0 until 32) {
            val index = videaSecret.indexOf(lo[i]) - 31
            result += s[i - index]
        }

        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val randomSeed = (1..8).map { chars.random() }.joinToString("")

        val key = result.substring(16) + randomSeed
        return Triple(randomSeed, result.take(16), key)
    }

    private suspend fun offerOfficialWatchPage(deniedErrors: List<Element>) {
        val handoff = coroutineContext[VideaWatchPageHandoff] ?: return
        for (error in deniedErrors) {
            val candidates = listOf(error.text(), error.attr("href"), error.attr("url")) +
                    error.getElementsByTag("a").map { it.attr("href") }
            val page = candidates.asSequence().map { it.trim() }.firstOrNull {
                watchPage.matches(it) && it.none { ch -> ch < ' ' || ch == '\u007f' }
            } ?: continue
            handoff.offer(page)
            Log.i(name, "Official watch page available for browser handoff")
            return
        }
        Log.i(name, "No validated official watch page supplied")
    }

    /**
     * Extract video metadata using F-code (bypasses noembed blocks)
     */
    private suspend fun extractVideaFCodeStreams(fcode: String): VideaVideoData? {
        return try {
            val playerUrl = "$mainUrl/player?f=$fcode&s=%7B%22loc%22%3A1%7D"
            val resp = withTimeoutOrNull(6000L) {
                app.get(playerUrl)
            } ?: return null

            if (resp.code !in 200..299) return null

            val html = resp.text
            val nonceMatch = """_xt\s*=\s*"([^"]+)""".toRegex().find(html) ?: return null

            val _xt = nonceMatch.groupValues[1]
            val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            val randomSeed = (1..8).map { chars.random() }.joinToString("")

            val c = mutableMapOf<String, String>()
            var r = listOf("e", "a", "g", "j", "d", "c", "h", "i", "b", "f")

            for (i in _xt.indices) {
                if (i % 8 == 0) c[r[i / 8 + 1]] = ""
                c[r[i / 8 + 1]] = c[r[i / 8 + 1]]!! + _xt[i]
            }
            c[r[0]] = randomSeed

            val d = c["a"]!! + c["g"]!! + c["j"]!! + c["d"]!!
            val u = c["c"]!! + c["h"]!! + c["i"]!! + c["b"]!!
            var m = ""
            for (i in d.indices) {
                m += u[(i - (videaSecret.indexOf(d[i]) - 31) + u.length) % u.length]
            }

            r = listOf("f", "h", "c", "b", "i")
            for (i in m.indices) {
                if (i % 8 == 0) c[r[i / 8 + 1]] = ""
                c[r[i / 8 + 1]] = c[r[i / 8 + 1]]!! + m[i]
            }
            c[r[0]] = ""

            val _s = c["e"]!!
            val _t = c["h"]!! + c["c"]!!

            val xmlUrl = "$mainUrl/player/xml?f=$fcode&s=%7B%22loc%22%3A1%7D&_s=$_s&_t=$_t"
            val xmlResp = withTimeoutOrNull(6000L) {
                app.get(xmlUrl)
            } ?: return null

            val xs = xmlResp.headers["X-Videa-Xs"] ?: ""
            c["f"] = xs

            val raw = xmlResp.text
            val xmlStr = if (raw.startsWith("<?xml")) {
                raw
            } else {
                val key = c["b"]!! + c["i"]!! + c["e"]!! + c["f"]!!
                val cipherBuf = raw.toByteArray()
                rc4DecryptBytes(cipherBuf, key)
            }

            if (!xmlStr.contains("<video_source")) return null
            parseVideoDataFromXml(xmlStr, html)
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun parseVideoSources(xml: String, callback: (ExtractorLink) -> Unit) {
        if (!xml.trimStart().startsWith("<") ||
            xml.contains('\uFFFD') ||
            xml.any { it < ' ' && it != '\n' && it != '\r' && it != '\t' } ||
            xml.contains("<!DOCTYPE", ignoreCase = true) ||
            xml.contains("<!ENTITY", ignoreCase = true)) {
            Log.i(name, "Invalid Videa metadata")
            return
        }

        val parser = Parser.xmlParser().setTrackErrors(8)
        val document = Ksoup.parse(xml, parser = parser)
        if (parser.getErrors().isNotEmpty()) {
            Log.i(name, "Videa metadata XML parse failed")
            return
        }

        val errors = document.getElementsByTag("error")
        val deniedErrors = errors.filter {
            denial.containsMatchIn(it.outerHtml().substringBefore('>'))
        }
        if (deniedErrors.isNotEmpty()) {
            Log.i(name, "Embedding restricted")
            offerOfficialWatchPage(deniedErrors)
            return
        }

        if (errors.isNotEmpty() || xml.contains("noembed", ignoreCase = true)) {
            Log.i(name, "Videa metadata contains an error or restriction marker")
            return
        }

        val now = unixTime
        val seen = mutableSetOf<String>()
        for (source in document.getElementsByTag("video_source")) {
            val sourceName = source.attr("name").trim()
            val exp = source.attr("exp").trim()
            if (sourceName.isEmpty() || exp.toLongOrNull()?.let { it > now } != true) continue

            var sourceUrl = source.text().trim()
            if (sourceUrl.startsWith("//")) sourceUrl = "https:$sourceUrl"
            if (!sourceUrl.startsWith("https://")) continue

            val hash = document.getElementsByTag("hash_value_$sourceName")
                .firstOrNull()?.text()?.trim().orEmpty()
            if (hash.isEmpty()) continue

            val separator = if ('?' in sourceUrl) "&" else "?"
            val finalUrl = "$sourceUrl${separator}md5=$hash&expires=$exp"
            if (!seen.add(finalUrl)) continue
            val height = source.attr("height").toIntOrNull()?.takeIf { it in 1..4320 }

            callback(
                newExtractorLink(
                    name, "$sourceName - $name", finalUrl, ExtractorLinkType.VIDEO
                ) {
                    this.quality = height ?: Qualities.Unknown.value
                    this.referer = mainUrl
                }
            )
        }
        Log.i(name, "Permitted Videa sources delivered: ${seen.size}")
    }

    private fun parseVideoDataFromXml(xmlStr: String, htmlContext: String): VideaVideoData? {
        return try {
            val parser = Parser.xmlParser().setTrackErrors(8)
            val document = Ksoup.parse(xmlStr, parser = parser)
            if (parser.getErrors().isNotEmpty()) return null

            val errors = document.getElementsByTag("error")
            val deniedErrors = errors.filter {
                denial.containsMatchIn(it.outerHtml().substringBefore('>'))
            }
            if (deniedErrors.isNotEmpty() || errors.isNotEmpty()) {
                return null
            }

            val titleMatch = """<title>([^<]+)<\/title>""".toRegex().find(xmlStr)
            val durationMatch = """<duration>(\d+)<\/duration>""".toRegex().find(xmlStr)

            val videoTitle = titleMatch?.groupValues?.get(1)?.trim() ?: "Videa Stream"
            val duration = durationMatch?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val uploadYear = extractUploadYearFromText(xmlStr) ?: extractUploadYearFromText(htmlContext)

            val sources = mutableListOf<VideaSource>()
            val sourceRegex = """<video_source\s+([^>]+)>([^<]+)<\/video_source>""".toRegex()

            for (match in sourceRegex.findAll(xmlStr)) {
                val attrs = match.groupValues[1]
                var url = match.groupValues[2].trim()
                if (url.startsWith("//")) url = "https:$url"

                val nameMatch = """name="([^"]+)"""".toRegex().find(attrs)
                val widthMatch = """width="([^"]+)"""".toRegex().find(attrs)
                val heightMatch = """height="([^"]+)"""".toRegex().find(attrs)
                val expMatch = """exp="([^"]+)"""".toRegex().find(attrs)

                val name = nameMatch?.groupValues?.get(1) ?: "unknown"
                val width = widthMatch?.groupValues?.get(1) ?: ""
                val height = heightMatch?.groupValues?.get(1) ?: ""
                val exp = expMatch?.groupValues?.get(1) ?: ""

                val hashRegex = """<hash_value_$name>([^<]+)<\/hash_value_$name>""".toRegex()
                val hashMatch = hashRegex.find(xmlStr)

                if (hashMatch != null && exp.isNotEmpty()) {
                    val hash = hashMatch.groupValues[1]
                    val sep = if ('?' in url) "&" else "?"
                    url = "$url${sep}md5=$hash&expires=$exp"
                }

                val hNum = height.toIntOrNull() ?: when {
                    name.contains("1080") -> 1080
                    name.contains("720") -> 720
                    else -> 480
                }

                sources.add(VideaSource(name, hNum, url, width))
            }

            if (sources.isNotEmpty()) {
                VideaVideoData(videoTitle, duration, uploadYear, sources)
            } else null
        } catch (e: Exception) {
            null
        }
    }

    private fun extractUploadYearFromText(text: String?): Int? {
        if (text == null) return null
        val patterns = listOf(
            """<(?:upload_date|created_at|date|pubDate)>[^<]*?\b(20\d{2})\b""".toRegex(RegexOption.IGNORE_CASE),
            """"(?:uploadDate|datePublished|upload_date|created_at)"\s*:\s*"(20\d{2})""".toRegex(RegexOption.IGNORE_CASE),
            """\b(20\d{2})[.\-/](?:0[1-9]|1[0-2])[.\-/](?:0[1-9]|[12]\d|3[01])\b""".toRegex()
        )

        for (pattern in patterns) {
            val match = pattern.find(text)
            if (match != null) {
                val year = match.groupValues[1].toIntOrNull() ?: continue
                if (year in 2005..2030) return year
            }
        }
        return null
    }

    private fun normalizeString(s: String): String {
        return Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("""[\u0300-\u036f]"""), "")
            .lowercase()
            .replace(Regex("""[^a-z0-9\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun isTitleMatch(targetTitle: String?, candidateTitle: String?, targetYear: String? = null, isSeries: Boolean = false): Boolean {
        if (targetTitle.isNullOrEmpty() || candidateTitle.isNullOrEmpty()) return false
        if (junkTitleRegex.containsMatchIn(candidateTitle)) return false

        var cleanTarget = targetTitle.replace(Regex("""\s*[-–:]\s*(a film|the movie|film|sorozat)\s*$""", RegexOption.IGNORE_CASE), "").trim()
        if (cleanTarget.isEmpty()) cleanTarget = targetTitle

        val normTarget = normalizeString(cleanTarget)
        val normCand = normalizeString(candidateTitle)

        if (!isSeries) {
            val targetHasNumber = normTarget.contains(Regex("""\b([2-9]|ii|iii|iv|v|vi)\b""", RegexOption.IGNORE_CASE))
            val candHasNumber = normCand.contains(Regex("""\b([2-9]|ii|iii|iv|v|vi)\b""", RegexOption.IGNORE_CASE))
            if (!targetHasNumber && candHasNumber) return false

            if (targetYear != null) {
                val tYear = targetYear.toIntOrNull()
                if (tYear != null) {
                    val candYears = extractCandidateYears(normCand, normTarget)
                    if (candYears.isNotEmpty() && !candYears.any { Math.abs(it - tYear) <= 1 }) {
                        return false
                    }
                }
            }

            if (normTarget.length <= 3) {
                if (!normCand.contains(Regex("""\b${Regex.escape(normTarget)}\b""", RegexOption.IGNORE_CASE))) return false
                val hasMovieCue = normCand.contains(Regex("""\b(film|teljes|mozi|szinkron|szinkronos|magyarul|felirat|feliratos|hd|1080p|720p)\b""", RegexOption.IGNORE_CASE))
                val hasExactYear = targetYear != null && normCand.contains(targetYear)
                return hasMovieCue || hasExactYear || normCand == normTarget
            }
        }

        val stopWords = setOf("egy", "nem", "mint", "hogy", "the", "and", "film", "teljes", "magyarul", "online", "szinkronos")
        val targetWords = normTarget.split(" ").filter { it.length >= 2 && it !in stopWords }

        if (targetWords.isEmpty()) {
            val rawWords = normTarget.split(" ").filter { it.length >= 2 }
            return if (rawWords.isEmpty()) {
                normCand.contains(Regex("""\b${Regex.escape(normTarget)}\b""", RegexOption.IGNORE_CASE))
            } else {
                rawWords.all { w -> normCand.contains(Regex("""\b${Regex.escape(w)}\b""", RegexOption.IGNORE_CASE)) }
            }
        }

        if (targetWords.size == 1 && targetWords[0].length <= 3) {
            return normCand.contains(Regex("""\b${Regex.escape(targetWords[0])}\b""", RegexOption.IGNORE_CASE))
        }

        val matched = targetWords.count { w ->
            if (w.length <= 3) {
                normCand.contains(Regex("""(?:^|\s)${Regex.escape(w)}(?:\s|$)""", RegexOption.IGNORE_CASE))
            } else {
                normCand.contains(Regex("""(?:^|\s)${Regex.escape(w)}""", RegexOption.IGNORE_CASE))
            }
        }

        return if (targetWords.size <= 2) {
            matched == targetWords.size
        } else {
            val ratio = matched.toDouble() / targetWords.size
            ratio >= 0.6
        }
    }

    private fun extractCandidateYears(candidateTitle: String, targetTitle: String = ""): List<Int> {
        val titleYears = mutableSetOf<Int>()
        for (match in Regex("""\b(19\d\d|20\d\d)\b""").findAll(targetTitle)) {
            titleYears.add(match.groupValues[1].toInt())
        }

        val found = mutableListOf<Int>()
        for (match in Regex("""\b(19\d\d|20\d\d)\b""").findAll(candidateTitle)) {
            val y = match.groupValues[1].toInt()
            if (!titleYears.contains(y)) {
                found.add(y)
            }
        }
        return found
    }

    private fun isValidRuntime(durationSeconds: Long, runtimeMinutes: Int?): Boolean {
        if (durationSeconds <= 0 || runtimeMinutes == null || runtimeMinutes <= 0) return true

        val targetSec = runtimeMinutes * 60L
        val palAdjustedSec = (targetSec * 0.96).toLong()
        val minSec = maxOf(1800L, palAdjustedSec - 600L)
        val maxSec = targetSec + 600L

        return durationSeconds >= minSec && durationSeconds <= maxSec
    }

    private fun rc4DecryptBytes(encryptedBytes: ByteArray, key: String): String {
        val isBase64 = encryptedBytes.all { byte ->
            val char = byte.toInt() and 0xFF
            char in 32..126 || char == 10 || char == 13
        }

        val actualEncryptedBytes = if (isBase64) {
            val base64String = encryptedBytes.decodeToString()
                .replace("\r", "")
                .replace("\n", "")
                .replace(" ", "")
                .trim()
            base64DecodeArray(base64String)
        } else {
            encryptedBytes
        }

        val keyBytes = key.encodeToByteArray()
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0..255) {
            j = (j + s[i] + (keyBytes[i % keyBytes.size].toInt() and 0xFF)) % 256
            s[i] = s[j].also { s[j] = s[i] }
        }

        var i = 0
        j = 0
        val result = ByteArray(actualEncryptedBytes.size)
        for (k in actualEncryptedBytes.indices) {
            i = (i + 1) % 256
            j = (j + s[i]) % 256
            s[i] = s[j].also { s[j] = s[i] }
            val keyStreamByte = s[(s[i] + s[j]) % 256]
            result[k] = ((actualEncryptedBytes[k].toInt() and 0xFF) xor keyStreamByte).toByte()
        }

        return result.decodeToString()
    }
}
