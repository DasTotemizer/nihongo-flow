package app.nihongoflow.core.anki

import app.nihongoflow.core.study.InMemoryStore
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Manual check against a large deck: `LARGE_APKG=/path/deck.apkg ./gradlew :core:anki:test --tests '*LargeDeck*'`. */
@EnabledIfEnvironmentVariable(named = "LARGE_APKG", matches = ".+")
class LargeDeckTest {
    @TempDir
    lateinit var tmp: File

    @Test
    fun `a large deck imports`() = runTest {
        val store = InMemoryStore()
        val importer = AnkiImporter(store, store, store)
        val t0 = System.currentTimeMillis()
        AnkiPackageReader(JdbcSql.opener, File(tmp, "w")).read(File(System.getenv("LARGE_APKG"))).use { pkg ->
            val t1 = System.currentTimeMillis()
            val preview = importer.preview(pkg.collection)
            val mappings = preview.noteTypes.associate { it.noteType.id to it.guess }
            println("LARGE read ${t1 - t0} ms, ${preview.noteCount} notes, ${preview.mediaCount} media, types ${preview.noteTypes.map { it.noteType.name to it.guess }}")
            val check = importer.check(pkg.collection, mappings)
            println("LARGE check $check")
            val r = importer.import(pkg, AnkiImportOptions(mappings), File(tmp, "media"), "deck")
            println("LARGE import ${System.currentTimeMillis() - t1} ms: $r")
            assertTrue(r.notesAdded > 0)
        }
    }
}
