package ru.audiosynchronizer

import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import ru.audiosynchronizer.network.*
import ru.audiosynchronizer.protocol.*
import ru.audiosynchronizer.sync.*
import java.io.File

/** Test-only entry point. The desktop runner compares both codes before confirming either. */
class PairTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val app = instrumentation.targetContext.applicationContext as App
    private val session get() = app.session
    private val state get() = session.player.current
    private val peer get() = session.link.status.value
    private val events get() = File(app.filesDir,"pair-events")
    private val permit get() = File(app.filesDir,"pair-approve")

    private fun ui(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun event(text: String) {
        events.appendText(text + "\n")
        println(text)
    }
    private fun report(label: String) {
        val s = state
        val stats = s.stats
        event("$label pos=${s.positionNs/MS} rendered=${stats.renderedNs/MS} callbacks=${stats.callbacks} signal=${stats.signalFrames} xruns=${stats.xruns} latencyNs=${stats.latencyNs} rttNs=${peer.rttNs}")
    }

    private fun await(label: String, timeout: Long = 30_000, done: () -> Boolean) {
        val limit = SystemClock.elapsedRealtime() + timeout
        while (!done()) {
            if (SystemClock.elapsedRealtime() > limit || peer.step == LinkStep.FAILED || state.retrySend) {
                val issue = "FAIL $label step=${peer.step} phase=${state.phase} pos=${state.positionNs/MS} progress=${(state.progress*100).toInt()} peer=${peer.message} player=${state.notice}"
                event(issue)
                fail(issue)
            }
            SystemClock.sleep(35)
        }
    }

    @Before fun init() {
        Assume.assumeTrue(args.getString("pair") == "1")
        events.writeText("")
        permit.delete()
        instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @After fun finish() {
        if (args.getString("pair") == "1") {
            ui { session.leave() }
            permit.delete()
        }
    }

    private fun connect(host: Boolean) {
        if (host) {
            ui { session.open(Role.HOST) }
            await("listen") { peer.step == LinkStep.WAIT }
            val address = DiscoveryManager.addresses(false).firstOrNull()
            event("LISTEN ${address ?: "-"} ${peer.pin}")
        } else {
            val ep = Endpoint(requireNotNull(args.getString("address")), requireNotNull(args.getString("pin")))
            ui { session.open(Role.LISTENER); session.join(ep) }
        }
        await("verify",90_000) { peer.step == LinkStep.VERIFY }
        val code = peer.code.filter(Char::isDigit)
        event("VERIFY $code")
        await("approval",75_000) { permit.isFile && permit.readText().trim() == code }
        ui { session.link.confirm() }
        await("clock") { peer.step == LinkStep.ONLINE }
        report("PAIRED")
    }

    @Test fun host() {
        connect(true)
        // Cancel immediately after the offer, including when Accept is still in flight.
        runBlocking {
            withTimeout(30_000) {
                ui { session.prepare(null) }
                session.player.status.first { it.phase == Phase.SENDING }
                withContext(Dispatchers.Main) { session.discard() }
                session.player.status.first { it.phase == Phase.EMPTY }
            }
        }
        assertTrue(session.link.online)
        event("CANCELLED")
        ui { session.prepare(null) }
        await("track",60_000) { peer.step == LinkStep.ONLINE && state.phase == Phase.READY }
        report("VERIFIED")
        event("HASH " + requireNotNull(state.track).hash)
        ui { session.player.play() }
        await("first playout") { state.phase == Phase.PLAYING && state.stats.signalFrames > 100 }
        report("FIRST")
        await("pause from listener") { state.phase == Phase.PAUSED }
        report("PAUSED")
        // Leave the authoritative pause visible while the remote observes its reply.
        SystemClock.sleep(1900)
        ui { session.player.seek(11 * SECOND) }
        SystemClock.sleep(1600)
        ui { session.player.play() }
        await("seek playback") { state.phase == Phase.PLAYING && state.positionNs > 11*SECOND && state.stats.signalFrames > 0 }
        report("RESUMED")
        await("forced drop") { peer.step != LinkStep.ONLINE }
        report("INTERRUPTED")
        await("reconnect",55_000) { peer.step == LinkStep.ONLINE && state.phase == Phase.PAUSED }
        report("RESTORED")
        assertTrue(state.positionNs >= 11*SECOND)
        SystemClock.sleep(900)
        ui { session.player.seek(27*SECOND); session.player.play() }
        await("end") { state.phase == Phase.ENDED }
        report("ENDED")
        assertTrue(state.stats.signalFrames > 0)
        SystemClock.sleep(900)
        // Same bytes, new timeline starting from revision 1. The peer must not reject
        // this start as a delayed packet from the previous selection.
        ui { session.prepare(null) }
        await("same track") { peer.step == LinkStep.ONLINE && state.phase == Phase.READY }
        ui { session.player.seek(28*SECOND); session.player.play() }
        await("replay") { state.phase == Phase.PLAYING && state.stats.signalFrames > 0 }
        report("REPLAY")
        await("replay end") { state.phase == Phase.ENDED }
        SystemClock.sleep(1600)
        event("PASS")
    }

    @Test fun listener() {
        connect(false)
        await("receive",60_000) { state.track != null && !state.working }
        val original = session.player.source
        event("HASH " + requireNotNull(state.track).hash)
        await("audible frames") { state.phase == Phase.PLAYING && state.positionNs > 3*SECOND && state.stats.signalFrames > 100 }
        report("FIRST")
        ui { session.player.pause() }
        await("pause") { state.phase == Phase.PAUSED }
        report("LOCAL_PAUSE")
        SystemClock.sleep(750)
        assertEquals(Phase.PAUSED, state.phase)
        report("PAUSED")
        await("seek") { state.positionNs == 11 * SECOND }
        report("SEEK")
        await("resumed") { state.phase == Phase.PLAYING && state.positionNs >= 13 * SECOND && state.stats.signalFrames > 0 }
        report("RESUMED")
        ui { session.link.connection?.close() }
        await("drop") { peer.step != LinkStep.ONLINE }
        report("INTERRUPTED")
        // ONLINE may precede the new offer. A reused track resets the output stats
        // before it receives the host's authoritative position.
        await("restored",55_000) {
            peer.step == LinkStep.ONLINE && state.phase == Phase.PAUSED && state.stats.callbacks == 0L
        }
        assertSame("Verified audio should survive reconnect",original,session.player.source)
        report("RESTORED")
        await("end") { state.phase == Phase.ENDED }
        report("ENDED")
        assertTrue(state.stats.signalFrames > 0)
        await("replay") { state.phase == Phase.PLAYING && state.stats.signalFrames > 0 }
        assertSame("Repeated selection should reuse verified audio",original,session.player.source)
        report("REPLAY")
        await("replay end") { state.phase == Phase.ENDED }
        event("PASS")
    }
}
