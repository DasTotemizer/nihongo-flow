package app.nihongoflow.ui.decks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.nihongoflow.NihongoFlowApplication
import app.nihongoflow.core.study.RestartCounts
import app.nihongoflow.ui.components.MutedText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Asks which cards to start again, saves a backup of everything first (so Settings › Backup
 * can bring it back), then makes those cards new. Review history is kept.
 */
@Composable
fun RestartDeckDialog(deckId: String, deckName: String, counts: RestartCounts, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var onlyStruggling by remember { mutableStateOf(counts.struggling > 0) }
    var busy by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Start $deckName again?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (counts.started == 0) {
                    Text("You haven't started any cards in this deck yet, so there's nothing to start again.")
                    return@Column
                }
                Text("Which cards?", style = MaterialTheme.typography.titleSmall)
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Choice(
                        selected = onlyStruggling,
                        enabled = counts.struggling > 0,
                        title = "Only the ones I keep forgetting",
                        detail = if (counts.struggling == 0) "None right now: you're remembering all your started cards."
                        else "${counts.struggling} cards go back to new and you learn them again properly. The ${counts.started - counts.struggling} you know stay as they are.",
                    ) { onlyStruggling = true }
                    Choice(
                        selected = !onlyStruggling,
                        enabled = true,
                        title = "The whole deck",
                        detail = "All ${counts.started} started cards go back to new, as if you'd just added the deck.",
                    ) { onlyStruggling = false }
                }
                MutedText("A backup is saved first, so you can undo this in Settings › Backup. Your review history is kept. The cards come back at your usual pace, a few new words a day.")
            }
        },
        confirmButton = {
            if (counts.started > 0) {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        val container = (context.applicationContext as NihongoFlowApplication).container
                        val message = try {
                            withContext(Dispatchers.IO) {
                                val file = File(context.filesDir, "backups/before-restart-${System.currentTimeMillis()}.zip")
                                file.parentFile?.mkdirs()
                                file.outputStream().use { container.backups.backup(it) }
                            }
                            val n = container.study.restartDeck(deckId, onlyStruggling)
                            if (n == 1) "1 card is new again." else "$n cards are new again."
                        } catch (e: Exception) {
                            "Nothing was changed: the backup couldn't be saved (${e.javaClass.simpleName})."
                        }
                        busy = false
                        onDone(message)
                    }
                }) { Text(if (busy) "Starting again…" else "Start again") }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(if (counts.started == 0) "OK" else "Cancel") } },
    )
}

@Composable
private fun Choice(selected: Boolean, enabled: Boolean, title: String, detail: String, onSelect: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.padding(start = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            MutedText(detail)
        }
    }
}
