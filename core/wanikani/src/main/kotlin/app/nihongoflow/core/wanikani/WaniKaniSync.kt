package app.nihongoflow.core.wanikani

import app.nihongoflow.core.study.Fields
import app.nihongoflow.core.study.JapaneseText
import app.nihongoflow.core.study.Note
import app.nihongoflow.core.study.NoteKind
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File

/** Everything kept offline from the last sync. */
data class WkCache(
    val user: WkUser?,
    val subjects: Map<Long, WkSubject>,
    val assignments: Map<Long, WkAssignment>,
    /** When the last successful sync started; the next one asks only for changes since. */
    val syncedAt: Instant?,
) {
    companion object {
        val EMPTY = WkCache(null, emptyMap(), emptyMap(), null)
    }
}

interface WaniKaniStore {
    suspend fun load(): WkCache
    suspend fun save(cache: WkCache)
    suspend fun clear()
}

class InMemoryWaniKaniStore : WaniKaniStore {
    var cache = WkCache.EMPTY
    override suspend fun load() = cache
    override suspend fun save(cache: WkCache) { this.cache = cache }
    override suspend fun clear() { cache = WkCache.EMPTY }
}

/** The offline cache as one JSON file, written to a temporary file first so a crash can't half-write it. */
class FileWaniKaniStore(private val file: File) : WaniKaniStore {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun load(): WkCache = runCatching { if (file.isFile) decode(json.parseToJsonElement(file.readText()).jsonObject) else null }
        .getOrNull() ?: WkCache.EMPTY

    override suspend fun save(cache: WkCache) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(encode(cache).toString())
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    override suspend fun clear() { file.delete() }

    private fun encode(c: WkCache) = JsonObject(
        buildMap {
            c.user?.let { put("user", JsonObject(mapOf("username" to JsonPrimitive(it.username), "level" to JsonPrimitive(it.level), "max" to JsonPrimitive(it.maxLevelGranted)))) }
            c.syncedAt?.let { put("syncedAt", JsonPrimitive(it.toString())) }
            put("subjects", JsonArray(c.subjects.values.map { s ->
                JsonObject(mapOf(
                    "id" to JsonPrimitive(s.id), "type" to JsonPrimitive(s.type.apiName), "level" to JsonPrimitive(s.level),
                    "chars" to JsonPrimitive(s.characters),
                    "meanings" to JsonArray(s.meanings.map(::JsonPrimitive)), "readings" to JsonArray(s.readings.map(::JsonPrimitive)),
                ))
            }))
            put("assignments", JsonArray(c.assignments.values.map { a ->
                JsonObject(mapOf(
                    "id" to JsonPrimitive(a.id), "subject" to JsonPrimitive(a.subjectId), "stage" to JsonPrimitive(a.srsStage),
                    "available" to JsonPrimitive(a.availableAt?.toString()), "started" to JsonPrimitive(a.startedAt?.toString()),
                    "burned" to JsonPrimitive(a.burnedAt?.toString()), "hidden" to JsonPrimitive(a.hidden),
                ))
            }))
        },
    )

