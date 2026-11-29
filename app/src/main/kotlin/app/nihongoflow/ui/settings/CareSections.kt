package app.nihongoflow.ui.settings

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import app.nihongoflow.MainActivity
import app.nihongoflow.NihongoFlowApplication
import app.nihongoflow.backup.BackupException
import app.nihongoflow.backup.BackupInfo
import app.nihongoflow.core.study.IntegrityReport
import app.nihongoflow.reminders.Reminders
import app.nihongoflow.ui.components.MutedText
import app.nihongoflow.ui.components.SectionCard
import app.nihongoflow.ui.components.Stepper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import java.io.File

private fun container(context: Context) = (context.applicationContext as NihongoFlowApplication).container

@Composable
fun ReminderSection() {
    val context = LocalContext.current
    var setting by remember { mutableStateOf(Reminders.setting(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        setting = setting.copy(on = granted)
        Reminders.save(context, setting)
    }
    fun save(next: Reminders.Setting) {
        setting = next
        if (next.on && !Reminders.canNotify(context) && Build.VERSION.SDK_INT >= 33) {
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            Reminders.save(context, next)
        }
    }
    SectionCard {
        Text("Daily reminder", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Remind me when a session is ready", modifier = Modifier.weight(1f))
            Switch(checked = setting.on, onCheckedChange = { save(setting.copy(on = it)) })
        }
        if (setting.on) {
            Stepper("Time", setting.hour, 5..23, suffix = ":00") { h -> save(setting.copy(hour = h, minute = 0)) }
        }
        MutedText("Only on days with cards waiting. Never during a full holiday or a pause, and never about missed days.")
    }
}

@Composable
fun BackupSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<Pair<File, BackupInfo>?>(null) }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            message = try {
                val info = withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)!!.use { container(context).backups.backup(it) }
                }
                "Backup saved, with ${info.mediaFiles} audio and picture files."
            } catch (e: Exception) {
                "The backup couldn't be saved (${e.message ?: e.javaClass.simpleName}). Nothing was changed."
            }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                pending = withContext(Dispatchers.IO) {
                    val copy = File(context.cacheDir, "restore-candidate.zip")
                    context.contentResolver.openInputStream(uri)!!.use { input -> copy.outputStream().use { input.copyTo(it) } }
                    copy to copy.inputStream().use { container(context).backups.inspect(it) }
                }
            } catch (e: BackupException) {
                message = e.message
            } catch (e: Exception) {
                message = "That file couldn't be read."
            }
        }
    }

    SectionCard {
        Text("Backup", style = MaterialTheme.typography.titleMedium)
        MutedText("Saves your decks, cards, review history, settings, audio and pictures to one file you keep, for a new phone or just in case.")
        Row {
            Button(onClick = { save.launch("nihongo-flow-backup.zip") }) { Text("Back up now") }
        }
        OutlinedButton(onClick = { pick.launch(arrayOf("application/zip", "application/octet-stream")) }) { Text("Restore from a backup") }
        message?.let { Text(it) }
        val copies = remember(pending) {
            File(context.filesDir, "backups").listFiles()?.filter { it.isFile && it.name.endsWith(".zip") }
                ?.sortedByDescending { it.lastModified() }?.take(5).orEmpty()
        }
        if (copies.isNotEmpty()) {
            Text("Saved automatically", style = MaterialTheme.typography.titleSmall)
            MutedText("Taken just before a deck was started again or a backup was restored. Bring one back to undo that.")
            copies.forEach { file ->
                val stamp = kotlinx.datetime.Instant.fromEpochMilliseconds(file.lastModified())
                    .toLocalDateTime(TimeZone.currentSystemDefault())
                val what = when {
                    file.name.startsWith("before-restart") -> "Before starting a deck again"
                    file.name.startsWith("before-restore") -> "Before restoring a backup"
                    else -> "Saved copy"
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                        Text(what)
                        MutedText("${stamp.date} ${stamp.hour.toString().padStart(2, '0')}:${stamp.minute.toString().padStart(2, '0')}")
                    }
                    TextButton(onClick = {
                        scope.launch {
                            try {
                                pending = withContext(Dispatchers.IO) { file to file.inputStream().use { container(context).backups.inspect(it) } }
                            } catch (e: BackupException) {
                                message = e.message
                            } catch (e: Exception) {
                                message = "That copy couldn't be read."
                            }
                        }
                    }) { Text("Bring back") }
                }
            }
        }
    }

    pending?.let { (file, info) ->
        val date = info.createdAt.toLocalDateTime(TimeZone.currentSystemDefault()).date
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Restore this backup?") },
            text = {
                Text(
                    "This backup is from $date. It replaces what's on this phone now. " +
                        "Your current data is saved first as a safety copy inside the app, so it can be brought back. " +
                        "The app restarts when it's done.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val stamp = System.currentTimeMillis()
                                container(context).backups.restore(file, File(context.filesDir, "backups/before-restore-$stamp.zip"))
                            }
                            restart(context)
                        } catch (e: Exception) {
                            message = "The restore stopped (${e.message ?: e.javaClass.simpleName}). Restart the app; your safety copy is kept."
                        }
                    }
                }) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } },
        )
    }
}

