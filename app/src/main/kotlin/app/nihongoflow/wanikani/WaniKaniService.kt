package app.nihongoflow.wanikani

import android.content.Context
import app.nihongoflow.core.model.CardId
import app.nihongoflow.core.study.StudyService
import app.nihongoflow.core.wanikani.FileWaniKaniStore
import app.nihongoflow.core.wanikani.SyncResult
import app.nihongoflow.core.wanikani.WaniKaniApi
import app.nihongoflow.core.wanikani.WaniKaniDashboard
import app.nihongoflow.core.wanikani.WaniKaniException
import app.nihongoflow.core.wanikani.WaniKaniStore
import app.nihongoflow.core.wanikani.WaniKaniSync
import app.nihongoflow.core.wanikani.WkCache
import app.nihongoflow.core.wanikani.WkDashboard
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import java.io.File

/**
 * The WaniKani connection: token in the Keystore vault, data in an offline cache file.
 * Read only: it never submits reviews or lessons.
 */
class WaniKaniService(
    context: Context,
    private val study: StudyService,
    private val vault: TokenVault = TokenVault(context),
    private val store: WaniKaniStore = FileWaniKaniStore(File(context.filesDir, "wanikani/cache.json")),
    private val api: WaniKaniApi = WaniKaniApi(),
) {
    private val sync = WaniKaniSync(api, store)
    private val lock = Mutex()
    @Volatile private var cached: WkCache? = null

    val connected: Boolean get() = vault.read() != null

    /** Checks the token with WaniKani, then keeps it and does the first sync. */
    suspend fun connect(token: String): SyncResult = lock.withLock {
        val clean = token.trim()
        api.user(clean) // throws TokenRejected before anything is saved
        store.clear()
        vault.write(clean)
        sync.sync(clean).also { cached = null }
    }

    suspend fun syncNow(): SyncResult = lock.withLock {
        val token = vault.read() ?: throw WaniKaniException.TokenRejected()
        try {
            sync.sync(token).also { cached = null }
        } catch (e: WaniKaniException.TokenRejected) {
            throw e // kept connected so the learner sees why and can paste a new token
        }
    }

    /** Forgets the token and every cached WaniKani detail. Nihongo Flow cards are untouched. */
    suspend fun disconnect() = lock.withLock {
        vault.clear()
        store.clear()
        cached = null
    }

    private suspend fun cache(): WkCache = cached ?: store.load().also { cached = it }

    suspend fun dashboard(): WkDashboard = WaniKaniDashboard.build(cache(), study.allNotes(), Clock.System.now())

    /** "Also on WaniKani · Guru" for a review card, or null. */
    suspend fun statusFor(cardId: CardId): String? {
        if (!connected) return null
        val note = study.noteOfCard(cardId) ?: return null
        val match = WaniKaniDashboard.statusOf(note, cache()) ?: return null
        return "Also on WaniKani · ${match.group.label} · level ${match.subject.level}"
    }
}
