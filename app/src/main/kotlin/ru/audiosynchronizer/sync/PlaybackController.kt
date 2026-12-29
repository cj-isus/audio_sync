package ru.audiosynchronizer.sync

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.audiosynchronizer.audio.*
import ru.audiosynchronizer.network.PreparedTrack
import ru.audiosynchronizer.network.RoomLink
import ru.audiosynchronizer.protocol.*
import ru.audiosynchronizer.protocol.Message.*

/** Only this controller owns an audio handle. The listener must prime before the host sets T0. */
class PlaybackController(
    context: Context,
    private val scope: CoroutineScope,
    private val link: RoomLink,
    private val onMissingSource: (PreparedTrack) -> Unit,
    private val role: () -> Role
) {
    private val state = MutableStateFlow(PlayerState())
    val status = state.asStateFlow()
    val current get() = state.value
    var source: PreparedTrack? = null
        private set
    private var timeline = TimelineManager()
    private var device: AudioEngine? = null
    private val focus = AudioFocus(context) { scope.launch { pause("Звук приостановлен. Проверьте аудиовыход.") } }
    private var openJob: Job? = null
    private var tick: Job? = null
    private var guard: Job? = null
    private var waveform: Job? = null
    private var remoteReady = false
    private var listenerRevision = 0L
    private var awaitingAck: Long? = null
    private val host get() = role() == Role.HOST
    private val listener get() = role() == Role.LISTENER
    private val offset get() = if (listener) link.offsetNs else 0L
    private val now get() = link.localTimeNs() + offset

    fun update(f: (PlayerState) -> PlayerState) { state.value = f(current) }
    fun notice(message: String?) = update { it.copy(notice = message) }

    fun replace(track: PreparedTrack?, sending: Boolean = false) {
        stopAudio()
        waveform?.cancel()
        if (source !== track) source?.let { old -> scope.launch(Dispatchers.IO) { old.close() } }
        val reused = track != null && source === track
        val existingPeaks = if (reused) current.peaks else emptyList()
        // Keep the paused cursor visible while the host confirms the position.
        // Reset the revision even for identical PCM, as this can be a new selection.
        val displayPosition = if (reused && listener) current.positionNs else 0L
        source = track
        timeline = TimelineManager()
        listenerRevision = 0
        // The host may not publish READY even briefly until the peer has verified the PCM.
        val initial = when {
            track == null -> Phase.EMPTY
            sending -> Phase.SENDING
            else -> Phase.READY
        }
        state.value = PlayerState(initial, track?.meta, positionNs = displayPosition,
            delayMs = current.delayMs, output = current.output, peaks = existingPeaks)
        if (track != null && existingPeaks.isEmpty()) waveform = scope.launch {
            val shape = withContext(Dispatchers.IO) { runCatching { track.waveform() }.getOrDefault(emptyList()) }
            if (source === track) update { it.copy(peaks = shape) }
        }
    }

    fun clear() {
        replace(null)
        state.value = PlayerState()
    }

    fun configure(delayMs: Int = current.delayMs, output: Output = current.output) {
        update { it.copy(delayMs = delayMs.coerceIn(-MAX_TRIM_MS, MAX_TRIM_MS), output = output) }
        applySchedule()
    }

    fun play() {
        if (listener || !current.canPlay || (host && !link.online)) return
        val track = source ?: return
        if (!track.available) return onMissingSource(track)
        val id = timeline.arm()
        remoteReady = !host
        if (host) link.send(Prime(id))
        prepare(id)
    }

    fun primeFromHost(id: Long) {
        checkWire(listener && source != null && id > listenerRevision && !current.working)
        listenerRevision = id
        prepare(id)
    }

    private fun prepare(id: Long) {
        val audio = source ?: return
        stopAudio()
        update { it.copy(phase = Phase.PRIMING, stats = AudioStats(), notice = null) }
        if (!focus.request()) {
            problem(Fault.FOCUS)
            return
        }
        guard = scope.launch {
            delay(10_000)
            if (current.phase == Phase.PRIMING) problem(Fault.OUTPUT)
        }
        openJob = scope.launch(Dispatchers.IO) {
            var handle: AudioEngine? = null
            try {
                handle = AudioEngine(audio)
                val probe = handle
                withTimeoutOrNull(4500) {
                    do {
                        delay(25)
                        val stats = probe.stats()
                        if (stats.lost) break
                    } while (stats.callbacks < 2)
                }
                val ready = probe.stats()
                if (ready.lost || ready.callbacks < 2) throw AudioProblem("Нет ответа аудиовыхода.")
                withContext(Dispatchers.Main.immediate) {
                    if (source === audio && current.phase == Phase.PRIMING) {
                        device = probe
                        handle = null
                        update { it.copy(stats = ready) }
                        startTicker(probe)
                        if (listener) link.send(Primed(id)) else startIfReady(id)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                withContext(Dispatchers.Main.immediate) {
                    if (source === audio && current.phase == Phase.PRIMING) {
                        when {
                            audio.available -> problem(Fault.OUTPUT)
                            listener -> {
                                // The host can automatically supply a fresh copy on reconnect.
                                replace(null)
                                link.connection?.close()
                            }
                            else -> onMissingSource(audio)
                        }
                    }
                }
            } catch (_: LinkageError) {
                withContext(Dispatchers.Main.immediate) { if (source === audio) problem(Fault.OUTPUT) }
            } finally {
                handle?.close()
            }
        }
    }

    fun primed(id: Long) {
        checkWire(host)
        if (timeline.priming != id || current.phase != Phase.PRIMING) return
        remoteReady = true
        startIfReady(id)
    }

    private fun startIfReady(id: Long) {
        if (device == null || !remoteReady || (host && !link.online)) return
        val t = timeline.start(id, now, link.rttNs, current.positionNs, current.durationNs) ?: return
        schedule(t)
    }

    private fun schedule(t: Timeline) {
        guard?.cancel()
        link.connection?.playing = true
        update { it.copy(phase = Phase.COUNTDOWN, positionNs = t.fromNs, countdownNs = (t.atNs - now).coerceAtLeast(0)) }
        applySchedule()
        if (host) {
            awaitingAck = t.revision
            link.send(Anchor(t))
            guard = scope.launch {
                delay(timeline.ackWaitMs(t, now))
                if (awaitingAck == t.revision) pause("Второй телефон не подтвердил старт. Попробуйте ещё раз.")
            }
        }
    }

    fun acknowledge(id: Long) {
        if (awaitingAck == id) {
            awaitingAck = null
            guard?.cancel()
        }
    }

    fun accept(t: Timeline) {
        checkWire(listener && source != null && t.fromNs <= current.durationNs && t.atNs - now <= 3 * SECOND)
        if (!timeline.acceptForOutput(t, now, current.delayMs)) return
        listenerRevision = maxOf(listenerRevision, t.revision)
        if (t.playing) {
            if (device == null) {
                problem(Fault.OUTPUT)
                return
            }
            if (!timeline.timeline.playing) {
                // Withhold the Ack for this revision. An unversioned Pause could
                // cancel a newer play the host already started after its timeout.
                // Silence the output but keep it primed for a newer seek in flight.
                guard?.cancel()
                applySchedule()
                update { it.copy(phase = Phase.PRIMING, positionNs = t.fromNs, countdownNs = 0L) }
                guard = scope.launch {
                    delay(3000)
                    if (timeline.timeline.revision == t.revision && current.phase == Phase.PRIMING) {
                        pauseAt(t.fromNs, tellPeer = false)
                        notice("Команда пришла с задержкой. Нажмите «Играть» на первом телефоне ещё раз.")
                    }
                }
                return
            }
            schedule(t)
            link.send(Ack(t.revision))
        } else {
            stopAudio()
            update { it.copy(positionNs = t.fromNs, phase = phaseAt(t.fromNs, it.durationNs), countdownNs = 0) }
        }
    }

    private fun applySchedule() {
        device?.schedule(timeline.timeline, offset, current.delayMs, current.output)
    }

    private fun startTicker(handle: AudioEngine) {
        tick?.cancel()
        tick = scope.launch {
            val watchdog = OutputWatchdog()
            while (isActive && device === handle) {
                val stats = withContext(Dispatchers.IO) {
                    handle.stats().also { watchdog.observe(it, link.localTimeNs()) }
                }
                if (!isActive || device !== handle) break
                val failure = watchdog.failure(link.localTimeNs())
                if (failure != null) {
                    problem(Fault.OUTPUT, failure)
                    break
                }
                val t = timeline.timeline
                if (t.playing && current.phase != Phase.PRIMING) {
                    applySchedule()
                    val sampledAt = link.localTimeNs()
                    val time = sampledAt + offset
                    val remaining = (t.atNs - time).coerceAtLeast(0L)
                    val position = t.position(time, current.durationNs)
                    update {
                        it.copy(positionNs = position, sampledAtNs = sampledAt, countdownNs = remaining, stats = stats,
                            phase = if (remaining > 0) Phase.COUNTDOWN else Phase.PLAYING)
                    }
                    if (timeline.shouldFinish(time, current.durationNs, listener)) {
                        if (listener) {
                            stopAudio()
                            update { it.copy(phase = Phase.ENDED, positionNs = it.durationNs) }
                        } else pauseAt(current.durationNs)
                        break
                    }
                }
                delay(85)
            }
        }
    }

    fun seek(ns: Long) {
        if (host && !link.online) return
        if (listener || source == null || current.working || current.phase == Phase.PRIMING || current.retrySend) return
        val target = ns.coerceIn(0, current.durationNs)
        if (current.playing && target < current.durationNs) {
            val time = now
            // An older listener may already have released its output in the end-of-track
            // tail. Reopen both streams instead of asking it to seek a closed stream.
            if (host && timeline.timeline.position(time, current.durationNs) >= current.durationNs) {
                pauseAt(target)
                play()
            } else schedule(timeline.move(target, time, true, link.rttNs))
        } else pauseAt(target)
    }

    fun pause(message: String? = null, tellPeer: Boolean = true) {
        if (!current.playing) return
        val position = if (timeline.timeline.playing && current.phase != Phase.PRIMING)
            timeline.timeline.position(now, current.durationNs) else current.positionNs
        pauseAt(position, tellPeer)
        if (message != null) notice(message)
    }

    private fun pauseAt(ns: Long, tellPeer: Boolean = true) {
        stopAudio()
        if (!listener) {
            val t = timeline.pause(ns, now)
            if (host && link.online && tellPeer) link.send(Anchor(t))
        } else if (tellPeer && link.online) link.send(Pause)
        update { it.copy(phase = phaseAt(ns, it.durationNs), positionNs = ns, countdownNs = 0L) }
    }

    fun sendPosition() {
        if (source == null || !host || !link.online) return
        pauseAt(current.positionNs)
    }

    private fun phaseAt(position: Long, duration: Long) = when {
        position >= duration -> Phase.ENDED
        position == 0L -> Phase.READY
        else -> Phase.PAUSED
    }

    internal fun problem(fault: Fault, failure: OutputWatchdog.Failure? = null) {
        if (link.online) link.send(Problem(fault))
        // The host owns the timeline even when either side loses its speaker.
        // The listener sends only Problem and then accepts the host's paused anchor.
        if (current.playing) pause(tellPeer = host) else stopAudio()
        notice(when {
            fault == Fault.FOCUS -> "Не удалось получить аудиофокус. Завершите звонок или другое воспроизведение."
            failure == OutputWatchdog.Failure.STALLED -> "Аудиовыход не отвечает. Проверьте динамик или наушники и повторите."
            failure == OutputWatchdog.Failure.DISCONNECTED -> "Аудиовыход отключён. Выберите динамик или наушники и повторите."
            else -> "Аудиовыход недоступен. Проверьте динамик или наушники и повторите."
        })
    }

    private fun stopAudio() {
        link.connection?.playing = false
        guard?.cancel()
        awaitingAck = null
        openJob?.cancel()
        tick?.cancel()
        val handle = device
        device = null
        if (handle != null) {
            handle.schedule(Timeline(), 0, 0, Output.BOTH)
            scope.launch(Dispatchers.IO) { handle.close() }
        }
        focus.release()
    }
}
