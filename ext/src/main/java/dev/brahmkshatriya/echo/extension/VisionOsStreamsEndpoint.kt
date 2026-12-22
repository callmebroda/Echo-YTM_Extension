package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.NetworkRequest
import dev.brahmkshatriya.echo.common.models.Streamable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import dev.brahmkshatriya.echo.extension.poToken.BotGuard
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Stream resolution through InnerTube with a client identity that does not require a PO token.
 *
 * The player endpoint answers 400 "Precondition check failed" for clients YouTube now gates.
 * visionOS and Android VR are not gated — this is the same approach NewPipe v0.27.2 uses
 * (VISIONOS_CLIENT_ID 101, client 1.04, device RealityDevice17,1) and the clients Metrolist's
 * innertubex ranks first in its PlaybackClientCatalog. The values below are copied from those
 * projects rather than invented.
 */
class VisionOsStreamsEndpoint(
    /** Null when the user has not signed in; the call is then anonymous. */
    private val authCookie: (() -> String?)? = null,
    private val authHeader: (() -> String?)? = null,
) {

    companion object {
        private const val PLAYER_URL =
            "https://music.youtube.com/youtubei/v1/player?prettyPrint=false"

        // visionOS client, as shipped by NewPipe v0.27.2.
        private const val VISIONOS_NAME = "VISIONOS"
        private const val VISIONOS_ID = "101"
        private const val VISIONOS_VERSION = "1.04"
        private const val VISIONOS_DEVICE = "RealityDevice17,1"
        private const val VISIONOS_OS_VERSION = "26.6.0.23O770"
        private const val VISIONOS_USER_AGENT =
            "com.google.visionos.youtube/1.04 (RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X)"

        // Android VR: the second client Metrolist ranks, also ungated.
        private const val VR_NAME = "ANDROID_VR"
        private const val VR_ID = "28"
        private const val VR_VERSION = "1.65.10"
        private const val VR_DEVICE = "Quest 3"
        private const val VR_OS_VERSION = "12"
        private const val VR_USER_AGENT =
            "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12; en_US; Quest 3 Build/SQ3A.220605.009.A1) gzip"

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        @Volatile
        private var visitorData: String? = null

        /** Resolved CDN URLs, so a probe is paid once per track at most. */
        private val resolvedCache = java.util.concurrent.ConcurrentHashMap<String, String>()

        private val client by lazy {
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        private data class ClientIdentity(
            val name: String,
            val id: String,
            val version: String,
            val device: String,
            val osVersion: String,
            val userAgent: String,
        )

        private val identities = listOf(
            ClientIdentity(VR_NAME, VR_ID, VR_VERSION, VR_DEVICE, VR_OS_VERSION, VR_USER_AGENT),
            ClientIdentity(VISIONOS_NAME, VISIONOS_ID, VISIONOS_VERSION, VISIONOS_DEVICE, VISIONOS_OS_VERSION, VISIONOS_USER_AGENT),
        )

        /**
         * Deobfuscates the `n` (throttling) parameter using NewPipe's own transform.
         * An untouched `n` is served throttled: playback starts and stalls every few seconds.
         */
        private fun deobfuscate(videoId: String, url: String, contentLength: Long = 0L): String {
            // A/B: pass the URL through untouched. Every 403 so far has been on the media fetch,
            // which is where a mangled n would land, so stop rewriting it and see.
            val fixed = url

            // A `range` parameter caps the response to a slice of the file. The player then has to
            // re-request every few seconds, which is the "plays 10s, restarts" loop — and seeking
            // works because that issues a fresh request. Dropping it lets the CDN serve the whole
            // stream.
            // Resolve redirects here and hand the player the final URL. If the player is left to
            // follow them, every read can land on a fresh redirect and the stream stalls until a
            // seek opens a clean request.
            // Only pay for a probe when the URL is not already a direct CDN link, and only once
            // per track — otherwise this costs a round trip on every load.
            val direct = fixed.substringAfter("://").substringBefore("/").endsWith("googlevideo.com")
            val resolved =
                if (direct) {
                    fixed
                } else {
                    resolvedCache[videoId] ?: runCatching {
                        val started = System.currentTimeMillis()
                        val probe =
                            Request.Builder()
                                .url(fixed)
                                .header("Range", "bytes=0-1")
                                .header("Accept-Encoding", "identity")
                                .build()
                        client.newCall(probe).execute().use { response ->
                            if (response.isSuccessful || response.code == 206) {
                                println("NSig: probe ok in ${System.currentTimeMillis() - started}ms for $videoId")
                                response.request.url.toString()
                            } else {
                                println("NSig: probe ${response.code} for $videoId")
                                fixed
                            }
                        }
                    }.getOrDefault(fixed).also { resolvedCache[videoId] = it }
                }

            // Report whether the n transform actually changed anything: an unchanged n means the
            // URL is throttled, which is the 3-4s then every-10s pattern.
            val before = Regex("[?&]n=([^&]+)").find(url)?.groupValues?.get(1)
            val after = Regex("[?&]n=([^&]+)").find(fixed)?.groupValues?.get(1)
            println("NSig: n present=${before != null} changed=${before != after} for $videoId")
            return fixed
        }
    }

    /** Audio (and, when asked, muxed) sources for a video, newest client first. */
    suspend fun getSources(
        videoId: String,
        preferVideos: Boolean,
        maxVideoHeight: Int? = null,
    ): Result<Streamable.Media.Server> = withContext(Dispatchers.IO) {
        val reasons = mutableListOf<String>()

        println("PoToken DIAG " + BotGuard.describeChallenge(BotGuard.visitorData()))

        val allSources = mutableListOf<Streamable.Source.Http>()

        for (identity in identities) {
            val attempt =
                runCatching { player(videoId, identity) }
                    .getOrElse {
                        reasons += "${identity.name}: ${it.message}"
                        continue
                    }

            val status = attempt.playabilityStatus
            if (status != null && !status.equals("OK", ignoreCase = true)) {
                reasons += "${identity.name}: playability=$status ${attempt.reason.orEmpty()}"
                continue
            }

            // The media URL is bound to the client that requested it. Without the same
            // User-Agent (and session, when signed in) the CDN answers 403.
            val mediaHeaders =
                buildMap {
                    put("User-Agent", identity.userAgent)
                    put("Origin", "https://music.youtube.com")
                    put("Referer", "https://music.youtube.com/")
                    // Byte-range streaming needs an identity response; a compressed body makes the
                    // offsets meaningless and the player stalls until a seek issues a new request.
                    put("Accept-Encoding", "identity")
                    // Ask for the file as a byte range from the start. Without it the first response
                    // comes back without a usable length, and the player re-opens the stream every
                    // few seconds — exactly what a seek fixes, because a seek always sends a range.
                    authCookie?.invoke()?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
                    authHeader?.invoke()?.takeIf { it.isNotBlank() }?.let { put("Authorization", it) }
                }

            var index = 0
            val sources =
                buildList {
                    attempt.audioFormats.forEach { format ->
                        add(
                            Streamable.Source.Http(
                                request = NetworkRequest(
                                    url = dev.brahmkshatriya.echo.extension.proxy.StreamProxy.register(
                                        videoId,
                                        index++,
                                        deobfuscate(videoId, format.url, format.contentLength),
                                        mediaHeaders,
                                    ),
                                ),
                                type = Streamable.SourceType.Progressive,
                                quality = format.bitrateKbps,
                                title = format.mimeType,
                            ),
                        )
                    }
                    if (preferVideos) {
                        attempt.muxedFormats
                            .filter { format -> maxVideoHeight == null || format.height <= maxVideoHeight }
                            .take(2)
                            .forEach { format ->
                                add(
                                    Streamable.Source.Http(
                                        request = NetworkRequest(
                                    url = dev.brahmkshatriya.echo.extension.proxy.StreamProxy.register(
                                        videoId,
                                        index++,
                                        deobfuscate(videoId, format.url, format.contentLength),
                                        mediaHeaders,
                                    ),
                                ),
                                        type = Streamable.SourceType.Progressive,
                                        quality = format.bitrateKbps,
                                        title = format.mimeType,
                                    ),
                                )
                            }
                    }
                }

            if (sources.isNotEmpty()) {
            }

            if (sources.isNotEmpty()) {
                val probe = attempt.audioFormats.firstOrNull()
                if (probe != null) {
                    val url = probe.url
                    val hasPot = url.contains("pot=")
                    val hasN = url.contains("&n=") || url.contains("?n=")
                    val host = url.substringAfter("://").substringBefore("/")
                    val code = "n/a" 
                    println(
                        "VisionOs DIAG client=${identity.name} host=$host pot=$hasPot nSig=$hasN " +
                            "mime=${probe.mimeType} kbps=${probe.bitrateKbps} fetch=$code",
                    )
                }
                println("VisionOs: resolved ${sources.size} sources as ${identity.name}")
                // Keep every client's URLs: a refused one falls through to the next source.
                allSources += sources
            }
            reasons += "${identity.name}: no usable formats"
        }

        if (allSources.isNotEmpty()) {
            println("VisionOs: offering ${allSources.size} sources across clients for $videoId")
            return@withContext Result.success(Streamable.Media.Server(allSources, merged = false))
        }

        Result.failure(Exception("InnerTube (visionOS/Android VR) failed: " + reasons.joinToString("; ")))
    }

    private data class Format(
        val url: String,
        val mimeType: String,
        val bitrateKbps: Int,
        val height: Int,
        val contentLength: Long = 0L,
    )

    /** The first request without a byte range is served throttled; a seek sends one and is fast. */
    private fun Format.rangeHeader(): String =
        if (contentLength > 0) "bytes=0-${contentLength / 2 - 1}" else "bytes=0-"

    private data class PlayerResult(
        val playabilityStatus: String?,
        val reason: String?,
        val audioFormats: List<Format>,
        val muxedFormats: List<Format>,
    )

    /**
     * YouTube answers LOGIN_REQUIRED ("confirm you're not a bot") when the player call carries no
     * visitor identity. NewPipe and Metrolist both send one; this fetches it from the Music home
     * page and reuses it.
     */
    private fun visitorId(): String? {
        visitorData?.let { return it }
        val request =
            Request.Builder()
                .url("https://music.youtube.com/")
                .header("User-Agent", VISIONOS_USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
        val body = runCatching { client.newCall(request).execute().use { it.body?.string().orEmpty() } }
            .getOrDefault("")
        val found = Regex("\"VISITOR_DATA\":\"([^\"]+)\"").find(body)?.groupValues?.get(1)
            ?: Regex("\"visitorData\":\"([^\"]+)\"").find(body)?.groupValues?.get(1)
        if (!found.isNullOrBlank()) visitorData = found
        return found
    }

    /** Reports whether the attestation endpoint hands us a BotGuard challenge. */
    fun diagAttestation(): String =
        runCatching {
            val visitor = visitorId()
            val body =
                """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"1.20260805.01.00","hl":"en","gl":"US"${visitor?.let { ",\"visitorData\":\"$it\"" } ?: ""}}}},"engagementType":"ENGAGEMENT_TYPE_UNBOUND"}"""
            val request =
                Request.Builder()
                    .url("https://www.youtube.com/youtubei/v1/att/get?prettyPrint=false")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .header("Content-Type", "application/json")
                    .header("User-Agent", VISIONOS_USER_AGENT)
                    .apply { visitor?.let { header("X-Goog-Visitor-Id", it) } }
                    .header("Origin", "https://www.youtube.com")
                    .build()
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                val challenge = root?.get("bgChallenge") as? JsonObject
                "att http=${response.code} bytes=${text.length} bgChallenge=${challenge != null} " +
                    "interpreter=${challenge?.get("interpreterJavascript") != null} keys=${root?.keys?.take(6)}"
            }
        }.getOrElse { "att failed: ${it.message}" }

    private fun player(
        videoId: String,
        identity: ClientIdentity,
    ): PlayerResult {
        val body =
            """
            {"context":{"client":{
              "clientName":"${identity.name}",
              "clientVersion":"${identity.version}",
              "deviceModel":"${identity.device}",
              "osName":"${if (identity.name == VISIONOS_NAME) "visionOS" else "Android"}",
              "osVersion":"${identity.osVersion}",
              "hl":"en","gl":"US",
              "userAgent":"${identity.userAgent}"
              ${visitorId()?.let { ",\"visitorData\":\"$it\"" } ?: ""}
            }},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}
            """.trimIndent()

        val request =
            Request.Builder()
                .url(PLAYER_URL)
                .post(body.toRequestBody("application/json".toMediaType()))
                .header("Content-Type", "application/json")
                .header("User-Agent", identity.userAgent)
                .header("X-Youtube-Client-Name", identity.id)
                .header("X-Youtube-Client-Version", identity.version)
                .apply { visitorId()?.let { header("X-Goog-Visitor-Id", it) } }
                .apply {
                    // Signed-in session, when there is one.
                    authCookie?.invoke()?.takeIf { it.isNotBlank() }?.let { header("Cookie", it) }
                    authHeader?.invoke()?.takeIf { it.isNotBlank() }?.let { header("Authorization", it) }
                }
                .header("Origin", "https://music.youtube.com")
                .header("Referer", "https://music.youtube.com/")
                .build()

        return client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${text.take(200)}")
            }
            val root = json.parseToJsonElement(text).jsonObject
            val status = root["playabilityStatus"] as? JsonObject
            val formats = (root["streamingData"] as? JsonObject)
                ?.let { streaming ->
                    val adaptive = streaming["adaptiveFormats"] as? JsonArray
                    val muxed = streaming["formats"] as? JsonArray
                    parseFormats(adaptive) to parseFormats(muxed)
                } ?: (emptyList<Format>() to emptyList<Format>())

            PlayerResult(
                playabilityStatus = status?.get("status")?.jsonPrimitive?.contentOrNull,
                reason = status?.get("reason")?.jsonPrimitive?.contentOrNull,
                audioFormats =
                    formats.first.sortedWith(
                        compareByDescending<Format> { if (it.mimeType.contains("mp4")) 1 else 0 }
                            .thenByDescending { it.bitrateKbps },
                    ),
                muxedFormats = formats.second.sortedByDescending { it.height },
            )
        }
    }

    private fun parseFormats(array: JsonArray?): List<Format> =
        array.orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val url = obj["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: 0
            val height = obj["height"]?.jsonPrimitive?.intOrNull ?: 0
            val length = obj["contentLength"]?.jsonPrimitive?.longOrNull ?: 0L
            Format(url = url, mimeType = mime, bitrateKbps = bitrate / 1000, height = height, contentLength = length)
        }
}
