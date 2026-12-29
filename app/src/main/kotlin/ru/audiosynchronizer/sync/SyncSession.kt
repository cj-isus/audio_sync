package ru.audiosynchronizer.sync

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.audiosynchronizer.audio.*
import ru.audiosynchronizer.network.*
import ru.audiosynchronizer.protocol.*
import ru.audiosynchronizer.protocol.Message.*
import ru.audiosynchronizer.service.SyncService
import java.io.Closeable
import java.io.File
import java.io.IOException

private const val MAX_INTERRUPTED_OFFERS = 3

/** Process-scoped controller, shared by Compose and the foreground service. The view may rotate
 * or open the Android picker without replacing the clock, socket or audio stream.
 */
class SyncSession(private val app: Context) : LinkEvents {
    private val scope = MainScope()
    private val currentRole = MutableStateFlow(Role.HOME)
    val role = currentRole.asStateFlow()
    // A search has no service, but needs a distinct owner for Android permission results.
    // Only the main thread advances this sequence. Rotating the screen keeps the same id.
    private var operationId = android.os.SystemClock.elapsedRealtimeNanos()
    internal val searchId: Long get() = if (role.value == Role.LISTENER &&
        link.status.value.step == LinkStep.SEARCH) operationId else 0L
    private val requestedService = MutableStateFlow(0L)
    internal val serviceId = requestedService.asStateFlow()
    val discovery = DiscoveryManager(app)
    val hotspot = HotspotManager(app)
    val link = RoomLink(scope, discovery, this)
    val player = PlaybackController(app, scope, link, ::clearMissingSource) { role.value }
    private val dir = File(app.cacheDir, "pair-pcm")
    private val storage = scope.async(Dispatchers.IO) {
        dir.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
        dir
    }
    private var preparation: Job? = null
    private var sender: Job? = null
    private var outgoingCommand: Job? = null
    private var clearPending = false
    private var interruptedOffers = 0
    private var deadline: Job? = null
    @Volatile private var incoming: FileTransfer? = null
    private var partial: FileTransfer? = null
    private var canRetain = false
    @Volatile var lastResumeBytes = 0L
        private set
    @Volatile private var ignoring = false
    private var chunksAt = 0L
    private val host get() = role.value == Role.HOST

    // Android may evict the cache directory itself while this process is alive.
    private suspend fun cacheDirectory() = storage.await().also {
        if (!it.isDirectory && !it.mkdirs() && !it.isDirectory) throw SpaceError()
    }

    fun open(value: Role) {
        if (role.value != Role.HOME || value == Role.HOME) return
        player.clear()
        currentRole.value = value
        when (value) {
            Role.HOST -> if (startService()) link.start()
            Role.LISTENER -> beginSearch()
            Role.SOLO -> if (startService()) prepare(null)
            Role.HOME -> Unit
        }
    }

    private fun beginSearch() {
        operationId++
        link.search()
    }

    private fun startService(): Boolean {
        return try {
            val id = ++operationId
            SyncService.start(app, id, role.value == Role.SOLO)
            requestedService.value = id
            true
        } catch (_: RuntimeException) {
            leave("Android не запустил сеанс. Откройте приложение и повторите.")
            false
        }
    }

    fun join(endpoint: Endpoint) {
        if (role.value == Role.LISTENER && link.status.value.step == LinkStep.SEARCH && startService())
            link.start(endpoint)
    }

    fun backToSearch() {
        if (role.value != Role.LISTENER) return
        requestedService.value = 0L
        cancelTransfers()
        player.clear()
        beginSearch()
    }

    fun leave(message: String? = null) {
        // Even a cancelled foreground start must publish before Android can stop it.
        requestedService.value = 0L
        link.reset()
        cancelTransfers()
        clearPending = false
        hotspot.stop()
        player.clear()
        currentRole.value = Role.HOME
        player.notice(message)
    }

    override fun paired() {
        if (!host) return
        if (clearPending) clearTrack(player.current.notice)
        else if (!player.current.retrySend) sendOffer()
    }

