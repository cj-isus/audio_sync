package ru.audiosynchronizer.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import ru.audiosynchronizer.MainActivity
import ru.audiosynchronizer.R
import ru.audiosynchronizer.network.LinkStep
import ru.audiosynchronizer.sync.*

data class NotificationState(val title: String, val subtitle: String, val pause: Boolean, val play: Boolean) {
    companion object {
        fun from(role: Role, step: LinkStep, player: PlayerState): NotificationState {
            val label = when {
                step == LinkStep.RETURNING -> "Восстанавливаем соединение"
                step == LinkStep.VERIFY -> "Сверьте код на телефонах"
                step == LinkStep.FAILED -> "Нет соединения"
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
            return NotificationState(player.track?.title ?: "Аудиосинхронизатор", label, player.playing,
                role != Role.LISTENER && player.canPlay && (role == Role.SOLO || step == LinkStep.ONLINE))
        }
    }
}

class SyncNotification(private val context: Context) {
    private val channel = "pair-playback"
    private val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    init {
        val c = NotificationChannel(channel, "Сеанс и плеер", NotificationManager.IMPORTANCE_LOW)
        c.setShowBadge(false)
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(c)
    }

    private fun command(action: String): PendingIntent = PendingIntent.getService(context, 0,
        Intent(context, SyncService::class.java).setAction(action), flags)

    fun build(state: NotificationState, token: MediaSession.Token): Notification {
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
        val builder = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(state.title)
            .setContentText(state.subtitle)
            .setContentIntent(open)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
        if (state.pause || state.play) {
            val icon = if (state.pause) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            val label = if (state.pause) "Пауза" else "Играть"
            builder.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, icon),
                label, command(if (state.pause) SyncService.PAUSE else SyncService.PLAY)).build())
        }
        builder.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, R.drawable.ic_stat),
            "Завершить", command(SyncService.END)).build())
        if (state.pause || state.play) {
            builder.setStyle(Notification.MediaStyle().setMediaSession(token).setShowActionsInCompactView(0, 1))
        }
        return builder.build()
    }
}
