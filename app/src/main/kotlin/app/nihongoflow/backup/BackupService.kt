package app.nihongoflow.backup

import android.content.Context
import app.nihongoflow.data.NihongoFlowDatabase
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** What a backup file holds, read before anything is restored. */
data class BackupInfo(val createdAt: Instant, val schemaVersion: Int, val appVersion: String, val mediaFiles: Int)

class BackupException(message: String) : Exception(message)

/**
 * Backups are one zip: `manifest.json`, the database, and the audio and pictures. The
 * WaniKani token is never included (it can't be decrypted on another phone anyway).
 */
class BackupService(
    private val context: Context,
    private val db: () -> NihongoFlowDatabase,
    private val dbName: String = NihongoFlowDatabase.FILE_NAME,
) {
    private val mediaDir get() = File(context.filesDir, "media")
    private val dbFile get() = context.getDatabasePath(dbName)

    /** Writes a full backup to [out]. Safe while the app is open: the journal is folded in first. */
    fun backup(out: OutputStream): BackupInfo {
        val database = db()
        database.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { it.moveToFirst() }
        val media = mediaDir.listFiles()?.filter { it.isFile }.orEmpty()
        val info = BackupInfo(Clock.System.now(), database.openHelper.readableDatabase.version, appVersion(), media.size)
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(manifest(info).toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(DB_ENTRY))
            dbFile.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
            media.forEach { f ->
                zip.putNextEntry(ZipEntry("media/${f.name}"))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return info
    }

    /** Checks a backup without changing anything. */
    fun inspect(input: InputStream): BackupInfo {
        var info: BackupInfo? = null
        var hasDb = false
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                when (e.name) {
                    MANIFEST -> info = parse(zip.readBytes().toString(Charsets.UTF_8))
                    DB_ENTRY -> hasDb = SQLITE_HEADER.contentEquals(readUpTo(zip, SQLITE_HEADER.size))
                }
            }
        }
        val i = info ?: throw BackupException("This isn't a Nihongo Flow backup.")
        if (!hasDb) throw BackupException("This backup is incomplete: it has no study data.")
        if (i.schemaVersion > CURRENT_SCHEMA) throw BackupException("This backup is from a newer version of Nihongo Flow. Update the app, then restore it.")
        return i
    }

    /**
     * Replaces this phone's study data with [backup]'s. The current data is first saved to
     * [safetyCopy], so nothing is lost if this wasn't what was wanted. Closes the database:
     * the app must restart afterwards.
     */
    fun restore(backup: File, safetyCopy: File): BackupInfo {
        val info = backup.inputStream().use { inspect(it) }
        safetyCopy.parentFile?.mkdirs()
        safetyCopy.outputStream().use { backup(it) }
        db().close()

        val staging = File(context.cacheDir, "restore").apply { deleteRecursively(); mkdirs() }
        val stagedMedia = File(staging, "media").apply { mkdirs() }
        val stagedDb = File(staging, "db")
        ZipInputStream(backup.inputStream().buffered()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                when {
                    e.name == DB_ENTRY -> stagedDb.outputStream().use { zip.copyTo(it) }
                    e.name.startsWith("media/") && !e.isDirectory -> {
                        val name = e.name.removePrefix("media/")
                        if (name.isNotBlank() && '/' !in name && '\\' !in name && name != "." && name != "..") {
                            File(stagedMedia, name).outputStream().use { zip.copyTo(it) }
                        }
                    }
                }
            }
        }
        listOf("", "-wal", "-shm", "-journal").forEach { File(dbFile.path + it).delete() }
        stagedDb.copyTo(dbFile, overwrite = true)
        mediaDir.deleteRecursively()
        stagedMedia.copyRecursively(mediaDir, overwrite = true)
        staging.deleteRecursively()
        return info
    }

    private fun appVersion(): String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()

    private fun readUpTo(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = input.read(buf, read, n - read)
            if (r < 0) break
            read += r
        }
        return buf.copyOf(read)
    }

    private fun manifest(i: BackupInfo) = JsonObject(
        mapOf(
            "app" to JsonPrimitive("nihongo-flow"),
            "createdAt" to JsonPrimitive(i.createdAt.toString()),
            "schemaVersion" to JsonPrimitive(i.schemaVersion),
            "appVersion" to JsonPrimitive(i.appVersion),
            "mediaFiles" to JsonPrimitive(i.mediaFiles),
        ),
    ).toString()

    private fun parse(text: String): BackupInfo = try {
        val o = Json.parseToJsonElement(text).jsonObject
        if (o["app"]?.jsonPrimitive?.content != "nihongo-flow") throw BackupException("This isn't a Nihongo Flow backup.")
        BackupInfo(
            Instant.parse(o["createdAt"]!!.jsonPrimitive.content),
            o["schemaVersion"]!!.jsonPrimitive.int,
            o["appVersion"]?.jsonPrimitive?.content.orEmpty(),
            o["mediaFiles"]?.jsonPrimitive?.int ?: 0,
        )
    } catch (e: BackupException) {
        throw e
    } catch (e: Exception) {
        throw BackupException("This backup's details couldn't be read.")
    }

    companion object {
        const val MANIFEST = "manifest.json"
        const val DB_ENTRY = "nihongo-flow.db"
        const val CURRENT_SCHEMA = 4
        private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray()
    }
}
