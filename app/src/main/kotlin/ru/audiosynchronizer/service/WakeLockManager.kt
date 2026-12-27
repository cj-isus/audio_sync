package ru.audiosynchronizer.service

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock

/** Held only for an active transfer, time synchronization or playout. Bounded OS timeout. */
class WakeLockManager(context: Context) {
    private val cpu = context.getSystemService(PowerManager::class.java)
        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioSynchronizer:session")
        ?.apply { setReferenceCounted(false) }

    @Suppress("DEPRECATION")
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "AudioSynchronizer:audio")
        ?.apply { setReferenceCounted(false) }
    private var acquiredAt: Long? = null

    fun update(active: Boolean) {
        if (!active) {
            if (acquiredAt == null) return
            runCatching { if (cpu?.isHeld == true) cpu.release() }
            runCatching { if (wifi?.isHeld == true) wifi.release() }
            acquiredAt = null
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (acquiredAt?.let { now - it < 4 * 60_000 } == true) return
        acquiredAt = now
        runCatching { cpu?.acquire(5 * 60_000L) }
        runCatching { if (wifi?.isHeld == false) wifi.acquire() }
    }
}
