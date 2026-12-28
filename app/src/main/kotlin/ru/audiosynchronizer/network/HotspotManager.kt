package ru.audiosynchronizer.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class HotspotInfo(
    val ssid: String? = null,
    val passphrase: String? = null,
    val starting: Boolean = false,
    val error: String? = null,
    val stoppedBySystem: Boolean = false
)

class HotspotManager(private val context: Context) {
    private val state = MutableStateFlow(HotspotInfo())
    val info = state.asStateFlow()
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var generation = 0

    @SuppressLint("MissingPermission") // Both API-specific grants are checked below.
    @Suppress("DEPRECATION")
    fun start() {
        if (state.value.starting || reservation != null) return
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            fail("Для точки доступа нужно разрешение. Можно подключить телефоны к одной сети Wi-Fi.")
            return
        }
        val request = ++generation
        val handler = Handler(Looper.getMainLooper())
        state.value = HotspotInfo(starting = true)
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(result: WifiManager.LocalOnlyHotspotReservation) {
                if (request != generation) {
                    runCatching { result.close() }
                    return
                }
                val data = runCatching {
                    if (Build.VERSION.SDK_INT >= 30) {
                        val config = result.softApConfiguration
                        val ssid = if (Build.VERSION.SDK_INT >= 33) config.wifiSsid?.toString()?.removeSurrounding("\"")
                                   else config.ssid
                        ssid to config.passphrase
                    } else {
                        val config = result.wifiConfiguration
                        config?.SSID?.removeSurrounding("\"") to config?.preSharedKey?.removeSurrounding("\"")
                    }
                }.getOrNull()
                if (data?.first.isNullOrBlank() || data?.second.isNullOrBlank()) {
                    runCatching { result.close() }
                    fail("Телефон не показал параметры сети. Включите точку в настройках или используйте общий Wi-Fi.")
                    return
                }
                reservation = result
                state.value = HotspotInfo(data?.first, data?.second)
            }

            override fun onStopped() {
                if (generation == request) {
                    val wasRunning = reservation != null
                    reservation = null
                    fail("Точка доступа выключена. Подключитесь к Wi-Fi или создайте её снова.", wasRunning)
                }
            }

            override fun onFailed(reason: Int) {
                if (request == generation) fail(when (reason) {
                    ERROR_NO_CHANNEL -> "Сейчас нет свободного канала. Выберите общую сеть Wi-Fi."
                    ERROR_TETHERING_DISALLOWED -> "Настройки телефона запрещают раздачу. Используйте общую сеть Wi-Fi."
                    ERROR_INCOMPATIBLE_MODE -> "Уже включена другая раздача. Подключите второй телефон к ней."
                    else -> "Не получилось создать точку доступа. Попробуйте общую сеть Wi-Fi."
                })
            }
        }
        try {
            val wifi = requireNotNull(context.applicationContext.getSystemService(WifiManager::class.java))
            wifi.startLocalOnlyHotspot(callback, handler)
            handler.postDelayed({
                if (generation == request && state.value.starting)
                    fail("Нет ответа от Wi-Fi. Попробуйте снова или создайте точку в настройках телефона.")
            }, 15_000)
        } catch (_: SecurityException) {
            fail("Проверьте разрешение на Wi-Fi и включите геолокацию для точки доступа в настройках Android.")
        } catch (_: Exception) {
            fail("Точка доступа недоступна. Подключите телефоны к общей сети Wi-Fi.")
        }
    }

    private fun fail(reason: String, stoppedBySystem: Boolean = false) {
        ++generation
        state.value = HotspotInfo(error = reason, stoppedBySystem = stoppedBySystem)
    }

    fun stop() {
        ++generation
        runCatching { reservation?.close() }
        reservation = null
        state.value = HotspotInfo()
    }
}
