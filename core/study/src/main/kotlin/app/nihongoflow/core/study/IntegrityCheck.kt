package app.nihongoflow.core.study

import kotlinx.datetime.Instant

/** What a data check found. Every count is zero for a healthy collection. */
data class IntegrityReport(
    val notes: Int,
    val cards: Int,
    val reviews: Int,
    /** Cards whose note is gone. */
    val cardsWithoutNote: Int,
    /** Notes or cards pointing at a deck that no longer exists. */
    val itemsWithoutDeck: Int,
    /** Memory states for cards that no longer exist. */
    val memoryWithoutCard: Int,
    /** Review history rows for cards that no longer exist. */
    val historyWithoutCard: Int,
    /** Notes that should have more cards than they do (fixed by adding them, nothing removed). */
    val notesMissingCards: Int,
    /** History rows whose "after" state doesn't lead to the next row's "before" state (a deliberate reset to new is fine). */
    val brokenHistoryChains: Int,
) {
    val healthy: Boolean get() = cardsWithoutNote + itemsWithoutDeck + memoryWithoutCard + historyWithoutCard + notesMissingCards + brokenHistoryChains == 0
}

/**
 * Read-only checks over the whole collection. It never changes or deletes anything; the
 * only repair offered elsewhere is adding missing cards, which loses nothing.
 */
object IntegrityCheck {

    suspend fun run(collection: CollectionRepository, progress: ProgressRepository): IntegrityReport {
        val decks = collection.decks().map { it.id }.toSet()
        val notes = collection.allNotes()
        val noteIds = notes.map { it.id }.toSet()
        val cards = collection.allCards()
        val cardIds = cards.map { it.id }.toSet()
        val memory = progress.allMemory()
        val history = progress.reviewsSince(Instant.DISTANT_PAST)
        val listening = ReviewDirection.LISTENING in progress.settings().enabledDirections
        val cardsByNote = cards.groupBy { it.noteId }

        val missing = notes.count { n ->
            val have = cardsByNote[n.id].orEmpty().map { it.templateKey }.toSet()
            CardGenerator.requiredCards(n, listening).any { (t, c) ->
                (if (t == CardTemplate.CLOZE) "cloze:$c" else t.name) !in have
            }
        }
        val broken = history.groupBy { it.cardId }.values.sumOf { rows ->
            rows.sortedBy { it.reviewedAt }.zipWithNext().count { (a, b) -> a.stateAfter != b.stateBefore && !b.stateBefore.isNew }
        }
        return IntegrityReport(
            notes = notes.size,
            cards = cards.size,
            reviews = history.size,
            cardsWithoutNote = cards.count { it.noteId !in noteIds },
            itemsWithoutDeck = notes.count { it.deckId !in decks } + cards.count { it.deckId !in decks },
            memoryWithoutCard = memory.keys.count { it !in cardIds },
            historyWithoutCard = history.count { it.cardId !in cardIds },
            notesMissingCards = missing,
            brokenHistoryChains = broken,
        )
    }
}
