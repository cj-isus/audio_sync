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
    val attempt: Int = 0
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
    private var attempt = 0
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
        discovery.discover()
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
        attempt = 0
        if (identity == null) start(target) else connect()
    }

    private fun connect() {
        val cert = identity ?: return
        val token = ++generation
        val resume = trusted != null
        val link = ConnectionManager(cert, target, if (isHost) "Первый телефон" else "Второй телефон",
            trusted, ::localTimeNs)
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
        state.value = PeerState(step, pin = if (isHost) cert.pin else null, attempt = attempt)
        task = scope.launch {
            var failure: Exception? = null
            try {
                link.run(
                    onListening = {
                        withContext(Dispatchers.Main.immediate) {
                            if (generation == token && !resume) {
                                state.value = state.value.copy(step = LinkStep.WAIT)
                                discovery.publish(cert.pin.take(4).uppercase())
                            }
                        }
                    },
                    onLink = { pin, code, name ->
                        withContext(Dispatchers.Main.immediate) {
                            if (token == generation) {
                                discovery.stopAll()
                                candidate = pin
                                state.value = state.value.copy(step = LinkStep.VERIFY, code = code, peerName = name)
                                armTimeout(90_000, "Время сверки истекло. Подключитесь ещё раз.")
                                if (resume) confirm()
                            }
                        }
                    },
                    onPacket = { msg, receivedAt ->
                        if (msg is Data) {
                            checkWire(!isHost && online && connection === link)
                            lastDataAt = receivedAt
                            events.receiveChunk(link, msg.bytes)
                        } else withContext(Dispatchers.Main.immediate) {
                            if (token == generation) dispatch(msg, receivedAt)
                        }
                    }
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                failure = e
            } finally {
                link.close()
                if (token == generation) disconnected(failure)
            }
        }
        if (resume && isHost) armTimeout(30_000, "Второй телефон не вернулся. Проверьте сеть и повторите.")
    }

    private fun armTimeout(ms: Long, message: String) {
        timeout?.cancel()
        val token = generation
        timeout = scope.launch {
            delay(ms)
            if (generation == token) {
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
            lastGoodSample = localTimeNs()
            probes = scope.launch {
                while (isActive) {
                    // Audio blocks can queue probes behind them. A large file is still
                    // making progress while these high-RTT samples are being filtered.
                    if (localTimeNs() - maxOf(lastGoodSample, lastDataAt) > 12 * SECOND) {
                        connection?.close()
                        break
                    }
                    send(Ping(0))
                    delay(if (clock.ready) 900 else 90)
                }
            }
        }
    }

    private fun onlineNow() {
        if (state.value.step != LinkStep.SYNC) return
        timeout?.cancel()
        attempt = 0
        state.value = state.value.copy(step = LinkStep.ONLINE, attempt = 0)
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
        discovery.stopAll()
        if (wasOnline || confirmed) events.interrupted()
        if (left && confirmed) {
            events.endedByOther()
            return
        }
        if (confirmed && attempt < 6 && error !is ProtocolError && error !is BindException) {
            attempt++
            val token = generation
            state.value = PeerState(step = LinkStep.RETURNING, attempt = attempt)
            task = scope.launch {
                delay(if (isHost) 250L else 750L + attempt * 450L)
                if (generation == token) connect()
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
        state.value = PeerState(step = LinkStep.FAILED, message = reason)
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
        attempt = 0
        identity = null
        trusted = null
        candidate = null
        target = null
        discovery.stopAll()
        state.value = PeerState()
    }
}
