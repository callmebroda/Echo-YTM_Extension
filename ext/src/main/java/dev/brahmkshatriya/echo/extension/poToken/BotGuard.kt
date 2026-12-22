package dev.brahmkshatriya.echo.extension.poToken

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Fetches the BotGuard challenge and reports what it contains.
 *
 * A PO token is the only mechanism that stops both symptoms: the 403 on fetch and the throttled
 * URL that stalls every few seconds. Working clients mint one by running the challenge script;
 * this is step one — get the challenge and see its shape on a real device.
 */
object BotGuard {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    fun visitorData(): String? =
        runCatching {
            val body =
                client.newCall(Request.Builder().url("https://music.youtube.com/").header("User-Agent", UA).build())
                    .execute().use { it.body?.string().orEmpty() }
            Regex("\"VISITOR_DATA\":\"([^\"]+)\"").find(body)?.groupValues?.get(1)
        }.getOrNull()

    /** Returns a description of the challenge so the device log tells us what we have to run. */
    fun describeChallenge(visitor: String?): String =
        runCatching {
            val body =
                buildString {
                    append("{\"context\":{\"client\":{\"clientName\":\"WEB_REMIX\",\"clientVersion\":\"1.20260805.01.00\",\"hl\":\"en\",\"gl\":\"US\"")
                    if (!visitor.isNullOrBlank()) append(",\"visitorData\":\"$visitor\"")
                    append("}},\"engagementType\":\"ENGAGEMENT_TYPE_UNBOUND\"}")
                }
            val request =
                Request.Builder()
                    .url("https://www.youtube.com/youtubei/v1/att/get?prettyPrint=false")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .header("Content-Type", "application/json")
                    .header("User-Agent", UA)
                    .header("Origin", "https://www.youtube.com")
                    .apply { if (!visitor.isNullOrBlank()) header("X-Goog-Visitor-Id", visitor) }
                    .build()
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                val challenge = root?.get("bgChallenge") as? JsonObject
                val interpreter = challenge?.get("interpreterJavascript") as? JsonObject
                "att http=${response.code} bytes=${text.length} challenge=${challenge != null} " +
                    "program=${interpreter?.get("programJs")?.jsonPrimitive?.contentOrNull?.length ?: 0} " +
                    "keys=${challenge?.keys?.take(4)}"
            }
        }.getOrElse { "att failed: ${it.message}" }
}
