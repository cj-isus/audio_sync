package ru.audiosynchronizer

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import ru.audiosynchronizer.audio.CheckSignal
import ru.audiosynchronizer.protocol.MS
import ru.audiosynchronizer.sync.Phase
import ru.audiosynchronizer.sync.Role

class MediaControllerIsolationTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext.applicationContext as App
    private val session get() = app.session
    private val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))

    private fun ui(action: () -> Unit) {
        var failure: Throwable? = null
        runner.runOnMainSync { failure = runCatching(action).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun await(label: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 25_000
        while (!ready()) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                val player = session.player.current
                fail("Timeout waiting for $label: ${session.role.value} ${player.phase} ${player.positionNs / MS} ms")
            }
            SystemClock.sleep(50)
        }
    }

    private fun notification() = notifications.activeNotifications.firstOrNull {
        it.packageName == app.packageName && it.id == 17
    }?.notification

    private data class Controls(val controller: MediaController, val end: PendingIntent)

    @Suppress("DEPRECATION") // The one-argument getParcelable works back to API 26.
    private fun readyControls(previous: Controls? = null): Controls {
        lateinit var result: Controls
        await("ready player and current media notification") {
            val player = session.player.current
            if (session.role.value != Role.SOLO || player.phase != Phase.READY ||
                player.positionNs != 0L || player.track?.title != CheckSignal.TITLE) return@await false
            val notice = notification() ?: return@await false
            val end = notice.actions?.lastOrNull()?.actionIntent ?: return@await false
            // Both tracks have identical metadata. Wait for the new notification
            // independently of the token whose isolation we are testing.
            if (end == previous?.end) return@await false
            val token = notice.extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
                ?: return@await false
            val controller = MediaController(app, token)
            val state = controller.playbackState ?: return@await false
            val required = PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
            if (state.state != PlaybackState.STATE_PAUSED || state.position != 0L ||
                (state.actions and required) != required) return@await false
            assertEquals(app.packageName, controller.packageName)
            result = Controls(controller, end)
            true
        }
        return result
    }

    private fun seek(controls: Controls, ms: Long) {
        controls.controller.transportControls.seekTo(ms)
        await("seek to $ms ms") {
            val player = session.player.current
            session.role.value == Role.SOLO && player.phase == Phase.PAUSED &&
                player.positionNs == ms * MS && controls.controller.playbackState?.position == ms
        }
    }

    private fun assertUnchanged(phase: Phase, ms: Long) {
        // A transport command crosses Binder before its callback reaches the main thread.
        SystemClock.sleep(2_000)
        ui {
            assertEquals(Role.SOLO, session.role.value)
            assertEquals(phase, session.player.current.phase)
            assertEquals(ms * MS, session.player.current.positionNs)
        }
    }

    @Test fun previousControllerCannotSeekOrStopReplacementPlayer() {
        assumeTrue("Run on an emulator or explicitly pass -e allowPhysical true",
            Build.HARDWARE in setOf("ranchu", "goldfish") ||
                InstrumentationRegistry.getArguments().getString("allowPhysical") == "true")
        val activity = runner.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            ui {
                assertEquals(Role.HOME, session.role.value)
                session.open(Role.SOLO)
            }
            val old = readyControls()
            val track = requireNotNull(session.player.current.track)
            seek(old, 3_000)
            // Reuse of the same Android Service is possible within this one main-thread turn.
            ui {
                session.leave()
                session.open(Role.SOLO)
            }
            val current = readyControls(old)
            assertEquals(track, session.player.current.track)
            assertNotEquals(old.controller.sessionToken, current.controller.sessionToken)

            old.controller.transportControls.seekTo(7_000)
            assertUnchanged(Phase.READY, 0)
            seek(current, 5_000)
            old.controller.transportControls.stop()
            assertUnchanged(Phase.PAUSED, 5_000)
            current.controller.transportControls.stop()
            await("current controller to close the player") {
                session.role.value == Role.HOME && session.player.current.phase == Phase.EMPTY &&
                    notification() == null
            }
        } finally {
            ui {
                session.leave()
                activity.finish()
            }
        }
    }
}
