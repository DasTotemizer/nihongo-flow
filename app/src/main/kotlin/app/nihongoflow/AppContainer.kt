package app.nihongoflow

import android.content.Context
import app.nihongoflow.backup.BackupService
import app.nihongoflow.core.study.StudyService
import app.nihongoflow.data.NihongoFlowDatabase
import app.nihongoflow.data.RoomStore
import app.nihongoflow.importer.ImportService
import app.nihongoflow.wanikani.WaniKaniService

/**
 * Manual dependency container. One database and one StudyService for the whole app.
 * (A DI framework can replace this later without touching screens, which only see
 * StudyService.)
 */
class AppContainer(context: Context) {
    val database: NihongoFlowDatabase = NihongoFlowDatabase.open(context)
    private val store = RoomStore(database)
    val study: StudyService = StudyService(collection = store, progress = store)
    val imports: ImportService = ImportService(context.applicationContext, store, store, store)
    val wanikani: WaniKaniService = WaniKaniService(context.applicationContext, study)
    val backups: BackupService = BackupService(context.applicationContext, { database })
}
