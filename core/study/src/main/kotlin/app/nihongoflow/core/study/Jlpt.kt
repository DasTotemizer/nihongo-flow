package app.nihongoflow.core.study

/**
 * A note's JLPT level, "N5" to "N1": from its JLPT field, or from a tag such as
 * `JLPT_N5`, `JLPT::N4` or `N3` (how most Anki decks mark it). Null when unknown.
 */
object Jlpt {
    val LEVELS = listOf("N5", "N4", "N3", "N2", "N1")
    private val pattern = Regex("""(?i)^(?:jlpt[\s_:\-]*)?n([1-5])$""")
    private val inTag = Regex("""(?i)jlpt[\s_:\-]*n?([1-5])""")

    fun of(note: Note): String? {
        parse(note.field(Fields.JLPT))?.let { return it }
        for (tag in note.tags) {
            val leaf = tag.substringAfterLast("::")
            (pattern.find(leaf.trim()) ?: inTag.find(tag))?.let { return "N" + it.groupValues[1] }
        }
        return null
    }

    fun parse(text: String): String? = pattern.find(text.trim())?.let { "N" + it.groupValues[1] }
}
