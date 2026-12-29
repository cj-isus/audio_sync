package ru.audiosynchronizer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.audiosynchronizer.network.LinkStep
import ru.audiosynchronizer.sync.*
import ru.audiosynchronizer.ui.*
import ru.audiosynchronizer.ui.theme.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        val session = (application as App).session
        setContent { AudioSynchronizerTheme { MainApp(session) } }
    }
}

@Composable
private fun MainApp(session: SyncSession) {
    val role by session.role.collectAsStateWithLifecycle()
    val sessionId by session.serviceId.collectAsStateWithLifecycle()
    val peer by session.link.status.collectAsStateWithLifecycle()
    val player by session.player.status.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf("") }
    var leave by rememberSaveable { mutableStateOf(false) }
    // Android can recreate this activity while Files is on top and the other
    // phone can leave meanwhile. Consume the result even on the home screen.
    var pickerOwner by rememberSaveable { mutableLongStateOf(0L) }
    var pickerError by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(remember { ActivityResultContracts.OpenDocument() }) { uri ->
        val owner = pickerOwner
        pickerOwner = 0L
        if (uri != null) pickerError = session.prepareSelection(owner, uri)
    }
    val choose: () -> Unit = {
        if (pickerOwner == 0L && sessionId != 0L && sessionId == session.serviceId.value) {
            pickerOwner = sessionId
            try {
                picker.launch(arrayOf("audio/*", "application/ogg", "audio/x-wav"))
            } catch (_: RuntimeException) {
                pickerOwner = 0L
                pickerError = "Не удалось открыть приложение «Файлы». Проверьте настройки телефона."
            }
        }
    }
    val screen = LocalView.current
    LaunchedEffect(role, peer.step) {
        if (role == Role.HOME || peer.step != LinkStep.ONLINE) {
            if (page == "tune" && role != Role.SOLO) page = ""
        }
        if (role == Role.HOME) leave = false
    }
    DisposableEffect(role, peer.step, peer.recovering) {
        screen.keepScreenOn = !peer.recovering && role != Role.HOME && role != Role.SOLO &&
            peer.step in setOf(LinkStep.WAIT, LinkStep.VERIFY, LinkStep.SYNC)
        onDispose { screen.keepScreenOn = false }
    }
    val back: () -> Unit = {
        when {
            page.isNotEmpty() -> page = ""
            peer.recovering -> leave = true
            role == Role.LISTENER && peer.step in setOf(LinkStep.FAILED, LinkStep.CONNECTING, LinkStep.VERIFY) ->
                session.backToSearch()
            peer.step == LinkStep.ONLINE || peer.step == LinkStep.RETURNING || player.playing || player.working -> leave = true
            else -> session.leave()
        }
    }
    BackHandler(enabled = role != Role.HOME || page.isNotEmpty()) { back() }
    key(role, page) {
        when {
            page == "help" -> HelpPage(back, { page = "privacy" })
            page == "privacy" -> PrivacyPage(back)
            page == "tune" -> TuningPage(session, role, player, peer, back)
            role == Role.HOME -> Home(session, player.notice, { page = "help" }, { page = "privacy" })
            role == Role.SOLO || peer.step == LinkStep.ONLINE ->
                PlayerScreen(session, role, player, peer, back, choose) { page = "tune" }
            else -> PairScreen(session, role, peer, back)
        }
    }
    val message = pickerError
    if (message != null) AlertDialog(
        onDismissRequest = { pickerError = null },
        title = { Text("Файл не открыт") },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = { pickerError = null }) { Text("Понятно") } }
    )
    else if (leave) AlertDialog(
        onDismissRequest = { leave = false },
        title = { Text(if (role == Role.SOLO) "Закрыть плеер?" else "Завершить сеанс?") },
        text = { Text("Звук остановится. Временная копия трека удалится, исходный файл останется на телефоне.") },
        confirmButton = { TextButton(onClick = { leave = false; session.leave() }) { Text("Завершить", color=Coral) } },
        dismissButton = { TextButton(onClick = { leave = false }) { Text("Остаться") } }
    )
}
