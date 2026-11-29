package app.nihongoflow.core.study

import app.nihongoflow.core.holiday.HolidayMode
import app.nihongoflow.core.holiday.HolidayPeriod
import app.nihongoflow.core.holiday.HolidayRules
import app.nihongoflow.core.holiday.HolidayStatus
import app.nihongoflow.core.model.CardId
import app.nihongoflow.core.model.MemoryState
import app.nihongoflow.core.model.Rating
import app.nihongoflow.core.model.ReviewRecord
import app.nihongoflow.core.model.StudyDayClock
import app.nihongoflow.core.scheduler.FsrsOptimizer
import app.nihongoflow.core.scheduler.FsrsScheduler
import app.nihongoflow.core.scheduler.OptimisationResult
import app.nihongoflow.core.scheduler.ParameterSafeguards
import app.nihongoflow.core.scheduler.TrainingReview
import app.nihongoflow.core.workload.DeferralLedger
import app.nihongoflow.core.workload.NewCardCandidate
import app.nihongoflow.core.workload.PaceEstimate
import app.nihongoflow.core.workload.ReviewCandidate
import app.nihongoflow.core.workload.SessionPlan
import app.nihongoflow.core.workload.SessionSize
import app.nihongoflow.core.workload.TodayProgress
import app.nihongoflow.core.workload.WorkloadManager
import app.nihongoflow.core.workload.WorkloadRequest
import kotlinx.datetime.Clock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** What the home screen needs. */
data class HomeState(
    val plan: SessionPlan,
    val holiday: HolidayStatus,
    val deckCount: Int,
    val cardCount: Int,
    val newWordPace: NewWordPace? = null,
)

/** What restarting a deck would affect. */
data class RestartCounts(
    val cards: Int,
    /** Cards answered at least once (and not already new again). */
    val started: Int,
    /** Started cards that keep being forgotten: forgotten twice or more after learning, or forgotten last time. */
    val struggling: Int,
)

/**
 * How recent new words are going, and how many new words today because of it.
 *
 * @property checked new words from the last two weeks that have had their first check on a later day.
 * @property remembered how many of those were remembered at that check.
 */
data class NewWordPace(val usual: Int, val today: Int, val checked: Int, val remembered: Int) {
    val slowed: Boolean get() = today < usual
    val share: Double get() = if (checked == 0) 1.0 else remembered.toDouble() / checked
}

sealed interface SaveNoteResult {
    data class Saved(val note: Note, val cardsCreated: Int) : SaveNoteResult

    /** Nothing saved: these existing notes look like the same item. Call again with allowDuplicate. */
    data class PossibleDuplicate(val existing: List<Note>) : SaveNoteResult

    data class Invalid(val reason: String) : SaveNoteResult
}

/**
 * The single entry point the UI uses for studying. It joins the memory scheduler, the
 * workload manager and Holiday Mode over the repositories, and keeps every rule in one
 * place so the UI holds no learning logic.
 */
