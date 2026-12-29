package ru.audiosynchronizer.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import android.os.Build
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import ru.audiosynchronizer.App
import ru.audiosynchronizer.network.LinkStep
import ru.audiosynchronizer.network.PeerState
import ru.audiosynchronizer.protocol.MS
import ru.audiosynchronizer.sync.*

class SyncService : Service() {
    private val scope = MainScope()
    private val session by lazy { (application as App).session }
    private lateinit var locks: WakeLockManager
    private lateinit var notifications: SyncNotification
    private var media: MediaSession? = null
    private var last: NotificationState? = null
    private var lastPosition = -1L
    private var lastUpdate = 0L
    private var lastStartId = 0
    private var serviceId = 0L
    private var lastActive = 0L
    private val current get() = serviceId != 0L && serviceId == session.serviceId.value

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        locks = WakeLockManager(this)
        notifications = SyncNotification(this)
        scope.launch {
            // Read the live values on the main thread. A queued emission can
            // belong to an earlier session that has already been replaced.
            combine(session.serviceId, session.link.status, session.player.status) { _, _, _ -> Unit }
                .collect { refresh() }
        }
        scope.launch {
            while (isActive) {
                val player = session.player.current
                val peer = session.link.status.value
                val work = current && (player.playing || player.working ||
                    peer.step == LinkStep.SYNC || peer.step == LinkStep.RETURNING ||
                    (peer.recovering && peer.step != LinkStep.FAILED))
                locks.update(work)
                val now = SystemClock.elapsedRealtime()
                if (work) lastActive = now
                if (current && now - lastActive > 30 * 60_000L) {
                    session.leave("Сеанс завершён после 30 минут без воспроизведения.")
                }
                delay(1000)
            }
        }
    }

    // Android can reuse one Service instance for a queued restart. A controller
    // holds the MediaSession token, even while the old session is inactive.
    private fun mediaForSession(): MediaSession {
        media?.let { return it }
        val owner = serviceId
        val channel = MediaSession(this, "AudioSynchronizer")
        media = channel
        channel.setCallback(object : MediaSession.Callback() {
            private val active get() = media === channel && serviceId == owner && current

            override fun onPlay() { if (active) session.player.play() }
            override fun onPause() { if (active) session.player.pause() }
            override fun onStop() { if (active) endFromControls() }
            override fun onSeekTo(pos: Long) { if (active) session.player.seek(pos * MS) }
        })
        return channel
    }

    private fun releaseMedia() {
        val old = media ?: return
        media = null
        old.setCallback(null)
        old.release()
    }

    private fun finishRequest() {
        if (lastStartId == 0) return
        // A newer start may already be in Android's queue. Never stop that one.
        stopSelfResult(lastStartId)
        lastStartId = 0
        serviceId = 0L
        notifications.revokeControls()
        releaseMedia()
        locks.update(false)
    }

    private fun refresh() {
        if (lastStartId == 0) return
        if (!current) return finishRequest()
        render(session.role.value, session.link.status.value, session.player.current)
    }

    private inline fun promote(solo: Boolean, playing: Boolean, notification: () -> Notification): Boolean {
        val types = if (Build.VERSION.SDK_INT < 29) 0 else {
            (if (solo) 0 else ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) or
                (if (solo || playing) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        }
        return try {
            ServiceCompat.startForeground(this, 17, notification(), types)
            true
        } catch (_: RuntimeException) {
            if (current) session.leave("Android прервал фоновый сеанс. Откройте плеер заново.")
            finishRequest()
            false
        }
    }

    private fun render(role: Role, peer: PeerState, state: PlayerState) {
        val view = NotificationState.from(role, peer, state)
        val playerVisible = state.track != null && !state.working
        if (last != view) {
            val shown = promote(role == Role.SOLO, state.playing) {
                notifications.build(view, mediaForSession().sessionToken, serviceId)
            }
            if (!shown) return
            val channel = media ?: return
            channel.isActive = playerVisible && !view.recovering
            channel.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, view.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Аудиосинхронизатор")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationNs / MS).build())
        }
        val position = state.positionNs / MS
        val now = SystemClock.elapsedRealtime()
        if (playerVisible && (last != view || now - lastUpdate > 2000 ||
                kotlin.math.abs(lastPosition - position) > 2500 || (!state.playing && lastPosition != position))) {
            var actions = if (view.recovering) 0L else PlaybackState.ACTION_STOP
            if (view.pause) actions = actions or PlaybackState.ACTION_PAUSE
            if (view.play) actions = actions or PlaybackState.ACTION_PLAY
            if (role != Role.LISTENER && (view.pause || view.play)) actions = actions or PlaybackState.ACTION_SEEK_TO
            val playing = state.phase == Phase.PLAYING
            // A network status update can trigger render between two audio ticks.
            // Publish the time that belongs to this position, not the repaint time.
            val sampledAt = if (playing && state.sampledAtNs > 0) state.sampledAtNs / MS else now
            media?.setPlaybackState(PlaybackState.Builder().setActions(actions)
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    position, if (playing) 1f else 0f, sampledAt).build())
            lastPosition = position
            lastUpdate = now
        }
        last = view
    }

    // Android may still deliver the previous notification's action while replacing it.
    // Let the recovery screen confirm discarding the retained track in that case.
    private fun endFromControls() {
        if (current && !session.link.status.value.recovering) session.leave()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val request = intent?.getLongExtra(SERVICE_ID, 0L) ?: 0L
        if (intent?.action == START) {
            if (serviceId != request) releaseMedia()
            serviceId = request
            lastActive = SystemClock.elapsedRealtime()
            last = null
            // Back may have cancelled the session before onCreate. Android
            // still requires this start to promote synchronously before stop.
            if (current) refresh()
            else promote(intent.getBooleanExtra(SOLO, false), false) { notifications.closing() }
        } else if (current && request == serviceId) {
            when (intent?.action) {
                PAUSE -> session.player.pause()
                PLAY -> session.player.play()
                END -> endFromControls()
            }
        }
        if (!current) finishRequest()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        session.leave()
        finishRequest()
    }

    override fun onDestroy() {
        scope.cancel()
        locks.update(false)
        notifications.revokeControls()
        releaseMedia()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val START = "ru.audiosynchronizer.START"
        private const val SOLO = "solo"
        internal const val SERVICE_ID = "serviceId"
        const val END = "ru.audiosynchronizer.END"
        const val PAUSE = "ru.audiosynchronizer.PAUSE"
        const val PLAY = "ru.audiosynchronizer.PLAY"
        fun start(context: Context, id: Long, solo: Boolean) {
            val intent = Intent(context, SyncService::class.java).setAction(START)
                .putExtra(SERVICE_ID, id).putExtra(SOLO, solo)
            checkNotNull(context.startForegroundService(intent))
        }
    }
}
