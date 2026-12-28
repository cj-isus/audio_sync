package ru.audiosynchronizer.service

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
    private lateinit var media: MediaSession
    private var last: NotificationState? = null
    private var lastPosition = -1L
    private var lastUpdate = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        locks = WakeLockManager(this)
        notifications = SyncNotification(this)
        media = MediaSession(this, "AudioSynchronizer")
        media.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = session.player.play()
            override fun onPause() = session.player.pause()
            override fun onStop() = endFromControls()
            override fun onSeekTo(pos: Long) = session.player.seek(pos * MS)
        })
        scope.launch {
            combine(session.role, session.link.status, session.player.status) { role, peer, state ->
                Triple(role, peer, state)
            }.collect { (role, peer, state) ->
                if (role != Role.HOME) render(role, peer, state)
            }
        }
        scope.launch {
            var active = SystemClock.elapsedRealtime()
            while (isActive) {
                val player = session.player.current
                val peer = session.link.status.value
                val work = player.playing || player.working ||
                    peer.step == LinkStep.SYNC || peer.step == LinkStep.RETURNING ||
                    (peer.recovering && peer.step != LinkStep.FAILED)
                locks.update(work)
                val now = SystemClock.elapsedRealtime()
                if (work) active = now
                if (now - active > 30 * 60_000L) {
                    session.leave("Сеанс завершён после 30 минут без воспроизведения.")
                    break
                }
                delay(1000)
            }
        }
    }

    private fun render(role: Role, peer: PeerState, state: PlayerState) {
        val view = NotificationState.from(role, peer, state)
        val playerVisible = state.track != null && !state.working
        if (last != view) {
            val types = if (Build.VERSION.SDK_INT < 29) 0 else {
                (if (role != Role.SOLO) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0) or
                    (if (role == Role.SOLO || state.playing) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            }
            try {
                ServiceCompat.startForeground(this, 17, notifications.build(view, media.sessionToken), types)
            } catch (_: RuntimeException) {
                session.leave("Android прервал фоновый сеанс. Откройте плеер заново.")
                stopSelf()
                return
            }
            media.isActive = playerVisible && !view.recovering
            media.setMetadata(MediaMetadata.Builder()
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
            media.setPlaybackState(PlaybackState.Builder().setActions(actions)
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
        if (!session.link.status.value.recovering) session.leave()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (session.role.value == Role.HOME) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            PAUSE -> session.player.pause()
            PLAY -> session.player.play()
            END -> endFromControls()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        session.leave()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        locks.update(false)
        notifications.revokeControls()
        media.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val END = "ru.audiosynchronizer.END"
        const val PAUSE = "ru.audiosynchronizer.PAUSE"
        const val PLAY = "ru.audiosynchronizer.PLAY"
        fun start(context: Context) { context.startForegroundService(Intent(context, SyncService::class.java)) }
        fun stop(context: Context) { context.stopService(Intent(context, SyncService::class.java)) }
    }
}