    override fun interrupted() {
        // A successful clock handshake resets the link retry count, but it does
        // not mean a large transfer has succeeded. Limit consecutive failures.
        val manual = host && player.current.phase == Phase.SENDING &&
            ++interruptedOffers >= MAX_INTERRUPTED_OFFERS
        cancelTransfers(interrupted = true)
        player.pause(tellPeer = false)
        if (manual) {
            player.update { it.copy(phase = Phase.READY, progress = 0f, retrySend = true,
                notice = "Передача несколько раз прерывалась. Проверьте Wi-Fi и нажмите «Отправить снова».") }
        } else if (player.current.working) {
            val track = player.source
            player.update { it.copy(phase = if (track != null) Phase.PAUSED else Phase.EMPTY,
                track = track?.meta, progress = 0f) }
        }
    }

    override fun endedByOther() = leave("На другом телефоне завершили сеанс.")

    // The foreground service id survives a rotation and reconnect, but changes
    // with the actual player session. Never save or queue an unclaimed URI.
    internal fun prepareSelection(owner: Long, uri: Uri): String? {
        val error = player.current.selectionError(owner, serviceId.value, role.value, link.online)
        if (error == null) prepare(uri)
        return error
    }

    fun prepare(uri: Uri?) {
        if (role.value != Role.SOLO && !(host && link.online)) return
        if (player.current.working) return
        player.pause()
        val previous = player.current
        player.update { it.copy(phase = Phase.DECODING, progress = 0f, notice = null) }
        preparation?.cancel()
        preparation = scope.launch(Dispatchers.IO) {
            var loaded: PreparedTrack? = null
            try {
                var last = 0L
                loaded = AudioSourceFactory.prepare(app, cacheDirectory(), uri) { fraction ->
                    val now = System.nanoTime()
                    if (now - last > 100 * MS) {
                        last = now
                        launch(Dispatchers.Main.immediate) {
                            if (player.current.phase == Phase.DECODING) player.update { it.copy(progress = fraction) }
                        }
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    player.replace(loaded, sending = host)
                    loaded = null
                    interruptedOffers = 0
                    if (host && link.online) sendOffer()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main.immediate) {
                    val message = when (e) {
                        is AudioProblem, is SpaceError -> e.message
                        is SecurityException -> "Доступ к файлу закрыт. Выберите его заново."
                        else -> "Не получилось открыть запись. Попробуйте обычный MP3, WAV, FLAC или AAC."
                    }
                    player.update {
                        previous.copy(notice = message, delayMs = it.delayMs, output = it.output)
                    }
                }
            } finally {
                loaded?.close()
            }
        }
    }

    fun cancelPreparation() {
        if (player.current.phase != Phase.DECODING) return
        preparation?.cancel()
        player.update { it.copy(phase = when {
            player.source == null -> Phase.EMPTY
            it.positionNs > 0L -> Phase.PAUSED
            else -> Phase.READY
        }, progress = 0f, track = player.source?.meta) }
    }

    fun offer() {
        if (!host || !link.online || player.current.working || player.current.playing) return
        interruptedOffers = 0
        sendOffer()
    }

    private fun sendOffer() {
        val track = player.source ?: return
        val owner = link.connection ?: return
        if (!track.available) return clearMissingSource(track)
        lastResumeBytes = 0
        player.update { it.copy(phase = Phase.SENDING, progress = 0f, notice = null, retrySend = false) }
        // A manual retry can follow a receiver error while the old producer
        // is still unwinding. Its last chunk must precede the next Offer.
        val previous = sender
        outgoingCommand = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            previous?.join()
            if (owner === link.connection && player.current.phase == Phase.SENDING && player.source === track) {
                sender = null
                owner.send(Offer(track.meta))
                transferDeadline(15_000)
            }
        }
    }

    private fun transferDeadline(ms: Long) {
        deadline?.cancel()
        val owner = link.connection ?: return
        deadline = scope.launch {
            delay(ms)
            if (owner === link.connection && player.current.phase in setOf(Phase.SENDING, Phase.RECEIVING, Phase.CLEARING))
                owner.close()
        }
    }

