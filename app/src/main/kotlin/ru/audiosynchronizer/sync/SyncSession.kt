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
import java.io.File
import java.io.IOException

/** Process-scoped controller, shared by Compose and the foreground service. The view may rotate
 * or open the Android picker without replacing the clock, socket or audio stream.
 */
class SyncSession(private val app: Context) : LinkEvents {
    private val scope = MainScope()
    private val currentRole = MutableStateFlow(Role.HOME)
    val role = currentRole.asStateFlow()
    val discovery = DiscoveryManager(app)
    val hotspot = HotspotManager(app)
    val link = RoomLink(scope, discovery, this)
    val player = PlaybackController(app, scope, link) { role.value }
    private val dir = File(app.cacheDir, "pair-pcm")
    private val storage = scope.async(Dispatchers.IO) {
        if (!dir.exists()) dir.mkdirs()
        dir.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
        dir
    }
    private var preparation: Job? = null
    private var sender: Job? = null
    private var clearing: Job? = null
    private var deadline: Job? = null
    @Volatile private var incoming: FileTransfer? = null
    @Volatile private var ignoring = false
    private var chunksAt = 0L
    private val host get() = role.value == Role.HOST

    fun open(value: Role) {
        if (role.value != Role.HOME || value == Role.HOME) return
        player.clear()
        currentRole.value = value
        when (value) {
            Role.HOST -> if (startService()) link.start()
            Role.LISTENER -> link.search()
            Role.SOLO -> if (startService()) prepare(null)
            Role.HOME -> Unit
        }
    }

    private fun startService(): Boolean {
        return try {
            SyncService.start(app)
            true
        } catch (_: RuntimeException) {
            leave("Android не запустил сеанс. Откройте приложение и повторите.")
            false
        }
    }

    fun join(endpoint: Endpoint) {
        if (role.value == Role.LISTENER && startService()) link.start(endpoint)
    }

    fun backToSearch() {
        if (role.value != Role.LISTENER) return
        cancelTransfers()
        player.clear()
        link.search()
        SyncService.stop(app)
    }

    fun leave(message: String? = null) {
        link.reset()
        cancelTransfers()
        hotspot.stop()
        player.clear()
        currentRole.value = Role.HOME
        SyncService.stop(app)
        player.notice(message)
    }

    override fun paired() {
        if (host && player.source != null) offer()
    }

    override fun interrupted() {
        cancelTransfers()
        player.pause(tellPeer = false)
        if (player.current.working) {
            val track = player.source
            player.update { it.copy(phase = if (track != null) Phase.PAUSED else Phase.EMPTY,
                track = track?.meta, progress = 0f) }
        }
    }

    override fun endedByOther() = leave("На другом телефоне завершили сеанс.")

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
                loaded = AudioSourceFactory.prepare(app, storage.await(), uri) { fraction ->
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
                    if (host && link.online) offer()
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
                    player.update { previous.copy(notice = message) }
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
        val track = player.source ?: return
        if (!host || !link.online) return
        player.update { it.copy(phase = Phase.SENDING, progress = 0f, notice = null, retrySend = false) }
        link.send(Offer(track.meta))
        transferDeadline(15_000)
    }

    private fun transferDeadline(ms: Long) {
        deadline?.cancel()
        deadline = scope.launch {
            delay(ms)
            if (player.current.phase in setOf(Phase.SENDING, Phase.RECEIVING, Phase.CLEARING)) link.connection?.close()
        }
    }

