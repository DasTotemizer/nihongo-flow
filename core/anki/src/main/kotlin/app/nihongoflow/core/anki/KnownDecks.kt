package app.nihongoflow.core.anki

import app.nihongoflow.core.study.ContentSource
import app.nihongoflow.core.study.SourceKind

/**
 * Decks the Deck Library knows about. When the learner imports one (downloaded from its
 * official source), its decks carry the right credit and licence note, and the library can
 * show it as installed. Nothing here is bundled: these are only descriptions.
 */
object KnownDecks {
    const val KAISHI_RELEASES = "https://github.com/donkuri/Kaishi/releases/"

    val kaishi = ContentSource(
        kind = SourceKind.KAISHI,
        name = "Kaishi 1.5k",
        author = "栗 (donkuri), Tyogin and contributors",
        licence = "Licence not stated by the authors",
        url = KAISHI_RELEASES,
    )

    /** The known source of a package, judged by its file name and the deck names inside. */
    fun identify(fileName: String, deckNames: List<String>): ContentSource? {
        val looksLikeKaishi = "kaishi" in fileName.lowercase() || deckNames.any { "kaishi" in it.lowercase() }
        return if (looksLikeKaishi) kaishi else null
    }
}
