package app.nihongoflow.core.wanikani

import app.nihongoflow.core.study.Fields
import app.nihongoflow.core.study.Note
import app.nihongoflow.core.study.NoteKind
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaniKaniTest {

    @TempDir
    lateinit var tmp: File

    private val now = Instant.parse("2026-11-28T12:00:00Z")
    private val clock = object : Clock { override fun now() = now }
    private val base = "https://wk.test/v2"

    /** A fake WaniKani: answers by URL, records every request. */
    private class FakeWk(val token: String = "good") : WaniKaniHttp {
        val requests = mutableListOf<String>()
        val methods = mutableListOf<String>()
        val pages = mutableMapOf<String, String>()
        var rateLimitOnce = mutableSetOf<String>()
        var offline = false
        override suspend fun get(url: String, headers: Map<String, String>): HttpResponse {
            requests += url
            methods += "GET"
            if (offline) throw IOException("no network")
            if (headers["Authorization"] != "Bearer $token") return HttpResponse(401, emptyMap(), """{"error":"Unauthorized"}""")
            if (rateLimitOnce.remove(url)) return HttpResponse(429, mapOf("RateLimit-Reset" to "0"), "")
            val key = pages.keys.firstOrNull { url == it } ?: pages.keys.firstOrNull { url.startsWith(it) && '?' in url.removePrefix(it).take(1) }
            return HttpResponse(200, emptyMap(), pages[key ?: return HttpResponse(404, emptyMap(), "")]!!)
        }
    }

    private fun subjectJson(id: Long, type: String, chars: String, meaning: String, reading: String?) = """
        {"id":$id,"object":"$type","data":{"level":1,"characters":"$chars",
          "meanings":[{"meaning":"$meaning","primary":true,"accepted_answer":true}],
          "readings":[${reading?.let { """{"reading":"$it","primary":true,"accepted_answer":true}""" } ?: ""}]}}
    """.trimIndent()

    private fun assignmentJson(id: Long, subject: Long, stage: Int, available: String?) = """
        {"id":$id,"object":"assignment","data":{"subject_id":$subject,"srs_stage":$stage,
          "available_at":${available?.let { "\"$it\"" } ?: "null"},"started_at":"2026-11-01T00:00:00Z","burned_at":null,"hidden":false}}
    """.trimIndent()

    private fun fake() = FakeWk().apply {
        pages["$base/user"] = """{"data":{"username":"lee","level":3,"subscription":{"max_level_granted":3}}}"""
        // Two pages of subjects, to exercise pagination.
        pages["$base/subjects"] = """{"pages":{"next_url":"$base/subjects?page_after_id=2"},"data":[
            ${subjectJson(1, "kanji", "食", "eat", "しょく")},${subjectJson(2, "vocabulary", "食べる", "to eat", "たべる")}]}"""
        pages["$base/subjects?page_after_id=2"] = """{"pages":{"next_url":null},"data":[${subjectJson(3, "vocabulary", "飲む", "to drink", "のむ")}]}"""
        pages["$base/assignments"] = """{"pages":{"next_url":null},"data":[
            ${assignmentJson(10, 2, 5, "2026-11-28T10:00:00Z")},${assignmentJson(11, 1, 2, "2026-11-28T20:00:00Z")}]}"""
    }

    private fun note(word: String) = Note("n-$word", "d", NoteKind.VOCABULARY, mapOf(Fields.WORD to word, Fields.MEANING to "x"), createdAt = now, updatedAt = now)

    @Test
    fun `a valid token syncs every page into the offline cache, read only`() = runTest {
        val wk = fake()
        val store = InMemoryWaniKaniStore()
        val result = WaniKaniSync(WaniKaniApi(wk, base, clock) { }, store, clock).sync("good")
        assertTrue(result.full)
        assertEquals(3, store.cache.subjects.size)
        assertEquals(2, store.cache.assignments.size)
        assertEquals("lee", store.cache.user?.username)
        assertEquals(listOf("to eat"), store.cache.subjects.getValue(2).meanings)
        assertTrue(wk.methods.all { it == "GET" })
    }

    @Test
    fun `an invalid or revoked token is reported, not retried`() = runTest {
        val wk = fake()
        assertFailsWith<WaniKaniException.TokenRejected> { WaniKaniApi(wk, base, clock) { }.user("wrong") }
        assertEquals(1, wk.requests.size)
    }

    @Test
    fun `a rate limit is waited out`() = runTest {
        val wk = fake().apply { rateLimitOnce += "$base/user" }
        var waited = 0L
        val user = WaniKaniApi(wk, base, clock) { waited += it }.user("good")
        assertEquals("lee", user.username)
        assertTrue(waited >= 1_000)
    }

    @Test
    fun `later syncs only ask for changes and keep what was cached`() = runTest {
        val wk = fake()
        val store = InMemoryWaniKaniStore()
        val sync = WaniKaniSync(WaniKaniApi(wk, base, clock) { }, store, clock)
        sync.sync("good")
        wk.requests.clear()
        wk.pages["$base/subjects"] = """{"pages":{"next_url":null},"data":[]}"""
        wk.pages["$base/assignments"] = """{"pages":{"next_url":null},"data":[${assignmentJson(11, 1, 5, null)}]}"""
        val again = sync.sync("good")
        assertTrue(!again.full)
        assertTrue(wk.requests.filter { "subjects" in it || "assignments" in it }.all { "updated_after=" in it })
        assertEquals(3, store.cache.subjects.size)
        assertEquals(5, store.cache.assignments.getValue(11).srsStage)
    }

    @Test
    fun `offline is reported and the cache is untouched`() = runTest {
        val store = InMemoryWaniKaniStore()
        val sync = WaniKaniSync(WaniKaniApi(fake(), base, clock) { }, store, clock)
        sync.sync("good")
        val before = store.cache
        val offline = fake().apply { offline = true }
        assertFailsWith<WaniKaniException.Offline> { WaniKaniSync(WaniKaniApi(offline, base, clock) { }, store, clock).sync("good") }
        assertEquals(before, store.cache)
    }

    @Test
    fun `dashboard counts stages and finds words you study in both places`() = runTest {
        val store = InMemoryWaniKaniStore()
        WaniKaniSync(WaniKaniApi(fake(), base, clock) { }, store, clock).sync("good")
        val d = WaniKaniDashboard.build(store.cache, listOf(note("食べる"), note("飲む"), note("猫")), now)
        assertEquals(1, d.byGroup[SrsGroup.GURU])
        assertEquals(1, d.byGroup[SrsGroup.APPRENTICE])
        assertEquals(1, d.reviewsAvailableNow)
        assertEquals(Instant.parse("2026-11-28T20:00:00Z"), d.nextReviewAt)
        // 飲む is a WaniKani subject but not started, so it isn't an overlap yet.
        assertEquals(listOf("食べる"), d.overlaps.map { it.note.field(Fields.WORD) })
        assertEquals(SrsGroup.GURU, d.overlaps.single().group)
    }

    @Test
    fun `the cache survives a restart and disconnecting clears it`() = runTest {
        val file = File(tmp, "wk/cache.json")
        val store = FileWaniKaniStore(file)
        WaniKaniSync(WaniKaniApi(fake(), base, clock) { }, store, clock).sync("good")
        val reopened = FileWaniKaniStore(file).load()
        assertEquals(store.load(), reopened)
        assertEquals(3, reopened.subjects.size)
        store.clear()
        assertNull(FileWaniKaniStore(file).load().user)
    }
}
