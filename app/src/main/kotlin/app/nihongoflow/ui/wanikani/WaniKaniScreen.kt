package app.nihongoflow.ui.wanikani

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.nihongoflow.core.wanikani.SrsGroup
import app.nihongoflow.core.wanikani.WaniKaniException
import app.nihongoflow.core.wanikani.WkDashboard
import app.nihongoflow.ui.Navigator
import app.nihongoflow.ui.components.JText
import app.nihongoflow.ui.components.MutedText
import app.nihongoflow.ui.components.SectionCard
import app.nihongoflow.ui.decks.ConfirmDialog
import app.nihongoflow.ui.format.Formats
import app.nihongoflow.wanikani.WaniKaniService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock

private const val TOKEN_PAGE = "https://www.wanikani.com/settings/personal_access_tokens"
private const val WANIKANI = "https://www.wanikani.com/"

@Composable
fun WaniKaniScreen(service: WaniKaniService, nav: Navigator, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var connected by remember { mutableStateOf(service.connected) }
    var dashboard by remember { mutableStateOf<WkDashboard?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var confirmDisconnect by remember { mutableStateOf(false) }

    fun run(block: suspend () -> Unit) {
        busy = true
        message = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: WaniKaniException) {
                message = e.message
            } catch (e: Exception) {
                message = "Something went wrong (${e.javaClass.simpleName}). Your cards are safe."
            } finally {
                busy = false
                reload++
            }
        }
    }

    LaunchedEffect(connected, reload) {
        dashboard = if (connected) runCatching { service.dashboard() }.getOrNull() else null
    }
    // Refresh quietly when the screen opens; the cached figures show meanwhile.
    LaunchedEffect(Unit) { if (service.connected) run { service.syncNow() } }

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        TextButton(onClick = nav.back) { Text("‹ Back") }
        Text("WaniKani", style = MaterialTheme.typography.headlineMedium)

        if (!connected) {
            var token by remember { mutableStateOf("") }
            SectionCard {
                Text("Connect your account", style = MaterialTheme.typography.titleMedium)
                Text("See your WaniKani level and reviews here, and which of your words you're also learning on WaniKani.")
                MutedText("Nihongo Flow only reads from WaniKani. It never does reviews or lessons for you and never changes your WaniKani schedule.")
                Text("1. Open WaniKani's token page and generate a token. The default read-only permissions are all that's needed.")
                OutlinedButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TOKEN_PAGE))) } }) {
                    Text("Open the token page")
                }
                Text("2. Copy the token and paste it here.")
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("API token") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                MutedText("The token is stored encrypted on this phone only.")
                Button(enabled = token.isNotBlank() && !busy, onClick = {
                    run { service.connect(token); connected = true; token = "" }
                }) { Text(if (busy) "Connecting…" else "Connect") }
            }
        } else {
            val d = dashboard
            if (d == null) {
                CircularProgressIndicator()
            } else {
                DashboardContent(d)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(WANIKANI))) } }) {
                    Text("Open WaniKani")
                }
                OutlinedButton(enabled = !busy, onClick = { run { service.syncNow() } }) { Text(if (busy) "Syncing…" else "Sync now") }
            }
            TextButton(onClick = { confirmDisconnect = true }) { Text("Disconnect") }
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }

    if (confirmDisconnect) {
        ConfirmDialog(
            title = "Disconnect WaniKani?",
            message = "This removes the token and the WaniKani details saved on this phone. Your Nihongo Flow cards and progress stay as they are, and nothing changes on WaniKani.",
            confirm = "Disconnect",
            onDismiss = { confirmDisconnect = false },
        ) {
            confirmDisconnect = false
            run { service.disconnect(); connected = false }
        }
    }
}

@Composable
private fun DashboardContent(d: WkDashboard) {
    val now = Clock.System.now()
    SectionCard {
        Text(d.user?.let { "${it.username} · level ${it.level}" } ?: "WaniKani", style = MaterialTheme.typography.titleMedium)
        Stat("Reviews waiting on WaniKani", d.reviewsAvailableNow.toString())
        Stat("Coming up in the next 24 hours", d.reviewsNext24h.toString())
        d.nextReviewAt?.let { Stat("Next review", "in ${Formats.interval(now, it)}") }
        Stat("In lessons", (d.byGroup[SrsGroup.LESSON] ?: 0).toString())
        MutedText(d.syncedAt?.let { "Updated ${Formats.interval(it, now)} ago. Shown from this phone when you're offline." } ?: "Not synced yet.")
    }
    SectionCard {
        Text("Your WaniKani items", style = MaterialTheme.typography.titleMedium)
        listOf(SrsGroup.APPRENTICE, SrsGroup.GURU, SrsGroup.MASTER, SrsGroup.ENLIGHTENED, SrsGroup.BURNED).forEach { g ->
            Stat(g.label, (d.byGroup[g] ?: 0).toString())
        }
    }
    SectionCard {
        Text("Learning in both places", style = MaterialTheme.typography.titleMedium)
        if (d.overlaps.isEmpty()) {
            MutedText("None of your Nihongo Flow words are ones you've started on WaniKani.")
        } else {
            MutedText("${d.overlaps.size} of your Nihongo Flow cards are words or kanji you've started on WaniKani. Their cards show where they are on WaniKani, and each app keeps its own schedule.")
            d.overlaps.take(30).forEach { o ->
                Row(Modifier.fillMaxWidth()) {
                    JText(o.subject.characters.orEmpty(), MaterialTheme.typography.bodyLarge, Modifier.weight(1f))
                    MutedText(o.group.label)
                }
            }
            if (d.overlaps.size > 30) MutedText("and ${d.overlaps.size - 30} more")
        }
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}
