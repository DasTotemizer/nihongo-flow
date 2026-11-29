package app.nihongoflow.core.wanikani

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class HttpResponse(val code: Int, val headers: Map<String, String>, val body: String)

/** One GET request. Swapped for a fake in tests. Header names are compared ignoring case. */
fun interface WaniKaniHttp {
    suspend fun get(url: String, headers: Map<String, String>): HttpResponse
}

/** Plain HttpURLConnection, available on Android and the JVM alike. */
object UrlConnectionHttp : WaniKaniHttp {
    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            val h = c.headerFields.filterKeys { it != null }.mapValues { it.value.firstOrNull().orEmpty() }
            HttpResponse(code, h, body)
        } finally {
            c.disconnect()
        }
    }
}

/**
 * WaniKani API v2, read only: the user, subjects and assignments. Follows pagination,
 * waits out rate limits (a few times at most), and turns failures into [WaniKaniException].
 */
class WaniKaniApi(
    private val http: WaniKaniHttp = UrlConnectionHttp,
    private val base: String = "https://api.wanikani.com/v2",
    private val clock: Clock = Clock.System,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun user(token: String): WkUser {
        val data = get("$base/user", token).obj("data")
        return WkUser(
            username = data.str("username").orEmpty(),
            level = data.int("level") ?: 1,
            maxLevelGranted = data["subscription"]?.jsonObject?.int("max_level_granted") ?: 3,
        )
    }

    suspend fun subjects(token: String, updatedAfter: Instant? = null): List<WkSubject> =
        collection("$base/subjects", token, updatedAfter) { id, data, type -> subject(id, data, type) }

    suspend fun assignments(token: String, updatedAfter: Instant? = null): List<WkAssignment> =
        collection("$base/assignments", token, updatedAfter) { id, data, _ ->
            WkAssignment(
                id = id,
                subjectId = data.long("subject_id") ?: return@collection null,
                srsStage = data.int("srs_stage") ?: 0,
                availableAt = data.time("available_at"),
                startedAt = data.time("started_at"),
                burnedAt = data.time("burned_at"),
                hidden = data["hidden"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }

    private fun subject(id: Long, data: JsonObject, objectType: String): WkSubject? {
        val type = SubjectType.of(objectType) ?: return null
        fun list(key: String, field: String) = data[key]?.jsonArray.orEmpty()
            .map { it.jsonObject }
            .filter { it["accepted_answer"]?.jsonPrimitive?.booleanOrNull != false }
            .sortedByDescending { it["primary"]?.jsonPrimitive?.booleanOrNull == true }
            .mapNotNull { it.str(field) }
        return WkSubject(
            id = id,
            type = type,
            level = data.int("level") ?: 0,
            characters = data.str("characters"),
            meanings = list("meanings", "meaning"),
            readings = list("readings", "reading"),
        )
    }

    private suspend fun <T> collection(
        url: String,
        token: String,
        updatedAfter: Instant?,
        parse: (Long, JsonObject, String) -> T?,
    ): List<T> {
        val out = mutableListOf<T>()
        var next: String? = if (updatedAfter == null) url else "$url?updated_after=${URLEncoder.encode(updatedAfter.toString(), "UTF-8")}"
        var pages = 0
        while (next != null) {
            val page = get(next, token)
            page["data"]?.jsonArray.orEmpty().forEach { item ->
                val o = item.jsonObject
                val id = o.long("id") ?: return@forEach
                parse(id, o.obj("data"), o.str("object").orEmpty())?.let(out::add)
            }
            next = page["pages"]?.jsonObject?.str("next_url")
            if (++pages > 500) throw WaniKaniException.BadResponse(IllegalStateException("too many pages"))
        }
        return out
    }

    private suspend fun get(url: String, token: String): JsonObject {
        var attempt = 0
        while (true) {
            val response = try {
                http.get(url, mapOf("Authorization" to "Bearer $token", "Wanikani-Revision" to "20170710"))
            } catch (e: IOException) {
                throw WaniKaniException.Offline(e)
            }
            when (response.code) {
                in 200..299 -> return try {
                    json.parseToJsonElement(response.body).jsonObject
                } catch (e: Exception) {
                    throw WaniKaniException.BadResponse(e)
                }
                401, 403 -> throw WaniKaniException.TokenRejected()
                429 -> {
                    if (++attempt > 3) throw WaniKaniException.RateLimited()
                    sleep(waitMillis(response.headers))
                }
                else -> throw WaniKaniException.Server(response.code)
            }
        }
    }

    /** WaniKani sends the reset time as epoch seconds; wait until then, within reason. */
    private fun waitMillis(headers: Map<String, String>): Long {
        val h = headers.mapKeys { it.key.lowercase() }
        h["ratelimit-reset"]?.toLongOrNull()?.let { reset ->
            return ((reset * 1000 - clock.now().toEpochMilliseconds()) + 500).coerceIn(1_000, 65_000)
        }
        h["retry-after"]?.toLongOrNull()?.let { return (it * 1000).coerceIn(1_000, 65_000) }
        return 60_000
    }
}

private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
private fun JsonObject.obj(key: String): JsonObject = (this[key] as? JsonObject) ?: JsonObject(emptyMap())
private fun JsonObject.str(key: String): String? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
private fun JsonObject.int(key: String): Int? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull
private fun JsonObject.long(key: String): Long? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.longOrNull
private fun JsonObject.time(key: String): Instant? = str(key)?.let { runCatching { Instant.parse(it) }.getOrNull() }