/** Reopens the app on the restored data. */
private fun restart(context: Context) {
    val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    val pending = PendingIntent.getActivity(context, 1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
    context.getSystemService(AlarmManager::class.java)?.set(AlarmManager.RTC, System.currentTimeMillis() + 500, pending)
    Runtime.getRuntime().exit(0)
}

@Composable
fun DataCheckSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<IntegrityReport?>(null) }
    var busy by remember { mutableStateOf(false) }
    var added by remember { mutableStateOf<Int?>(null) }
    SectionCard {
        Text("Check my data", style = MaterialTheme.typography.titleMedium)
        MutedText("Looks for anything out of place in your collection. It only reads; nothing is changed.")
        OutlinedButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                report = runCatching { container(context).study.checkData() }.getOrNull()
                busy = false
            }
        }) { Text(if (busy) "Checking…" else "Check now") }
        report?.let { r ->
            if (r.healthy) {
                Text("All good: ${r.notes} notes, ${r.cards} cards and ${r.reviews} reviews check out.")
            } else {
                Text("Found something to look at:")
                if (r.notesMissingCards > 0) {
                    Text("• ${r.notesMissingCards} notes are missing a card.")
                    TextButton(onClick = {
                        scope.launch {
                            added = container(context).study.addMissingCards()
                            report = container(context).study.checkData()
                        }
                    }) { Text("Add the missing cards") }
                }
                if (r.cardsWithoutNote > 0) Text("• ${r.cardsWithoutNote} cards have no note.")
                if (r.itemsWithoutDeck > 0) Text("• ${r.itemsWithoutDeck} notes or cards are in a deck that's gone.")
                if (r.memoryWithoutCard + r.historyWithoutCard > 0) Text("• ${r.memoryWithoutCard + r.historyWithoutCard} saved reviews belong to cards that are gone.")
                if (r.brokenHistoryChains > 0) Text("• ${r.brokenHistoryChains} review history steps don't line up.")
                MutedText("Nothing has been removed. If this keeps showing, back up and send me the details.")
            }
        }
        added?.let { MutedText("Added $it cards.") }
    }
}

/**
 * Fits FSRS to the learner's own answers. Fitting changes nothing; the learner sees how the
 * fitted parameters compare with the ones in use on cards kept out of the fitting, then chooses.
 */
@Composable
fun FitToMeSection(settings: app.nihongoflow.core.study.StudySettings, onChanged: (app.nihongoflow.core.study.StudySettings) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val study = container(context).study
    var readiness by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var result by remember { mutableStateOf<app.nihongoflow.core.scheduler.OptimisationResult?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    androidx.compose.runtime.LaunchedEffect(settings.fsrsParameters) { readiness = runCatching { study.fittingReadiness() }.getOrNull() }

    SectionCard {
        Text("Fit to my memory", style = MaterialTheme.typography.titleMedium)
        MutedText("FSRS starts with settings that suit most people. Once you've answered enough cards, it can learn how your own memory works, so reviews come at better times for you.")
        val fittedAt = settings.fsrsFittedAt
        if (settings.fsrsParameters != null && fittedAt != null) {
            val date = fittedAt.toLocalDateTime(TimeZone.currentSystemDefault()).date
            Text("Using settings fitted to your ${settings.fsrsFittedFrom} answers on $date.")
        } else {
            Text("Using FSRS's standard settings.")
        }
        val r = readiness
        if (r != null && r.first < r.second) {
            MutedText("Fitting needs ${r.second} answers; you have ${r.first} so far. That's ${r.second - r.first} to go.")
        } else if (r != null) {
            val p = progress
            OutlinedButton(enabled = p == null, onClick = {
                result = null
                error = null
                progress = 0f
                scope.launch {
                    try {
                        result = withContext(Dispatchers.Default) { study.fitParameters { f -> progress = f.toFloat() } }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = "Fitting didn't work (${e.javaClass.simpleName}). Nothing was changed."
                    } finally {
                        progress = null
                    }
                }
            }) { Text(if (p != null) "Fitting… ${(p * 100).toInt()}%" else "Fit to my answers") }
            MutedText("Takes a few seconds. Nothing changes until you choose.")
        }
        result?.let { fit ->
            val better = 100 * (fit.current.logLoss - fit.fitted.logLoss) / fit.current.logLoss
            Text("Tested on ${fit.fitted.reviews} of your answers that it didn't learn from:")
            if (fit.improves) {
                Text("The fitted settings predict whether you'll remember a card ${"%.1f".format(better)}% better than the ones in use.")
            }
            MutedText("Log loss, lower is better: ${"%.4f".format(fit.current.logLoss)} in use, ${"%.4f".format(fit.fitted.logLoss)} fitted.")
            if (fit.improves) {
                Button(onClick = {
                    scope.launch {
                        study.useFittedParameters(fit)
                        result = null
                        onChanged(study.settings())
                    }
                }) { Text("Use the fitted settings") }
                MutedText("Your cards and history stay as they are. Each card moves to the new settings the next time you review it.")
            } else {
                MutedText("The fitted settings don't predict your answers better than the ones in use, so nothing needs to change. Try again after more reviews.")
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (settings.fsrsParameters != null) {
            TextButton(onClick = {
                scope.launch {
                    study.useDefaultParameters()
                    onChanged(study.settings())
                }
            }) { Text("Go back to the standard settings") }
        }
    }
}
