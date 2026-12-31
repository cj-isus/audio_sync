package ru.audiosynchronizer.network

import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.audiosynchronizer.protocol.*
import ru.audiosynchronizer.protocol.Message.*
import ru.audiosynchronizer.sync.ClockSynchronizer
import java.net.BindException
import java.net.SocketTimeoutException

enum class LinkStep { IDLE, SEARCH, STARTING, WAIT, CONNECTING, VERIFY, SYNC, ONLINE, RETURNING, FAILED }

data class PeerState(
    val step: LinkStep = LinkStep.IDLE,
    val peerName: String = "",
    val code: String = "",
    val confirmed: Boolean = false,
    val pin: String? = null,
    val rttNs: Long = 0,
    val jitterNs: Long = 0,
    val samples: Int = 0,
    val message: String? = null,
    val attempt: Int = 0,
    val recovering: Boolean = false
)

interface LinkEvents {
    fun paired()
    fun interrupted()
    fun endedByOther()
    suspend fun control(packet: Message)
    suspend fun receiveChunk(link: ConnectionManager, data: ByteArray)
}

/** All room state is owned by the main dispatcher. A unique transport guards every async callback. */
class RoomLink(
    private val scope: CoroutineScope,
    private val discovery: DiscoveryManager,
    private val events: LinkEvents
) {
    private val state = MutableStateFlow(PeerState())
    val status = state.asStateFlow()
    @Volatile var connection: ConnectionManager? = null
        private set
    private var identity: PeerTls? = null
    private var target: Endpoint? = null
    private var trusted: String? = null
    private var candidate: String? = null
    private var peerConfirmed = false
    private var clock = ClockSynchronizer()
    private var task: Job? = null
    private var probes: Job? = null
    private var timeout: Job? = null
    private var generation = 0L
    private var recovery: ReconnectWindow? = null
    private var recoveryTimer: Job? = null
    private var pendingWake: CompletableDeferred<Unit>? = null
    private var left = false
    private var lastGoodSample = 0L
    @Volatile private var lastDataAt = 0L
    val isHost get() = target == null
    val online get() = state.value.step == LinkStep.ONLINE
    val rttNs get() = state.value.rttNs
    // Both endpoints can sleep independently on pause. Keep one timebase from packet
    // stamping through the Android media session and the native output callback.
    fun localTimeNs(): Long = SystemClock.elapsedRealtimeNanos()
    val offsetNs get() = if (isHost) 0L else clock.offsetAt(localTimeNs())

    fun search() {
        reset()
        state.value = PeerState(LinkStep.SEARCH)
    }

    fun setSearchVisible(visible: Boolean) {
        // A late lifecycle callback must not cancel advertising or a recovery.
        if (state.value.step != LinkStep.SEARCH) return
        if (visible) discovery.discover() else discovery.stopAll()
    }

    fun start(endpoint: Endpoint? = null) {
        reset()
        target = endpoint
        state.value = PeerState(if (isHost) LinkStep.STARTING else LinkStep.CONNECTING)
        val token = generation
        task = scope.launch {
            try {
                identity = withContext(Dispatchers.IO) { PeerTls.create() }
                if (token == generation) connect()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (token == generation) fail("Не удалось создать защищённое соединение. Повторите попытку.")
            }
        }
    }

    fun retry() {
        if (state.value.step != LinkStep.FAILED) return
        if (trusted != null) beginRecovery()
        if (identity == null) start(target) else connect()
    }

    private fun beginRecovery(): ReconnectWindow {
        recovery?.let { return it }
        val window = ReconnectWindow(isHost, SystemClock.elapsedRealtime())
        recovery = window
        recoveryTimer = scope.launch {
            delay(window.remainingMs(SystemClock.elapsedRealtime()))
            if (recovery === window) expired()
        }
        fun advertiseOrFind() {
            if (isHost) identity?.let { discovery.publish(it.pin.take(4).uppercase()) }
            else discovery.discover()
        }
        advertiseOrFind()
        // A Wi-Fi address is only a hint. It may arrive before the first wait,
        // while a socket is connecting, or never (e.g. a restricted device).
        discovery.wifiReturn.watch {
            if (recovery === window) {
                if (discovery.status.value.warning != null) advertiseOrFind()
                if (!isHost) pendingWake?.complete(Unit)
            }
        }
        return window
    }

    private fun stopRecovery() {
        recovery = null
        recoveryTimer?.cancel()
        recoveryTimer = null
        pendingWake = null
        discovery.wifiReturn.stop()
        discovery.stopAll()
    }

    private fun expired() {
        generation++
        timeout?.cancel()
        probes?.cancel()
        connection?.close()
        connection = null
        task?.cancel()
        fail(if (isHost) "Второй телефон не вернулся." else "Первый телефон не отвечает.")
    }

    private fun connect() {
        val cert = identity ?: return
        val window = recovery
        if (window?.remainingMs(SystemClock.elapsedRealtime()) == 0L) return expired()
        val token = ++generation
        val resume = window != null
        val address = target?.let { endpoint ->
            window?.destination(endpoint, requireNotNull(trusted), discovery.status.value.found) ?: endpoint
        }
        val link = ConnectionManager(cert, address, if (isHost) "Первый телефон" else "Второй телефон",
            trusted, ::localTimeNs, prepareSocket = discovery.wifiRoute::bind)
        connection?.close()
        connection = link
        clock = ClockSynchronizer()
        lastDataAt = 0L
        candidate = null
        peerConfirmed = false
        left = false
        val step = when {
            resume -> LinkStep.RETURNING
            isHost -> LinkStep.STARTING
            else -> LinkStep.CONNECTING
        }
        state.value = PeerState(step, pin = if (isHost) cert.pin else null,
            attempt = window?.attempt ?: 0, recovering = resume)
        task = scope.launch {
            var failure: Exception? = null
            try {
                link.run(
                    onListening = {
                        withContext(Dispatchers.Main.immediate) {
                            if (generation == token && !resume && !link.isClosed) {
                                state.value = state.value.copy(step = LinkStep.WAIT)
                                discovery.publish(cert.pin.take(4).uppercase())
                            }
                        }
                    },
                    onLink = { pin, code, name ->
                        withContext(Dispatchers.Main.immediate) {
                            if (token == generation && connection === link && !link.isClosed) {
                                if (resume) target = address else discovery.stopAll()
                                candidate = pin
                                state.value = state.value.copy(step = LinkStep.VERIFY, code = code, peerName = name)
                                if (resume) {
                                    armTimeout(10_000, "Нет подтверждения от другого телефона.")
                                    confirm()
                                } else armTimeout(90_000, "Время сверки истекло. Подключитесь ещё раз.")
                            }
                        }
                    },
                    onPacket = { msg, receivedAt ->
                        if (msg is Data) {
                            checkWire(!isHost && online && connection === link)
                            lastDataAt = receivedAt
                            events.receiveChunk(link, msg.bytes)
                        } else withContext(Dispatchers.Main.immediate) {
                            // The transport can time out while this command waits for Main.
                            // A Leave already in flight still ends this specific session.
                            if (token == generation && connection === link && (!link.isClosed || msg == Leave)) {
                                dispatch(msg, receivedAt)
                            }
                        }
                    }
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                failure = e
            } finally {
                link.close()
                if (token == generation && connection === link) {
                    // A queued Leave may have been discarded with stale commands.
                    left = left || link.peerLeft
                    disconnected(failure)
                }
            }
        }
    }

    private fun armTimeout(ms: Long, message: String) {
        timeout?.cancel()
        val token = generation
        timeout = scope.launch {
            delay(ms)
            if (generation == token) {
                // A failed handshake consumes time in the same recovery window.
                // Let the transport's finally block start another attempt.
                if (recovery != null) {
                    connection?.close()
                    return@launch
                }
                generation++
                connection?.close()
                connection = null
                probes?.cancel()
                fail(message)
            }
        }
    }

    fun confirm() {
        if (state.value.step != LinkStep.VERIFY || state.value.confirmed) return
        state.value = state.value.copy(confirmed = true)
        send(Confirm)
        checkPair()
    }

    private fun checkPair() {
        if (!peerConfirmed || !state.value.confirmed || state.value.step != LinkStep.VERIFY) return
        trusted = candidate
        state.value = state.value.copy(step = LinkStep.SYNC, code = "")
        armTimeout(17_000, "Не удалось сверить часы. Попробуйте сеть с меньшей задержкой.")
        if (!isHost) {
            val owner = connection ?: return
            lastGoodSample = localTimeNs()
            probes = scope.launch {
                while (isActive && connection === owner) {
                    // Audio blocks can queue probes behind them. A large file is still
                    // making progress while these high-RTT samples are being filtered.
                    if (localTimeNs() - maxOf(lastGoodSample, lastDataAt) > 12 * SECOND) {
                        owner.close()
                        break
                    }
                    owner.send(Ping(0))
                    delay(if (clock.ready) 900 else 90)
                }
            }
        }
    }

    private fun onlineNow() {
        if (state.value.step != LinkStep.SYNC) return
        timeout?.cancel()
        if (recovery?.remainingMs(SystemClock.elapsedRealtime()) == 0L) return expired()
        stopRecovery()
        state.value = state.value.copy(step = LinkStep.ONLINE, attempt = 0, recovering = false)
        events.paired()
    }

    private suspend fun dispatch(msg: Message, now: Long) {
        when (msg) {
            Leave -> left = true
            Confirm -> {
                checkWire(state.value.step == LinkStep.VERIFY && !peerConfirmed)
                peerConfirmed = true
                checkPair()
            }
            is Pong -> {
                checkWire(!isHost && (online || state.value.step == LinkStep.SYNC))
                if (clock.observe(msg.t1, msg.t2, msg.t3, now)) {
                    val quality = Quality(clock.roundTripNs, clock.count, clock.jitterNs)
                    state.value = state.value.copy(rttNs = quality.rttNs, samples = quality.samples, jitterNs = quality.jitterNs)
                    if (clock.ready) {
                        lastGoodSample = now
                        send(quality)
                        onlineNow()
                    }
                }
            }
            is Quality -> {
                checkWire(isHost && (online || state.value.step == LinkStep.SYNC) &&
                    msg.samples >= ClockSynchronizer.MIN_SAMPLES && msg.rttNs <= 240 * MS && msg.jitterNs <= 35 * MS)
                state.value = state.value.copy(rttNs = msg.rttNs, samples = msg.samples, jitterNs = msg.jitterNs)
                onlineNow()
            }
            else -> {
                checkWire(online)
                events.control(msg)
            }
        }
    }

    private fun disconnected(error: Exception?) {
        val wasOnline = online
        val confirmed = trusted != null
        timeout?.cancel()
        probes?.cancel()
        connection = null
        if (wasOnline) events.interrupted()
        if (left && confirmed) {
            events.endedByOther()
            return
        }
        // A wrong or stale endpoint must never replace a trusted peer. Before
        // authentication it can only fail this attempt. A protocol error from
        // the authenticated participant remains terminal.
        if (confirmed && (error !is ProtocolError || candidate == null)) {
            val window = beginRecovery()
            val waitMs = window.nextDelayMs(SystemClock.elapsedRealtime()) ?: return expired()
            val token = generation
            state.value = PeerState(step = LinkStep.RETURNING, attempt = window.attempt, recovering = true)
            val wake = CompletableDeferred<Unit>()
            pendingWake = wake
            task = scope.launch {
                withTimeoutOrNull(waitMs) { wake.await() }
                if (pendingWake === wake) pendingWake = null
                if (generation == token && recovery === window) connect()
            }
            return
        }
        fail(when {
            left -> "На другом телефоне отменили подключение."
            error is ProtocolError -> error.message ?: "Проверьте версию приложения на обоих телефонах."
            error is BindException -> "Адрес занят. Закройте другую копию приложения и повторите."
            error is SocketTimeoutException -> "Нет ответа. Проверьте, что оба телефона в одной сети Wi-Fi."
            confirmed -> "Связь прервалась. Проверьте Wi-Fi. Позиция сохранена до выхода."
            else -> "Не получилось соединиться. Откройте пару на первом телефоне и проверьте сеть."
        })
    }

    private fun fail(reason: String) {
        stopRecovery()
        state.value = PeerState(step = LinkStep.FAILED, message = reason, recovering = trusted != null)
    }

    fun send(message: Message) { connection?.send(message) }

    fun reset() {
        generation++
        val old = connection
        val oldTask = task
        connection = null
        if (old != null && state.value.step in setOf(LinkStep.VERIFY, LinkStep.SYNC, LinkStep.ONLINE)) {
            old.send(Leave)
            scope.launch(Dispatchers.IO) {
                delay(400)
                old.close()
                oldTask?.cancel()
            }
        } else {
            old?.close()
            oldTask?.cancel()
        }
        task = null
        timeout?.cancel()
        probes?.cancel()
        stopRecovery()
        identity = null
        trusted = null
        candidate = null
        target = null
        state.value = PeerState()
    }
}