    private fun sendFile() {
        checkWire(host && player.current.phase == Phase.SENDING && sender?.isActive != true)
        val track = player.source ?: throw ProtocolError()
        val connection = link.connection ?: return
        transferDeadline(30_000)
        sender = scope.launch(Dispatchers.IO) {
            try {
                var last = 0L
                FileTransfer.send(track, connection::enqueue) { count ->
                    val now = System.nanoTime()
                    if (now - last >= 100 * MS || count == track.meta.bytes) {
                        last = now
                        launch(Dispatchers.Main.immediate) {
                            if (connection === link.connection && player.current.phase == Phase.SENDING &&
                                player.source === track) {
                                transferDeadline(30_000)
                                player.update { it.copy(progress = count.toFloat() / track.meta.bytes) }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                connection.close()
            }
        }
    }

    private suspend fun beginReceive(meta: Track) {
        checkWire(!host && incoming == null)
        val old = player.source
        ignoring = false
        if (old?.meta == meta && old.file.length() == meta.bytes) {
            // Same PCM may belong to a brand new selection. The host will send a fresh
            // position after Ready, even on reconnect. Keep the file, reset the timeline.
            player.replace(old)
            link.send(Ready(meta.hash))
            return
        }
        player.replace(null)
        val owner = link.connection
        val transfer = try {
            withContext(Dispatchers.IO + NonCancellable) { FileTransfer(storage.await(), meta) }
        } catch (_: IOException) {
            receiveError(Fault.SPACE)
            return
        }
        if (owner == null || owner !== link.connection) {
            transfer.close()
            return
        }
        incoming = transfer
        player.update { it.copy(phase = Phase.RECEIVING, track = meta, progress = 0f, notice = null) }
        chunksAt = 0L
        transferDeadline(30_000)
        link.send(Accept)
    }

    override suspend fun receiveChunk(link: ConnectionManager, data: ByteArray) {
        if (link !== this.link.connection || ignoring) return
        val transfer = incoming ?: throw ProtocolError()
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
                if (incoming === transfer) receiveError(if (e is ProtocolError) Fault.CORRUPT else Fault.SPACE)
            }
        }
    }

    private suspend fun finishReceive() {
        if (ignoring) return
        val transfer = incoming ?: throw ProtocolError()
        deadline?.cancel()
        try {
            val received = withContext(Dispatchers.IO + NonCancellable) { transfer.finish() }
            if (incoming !== transfer) {
                received.close()
                return
            }
            incoming = null
            player.replace(received)
            link.send(Ready(received.meta.hash))
        } catch (_: IOException) {
            if (incoming === transfer) receiveError(Fault.CORRUPT)
        }
    }

    private fun receiveError(fault: Fault) {
        ignoring = true
        incoming?.let { scope.launch(Dispatchers.IO) { it.close() } }
        incoming = null
        deadline?.cancel()
        player.replace(null)
        player.notice(if (fault == Fault.SPACE) "Освободите место на телефоне и попросите повторить отправку."
            else "Запись не прошла проверку. Попросите повторить отправку.")
        link.send(Problem(fault))
    }

    fun discard() {
        if (!host || player.current.phase != Phase.SENDING) return
        val owner = link.connection ?: return
        val oldSender = sender
        cancelTransfers()
        player.replace(null)
        // Drain the cancelled producer before Clear. Its last chunk must not be sent
        // after the next Offer. The peer echoes Clear once its receiver is detached.
        player.update { it.copy(phase = Phase.CLEARING) }
        transferDeadline(15_000)
        clearing = scope.launch {
            oldSender?.join()
            if (link.connection === owner && link.online) owner.send(Clear)
        }
    }

    private fun cancelTransfers() {
        preparation?.cancel()
        sender?.cancel()
        clearing?.cancel()
        deadline?.cancel()
        incoming?.let { scope.launch(Dispatchers.IO) { it.close() } }
        incoming = null
        ignoring = false
    }

    override suspend fun control(packet: Message) {
        when (packet) {
            is Offer -> beginReceive(packet.track)
            Accept -> if (player.current.phase == Phase.SENDING) sendFile()
            End -> { checkWire(!host); finishReceive() }
            is Ready -> {
                checkWire(host)
                if (player.current.phase == Phase.SENDING && player.source?.meta?.hash == packet.hash) {
                    deadline?.cancel()
                    player.update { it.copy(phase = Phase.READY, progress = 1f, notice = null) }
                    player.sendPosition()
                }
            }
            Clear -> {
                checkWire(!host || player.current.phase == Phase.CLEARING)
                cancelTransfers()
                player.replace(null)
                if (!host) link.send(Clear)
            }
            is Prime -> player.primeFromHost(packet.revision)
            is Primed -> player.primed(packet.revision)
            is Anchor -> player.accept(packet.timeline)
            is Ack -> { checkWire(host); player.acknowledge(packet.revision) }
            Pause -> { checkWire(host); player.pause("Второй телефон поставил на паузу.") }
            is Problem -> {
                when (packet.reason) {
                    Fault.SPACE, Fault.CORRUPT, Fault.CANCELLED -> {
                        checkWire(host)
                        if (player.current.phase != Phase.SENDING) return
                        sender?.cancel()
                        deadline?.cancel()
                        player.update { it.copy(phase = Phase.READY, retrySend = true, notice =
                            if (packet.reason == Fault.SPACE) "На втором телефоне недостаточно места."
                            else "Передача прервалась. Попробуйте отправить трек снова.") }
                    }
                    Fault.FOCUS, Fault.OUTPUT -> {
                        player.pause(tellPeer = false)
                        player.notice("Другой телефон не смог воспроизвести звук. Проверьте динамик и повторите.")
                    }
                }
            }
            else -> throw ProtocolError()
        }
    }
}
