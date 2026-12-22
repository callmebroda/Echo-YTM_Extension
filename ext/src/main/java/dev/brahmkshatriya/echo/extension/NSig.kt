package dev.brahmkshatriya.echo.extension

import meow.nyx.quackjs.PlayerProgram
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Transforms the `n` parameter of a stream URL.
 *
 * An untransformed `n` is served throttled — playback runs a few seconds, stalls, resumes — which
 * is the symptom this extension has been fighting. The transform is pure Kotlin (quackjs), the
 * same one Metrolist uses; the player script is fetched once and cached.
 */
object NSig {

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var program: PlayerProgram? = null
    @Volatile private var playerJsUrl: String? = null
    private val cache = ConcurrentHashMap<String, String>()

    private fun playerScript(videoId: String): String? {
        val url =
            playerJsUrl ?: runCatching {
                val body =
                    client.newCall(
                        Request.Builder()
                            .url("https://www.youtube.com/watch?v=$videoId")
                            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                            .header("Accept-Language", "en-US,en;q=0.9")
                            .build(),
                    ).execute().use { it.body?.string().orEmpty() }
                val path = Regex("\"jsUrl\":\"([^\"]+)\"").find(body)?.groupValues?.get(1)
                if (path == null) null else (if (path.startsWith("http")) path else "https://www.youtube.com$path")
                    .also { playerJsUrl = it }
            }.getOrNull() ?: return null

        return runCatching {
            client.newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build())
                .execute().use { it.body?.string().orEmpty() }
        }.getOrDefault("").takeIf { it.length > 1000 }
    }

    private fun ensureProgram(videoId: String): PlayerProgram? {
        program?.let { return it }
        val js = playerScript(videoId) ?: return null
        return runCatching { PlayerProgram.compile(js) }
            .onFailure { println("NSig: compile failed: ${it.message}") }
            .getOrNull()
            ?.also { program = it }
    }

    /** Returns the URL with a transformed `n`, or the original when there is nothing to do. */
    fun rewrite(videoId: String, url: String): String {
        val raw = Regex("[?&]n=([^&]+)").find(url)?.groupValues?.get(1) ?: return url
        cache[raw]?.let { done -> return url.replace("n=$raw", "n=$done") }

        val prog = ensureProgram(videoId) ?: run {
            println("NSig: no program for $videoId")
            return url
        }
        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        var out =
            runCatching { prog.transformN(decoded) }
                .onFailure { println("NSig: quackjs failed: ${it.message}") }
                .getOrNull()

        if (out == null || out == decoded) {
            out =
                runCatching {
                    org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
                        .getUrlWithThrottlingParameterDeobfuscated(videoId, url)
                        .let { rewritten ->
                            Regex("[?&]n=([^&]+)").find(rewritten)?.groupValues?.get(1)
                        }
                }.onFailure { println("NSig: newpipe failed: ${it.message}") }
                    .getOrNull()
            if (out != null) println("NSig: used NewPipe transform for $videoId")
        }

        if (out == null || out == decoded) {
            println("NSig: no transform produced for $videoId")
            return url
        }

        val encoded = URLEncoder.encode(out, "UTF-8")
        cache[raw] = encoded
        println("NSig: n transformed for $videoId")
        return url.replace("n=$raw", "n=$encoded")
    }
}
