package ru.audiosynchronizer

import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import ru.audiosynchronizer.audio.CheckSignal
import ru.audiosynchronizer.audio.PcmSink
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
    private val interruptTransfer get() = args.getString("interruptTransfer") == "1"
    private val resumeTitle = "Проверка докачки"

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

    // Only the synthetic PCM inside this debug application's private cache.
    private fun evictTestTrack(prefix: String) {
        val track = requireNotNull(session.player.source)
        val file = track.file.canonicalFile
        assertEquals(File(app.cacheDir, "pair-pcm").canonicalFile, file.parentFile)
        assertTrue(file.name.startsWith(prefix) && file.extension == "pcm")
        assertTrue(track.available)
        assertTrue(file.delete())
        assertFalse(track.available)
    }

    private fun await(label: String, timeout: Long = 30_000, retryExpected: Boolean = false, done: () -> Boolean) {
        val limit = SystemClock.elapsedRealtime() + timeout
        while (!done()) {
            if (SystemClock.elapsedRealtime() > limit || peer.step == LinkStep.FAILED || (state.retrySend && !retryExpected)) {
                val issue = "FAIL $label step=${peer.step} phase=${state.phase} pos=${state.positionNs/MS} progress=${(state.progress*100).toInt()} peer=${peer.message} player=${state.notice}"
                event(issue)
                fail(issue)
            }
            SystemClock.sleep(35)
        }
    }

    // An optional larger transfer, entirely inside the debug app's own cache. Never
    // disable the device's network or touch the user's media when simulating drops.
    private fun hostInterruptedTransfer() {
        assertTrue(session.link.connection?.supportsResume == true)
        val track = PcmSink(File(app.cacheDir, "pair-pcm"), resumeTitle).use { sink ->
            repeat(4) { CheckSignal.write(sink) }
            sink.finish()
        }
        ui { session.player.replace(track); session.offer() }
        repeat(3) { index ->
            await("transfer drop $index", 60_000, retryExpected = true) { !session.link.online }
            await("transfer return $index", 60_000, retryExpected = true) { session.link.online }
        }
        await("manual retry", retryExpected = true) { state.retrySend && !state.working }
        assertSame(track, session.player.source)
        assertFalse(state.canPlay)
        SystemClock.sleep(900)
        assertTrue(state.retrySend && !state.working)
        event("RETRY_LIMIT")
        ui { session.offer(); session.offer() }
        await("resumed upload", 120_000) { state.phase == Phase.READY && !state.retrySend }
        assertTrue(session.lastResumeBytes in 1..track.meta.bytes)
        event("PARTIAL offset=${session.lastResumeBytes} total=${track.meta.bytes}")
        SystemClock.sleep(1100)
    }

    private fun listenerInterruptedTransfer() {
        var previous = 0L
        repeat(3) { index ->
            val s = runBlocking {
                withTimeout(60_000) {
                    session.player.status.first {
                        val meta = it.track
                        it.phase == Phase.RECEIVING && meta?.title == resumeTitle &&
                            it.progress > session.lastResumeBytes.toFloat() / meta.bytes
                    }
                }
            }
            assertTrue(s.progress < 1f)
            assertTrue(session.link.connection?.supportsResume == true)
            val offset = session.lastResumeBytes
            if (index == 0) assertEquals(0L, offset) else assertTrue(offset > previous)
            previous = offset
            ui { session.link.connection?.close() }
            await("partial drop $index") { !session.link.online }
            await("partial return $index", 60_000) { session.link.online }
        }
        await("resumed download", 120_000) { state.phase == Phase.READY && state.track?.title == resumeTitle }
        val track = requireNotNull(session.player.source)
        assertTrue(track.available)
        assertTrue(session.lastResumeBytes in (previous + 1)..track.meta.bytes)
        event("PARTIAL offset=${session.lastResumeBytes} total=${track.meta.bytes}")
    }

    // Exercise the controller's failure path on a live pair without changing the
    // device's audio route or system settings.
    private fun outputFailures(host: Boolean) {
        val connection = requireNotNull(session.link.connection)
        val track = requireNotNull(session.player.source)
        var fromNs = state.positionNs

        fun resume(label: String) {
            if (host) ui { session.player.play() }
            await("$label playback") {
                val s = state
                // The start anchor repeats the host's pause position on both devices.
                if (s.phase == Phase.COUNTDOWN) assertEquals(fromNs, s.positionNs)
                s.phase == Phase.PLAYING && s.positionNs > fromNs + 400 * MS && s.stats.signalFrames > 100
            }
            assertNull(state.notice)
            assertSame(connection, session.link.connection)
            assertSame(track, session.player.source)
        }

        resume("output check")
        for (faultOnHost in listOf(false, true)) {
            val label = if (faultOnHost) "OUTPUT_HOST" else "OUTPUT_GUEST"
            var injected = false
            if (host == faultOnHost) {
                // Allow the remote test to observe real playout before stopping this side.
                await("$label active") { state.phase == Phase.PLAYING && state.positionNs >= fromNs + 2300 * MS }
                ui {
                    if (state.phase == Phase.PLAYING && state.stats.signalFrames > 100 &&
                        session.link.online && session.link.connection === connection) {
                        session.player.problem(Fault.OUTPUT)
                        injected = true
                    }
                }
                assertTrue("Output failure requires active playback", injected)
            }
            await("$label pause") { state.phase == Phase.PAUSED && state.notice != null }
            // The listener may pause locally first. Let the authoritative anchor arrive
            // and check the position remains fixed until the host explicitly plays.
            SystemClock.sleep(900)
            val paused = state
            assertEquals(Phase.PAUSED, paused.phase)
            assertTrue(paused.positionNs > fromNs && paused.canPlay && session.link.online)
            assertSame(connection, session.link.connection)
            assertSame(track, session.player.source)
            fromNs = paused.positionNs
            event("${label}_PAUSED pos=${fromNs / MS} posNs=$fromNs injected=${if (injected) 1 else 0}")
            SystemClock.sleep(if (host) 1600L else 300L)
            assertEquals(Phase.PAUSED, state.phase)
            assertEquals(fromNs, state.positionNs)
            resume(label)
            report("${label}_RESUMED")
        }
        // Return to the paused state expected by the existing 11-second seek.
        if (host) {
            await("manual restart after host failure") {
                state.phase == Phase.PLAYING && state.positionNs >= fromNs + 2300 * MS
            }
            ui { session.player.pause() }
        }
        await("pause after output checks") { state.phase == Phase.PAUSED && state.notice == null }
        assertSame(connection, session.link.connection)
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
        val before = SystemClock.elapsedRealtimeNanos()
        val local = session.link.localTimeNs()
        assertTrue(local in before..SystemClock.elapsedRealtimeNanos())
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
        if (interruptTransfer) hostInterruptedTransfer()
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
        if (interruptTransfer) outputFailures(host = true)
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
        SystemClock.sleep(1000)
        val connection = session.link.connection
        evictTestTrack("out-")
        ui { session.player.play() }
        await("host cache cleared") { state.phase == Phase.EMPTY && state.notice != null }
        assertSame(connection, session.link.connection)
        assertTrue(session.link.online)
        event("CLEARED")
        SystemClock.sleep(800)
        ui { session.prepare(null) }
        await("cache reload",60_000) { state.phase == Phase.READY }
        // The listener has removed its own verified test file. Its first Prime
        // must trigger a reconnect, followed by a fresh copy without auto-play.
        SystemClock.sleep(1400)
        ui { session.player.play() }
        await("lost listener track") { peer.step != LinkStep.ONLINE }
        await("recovered listener",75_000) { session.link.online && state.phase == Phase.READY }
        event("RECOVERED")
        ui { session.player.seek(27 * SECOND); session.player.play() }
        await("play after eviction") { state.phase == Phase.PLAYING && state.stats.signalFrames > 100 }
        report("RELOADED")
        if (interruptTransfer) {
            runBlocking {
                withTimeout(12_000) {
                    session.player.status.first { it.phase == Phase.PLAYING && it.positionNs == it.durationNs }
                    withContext(Dispatchers.Main) { session.player.seek(24 * SECOND) }
                }
            }
            await("seek from tail") {
                state.phase == Phase.PLAYING && state.positionNs in 24 * SECOND..26 * SECOND && state.stats.signalFrames > 0
            }
            report("TAIL")
        }
        await("final end") { state.phase == Phase.ENDED }
        SystemClock.sleep(1200)
        event("PASS")
    }

    @Test fun listener() {
        connect(false)
        if (interruptTransfer) listenerInterruptedTransfer()
        await("receive",60_000) { state.track?.title == CheckSignal.TITLE && !state.working }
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
        if (interruptTransfer) outputFailures(host = false)
        await("seek") { state.positionNs == 11 * SECOND }
        report("SEEK")
        await("resumed") { state.phase == Phase.PLAYING && state.positionNs >= 13 * SECOND && state.stats.signalFrames > 0 }
        report("RESUMED")
        // Observe the brief READY state before the host sends its paused anchor.
        // Polling RESTORED alone would miss a jump to zero on the lock screen.
        val pendingPosition = runBlocking {
            val ready = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                withTimeout(55_000) { session.player.status.first { it.phase == Phase.READY } }
            }
            ui { session.link.connection?.close() }
            await("drop") { peer.step != LinkStep.ONLINE }
            val paused = state.positionNs
            report("INTERRUPTED")
            ready.await().positionNs.also { assertEquals(paused, it) }
        }
        assertTrue("Reused audio must retain its paused cursor", pendingPosition >= 11 * SECOND)
        event("REUSED pos=${pendingPosition / MS}")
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
        val connection = session.link.connection
        await("clear after eviction") { state.phase == Phase.EMPTY }
        assertSame(connection, session.link.connection)
        assertTrue(session.link.online)
        event("CLEARED")
        await("second copy",60_000) { state.phase == Phase.READY }
        val missing = session.player.source
        evictTestTrack("in-")
        await("listener cache drop") { peer.step != LinkStep.ONLINE }
        await("fresh listener copy",75_000) { session.link.online && state.track != null && !state.working }
        assertNotSame(missing, session.player.source)
        assertTrue(requireNotNull(session.player.source).available)
        event("RECOVERED")
        await("play after eviction") { state.phase == Phase.PLAYING && state.stats.signalFrames > 100 }
        report("RELOADED")
        if (interruptTransfer) {
            await("remote seek from tail") {
                state.phase == Phase.PLAYING && state.positionNs in 24 * SECOND..26 * SECOND && state.stats.signalFrames > 0
            }
            report("TAIL")
        }
        await("final end") { state.phase == Phase.ENDED }
        event("PASS")
    }
}
