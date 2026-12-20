// Adapted for CloudStream - taken from https://github.com/vargalex/ResolveURL/blob/fix/videa-resolver-add-cookie/script.module.resolveurl/lib/resolveurl/plugins/videa.py
package com.lagradost.cloudstream3.extractors

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.parser.Parser
import com.fleeksoft.ksoup.nodes.Document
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

/**
 * Optional, request-scoped notification of an official watch page when embedding is denied.
 * Never launches a browser or submits a media link from the extractor itself.
 */
class VideaWatchPageHandoff(val offer: (String) -> Unit) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<VideaWatchPageHandoff>

    // Only share ongoing identical requests within the same playback attempt.
    // Completed metadata, errors and signed media URLs are never cached here.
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
            // Log only the exception category, never request URLs or decoding state.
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
            // Retain the state from this request only.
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
            // The catalogue often already supplies a player URL; do not fetch it twice.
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

        // Get player page to extract tokens
        val playerResponse = app.get(playerUrl)
        if (playerResponse.code !in 200..299 ||
            playerResponse.size?.let { it > 5_000_000 } == true) {
            Log.i(name, "Player page request rejected")
            playerResponse.body.close()
            return null
        }
        val playerHtml = playerResponse.text

        // Extract nonce and generate tokens
        val nonceMatch = """_xt\s*=\s*"([^"]+)""".toRegex().find(playerHtml) ?: return null
        val (s, t, key) = generateTokens(nonceMatch.groupValues[1])

        // Extract video parameter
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

        // Generate random seed
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val randomSeed = (1..8).map { chars.random() }.joinToString("")

        val key = result.substring(16) + randomSeed
        return Triple(randomSeed, result.take(16), key)
    }

    /**
     * Only expose a server-provided official watch page from an explicit noembed error.
     * No redirect is fetched, decoded again, or returned as an ExtractorLink.
     */
    private suspend fun offerOfficialWatchPage(document: Document) {
        val handoff = coroutineContext[VideaWatchPageHandoff] ?: return
        val denial = Regex("""=\s*["']noembed["']""", RegexOption.IGNORE_CASE)
        val watchPage = Regex("""https://(?:www\.)?videa\.hu/videok/[^\s<>"'\\]+""")
        for (error in document.getElementsByTag("error")) {
            if (!denial.containsMatchIn(error.outerHtml().substringBefore('>'))) continue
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

    private suspend fun parseVideoSources(xml: String, callback: (ExtractorLink) -> Unit) {
        // A failed decode or restricted response must never reach the source parser.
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
        val explicitDenial = Regex("""=\s*["']noembed["']""", RegexOption.IGNORE_CASE)
        if (errors.any { explicitDenial.containsMatchIn(it.outerHtml().substringBefore('>')) }) {
            Log.i(name, "Embedding restricted")
            offerOfficialWatchPage(document)
            return
        }
        // Continue to fail closed if an unrecognized restriction marker is present.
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

    private fun rc4DecryptBytes(encryptedBytes: ByteArray, key: String): String {
        // Check if data is Base64 encoded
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

        // RC4 key-scheduling algorithm (KSA)
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0..255) {
            j = (j + s[i] + (keyBytes[i % keyBytes.size].toInt() and 0xFF)) % 256
            s[i] = s[j].also { s[j] = s[i] }
        }

        // RC4 pseudo-random generation algorithm (PRGA)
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
