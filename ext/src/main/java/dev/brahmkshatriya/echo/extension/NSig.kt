package dev.brahmkshatriya.echo.extension

import meow.nyx.quackjs.PlayerProgram
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Rewrites the `n` parameter of a stream URL.
 *
 * An URL whose `n` is not transformed is served throttled — playback runs for a few seconds and
 * then stalls, which is exactly the "10 second loop" symptom. The transform is pure Kotlin
 * (quackjs), so no JS engine or WebView is involved; the player script is fetched once and cached.
 */
object NSig {

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var program: PlayerProgram? = null

    @Volatile
    private var playerJsUrl: String? = null

    private fun playerScriptUrl(videoId: String): String? {
        playerJsUrl?.let { return it }
        val body =
            runCatching {
                val request =
                    Request.Builder()
                        .url("https://www.youtube.com/watch?v=$videoId")
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .build()
                client.newCall(request).execute().use { it.body?.string().orEmpty() }
            }.getOrDefault("")
        val path = Regex("\"jsUrl\":\"([^\"]+)\"").find(body)?.groupValues?.get(1) ?: return null
        val url = if (path.startsWith("http")) path else "https://www.youtube.com$path"
        playerJsUrl = url
        return url
    }

    private fun ensureProgram(videoId: String): PlayerProgram? {
        program?.let { return it }
        val jsUrl = playerScriptUrl(videoId) ?: return null
        val js =
            runCatching {
                val request = Request.Builder().url(jsUrl).header("User-Agent", "Mozilla/5.0").build()
                client.newCall(request).execute().use { it.body?.string().orEmpty() }
            }.getOrDefault("")
        if (js.length < 1000) return null
        return runCatching { PlayerProgram.compile(js) }
            .onFailure { println("NSig: compile failed: ${it.message}") }
            .getOrNull()
            ?.also { program = it }
    }

    /** Returns the URL with a transformed `n`, or the original URL when nothing could be done. */
    fun rewrite(videoId: String, url: String): String {
        val n = Regex("[?&]n=([^&]+)").find(url)?.groupValues?.get(1) ?: return url
        val prog = ensureProgram(videoId) ?: return url
        val decoded = runCatching { java.net.URLDecoder.decode(n, "UTF-8") }.getOrDefault(n)
        val transformed =
            runCatching { prog.transformN(decoded) }
                .onFailure { println("NSig: transform failed: ${it.message}") }
                .getOrNull()
                ?: return url
        val encoded = java.net.URLEncoder.encode(transformed, "UTF-8")
        println("NSig: rewrote n for $videoId")
        return url.replace("n=$n", "n=$encoded")
    }
}
