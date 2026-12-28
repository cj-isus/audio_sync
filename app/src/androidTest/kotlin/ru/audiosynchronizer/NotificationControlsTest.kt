package ru.audiosynchronizer

import android.app.PendingIntent
import android.media.session.MediaSession
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import ru.audiosynchronizer.service.NotificationState
import ru.audiosynchronizer.service.SyncNotification

class NotificationControlsTest {
    @Test fun previousControlsStayRevokedAfterRecoveryAndServiceShutdown() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val context = runner.targetContext
        runner.runOnMainSync {
            val media = MediaSession(context, "TestPlaybackControls")
            val controls = SyncNotification(context)
            try {
                val paused = NotificationState("Трек", "На паузе", false, true, false)
                val offline = NotificationState("Трек", "Восстанавливаем пару", false, false, true)
                fun buttons(state: NotificationState) = controls.build(state, media.sessionToken).actions
                fun assertRevoked(action: PendingIntent) {
                    try {
                        action.send()
                        fail("An action from a previous connection was accepted")
                    } catch (_: PendingIntent.CanceledException) {
                        // Android rejected the original capability.
                    }
                }
                val old = buttons(paused)
                assertEquals(2, old.size)
                assertEquals("Открыть", buttons(offline).single().title.toString())
                val fresh = buttons(paused)
                assertEquals(2, fresh.size)
                old.forEach { assertRevoked(it.actionIntent) }
                assertNotEquals(old.last().actionIntent, fresh.last().actionIntent)
                controls.revokeControls()
                fresh.forEach { assertRevoked(it.actionIntent) }
            } finally {
                controls.revokeControls()
                media.release()
            }
        }
    }
}
