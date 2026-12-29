package ru.audiosynchronizer.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper

class HotspotManager(private val context: Context) {
    private val requests = HotspotRequests()
    val info = requests.info

    @SuppressLint("MissingPermission") // Both API-specific grants are checked below.
    @Suppress("DEPRECATION")
    fun start() {
        val request = requests.begin() ?: return
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            request.failed("Для точки доступа нужно разрешение. Можно подключить телефоны к одной сети Wi-Fi.")
            return
        }
        val handler = Handler(Looper.getMainLooper())
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(result: WifiManager.LocalOnlyHotspotReservation) {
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
                request.started(result, data?.first, data?.second)
            }

            override fun onStopped() {
                request.failed("Точка доступа выключена. Подключитесь к Wi-Fi или создайте её снова.")
            }

            override fun onFailed(reason: Int) {
                request.failed(when (reason) {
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
            handler.postDelayed({ request.timeout() }, 15_000)
        } catch (_: SecurityException) {
            request.failed(if (Build.VERSION.SDK_INT >= 33)
                "Проверьте разрешение «Устройства поблизости» в настройках приложения."
            else "Проверьте разрешение на местоположение и включите геолокацию в настройках Android.")
        } catch (_: IllegalStateException) {
            request.failed("Android пока не готов создать точку доступа. Подождите несколько секунд и попробуйте снова.")
        } catch (_: Exception) {
            request.failed("Точка доступа недоступна. Подключите телефоны к общей сети Wi-Fi.")
        }
    }

    fun stop() = requests.stop()
}
