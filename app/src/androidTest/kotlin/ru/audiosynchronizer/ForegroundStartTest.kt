package ru.audiosynchronizer

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import ru.audiosynchronizer.network.LinkStep
import ru.audiosynchronizer.protocol.Endpoint
import ru.audiosynchronizer.service.SyncService
import ru.audiosynchronizer.sync.Role

class ForegroundStartTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext.applicationContext as App
    private val session get() = app.session
    private val service = ComponentName(app, SyncService::class.java)

    // Keep the whole transition in one turn, before Android can run a service
    // callback on the main thread. Report assertion failures to the test thread.
    private fun ui(action: () -> Unit) {
        var failure: Throwable? = null
        runner.runOnMainSync { failure = runCatching(action).exceptionOrNull() }
        failure?.let { throw it }
    }

    // From Android 8 this API still reports the caller's own services.
    @Suppress("DEPRECATION")
    private fun awaitService(active: Boolean) {
        val manager = requireNotNull(app.getSystemService(ActivityManager::class.java))
        val deadline = SystemClock.elapsedRealtime() + 15_000
        var since = 0L
        while (true) {
            val running = manager.getRunningServices(Int.MAX_VALUE).firstOrNull { it.service == service }
            val now = SystemClock.elapsedRealtime()
            val matches = if (active) running?.foreground == true && running.started else running == null
            if (!matches) since = 0L
            else if (since == 0L) since = now
            else if (now - since >= 1_000) return
            if (now >= deadline) fail("Expected active=$active, started=${running?.started}, foreground=${running?.foreground}")
            SystemClock.sleep(100)
        }
    }

    private fun openHost() {
        session.open(Role.HOST)
        assertEquals(Role.HOST, session.role.value)
        assertEquals(LinkStep.STARTING, session.link.status.value.step)
    }

    private fun sendEnd(request: Long) {
        requireNotNull(app.startService(Intent(app, SyncService::class.java)
            .setAction(SyncService.END).putExtra(SyncService.SERVICE_ID, request)))
    }

    @Test fun immediateExitAndRestartBeforeFirstServiceCallback() {
        assumeTrue("Run on an emulator or explicitly pass -e allowPhysical true",
            Build.HARDWARE in setOf("ranchu", "goldfish") ||
                InstrumentationRegistry.getArguments().getString("allowPhysical") == "true")
        val activity = runner.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            ui {
                assertEquals(Role.HOME, session.role.value)
                openHost()
                session.leave()
            }
            awaitService(false)
            ui {
                assertEquals(Role.HOME, session.role.value)
                assertEquals(LinkStep.IDLE, session.link.status.value.step)
                session.open(Role.SOLO)
                assertEquals(Role.SOLO, session.role.value)
                session.leave()
            }
            awaitService(false)
            ui {
                session.open(Role.LISTENER)
                val search = session.searchId
                assertNotEquals(0L, search)
                assertEquals(0L, session.serviceId.value)
                // Return before RoomLink's queued connection job can open a socket.
                session.join(Endpoint("169.254.1.1"))
                assertEquals(LinkStep.CONNECTING, session.link.status.value.step)
                assertEquals(0L, session.searchId)
                session.backToSearch()
                assertNotEquals(0L, session.searchId)
                assertNotEquals(search, session.searchId)
            }
            awaitService(false)
            ui {
                assertEquals(Role.LISTENER, session.role.value)
                assertEquals(LinkStep.SEARCH, session.link.status.value.step)
                session.leave()
                assertEquals(0L, session.searchId)
                openHost()
                val cancelled = session.serviceId.value
                session.leave()
                openHost()
                assertNotEquals(cancelled, session.serviceId.value)
                // Simulate a notification action already in Android's queue.
                sendEnd(cancelled)
            }
            // An obsolete stop request must not tear down the replacement host.
            awaitService(true)
            ui {
                assertEquals(Role.HOST, session.role.value)
                sendEnd(session.serviceId.value)
            }
            awaitService(false)
            // Give Android time to deliver a delayed foreground-service exception.
            SystemClock.sleep(11_000)
            ui {
                assertEquals(Role.HOME, session.role.value)
                assertEquals(LinkStep.IDLE, session.link.status.value.step)
                assertNull(session.link.connection)
            }
            awaitService(false)
        } finally {
            ui {
                session.leave()
                activity.finish()
            }
        }
    }
}