    private fun decode(o: JsonObject): WkCache {
        fun t(e: JsonObject, k: String) = e[k]?.jsonPrimitive?.contentOrNull?.let { Instant.parse(it) }
        val user = o["user"]?.jsonObject?.let { WkUser(it["username"]!!.jsonPrimitive.content, it["level"]!!.jsonPrimitive.int, it["max"]!!.jsonPrimitive.int) }
        val subjects = o["subjects"]?.jsonArray.orEmpty().map { it.jsonObject }.mapNotNull { s ->
            WkSubject(
                id = s["id"]!!.jsonPrimitive.long,
                type = SubjectType.of(s["type"]!!.jsonPrimitive.content) ?: return@mapNotNull null,
                level = s["level"]!!.jsonPrimitive.int,
                characters = s["chars"]?.jsonPrimitive?.contentOrNull,
                meanings = s["meanings"]!!.jsonArray.map { it.jsonPrimitive.content },
                readings = s["readings"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
        }
        val assignments = o["assignments"]?.jsonArray.orEmpty().map { it.jsonObject }.map { a ->
            WkAssignment(
                id = a["id"]!!.jsonPrimitive.long, subjectId = a["subject"]!!.jsonPrimitive.long, srsStage = a["stage"]!!.jsonPrimitive.int,
                availableAt = t(a, "available"), startedAt = t(a, "started"), burnedAt = t(a, "burned"),
                hidden = a["hidden"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }
        return WkCache(user, subjects.associateBy { it.id }, assignments.associateBy { it.id }, t(o, "syncedAt"))
    }
}

private fun JsonArray?.orEmpty() = this ?: JsonArray(emptyList())

data class SyncResult(val subjectsChanged: Int, val assignmentsChanged: Int, val full: Boolean)

/**
 * Downloads WaniKani data into the offline cache. The first sync takes everything; later
 * ones only what changed since the last one began. Only GET requests are ever made.
 */
class WaniKaniSync(
    private val api: WaniKaniApi,
    private val store: WaniKaniStore,
    private val clock: Clock = Clock.System,
) {
    suspend fun sync(token: String): SyncResult {
        val before = store.load()
        val startedAt = clock.now()
        val since = before.syncedAt
        val user = api.user(token)
        val subjects = api.subjects(token, since)
        val assignments = api.assignments(token, since)
        store.save(
            WkCache(
                user = user,
                subjects = before.subjects + subjects.associateBy { it.id },
                assignments = before.assignments + assignments.associateBy { it.id },
                syncedAt = startedAt,
            ),
        )
        return SyncResult(subjects.size, assignments.size, full = since == null)
    }
}

/** A Nihongo Flow note that WaniKani also teaches. */
data class Overlap(val note: Note, val subject: WkSubject, val group: SrsGroup)

data class WkDashboard(
    val user: WkUser?,
    val syncedAt: Instant?,
    val byGroup: Map<SrsGroup, Int>,
    val reviewsAvailableNow: Int,
    val nextReviewAt: Instant?,
    val reviewsNext24h: Int,
    val overlaps: List<Overlap>,
)

object WaniKaniDashboard {

    fun build(cache: WkCache, notes: List<Note>, now: Instant): WkDashboard {
        val active = cache.assignments.values.filter { !it.hidden }
        val started = active.filter { it.startedAt != null && it.burnedAt == null }
        val due = started.filter { a -> a.availableAt?.let { it <= now } == true }
        val upcoming = started.mapNotNull { it.availableAt }.filter { it > now }
        return WkDashboard(
            user = cache.user,
            syncedAt = cache.syncedAt,
            byGroup = active.groupingBy { it.group }.eachCount(),
            reviewsAvailableNow = due.size,
            nextReviewAt = upcoming.minOrNull(),
            reviewsNext24h = upcoming.count { it <= now + kotlin.time.Duration.parse("24h") },
            overlaps = overlaps(cache, notes),
        )
    }

    /**
     * Notes that match a WaniKani subject: vocabulary by the written word, kanji by the
     * character. Only subjects the learner has started count, since those are the ones
     * WaniKani is teaching them.
     */
    fun overlaps(cache: WkCache, notes: List<Note>): List<Overlap> {
        val progress = cache.assignments.values.filter { !it.hidden && it.startedAt != null }.associateBy { it.subjectId }
        val vocab = mutableMapOf<String, WkSubject>()
        val kanji = mutableMapOf<String, WkSubject>()
        for (s in cache.subjects.values) {
            if (s.id !in progress) continue
            val chars = s.characters?.let(::key) ?: continue
            when (s.type) {
                SubjectType.VOCABULARY, SubjectType.KANA_VOCABULARY -> vocab[chars] = s
                SubjectType.KANJI -> kanji[chars] = s
                SubjectType.RADICAL -> Unit
            }
        }
        return notes.mapNotNull { n ->
            val subject = when (n.kind) {
                NoteKind.VOCABULARY -> vocab[key(n.field(Fields.WORD))]
                NoteKind.KANJI -> kanji[key(n.field(Fields.KANJI))]
                else -> null
            } ?: return@mapNotNull null
            Overlap(n, subject, progress.getValue(subject.id).group)
        }
    }

    /** Where a word stands on WaniKani, for showing on its card. */
    fun statusOf(note: Note, cache: WkCache): Overlap? = overlaps(cache, listOf(note)).firstOrNull()

    private fun key(text: String) = JapaneseText.normalizeReading(text.trim())
}
