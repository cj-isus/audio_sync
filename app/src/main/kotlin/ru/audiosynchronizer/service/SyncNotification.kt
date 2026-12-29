package ru.audiosynchronizer.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import ru.audiosynchronizer.MainActivity
import ru.audiosynchronizer.R
import ru.audiosynchronizer.network.LinkStep
import ru.audiosynchronizer.network.PeerState
import ru.audiosynchronizer.sync.*

data class NotificationState(
    val title: String, val subtitle: String, val pause: Boolean, val play: Boolean, val recovering: Boolean
) {
    companion object {
        fun from(role: Role, peer: PeerState, player: PlayerState): NotificationState {
            val step = peer.step
            val label = when {
                step == LinkStep.FAILED -> "Нет соединения"
                peer.recovering || step == LinkStep.RETURNING -> "Восстанавливаем пару"
                step == LinkStep.VERIFY -> "Сверьте код на телефонах"
                role != Role.SOLO && step != LinkStep.ONLINE -> "Подключение по Wi-Fi"
                player.phase == Phase.SENDING -> "Отправляем звук"
                player.phase == Phase.CLEARING -> "Отменяем передачу"
                player.phase == Phase.RECEIVING -> "Получаем звук"
                player.phase == Phase.DECODING -> "Подготовка аудио"
                player.phase == Phase.PLAYING -> if (role == Role.SOLO) "На этом телефоне" else "Играют два телефона"
                player.playing -> "Запускаем звук"
                player.phase == Phase.PAUSED -> "На паузе"
                player.phase == Phase.ENDED -> "Трек завершён"
                player.retrySend -> "Повторите передачу в плеере"
                player.track != null -> "Готово к воспроизведению"
                role == Role.SOLO -> "Выберите запись"
                else -> "Пара подключена"
            }
            return NotificationState(player.track?.title ?: "Аудиосинхронизатор", label,
                player.playing && !peer.recovering,
                role != Role.LISTENER && player.canPlay && (role == Role.SOLO || step == LinkStep.ONLINE),
                peer.recovering)
        }
    }
}

class SyncNotification(private val context: Context) {
    private val channel = "pair-playback"
    private val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    private val controls = mutableMapOf<String, PendingIntent>()
    private var serviceId = 0L

    init {
        val c = NotificationChannel(channel, "Сеанс и плеер", NotificationManager.IMPORTANCE_LOW)
        c.setShowBadge(false)
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(c)
    }

    private fun command(action: String) = controls.getOrPut(action) {
        val intent = Intent(context, SyncService::class.java).setAction(action).putExtra(SyncService.SERVICE_ID, serviceId)
        PendingIntent.getService(context, serviceId.hashCode(), intent, flags)
    }

    // Replacing a notification alone does not revoke commands held by the system UI.
    fun revokeControls() {
        controls.values.forEach { it.cancel() }
        controls.clear()
    }

    private fun builder() = Notification.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_stat)
        .setShowWhen(false)
        .setOnlyAlertOnce(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setOngoing(true)

    fun closing(): Notification = builder()
        .setContentTitle("Аудиосинхронизатор")
        .setContentText("Завершаем сеанс")
        .build()

    fun build(state: NotificationState, token: MediaSession.Token, request: Long): Notification {
        if (state.recovering || serviceId != request) revokeControls()
        serviceId = request
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
        val builder = builder()
            .setContentTitle(state.title)
            .setContentText(state.subtitle)
            .setContentIntent(open)
        if (state.pause || state.play) {
            val icon = if (state.pause) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            val label = if (state.pause) "Пауза" else "Играть"
            builder.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, icon),
                label, command(if (state.pause) SyncService.PAUSE else SyncService.PLAY)).build())
        }
        // While reconnecting, route the user to the screen that confirms discarding the track.
        builder.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, R.drawable.ic_stat),
            if (state.recovering) "Открыть" else "Завершить",
            if (state.recovering) open else command(SyncService.END)).build())
        if (state.pause || state.play) {
            builder.setStyle(Notification.MediaStyle().setMediaSession(token).setShowActionsInCompactView(0, 1))
        }
        return builder.build()
    }
}