    private fun sendFile(offset: Long) {
        checkWire(host && player.current.phase == Phase.SENDING && sender == null)
        val track = player.source ?: throw ProtocolError()
        val connection = link.connection ?: return
        checkWire(offset == 0L || (connection.supportsResume && track.meta.canResumeAt(offset)))
        lastResumeBytes = offset
        player.update { it.copy(progress = offset.toFloat() / track.meta.bytes) }
        transferDeadline(30_000)
        sender = scope.launch(Dispatchers.IO) {
            val producer = coroutineContext.job
            try {
                var last = 0L
                FileTransfer.send(track, offset, connection::enqueue) { count ->
                    val now = System.nanoTime()
                    if (now - last >= 100 * MS || count == track.meta.bytes) {
                        last = now
                        launch(Dispatchers.Main.immediate) {
                            if (producer === sender && connection === link.connection && player.current.phase == Phase.SENDING &&
                                player.source === track) {
                                transferDeadline(30_000)
                                player.update { it.copy(progress = count.toFloat() / track.meta.bytes) }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: SourceUnavailable) {
                withContext(Dispatchers.Main.immediate) {
                    if (producer === sender && connection === link.connection && player.current.phase == Phase.SENDING) {
                        clearMissingSource(track)
                    }
                }
            } catch (_: Exception) {
                if (isActive) connection.close()
            }
        }
    }

    private suspend fun beginReceive(meta: Track) {
        checkWire(!host && incoming == null)
        val owner = link.connection ?: return
        val old = player.source
        lastResumeBytes = 0
        ignoring = false
        if (old?.meta == meta && old.available) {
            // Same PCM may belong to a brand new selection. The host will send a fresh
            // position after Ready, even on reconnect. Keep the file, reset the timeline.
            partial?.let(::release)
            partial = null
            player.replace(old)
            link.send(Ready(meta.hash))
            return
        }
        player.replace(null)
        var candidate = partial
        partial = null
        try {
            withContext(Dispatchers.IO + NonCancellable) {
                candidate = FileTransfer.open(cacheDirectory(), meta, candidate, owner.supportsResume)
            }
            if (owner !== link.connection) return
            val transfer = requireNotNull(candidate)
            incoming = transfer
            candidate = null
            canRetain = owner.supportsResume
            val offset = transfer.received
            lastResumeBytes = offset
            player.update { it.copy(phase = Phase.RECEIVING, track = meta,
                progress = offset.toFloat() / meta.bytes, notice = null) }
            chunksAt = 0L
            transferDeadline(30_000)
            owner.send(if (offset > 0) Resume(offset) else Accept)
        } catch (_: IOException) {
            if (owner === link.connection) receiveError(Fault.SPACE)
        } finally {
            // Handle cancellation between the IO block and return to the main thread.
            candidate?.let(::release)
        }
    }

    override suspend fun receiveChunk(link: ConnectionManager, data: ByteArray) {
        val transfer = incoming
        if (link !== this.link.connection || ignoring) return
        transfer ?: throw ProtocolError()
        try {
            transfer.put(data)
            val now = System.nanoTime()
            if (now - chunksAt >= 100 * MS || transfer.received == transfer.track.bytes) {
                chunksAt = now
                // Progress is informational. Do not stall the socket reader behind a busy UI.
                val ratio = transfer.received.toFloat() / transfer.track.bytes
                scope.launch(Dispatchers.Main.immediate) {
                    if (incoming === transfer && this@SyncSession.link.connection === link) {
                        player.update { it.copy(progress = ratio) }
                        transferDeadline(30_000)
                    }
                }
            }
        } catch (e: IOException) {
            withContext(Dispatchers.Main.immediate) {
                if (incoming === transfer && this@SyncSession.link.connection === link)
                    receiveError(if (e is ProtocolError) Fault.CORRUPT else Fault.SPACE)
            }
        }
    }

    private suspend fun finishReceive() {
        if (ignoring) return
        val owner = link.connection ?: return
        val transfer = incoming ?: throw ProtocolError()
        deadline?.cancel()
        var completed: PreparedTrack? = null
        try {
            withContext(Dispatchers.IO + NonCancellable) { completed = transfer.finish() }
            if (incoming !== transfer || owner !== link.connection) return
            val received = requireNotNull(completed)
            incoming = null
            player.replace(received)
            completed = null
            owner.send(Ready(received.meta.hash))
        } catch (_: IOException) {
            if (incoming === transfer && owner === link.connection) receiveError(Fault.CORRUPT)
        } finally {
            completed?.let(::release)
        }
    }

    private fun release(data: Closeable) {
        scope.launch(Dispatchers.IO) { data.close() }
    }

    private fun receiveError(fault: Fault) {
        ignoring = true
        incoming?.let(::release)
        incoming = null
        lastResumeBytes = 0
        deadline?.cancel()
        player.replace(null)
        player.notice(if (fault == Fault.SPACE) "Освободите место на телефоне и попросите повторить отправку."
            else "Запись не прошла проверку. Попросите повторить отправку.")
        link.send(Problem(fault))
    }

    fun discard() {
        if (!host || player.current.phase != Phase.SENDING) return
        clearTrack(null)
    }

    private fun clearMissingSource(track: PreparedTrack) {
        if (player.source !== track) return
        clearTrack("Временная копия недоступна. Выберите трек ещё раз.")
    }

    private fun clearTrack(message: String?) {
        val oldSender = sender
        cancelTransfers()
        player.replace(null)
        player.notice(message)
        if (!host) return
        // A dropped Clear (or its reply) must be retried after reconnect.
        clearPending = true
        val owner = link.connection ?: return
        // Drain the cancelled producer before Clear. Its last chunk must not be sent
        // after the next Offer. The peer echoes Clear once its receiver is detached.
        player.update { it.copy(phase = Phase.CLEARING) }
        transferDeadline(15_000)
        outgoingCommand = scope.launch {
            oldSender?.join()
            if (link.connection === owner && link.online) owner.send(Clear)
        }
    }

    private fun cancelTransfers(interrupted: Boolean = false) {
        preparation?.cancel()
        sender?.cancel()
        outgoingCommand?.cancel()
        deadline?.cancel()
        if (interrupted && canRetain && incoming != null) {
            partial = incoming
        } else {
            incoming?.let(::release)
        }
        incoming = null
        canRetain = false
        if (!interrupted) {
            partial?.let(::release)
            partial = null
            interruptedOffers = 0
            lastResumeBytes = 0
        }
        ignoring = false
    }

    override suspend fun control(packet: Message) {
        when (packet) {
            is Offer -> beginReceive(packet.track)
            Accept -> if (player.current.phase == Phase.SENDING) sendFile(0L)
            is Resume -> if (player.current.phase == Phase.SENDING) sendFile(packet.offset)
            End -> { checkWire(!host); finishReceive() }
            is Ready -> {
                checkWire(host)
                val track = player.source
                if (player.current.phase == Phase.SENDING && track?.meta?.hash == packet.hash) {
                    if (!track.available) return clearMissingSource(track)
                    deadline?.cancel()
                    interruptedOffers = 0
                    player.update { it.copy(phase = Phase.READY, progress = 1f, notice = null) }
                    player.sendPosition()
                }
            }
            Clear -> {
                checkWire(!host || player.current.phase == Phase.CLEARING)
                cancelTransfers()
                if (host) {
                    clearPending = false
                    player.update { it.copy(phase = Phase.EMPTY) }
                } else {
                    player.replace(null)
                    link.send(Clear)
                }
            }
            is Prime -> player.primeFromHost(packet.revision)
            is Primed -> player.primed(packet.revision)
            is Anchor -> player.accept(packet.timeline)
            is Ack -> { checkWire(host); player.acknowledge(packet.revision) }
            Pause -> { checkWire(host); player.pause(byListener = true) }
            is Problem -> {
                when (packet.reason) {
                    Fault.SPACE, Fault.CORRUPT, Fault.CANCELLED -> {
                        checkWire(host)
                        if (player.current.phase != Phase.SENDING) return
                        sender?.cancel()
                        deadline?.cancel()
                        lastResumeBytes = 0
                        player.update { it.copy(phase = Phase.READY, retrySend = true, notice =
                            if (packet.reason == Fault.SPACE) "На втором телефоне недостаточно места."
                            else "Передача прервалась. Попробуйте отправить трек снова.") }
                    }
                    Fault.FOCUS, Fault.OUTPUT -> {
                        player.pause(tellPeer = host)
                        player.notice(if (packet.reason == Fault.FOCUS)
                            "На другом телефоне звук занят. Завершите звонок или другое воспроизведение."
                        else "Другой телефон не смог воспроизвести звук. Проверьте динамик и повторите.")
                    }
                }
            }
            else -> throw ProtocolError()
        }
    }
}
