package ru.audiosynchronizer.audio

import android.content.*
import android.media.*
import androidx.core.content.ContextCompat

class AudioFocus(private val context: Context, private val onLoss: () -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var active = false
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { change -> if (active && change < 0) onLoss() }
        .build()

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (active && intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onLoss()
        }
    }

    fun request(): Boolean {
        if (active) return true
        active = runCatching { manager?.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED }
            .getOrDefault(false)
        if (active) runCatching {
            ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        return active
    }

    fun release() {
        if (!active) return
        active = false
        runCatching { manager?.abandonAudioFocusRequest(request) }
        runCatching { context.unregisterReceiver(noisy) }
    }
}
