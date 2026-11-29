package app.nihongoflow.core.study

/**
 * Small nudges for the question side of a card, built only from the note's own fields.
 * Each one gives away a little more than the one before. Using a hint is the learner's
 * business: the answer is still rated as usual and nothing about scheduling changes.
 */
object Hints {

    fun forCard(note: Note, card: Card): List<String> {
        fun f(key: String) = MediaRefs.withoutRefs(note.field(key)).trim()
        val word = f(Fields.WORD)
        val reading = f(Fields.READING)
        val meaning = f(Fields.MEANING)
        val sentence = f(Fields.SENTENCE)
        val sentenceMeaning = f(Fields.SENTENCE_MEANING)
        val hints = when (card.template) {
            CardTemplate.RECOGNITION -> listOfNotNull(
                reading.takeIf { it.isNotBlank() && it != word }?.let { "Read as $it" },
                sentenceMeaning.takeIf { it.isNotBlank() }?.let { "In a sentence: $it" } ?: meaningShape(meaning),
            )
            CardTemplate.PRODUCTION -> listOfNotNull(
                kanaShape(reading.ifBlank { word }),
                sentence.takeIf { word.isNotBlank() && word in it }?.let { "In a sentence: " + it.replace(word, "＿".repeat(word.length)) },
            )
            CardTemplate.LISTENING -> listOfNotNull(kanaShape(reading.ifBlank { word }), meaningShape(meaning))
            CardTemplate.KANJI_MEANING -> listOfNotNull(
                (f(Fields.KUNYOMI).ifBlank { f(Fields.ONYOMI) }).takeIf { it.isNotBlank() }?.let { "Read as $it" },
                meaningShape(meaning),
            )
            CardTemplate.KANJI_READING -> listOfNotNull(
                meaning.takeIf { it.isNotBlank() }?.let { "Means: $it" },
                kanaShape(f(Fields.KUNYOMI).ifBlank { f(Fields.ONYOMI) }.split('、', ',', ' ', '・').firstOrNull().orEmpty()),
            )
            else -> emptyList()
        }
        return hints.filter { it.isNotBlank() }.distinct()
    }

    /** "た…る (3 kana)": the first and last sound and the length. */
    internal fun kanaShape(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return if (t.length <= 2) "Starts with ${t.first()}" else "${t.first()}…${t.last()} (${t.length} kana)"
    }

    /** "Starts with “t”, 2 words", from the first meaning given. */
    internal fun meaningShape(meaning: String): String? {
        val first = meaning.split(',', ';', '/').firstOrNull()?.trim().orEmpty()
        if (first.isEmpty()) return null
        val words = first.split(Regex("\\s+")).filter { it.isNotBlank() }
        val start = words.first().first()
        return "Starts with “$start”" + if (words.size > 1) ", ${words.size} words" else ""
    }
}