class StudyService(
    private val collection: CollectionRepository,
    private val progress: ProgressRepository,
    private val clock: Clock = Clock.System,
    private val timeZone: () -> TimeZone = { TimeZone.currentSystemDefault() },
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {

    private suspend fun dayClock() = dayClock(progress.settings())

    private fun dayClock(settings: StudySettings) = StudyDayClock(timeZone(), settings.dayStartHour)

    private fun scheduler(settings: StudySettings) = FsrsScheduler(settings.scheduler())

    // ---- Planning and reviewing -------------------------------------------------------

    suspend fun home(size: SessionSize = SessionSize.SUGGESTED): HomeState {
        val decks = collection.decks()
        return HomeState(
            plan = plan(size),
            holiday = holidayStatus(),
            deckCount = decks.size,
            cardCount = decks.sumOf { collection.cardCount(it.id) },
            newWordPace = newWordPace(),
        )
    }

    /**
     * Today's session. With [deckId], only that deck's cards are planned; the daily new-card
     * limit still counts new cards from every deck, and the shared recovery state is left as is.
     */
    suspend fun plan(size: SessionSize = SessionSize.SUGGESTED, deckId: String? = null): SessionPlan {
        val settings = progress.settings()
        val now = clock.now()
        val day = dayClock(settings)
        val today = day.studyDayOf(now)
        val endOfToday = day.endOf(today)
        val templates = ReviewDirection.enabledTemplates(settings.enabledDirections)

        val due = progress.dueCards(before = endOfToday)
            .filter { it.card.template in templates && (deckId == null || it.card.deckId == deckId) }
            .map { ReviewCandidate(it.card.id, it.memory, it.deferral) }
        val newCards = progress.newCards(limit = settings.newCardsPerDay * 4 + 20, deckId = deckId)
            .filter { it.template in templates }
            .map { NewCardCandidate(it.id) }

        val todays = progress.reviewsSince(day.startOf(today))
        val lastReview = progress.lastReviewTime()
        val holidays = progress.holidays()
        val lastStudyDay = lastReview?.let { day.studyDayOf(it) }
        val forecast = progress.countDue(endOfToday, day.endOf(today.plus(7, DateTimeUnit.DAY))) / 7.0
        val pace = PaceEstimate.fromRecentReviews(
            progress.reviewsSince(now - 30.days).mapNotNull { it.durationMillis },
        )

        val paced = settings.copy(newCardsPerDay = newWordPace(settings).today)
        val manager = WorkloadManager(paced.workload(), scheduler(settings))
        val plan = manager.plan(
            WorkloadRequest(
                now = now,
                clock = day,
                dueCards = due,
                newCards = newCards,
                today = TodayProgress(
                    reviewsDone = todays.count { !it.stateBefore.isNew },
                    newCardsIntroduced = todays.filter { it.stateBefore.isNew }.map { it.cardId }.distinct().size,
                ),
                lastStudyDay = lastStudyDay,
                recovery = progress.recovery(),
                holiday = HolidayRules.statusOn(today, holidays),
                pace = pace,
                size = size,
                forecastDuePerDay = forecast,
                cameBackFromHoliday = HolidayRules.justEnded(holidays, today, lastStudyDay) != null,
            ),
        )
        if (deckId == null) progress.saveRecovery(plan.nextRecoveryState)
        return plan
    }

    /** Starts a session from [plan]: records fair-deferral bookkeeping and returns the queue. */
    suspend fun startSession(plan: SessionPlan): ReviewSession {
        progress.saveDeferrals(DeferralLedger.recordSessionStart(progress.deferrals(), plan))
        return ReviewSession(plan.queue)
    }

    suspend fun cardFace(cardId: CardId): CardFace? {
        val card = collection.card(cardId) ?: return null
        val note = collection.note(card.noteId) ?: return null
        return CardRenderer.face(note, card)
    }

    /** Due time for each answer, for the answer buttons. */
    suspend fun preview(cardId: CardId): Map<Rating, Instant> {
        val settings = progress.settings()
        val now = clock.now()
        val state = memoryOf(cardId, now)
        return scheduler(settings).preview(state, now)
    }

    /** Applies one real answer and records it. Returns the new memory state. */
    suspend fun answer(cardId: CardId, rating: Rating, durationMillis: Long?): MemoryState {
        val settings = progress.settings()
        val now = clock.now()
        val before = memoryOf(cardId, now)
        val after = scheduler(settings).review(before, rating, now)
        progress.recordReview(ReviewRecord(cardId, rating, now, durationMillis, before, after))
        return after
    }

    private suspend fun memoryOf(cardId: CardId, now: Instant): MemoryState =
        progress.memory(cardId) ?: MemoryState.new(collection.card(cardId)?.createdAt ?: now)

    // ---- Decks and notes ----------------------------------------------------------------

    suspend fun decks(): List<Deck> = collection.decks()
    suspend fun deck(id: String): Deck? = collection.deck(id)
    suspend fun notes(deckId: String): List<Note> = collection.notes(deckId)
    suspend fun note(id: String): Note? = collection.note(id)
    suspend fun allNotes(): List<Note> = collection.allNotes()
    suspend fun noteOfCard(cardId: CardId): Note? = collection.card(cardId)?.let { collection.note(it.noteId) }
    suspend fun cardCount(deckId: String): Int = collection.cardCount(deckId)

    suspend fun createDeck(name: String, description: String = "", source: ContentSource = ContentSource.USER): Deck {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "A deck needs a name" }
        val deck = Deck(newId(), clean, description.trim(), source = source, createdAt = clock.now())
        collection.saveDeck(deck)
        return deck
    }

    suspend fun renameDeck(id: String, name: String, description: String) {
        val deck = collection.deck(id) ?: return
        require(name.isNotBlank()) { "A deck needs a name" }
        collection.saveDeck(deck.copy(name = name.trim(), description = description.trim()))
    }

    suspend fun deleteDeck(id: String) = collection.deleteDeck(id)

    /**
     * Creates or updates a note. Editing keeps every existing card and its history; cards
     * an edit no longer needs are suspended, not deleted.
     */
    suspend fun saveNote(
        deckId: String,
        kind: NoteKind,
        fields: Map<String, String>,
        tags: Set<String> = emptySet(),
        existingId: String? = null,
        allowDuplicate: Boolean = false,
        source: ContentSource = ContentSource.USER,
    ): SaveNoteResult {
        val clean = fields.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }
        validate(kind, clean)?.let { return SaveNoteResult.Invalid(it) }
        val now = clock.now()
        val previous = existingId?.let { collection.note(it) }
        if (!allowDuplicate) {
            val dupes = findDuplicates(kind, clean).filter { it.id != existingId }
            if (dupes.isNotEmpty()) return SaveNoteResult.PossibleDuplicate(dupes)
        }
        val note = Note(
            id = previous?.id ?: newId(),
            deckId = deckId,
            kind = kind,
            fields = (previous?.fields.orEmpty().filterKeys { it !in knownFields } + clean),
            tags = tags.map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            source = previous?.source ?: source,
            createdAt = previous?.createdAt ?: now,
            updatedAt = now,
        )
        var position = collection.maxNewPosition()
        val existingCards = previous?.let { collection.cards(it.id) }.orEmpty()
        val listening = ReviewDirection.LISTENING in progress.settings().enabledDirections
        val r = CardGenerator.reconcile(note, existingCards, now, nextNewPosition = { ++position }, newId = newId, listening = listening)
        collection.saveNote(note, r.created, r.updated)
        return SaveNoteResult.Saved(note, r.created.size)
    }

    suspend fun deleteNote(id: String) = collection.deleteNote(id)

    /** Notes of the same kind that are the same item: same written form and reading, or same text. */
    suspend fun findDuplicates(kind: NoteKind, fields: Map<String, String>): List<Note> {
        val key = duplicateKey(kind, fields) ?: return emptyList()
        return collection.allNotes().filter { it.kind == kind && duplicateKey(it.kind, it.fields) == key }
    }

    private fun duplicateKey(kind: NoteKind, f: Map<String, String>): String? = NoteRules.duplicateKey(kind, f)

    private fun validate(kind: NoteKind, f: Map<String, String>): String? = NoteRules.problem(kind, f)

    private val knownFields = setOf(
        Fields.WORD, Fields.READING, Fields.MEANING, Fields.SENTENCE, Fields.SENTENCE_READING, Fields.SENTENCE_MEANING,
        Fields.PITCH, Fields.JLPT, Fields.KANJI, Fields.ONYOMI, Fields.KUNYOMI, Fields.PATTERN, Fields.EXPLANATION,
        Fields.EXAMPLE, Fields.EXAMPLE_MEANING, Fields.FRONT, Fields.BACK, Fields.TEXT, Fields.EXTRA, Fields.NOTES,
    )

    // ---- Holiday Mode -------------------------------------------------------------------

    suspend fun holidayStatus(): HolidayStatus {
        val today = dayClock().studyDayOf(clock.now())
        return HolidayRules.statusOn(today, progress.holidays())
    }

    suspend fun today(): LocalDate = dayClock().studyDayOf(clock.now())

    /** Starts or schedules a holiday. Fails if it overlaps another one. */
    suspend fun scheduleHoliday(mode: HolidayMode, startsOn: LocalDate, endsOn: LocalDate?): Result<HolidayPeriod> {
        val period = runCatching {
            HolidayPeriod(newId(), mode, startsOn, if (mode == HolidayMode.INDEFINITE_PAUSE) null else endsOn)
        }.getOrElse { return Result.failure(it) }
        return HolidayRules.schedule(progress.holidays(), period).map {
            progress.saveHolidays(it)
            period
        }
    }

    /** Changes the mode or end date of the holiday in progress. */
    suspend fun changeActiveHoliday(mode: HolidayMode, endsOn: LocalDate?): Result<HolidayPeriod> {
        val active = holidayStatus() as? HolidayStatus.Active
            ?: return Result.failure(IllegalStateException("No holiday is active"))
        val changed = runCatching {
            active.period.copy(mode = mode, endsOn = if (mode == HolidayMode.INDEFINITE_PAUSE) null else endsOn)
        }.getOrElse { return Result.failure(it) }
        return HolidayRules.schedule(progress.holidays(), changed).map {
            progress.saveHolidays(it)
            changed
        }
    }

    suspend fun endHolidayNow() {
        progress.saveHolidays(HolidayRules.endNow(progress.holidays(), today()))
    }

    suspend fun cancelHoliday(id: String) {
        progress.saveHolidays(HolidayRules.cancelUpcoming(progress.holidays(), id, today()))
    }

    // ---- Settings and statistics --------------------------------------------------------

    suspend fun settings(): StudySettings = progress.settings()

    suspend fun saveSettings(settings: StudySettings) {
        settings.workload() // validates
        settings.scheduler()
        val before = progress.settings()
        progress.saveSettings(settings)
        if (ReviewDirection.LISTENING in settings.enabledDirections && ReviewDirection.LISTENING !in before.enabledDirections) {
            addMissingCards()
        }
    }

    /**
     * Gives every note the cards it should have now (such as listening cards for words with
     * audio). Existing cards, their memory and history are untouched. Returns how many were added.
     */
    suspend fun addMissingCards(): Int {
        val now = clock.now()
        var position = collection.maxNewPosition()
        var added = 0
        for (note in collection.allNotes()) {
            val existing = collection.cards(note.id)
            val r = CardGenerator.reconcile(note, existing, now, nextNewPosition = { ++position }, newId = newId, listening = true)
            if (r.created.isNotEmpty() || r.updated.isNotEmpty()) {
                collection.saveNote(note, r.created, r.updated)
                added += r.created.size
            }
        }
        return added
    }

    /** Whether the card has never been answered (or was started again). */
    suspend fun isNew(cardId: CardId): Boolean = progress.memory(cardId)?.isNew ?: true

    // ---- New-word pace --------------------------------------------------------------------

    /**
     * Looks at new words first answered in the last 14 days and, for those that have had
     * their first check on a later day, how many were remembered. With at least
     * [PACE_MIN_CHECKED] of them: 80% or more keeps the usual number of new words, 65% to 80%
     * gives 60% of it, below 65% gives 40% (always at least one). The memory schedule is
     * never touched; this only decides how many new words to start.
     */
    suspend fun newWordPace(settings: StudySettings? = null): NewWordPace {
        val s = settings ?: progress.settings()
        val usual = s.newCardsPerDay
        val now = clock.now()
        val rows = progress.reviewsSince(now - 30.days).groupBy { it.cardId }
        var checked = 0
        var remembered = 0
        for (history in rows.values) {
            val sorted = history.sortedBy { it.reviewedAt }
            val start = sorted.indexOfLast { it.stateBefore.isNew }
            if (start < 0 || sorted[start].reviewedAt < now - 14.days) continue
            val firstDay = sorted[start].reviewedAt
            val check = sorted.drop(start + 1).firstOrNull { it.reviewedAt - firstDay >= 12.hours } ?: continue
            checked++
            if (check.rating != Rating.AGAIN) remembered++
        }
        val pace = NewWordPace(usual, usual, checked, remembered)
        if (!s.slowNewWords || usual <= 1 || checked < PACE_MIN_CHECKED) return pace
        val today = when {
            pace.share >= 0.80 -> usual
            pace.share >= 0.65 -> kotlin.math.ceil(usual * 0.6).toInt()
            else -> kotlin.math.ceil(usual * 0.4).toInt()
        }.coerceIn(1, usual)
        return pace.copy(today = today)
    }

    // ---- Starting a deck again ------------------------------------------------------------

    private suspend fun restartable(deckId: String): Pair<List<CardId>, List<CardId>> {
        val ids = collection.notes(deckId).flatMap { collection.cards(it.id) }.map { it.id }
        val memory = progress.allMemory()
        val started = ids.filter { memory[it]?.isNew == false }
        val history = progress.reviewsSince(Instant.DISTANT_PAST).groupBy { it.cardId }
        val struggling = started.filter { id ->
            val rows = history[id].orEmpty().sortedBy { it.reviewedAt }
            val sinceReset = rows.drop(rows.indexOfLast { it.stateBefore.isNew }.coerceAtLeast(0))
            val lapses = sinceReset.count { it.rating == Rating.AGAIN && it.stateBefore.phase == app.nihongoflow.core.model.MemoryPhase.REVIEW }
            lapses >= 2 || sinceReset.lastOrNull()?.rating == Rating.AGAIN
        }
        return started to struggling
    }

    suspend fun restartCounts(deckId: String): RestartCounts {
        val (started, struggling) = restartable(deckId)
        return RestartCounts(collection.notes(deckId).sumOf { collection.cards(it.id).size }, started.size, struggling.size)
    }

    /**
     * Makes a deck's cards new again, all started ones or only those that keep being
     * forgotten. History is kept; the cards come back through the normal new-word limit.
     * Returns how many cards were restarted.
     */
    suspend fun restartDeck(deckId: String, onlyStruggling: Boolean): Int {
        val (started, struggling) = restartable(deckId)
        val ids = if (onlyStruggling) struggling else started
        progress.resetToNew(ids)
        return ids.size
    }

    // ---- Fitting FSRS to the learner -----------------------------------------------------

    /** Every real answer, one list per card; a card reset to new starts a new list. */
    private suspend fun trainingHistories(): List<List<TrainingReview>> =
        progress.reviewsSince(Instant.DISTANT_PAST).groupBy { it.cardId }.values.flatMap { rows ->
            val out = mutableListOf<MutableList<TrainingReview>>()
            for (r in rows.sortedBy { it.reviewedAt }) {
                if (r.stateBefore.isNew || out.isEmpty()) out += mutableListOf<TrainingReview>()
                out.last() += TrainingReview(r.rating, r.reviewedAt)
            }
            out
        }

    /** How many real answers there are, and how many fitting needs. */
    suspend fun fittingReadiness(): Pair<Int, Int> =
        progress.reviewsSince(Instant.DISTANT_PAST).size to ParameterSafeguards.MIN_REVIEWS_FOR_OPTIMISATION

    /**
     * Fits FSRS's parameters to the learner's own answers. Nothing is saved: the learner sees
     * how the fit compares with what's in use and chooses with [useFittedParameters].
     */
    suspend fun fitParameters(onProgress: (Double) -> Unit = {}): OptimisationResult =
        FsrsOptimizer.optimise(trainingHistories(), progress.settings().fsrsParameters, onProgress = onProgress)

    /**
     * Uses [result]'s parameters from the next answer on. Existing memory states and history
     * are left exactly as they are; each card moves to the new parameters as it's reviewed.
     */
    suspend fun useFittedParameters(result: OptimisationResult) {
        ParameterSafeguards.requireValid(result.parameters)
        progress.saveSettings(
            progress.settings().copy(fsrsParameters = result.parameters, fsrsFittedAt = clock.now(), fsrsFittedFrom = result.reviewsUsed),
        )
    }

    suspend fun useDefaultParameters() {
        progress.saveSettings(progress.settings().copy(fsrsParameters = null, fsrsFittedAt = null, fsrsFittedFrom = 0))
    }

    /** Read-only data check; see [IntegrityCheck]. */
    suspend fun checkData(): IntegrityReport = IntegrityCheck.run(collection, progress)

    suspend fun stats(): ProgressStats {
        val settings = progress.settings()
        val now = clock.now()
        return Statistics.compute(
            now = now,
            notes = collection.allNotes(),
            cards = collection.allCards(),
            memory = progress.allMemory(),
            reviews = progress.reviewsSince(Instant.DISTANT_PAST),
            scheduler = scheduler(settings),
            dayClock = dayClock(settings),
            today = plan(),
        )
    }
}

/** Fewer checked new words than this and the pace stays as set. */
const val PACE_MIN_CHECKED = 10
