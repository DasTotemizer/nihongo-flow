package app.nihongoflow.core.study

import app.nihongoflow.core.holiday.HolidayMode
import app.nihongoflow.core.holiday.HolidayStatus
import app.nihongoflow.core.model.MemoryPhase
import app.nihongoflow.core.model.Rating
import app.nihongoflow.core.workload.CardKind
import app.nihongoflow.core.workload.PlanMode
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class StudyServiceTest {

    private class TestClock(var now: Instant) : Clock {
        override fun now() = now
        fun advance(d: Duration) { now += d }
    }

    private val clock = TestClock(Instant.parse("2026-05-04T18:00:00Z"))
    private val store = InMemoryStore()
    private var ids = 0
    private val service = StudyService(store, store, clock, { TimeZone.UTC }, { "id-${++ids}" })

    private suspend fun vocab(deckId: String, word: String, reading: String, meaning: String, allowDuplicate: Boolean = false) =
        service.saveNote(
            deckId, NoteKind.VOCABULARY,
            mapOf(Fields.WORD to word, Fields.READING to reading, Fields.MEANING to meaning),
            allowDuplicate = allowDuplicate,
        )

    @Test
    fun `vocabulary note makes recognition and production cards`() = runTest {
        val deck = service.createDeck("Words")
        val saved = assertIs<SaveNoteResult.Saved>(vocab(deck.id, "食べる", "たべる", "to eat"))
        assertEquals(2, saved.cardsCreated)
        val cards = store.cards(saved.note.id)
        assertEquals(setOf(CardTemplate.RECOGNITION, CardTemplate.PRODUCTION), cards.map { it.template }.toSet())
    }

    @Test
    fun `duplicates are detected by word and reading, not by shared kanji`() = runTest {
        val deck = service.createDeck("Words")
        vocab(deck.id, "食べる", "たべる", "to eat")
        // Same word, reading typed in katakana and with full-width spacing: same item.
        assertIs<SaveNoteResult.PossibleDuplicate>(vocab(deck.id, "食べる ", "タベル", "eat"))
        // Shares 食 but is a different word.
        assertIs<SaveNoteResult.Saved>(vocab(deck.id, "食事", "しょくじ", "meal"))
        // Learner can still save on purpose.
        assertIs<SaveNoteResult.Saved>(vocab(deck.id, "食べる", "たべる", "to eat", allowDuplicate = true))
    }

    @Test
    fun `editing a note keeps its cards and review history`() = runTest {
        val deck = service.createDeck("Words")
        val note = assertIs<SaveNoteResult.Saved>(vocab(deck.id, "水", "みず", "water")).note
        val card = store.cards(note.id).first { it.template == CardTemplate.RECOGNITION }
        service.answer(card.id, Rating.GOOD, 3000)
        val before = store.memory(card.id)

        val edited = service.saveNote(
            deck.id, NoteKind.VOCABULARY,
            mapOf(Fields.WORD to "水", Fields.READING to "みず", Fields.MEANING to "water (cold)"),
            existingId = note.id,
        )
        assertIs<SaveNoteResult.Saved>(edited)
        assertEquals(0, edited.cardsCreated)
        assertEquals(before, store.memory(card.id))
        assertEquals(1, store.reviewsFor(card.id).size)
        assertEquals("water (cold)", store.note(note.id)!!.field(Fields.MEANING))
    }

    @Test
    fun `removing a cloze suspends its card instead of deleting history`() = runTest {
        val deck = service.createDeck("Sentences")
        val note = assertIs<SaveNoteResult.Saved>(
            service.saveNote(deck.id, NoteKind.CLOZE, mapOf(Fields.TEXT to "{{c1::駅}}まで{{c2::歩きます}}。")),
        ).note
        val c2 = store.cards(note.id).single { it.clozeNumber == 2 }
        service.answer(c2.id, Rating.GOOD, 2000)

        service.saveNote(deck.id, NoteKind.CLOZE, mapOf(Fields.TEXT to "{{c1::駅}}まで歩きます。"), existingId = note.id)
        val after = store.cards(note.id).single { it.clozeNumber == 2 }
        assertTrue(after.suspended)
        assertEquals(1, store.reviewsFor(c2.id).size)

        service.saveNote(deck.id, NoteKind.CLOZE, mapOf(Fields.TEXT to "{{c1::駅}}まで{{c2::歩きます}}。"), existingId = note.id)
        val restored = store.cards(note.id).single { it.clozeNumber == 2 }
        assertEquals(c2.id, restored.id)
        assertTrue(!restored.suspended)
    }

    @Test
    fun `invalid notes are explained, not saved`() = runTest {
        val deck = service.createDeck("Words")
        assertIs<SaveNoteResult.Invalid>(service.saveNote(deck.id, NoteKind.VOCABULARY, mapOf(Fields.WORD to "水")))
        assertIs<SaveNoteResult.Invalid>(service.saveNote(deck.id, NoteKind.CLOZE, mapOf(Fields.TEXT to "no cloze here")))
        assertTrue(store.allNotes().isEmpty())
    }

    @Test
    fun `a full study session works end to end`() = runTest {
        val deck = StarterDeck.install(service)
        assertEquals(StarterDeck.noteCount, store.notes(deck.id).size)
        // Installing twice does not duplicate.
        StarterDeck.install(service)
        assertEquals(1, store.decks().size)

        val plan = service.plan()
        assertEquals(PlanMode.NORMAL, plan.mode)
        assertEquals(5, plan.newCount) // default new cards per day
        val session = service.startSession(plan)

        var shown = 0
        while (true) {
            val id = session.next(clock.now) ?: break
            assertNotNull(service.cardFace(id))
            val preview = service.preview(id)
            assertEquals(4, preview.size)
            val rating = if (shown == 0) Rating.AGAIN else Rating.GOOD
            val state = service.answer(id, rating, 8000)
            session.onAnswered(id, state, clock.now)
            clock.advance(2.minutes)
            shown++
            assertTrue(shown < 100)
        }
        // Again and Good both leave cards in learning steps, so each new card came back.
        assertTrue(shown > plan.queue.size, "shown $shown for ${plan.queue.size} planned")
        assertEquals(shown, store.reviewCount())

        // Same day: new card limit reached.
        val later = service.plan()
        assertEquals(0, later.newCount)
    }

    @Test
    fun `disabled review directions are left out`() = runTest {
        val deck = service.createDeck("Words")
        vocab(deck.id, "水", "みず", "water")
        service.saveSettings(service.settings().copy(enabledDirections = setOf(ReviewDirection.JAPANESE_TO_ENGLISH)))
        val plan = service.plan()
        val templates = plan.queue.map { store.card(it.cardId)!!.template }.toSet()
        assertEquals(setOf(CardTemplate.RECOGNITION), templates)
    }

    @Test
    fun `holiday mode pauses new cards and a return eases back in`() = runTest {
        StarterDeck.install(service)
        // Study for a week.
        repeat(7) {
            val session = service.startSession(service.plan())
            while (true) {
                val id = session.next(clock.now) ?: break
                session.onAnswered(id, service.answer(id, Rating.GOOD, 6000), clock.now)
                clock.advance(30.seconds)
            }
            clock.advance(1.days)
        }
        val today = service.today()
        service.scheduleHoliday(HolidayMode.FULL, today, today.plus(13, DateTimeUnit.DAY)).getOrThrow()
        assertIs<HolidayStatus.Active>(service.holidayStatus())
        val onHoliday = service.plan()
        assertEquals(PlanMode.HOLIDAY, onHoliday.mode)
        assertEquals(0, onHoliday.newCount)

        val reviewsBefore = store.reviewCount()
        clock.advance(14.days)
        assertEquals(HolidayStatus.None, service.holidayStatus())
        assertEquals(reviewsBefore, store.reviewCount())
        val back = service.plan()
        assertTrue(back.mode == PlanMode.RECOVERY || back.mode == PlanMode.NORMAL)
        assertEquals(app.nihongoflow.core.workload.Greeting.WELCOME_BACK_FROM_HOLIDAY, back.greeting)
    }

    @Test
    fun `ending a holiday early returns to normal today`() = runTest {
        val today = service.today()
        service.scheduleHoliday(HolidayMode.INDEFINITE_PAUSE, today.plus(-3, DateTimeUnit.DAY), null).getOrThrow()
        assertIs<HolidayStatus.Active>(service.holidayStatus())
        service.endHolidayNow()
        assertEquals(HolidayStatus.None, service.holidayStatus())
    }

    @Test
    fun `statistics separate actual results from estimates and never reset`() = runTest {
        StarterDeck.install(service)
        repeat(3) {
            val session = service.startSession(service.plan())
            while (true) {
                val id = session.next(clock.now) ?: break
                session.onAnswered(id, service.answer(id, Rating.GOOD, 6000), clock.now)
                clock.advance(30.seconds)
            }
            clock.advance(1.days)
        }
        val stats = service.stats()
        assertEquals(3, stats.daysStudied)
        assertTrue(stats.totalReviews > 0)
        assertNotNull(stats.estimatedRetentionNow)
        assertTrue(stats.itemsStarted.getValue(NoteKind.VOCABULARY) > 0)

        clock.advance(20.days) // a long gap
        val later = service.stats()
        assertEquals(stats.daysStudied, later.daysStudied)
        assertEquals(stats.totalReviews, later.totalReviews)
        // The estimate moves with time; the history does not.
        assertTrue(later.estimatedRetentionNow!! < stats.estimatedRetentionNow!!)
    }

    @Test
    fun `review session brings back a card answered Again`() = runTest {
        val deck = service.createDeck("Words")
        vocab(deck.id, "水", "みず", "water")
        service.saveSettings(service.settings().copy(enabledDirections = setOf(ReviewDirection.JAPANESE_TO_ENGLISH)))
        val plan = service.plan()
        assertEquals(1, plan.queue.size)
        assertEquals(CardKind.NEW, plan.queue.single().kind)
        val session = service.startSession(plan)
        val id = session.next(clock.now)!!
        val state = service.answer(id, Rating.AGAIN, 4000)
        assertEquals(MemoryPhase.LEARNING, state.phase)
        session.onAnswered(id, state, clock.now)
        // Shown again (here immediately, as nothing else is left).
        assertEquals(id, session.next(clock.now))
        assertNull(session.next(clock.now + 1.hours))
    }

    @Test
    fun `deleting a deck removes its notes and cards`() = runTest {
        val deck = service.createDeck("Temp")
        vocab(deck.id, "水", "みず", "water")
        service.deleteDeck(deck.id)
        assertTrue(store.allNotes().isEmpty())
        assertTrue(store.decks().isEmpty())
    }

    @Test
    fun `a deck can be studied on its own`() = runTest {
        val mine = service.createDeck("Mine")
        val other = service.createDeck("Other")
        vocab(mine.id, "食べる", "たべる", "to eat")
        vocab(other.id, "飲む", "のむ", "to drink")
        val all = service.plan().queue.map { store.card(it.cardId)!!.deckId }.toSet()
        assertEquals(setOf(mine.id, other.id), all)
        val only = service.plan(deckId = other.id).queue
        assertTrue(only.isNotEmpty())
        assertTrue(only.all { store.card(it.cardId)!!.deckId == other.id })
    }

    @Test
    fun `statistics describe the collection before anything is studied`() = runTest {
        val deck = service.createDeck("Words")
        vocab(deck.id, "食べる", "たべる", "to eat")
        vocab(deck.id, "飲む", "のむ", "to drink")
        val stats = service.stats()
        assertEquals(2, stats.notesByKind[NoteKind.VOCABULARY])
        assertEquals(4, stats.totalCards)
        assertEquals(4, stats.cardsNotStarted)
        assertEquals(0, stats.totalReviews)
    }

    @Test
    fun `sounds and pictures go on the right side of the card`() = runTest {
        val deck = service.createDeck("Words")
        val saved = assertIs<SaveNoteResult.Saved>(
            service.saveNote(
                deck.id, NoteKind.VOCABULARY,
                mapOf(
                    Fields.WORD to "食べる", Fields.READING to "たべる", Fields.MEANING to "to eat",
                    Fields.AUDIO to "[sound:taberu.mp3]", Fields.SENTENCE_AUDIO to "[sound:taberu-s.mp3]",
                    Fields.IMAGE to "[image:eat.jpg]",
                ),
            ),
        )
        val cards = store.cards(saved.note.id).associateBy { it.template }
        val recognition = service.cardFace(cards.getValue(CardTemplate.RECOGNITION).id)!!
        assertEquals(emptyList(), recognition.frontSounds)
        assertEquals(listOf("taberu.mp3", "taberu-s.mp3"), recognition.backSounds)
        assertEquals(listOf("eat.jpg"), recognition.backImages)
        // On a meaning-to-word card, the word's audio would give the answer away.
        val production = service.cardFace(cards.getValue(CardTemplate.PRODUCTION).id)!!
        assertEquals(emptyList(), production.frontSounds)
        assertTrue("taberu.mp3" in production.backSounds)
        assertTrue(production.back.none { "[sound:" in it.text })
    }

    @Test
    fun `listening review is opt in and adds a card only for words with audio`() = runTest {
        val deck = service.createDeck("Words")
        val withAudio = assertIs<SaveNoteResult.Saved>(
            service.saveNote(deck.id, NoteKind.VOCABULARY, mapOf(Fields.WORD to "食べる", Fields.READING to "たべる", Fields.MEANING to "to eat", Fields.AUDIO to "[sound:taberu.mp3]")),
        ).note
        val silent = assertIs<SaveNoteResult.Saved>(vocab(deck.id, "飲む", "のむ", "to drink")).note
        assertTrue(store.cards(withAudio.id).none { it.template == CardTemplate.LISTENING })

        val recognition = store.cards(withAudio.id).first { it.template == CardTemplate.RECOGNITION }
        service.answer(recognition.id, Rating.GOOD, 3000)
        val settings = service.settings()
        service.saveSettings(settings.copy(enabledDirections = settings.enabledDirections + ReviewDirection.LISTENING))

        val listening = store.cards(withAudio.id).single { it.template == CardTemplate.LISTENING }
        assertTrue(store.cards(silent.id).none { it.template == CardTemplate.LISTENING })
        assertEquals(1, store.reviewsFor(recognition.id).size) // history untouched
        val face = service.cardFace(listening.id)!!
        assertEquals(listOf("taberu.mp3"), face.frontSounds)
        assertTrue(face.front.none { "食べる" in it.text })
        assertTrue(face.back.any { it.text == "食べる" })
    }

    @Test
    fun `JLPT levels come from the field or Anki-style tags`() = runTest {
        val now = clock.now
        fun n(fields: Map<String, String>, tags: Set<String> = emptySet()) =
            Note("x", "d", NoteKind.VOCABULARY, fields, tags, createdAt = now, updatedAt = now)
        assertEquals("N5", Jlpt.of(n(mapOf(Fields.JLPT to "N5"))))
        assertEquals("N4", Jlpt.of(n(emptyMap(), setOf("JLPT_N4"))))
        assertEquals("N3", Jlpt.of(n(emptyMap(), setOf("Japanese::JLPT::N3"))))
        assertEquals("N2", Jlpt.of(n(emptyMap(), setOf("jlpt2"))))
        assertEquals(null, Jlpt.of(n(emptyMap(), setOf("verb", "N"))))
    }

    @Test
    fun `the data check finds nothing wrong after normal use and spots orphans`() = runTest {
        StarterDeck.install(service)
        val session = service.startSession(service.plan())
        repeat(5) { session.next(clock.now)?.let { id -> session.onAnswered(id, service.answer(id, Rating.GOOD, 4000), clock.now) } }
        val ok = service.checkData()
        assertTrue(ok.healthy, ok.toString())
        assertTrue(ok.reviews > 0)

        // A note saved straight into a deck that doesn't exist.
        val stray = Note("stray", "no-such-deck", NoteKind.BASIC, mapOf(Fields.FRONT to "a", Fields.BACK to "b"), createdAt = clock.now, updatedAt = clock.now)
        store.saveNote(stray, emptyList(), emptyList())
        val bad = service.checkData()
        assertEquals(1, bad.itemsWithoutDeck)
        assertEquals(1, bad.notesMissingCards)
        assertTrue(!bad.healthy)
    }

    @Test
    fun `parameters fitted to real answers are used from the next answer, history untouched`() = runTest {
        val deck = service.createDeck("Words")
        repeat(100) { vocab(deck.id, "語$it", "ご$it", "word $it") }
        val cards = store.allCards()
        val random = kotlin.random.Random(5)
        assertEquals(0, service.fittingReadiness().first)
        kotlin.test.assertFailsWith<app.nihongoflow.core.scheduler.FsrsOptimizer.NotEnoughHistory> { service.fitParameters() }
        repeat(3) {
            for (c in cards) {
                service.answer(c.id, if (random.nextInt(4) == 0) Rating.AGAIN else Rating.GOOD, 3000)
                clock.advance(1.minutes)
            }
            clock.advance((2 + random.nextInt(5)).days)
        }
        val (have, need) = service.fittingReadiness()
        assertEquals(600, have)
        assertTrue(have >= need)
        val historyBefore = store.reviewsSince(Instant.DISTANT_PAST)
        val memoryBefore = store.allMemory()

        val result = service.fitParameters()
        assertEquals(600, result.reviewsUsed)
        assertTrue(app.nihongoflow.core.scheduler.ParameterSafeguards.problems(result.parameters).isEmpty())
        assertNull(service.settings().fsrsParameters, "fitting alone changes nothing")

        service.useFittedParameters(result)
        assertEquals(result.parameters, service.settings().fsrsParameters)
        assertEquals(600, service.settings().fsrsFittedFrom)
        assertEquals(historyBefore, store.reviewsSince(Instant.DISTANT_PAST))
        assertEquals(memoryBefore, store.allMemory())
        assertTrue(service.checkData().healthy)

        // The next answer is scheduled with the fitted parameters.
        val card = cards.first()
        val before = store.memory(card.id)!!
        service.answer(card.id, Rating.GOOD, 3000)
        val expected = app.nihongoflow.core.scheduler.FsrsScheduler(service.settings().scheduler().copy(enableFuzzing = false))
            .review(before, Rating.GOOD, clock.now)
        assertEquals(expected.stability, store.memory(card.id)!!.stability)

        service.useDefaultParameters()
        assertNull(service.settings().fsrsParameters)
    }

    @Test
    fun `a deck can start again, only the forgotten cards or all of them, keeping history`() = runTest {
        val deck = service.createDeck("Words")
        repeat(4) { vocab(deck.id, "語$it", "ご$it", "word $it") }
        val other = service.createDeck("Other")
        vocab(other.id, "猫", "ねこ", "cat")
        val cards = store.allCards()
        val inDeck = cards.filter { it.deckId == deck.id }
        // Everything learned, then one card forgotten.
        cards.forEach { service.answer(it.id, Rating.EASY, 2000) }
        clock.advance(30.days)
        service.answer(inDeck[0].id, Rating.AGAIN, 2000)
        val historyBefore = store.reviewsSince(Instant.DISTANT_PAST)

        assertEquals(RestartCounts(cards = 8, started = 8, struggling = 1), service.restartCounts(deck.id))
        assertEquals(1, service.restartDeck(deck.id, onlyStruggling = true))
        assertNull(store.memory(inDeck[0].id))
        assertNotNull(store.memory(inDeck[1].id))

        assertEquals(7, service.restartDeck(deck.id, onlyStruggling = false))
        assertTrue(inDeck.all { store.memory(it.id) == null })
        assertNotNull(store.memory(cards.first { it.deckId == other.id }.id), "other decks are untouched")
        assertEquals(historyBefore, store.reviewsSince(Instant.DISTANT_PAST))
        assertTrue(service.checkData().healthy)

        // Restarted cards come back as new words, within the daily limit, and start a fresh history.
        val plan = service.plan(deckId = deck.id)
        assertEquals(service.settings().newCardsPerDay.coerceAtMost(8), plan.queue.count { it.kind == CardKind.NEW })
        service.answer(inDeck[0].id, Rating.GOOD, 2000)
        assertTrue(store.reviewsFor(inDeck[0].id).last().stateBefore.isNew)
        assertTrue(service.checkData().healthy)
    }

    @Test
    fun `new words slow down while they aren't being remembered, and pick up again`() = runTest {
        val deck = service.createDeck("Words")
        repeat(30) { vocab(deck.id, "語$it", "ご$it", "word $it") }
        val recognition = store.allCards().filter { it.template == CardTemplate.RECOGNITION }.take(12)
        assertEquals(NewWordPace(5, 5, 0, 0), service.newWordPace())
        recognition.forEach { service.answer(it.id, Rating.GOOD, 2000) }
        clock.advance(1.days)
        recognition.forEachIndexed { i, c -> service.answer(c.id, if (i < 6) Rating.AGAIN else Rating.GOOD, 2000) }
        val slow = service.newWordPace()
        assertEquals(12, slow.checked)
        assertEquals(6, slow.remembered)
        assertEquals(2, slow.today)
        assertTrue(slow.slowed)
        assertEquals(2, service.plan().queue.count { it.kind == CardKind.NEW })

        // Switched off, the usual number comes back at once.
        service.saveSettings(service.settings().copy(slowNewWords = false))
        assertEquals(5, service.newWordPace().today)
        service.saveSettings(service.settings().copy(slowNewWords = true))

        // Two weeks on, those words have aged out and the pace is back to normal.
        clock.advance(15.days)
        assertEquals(5, service.newWordPace().today)
    }

    @Test
    fun `hints come from the note and give away a little at a time`() = runTest {
        val deck = service.createDeck("Words")
        val note = assertIs<SaveNoteResult.Saved>(
            service.saveNote(
                deck.id, NoteKind.VOCABULARY,
                mapOf(Fields.WORD to "食べる", Fields.READING to "たべる", Fields.MEANING to "to eat", Fields.SENTENCE to "朝ごはんを食べる。", Fields.SENTENCE_MEANING to "I eat breakfast."),
            ),
        ).note
        val cards = store.cards(note.id)
        val recognition = service.cardFace(cards.first { it.template == CardTemplate.RECOGNITION }.id)!!
        assertEquals(listOf("Read as たべる", "In a sentence: I eat breakfast."), recognition.hints)
        val production = service.cardFace(cards.first { it.template == CardTemplate.PRODUCTION }.id)!!
        assertEquals(listOf("た…る (3 kana)", "In a sentence: 朝ごはんを＿＿＿。"), production.hints)
    }

    @Test
    fun `a new word is shown in full first and checked two cards later`() {
        val planned = listOf("a", "b", "c", "d").map { app.nihongoflow.core.workload.PlannedCard(it, CardKind.NEW, app.nihongoflow.core.workload.PlanReason.NEW_CARD) }
        val session = ReviewSession(planned)
        val now = clock.now
        assertEquals("a", session.next(now))
        assertTrue(session.needsIntroduction("a", isNew = true))
        session.introduced("a")
        assertTrue(!session.needsIntroduction("a", isNew = true))
        assertEquals(listOf("b", "c", "a", "d"), List(4) { session.next(now) })
    }
}
