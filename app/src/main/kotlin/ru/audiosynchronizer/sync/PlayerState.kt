package ru.audiosynchronizer.sync

import ru.audiosynchronizer.audio.AudioStats
import ru.audiosynchronizer.protocol.*

enum class Role { HOME, HOST, LISTENER, SOLO }
enum class Phase { EMPTY, DECODING, SENDING, RECEIVING, CLEARING, READY, PRIMING, COUNTDOWN, PLAYING, PAUSED, ENDED }

data class PlayerState(
    val phase: Phase = Phase.EMPTY,
    val track: Track? = null,
    val progress: Float = 0f,
    val positionNs: Long = 0,
    val sampledAtNs: Long = 0,
    val countdownNs: Long = 0,
    val delayMs: Int = 0,
    val output: Output = Output.BOTH,
    val stats: AudioStats = AudioStats(),
    val peaks: List<Float> = emptyList(),
    val notice: String? = null,
    val retrySend: Boolean = false,
    val pausedByListener: Boolean = false
) {
    val playing get() = phase == Phase.PLAYING || phase == Phase.COUNTDOWN || phase == Phase.PRIMING
    val working get() = phase in setOf(Phase.DECODING, Phase.SENDING, Phase.RECEIVING, Phase.CLEARING)
    val canPlay get() = track != null && !working && !playing && !retrySend
    val durationNs get() = track?.durationNs ?: 0L

    internal fun selectionError(owner: Long, active: Long, role: Role, online: Boolean): String? = when {
        owner == 0L || owner != active || (role != Role.HOST && role != Role.SOLO) ->
            "Прежний сеанс завершён. Откройте нужный плеер и выберите файл заново."
        role == Role.HOST && !online ->
            "Связь с другим телефоном прервалась. Когда пара подключится, выберите файл заново."
        working -> "Дождитесь окончания подготовки текущей записи и выберите файл заново."
        else -> null
    }

    internal fun preparingOutput() = copy(
        phase = Phase.PRIMING, stats = AudioStats(), notice = null, pausedByListener = false
    )

    // A normal pause belongs to the position. Keep any independent error visible.
    internal fun stoppedAt(ns: Long, byListener: Boolean = false): PlayerState {
        val next = when {
            ns >= durationNs -> Phase.ENDED
            ns == 0L -> Phase.READY
            else -> Phase.PAUSED
        }
        return copy(phase = next, positionNs = ns, countdownNs = 0L,
            pausedByListener = byListener && next != Phase.ENDED)
    }
}
