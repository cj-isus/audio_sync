package ru.audiosynchronizer.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import ru.audiosynchronizer.network.*
import ru.audiosynchronizer.protocol.Endpoint
import ru.audiosynchronizer.sync.Role
import ru.audiosynchronizer.sync.SyncSession
import ru.audiosynchronizer.ui.theme.*

@Composable
fun PairScreen(session: SyncSession, role: Role, peer: PeerState, back: () -> Unit) {
    val host = role == Role.HOST
    val accent = if (host) Amber else Mint
    val label = when {
        peer.recovering -> if (host) "Первый телефон" else "Второй телефон"
        host -> "Создать пару"
        else -> "Подключиться"
    }
    // A trusted pair verifies its identity and synchronizes its clocks automatically.
    val step = if (peer.recovering && peer.step != LinkStep.FAILED) LinkStep.RETURNING else peer.step
    val guidance = if (host && peer.recovering && session.hotspot.info.collectAsStateWithLifecycle().value.stoppedBySystem)
        "Точка доступа выключена. Включите раздачу в настройках и подключите второй телефон или выберите общую сеть Wi-Fi."
    else "Верните оба телефона в одну сеть Wi-Fi."
    when (step) {
        LinkStep.SEARCH -> Join(session, back)
        LinkStep.WAIT -> Host(session, peer.pin, back)
        LinkStep.VERIFY -> Page {
            TopBar("Проверка пары",back)
            Heading("Сверьте код", "На обоих экранах должны быть одинаковые цифры. Подтвердите совпадение на каждом телефоне.")
            Sheet(if (host) Copper else Pine,accent.copy(alpha=.24f)) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Center) {
                    Symbol(Mark.PHONES,accent,Modifier.size(52.dp))
                }
                Text(peer.code,Modifier.fillMaxWidth(),textAlign=TextAlign.Center,
                    color=accent,fontWeight=FontWeight.Bold,fontSize=44.sp, lineHeight=54.sp,letterSpacing=2.sp)
                Text(if (host) "Первый телефон" else "Второй телефон",Modifier.fillMaxWidth(),
                    textAlign=TextAlign.Center,color=Paper,fontSize=16.sp)
            }
            if (peer.confirmed) Status("Ждём подтверждения на другом телефоне",accent,true)
            else Action("Код совпадает",Mark.SHIELD,accent) { session.link.confirm() }
            Action("Отменить подключение",tint=Muted,filled=false) { session.leave() }
        }
        LinkStep.FAILED -> Page {
            TopBar(label,back)
            Heading("Нет соединения",peer.message)
            if (peer.recovering) {
                Info("$guidance Если кнопка «Попробовать снова» есть на обоих экранах, нажмите её сначала на первом телефоне, затем на втором.")
            }
            Action("Попробовать снова",Mark.AGAIN,accent) { session.link.retry() }
            if (peer.recovering) {
                Info("Если первый телефон сменил IP-адрес и повтор не помог, завершите сеанс и создайте пару заново.")
                Action("Завершить сеанс",filled=false,tint=Muted,click=back)
            } else {
                if (!host) Action("Найти другую пару",filled=false) { session.backToSearch() }
                Action("На главную",filled=false,tint=Muted) { session.leave() }
            }
        }
        else -> Page {
            TopBar(label,back)
            val (title,details) = when (step) {
                LinkStep.SYNC -> "Сверяем часы" to "Измеряем задержку сети перед запуском звука."
                LinkStep.RETURNING -> "Восстанавливаем пару" to
                    "$guidance После подключения звук останется на паузе."
                LinkStep.CONNECTING -> "Ищем первый телефон" to "На первом телефоне оставьте открытым экран «Создать пару»."
                else -> "Открываем пару" to "Готовим защищённое соединение по Wi-Fi."
            }
            Heading(title,details)
            LinearProgressIndicator(modifier=Modifier.fillMaxWidth(),color=accent,trackColor=Line)
            if (step == LinkStep.RETURNING) {
                if (!host && peer.attempt > 0) Info("Попытка ${peer.attempt}")
                Action("Завершить сеанс",tint=Muted,filled=false,click=back)
            } else {
                Action("Отменить",tint=Muted,filled=false) { session.leave() }
            }
        }
    }
}

private fun Context.granted(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

@Composable
private fun PermissionHelp(permission: String, dismiss: () -> Unit) {
    val context = LocalContext.current
    val camera = permission == Manifest.permission.CAMERA
    var approximate by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        // Returning from Settings only updates the hint. Starting a device needs a new tap.
        if (context.granted(permission)) dismiss()
        else approximate = !camera && Build.VERSION.SDK_INT in 31..32 &&
            context.granted(Manifest.permission.ACCESS_COARSE_LOCATION)
    }
    val message = when {
        camera -> "Для сканирования разрешите доступ к камере. Без камеры выберите пару в списке или введите адрес."
        Build.VERSION.SDK_INT >= 33 -> "Для точки доступа разрешите «Устройства поблизости» в настройках приложения."
        approximate -> "Разрешено только приблизительное местоположение. Для точки доступа включите точное местоположение в разрешениях приложения."
        else -> "Для точки доступа разрешите доступ к точному местоположению. Приложение не определяет ваши координаты."
    }
    Notice(message, dismiss)
    Action("Настройки приложения", tint = if (camera) Mint else Amber, filled = false) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        runCatching { context.startActivity(intent) }.onFailure {
            Toast.makeText(context, "Откройте разрешения приложения в настройках Android.", Toast.LENGTH_LONG).show()
        }
    }
}

@Composable
private fun Host(session: SyncSession, pin: String?, back: () -> Unit) {
    val hotspot by session.hotspot.info.collectAsStateWithLifecycle()
    val search by session.discovery.status.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var manualError by remember { mutableStateOf<String?>(null) }
    var denied by rememberSaveable { mutableStateOf(false) }
    var requestedSession by rememberSaveable { mutableLongStateOf(0L) }
    val required = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION
    fun waiting(id: Long) = id != 0L && session.serviceId.value == id && session.role.value == Role.HOST &&
        session.link.status.value.let { it.step == LinkStep.WAIT && it.pin == pin && pin != null }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val id = requestedSession
        requestedSession = 0L
        if (waiting(id)) {
            if (grants[required] == true && context.granted(required)) session.hotspot.start()
            else denied = true
        }
    }
    var selected by rememberSaveable { mutableStateOf("") }
    // Discard the previous network's address and image as soon as the network changes.
    val hosts by key(hotspot.ssid, hotspot.starting) {
        produceState<List<String>?>(null) {
            while (isActive && !hotspot.starting) {
                value = withContext(Dispatchers.IO) { DiscoveryManager.addresses(hotspot.ssid != null) }
                delay(1800)
            }
        }
    }
    val ip = hosts?.firstOrNull { it == selected } ?: hosts?.firstOrNull()
    val invitation = if (ip != null && pin != null) Endpoint(ip,pin).invitation() else null
    val barcode by key(invitation) {
        produceState<android.graphics.Bitmap?>(null) {
            if (invitation != null) value = withContext(Dispatchers.Default) { QrCodeGenerator.generate(invitation,720) }
        }
    }
    Page {
        TopBar("Создать пару",back)
        if (hotspot.ssid != null) {
            Sheet(Copper) {
                Status("Точка доступа включена",Amber)
                Info("Подключите второй телефон к этой сети в настройках Wi-Fi. Интернет не нужен.")
                SelectionContainer { Text("Сеть  ${hotspot.ssid}\nПароль  ${hotspot.passphrase}",color=Paper,
                    fontWeight=FontWeight.SemiBold,fontSize=17.sp,lineHeight=25.sp) }
                TextButton(onClick={ session.hotspot.stop(); selected="" }) { Text("Выключить точку",color=Amber) }
            }
        }
        if (barcode != null) Heading("Покажите QR-код", "На втором телефоне откройте «Подключиться» в той же сети Wi-Fi.")
        else if (invitation != null) Heading("Адрес пары", "На втором телефоне откройте «Подключиться» и введите адрес.")
        else Heading("Общая сеть Wi-Fi")
        Sheet {
            if (ip != null && pin != null) {
                Status("Ожидаем второй телефон",Amber,true)
                barcode?.let { bmp ->
                    Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
                        Image(bmp.asImageBitmap(),"QR-код пары",Modifier.widthIn(max=232.dp)
                            .fillMaxWidth(.77f).aspectRatio(1f).clip(RoundedCornerShape(18.dp)))
                    }
                }
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("AudioSync-" + pin.take(4).uppercase(),color=Muted,fontSize=14.sp)
                        Text(ip,color=Paper,fontWeight=FontWeight.Bold,fontSize=22.sp)
                    }
                    IconButton(modifier=Modifier.semantics { contentDescription="Скопировать адрес" }, onClick={
                        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Адрес",ip))
                        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context,"Адрес скопирован",Toast.LENGTH_SHORT).show()
                    }) { Symbol(Mark.COPY,Amber) }
                }
                if ((hosts?.size ?: 0) > 1) {
                    TextButton(onClick={
                        val options = hosts.orEmpty()
                        if (options.isNotEmpty()) selected = options[(options.indexOf(ip)+1)%options.size]
                    }) { Text("Другой адрес",color=Amber) }
                }
                search.warning?.let {
                    Info(if (barcode != null) it else "Поиск рядом недоступен. На втором телефоне введите адрес.")
                }
            } else if (hotspot.starting) {
                Status("Включаем точку доступа",Amber,true)
            } else if (hotspot.ssid != null) {
                Status("Ждём адрес точки доступа",Amber,true)
                if (pin != null && search.warning == null)
                    Info("На втором телефоне откройте «Подключиться» и найдите в списке AudioSync-${pin.take(4).uppercase()}.")
            } else if (hosts == null) {
                Status("Ищем адрес Wi-Fi",Amber,true)
            } else {
                Info("Не нашли адрес Wi-Fi. Подключитесь к роутеру или создайте точку доступа.")
                Action("Настройки Wi-Fi",Mark.WIFI,Amber,false) {
                    runCatching { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
                        .onFailure { manualError = "Откройте настройки Wi-Fi на телефоне." }
                }
            }
        }
        if (hotspot.ssid == null && !hotspot.starting) {
            if (denied) PermissionHelp(required) { denied = false }
            else Notice(manualError ?: hotspot.error) { manualError=null;session.hotspot.stop() }
            OptionRow("Нет общей сети?", "Создать точку доступа", Mark.WIFI, Amber) {
                val id = session.serviceId.value
                if (!waiting(id) || requestedSession == id) return@OptionRow
                manualError=null
                selected=""
                denied = false
                if (context.granted(required)) session.hotspot.start()
                else {
                    requestedSession = id
                    try {
                        permission.launch(if (Build.VERSION.SDK_INT >= 33) arrayOf(required)
                            else arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, required))
                    } catch (_: RuntimeException) {
                        requestedSession = 0L
                        denied = true
                    }
                }
            }
        }
    }
}

@Composable
private fun Join(session: SyncSession, back: () -> Unit) {
    val context = LocalContext.current
    val search by session.discovery.status.collectAsStateWithLifecycle()
    var manual by rememberSaveable { mutableStateOf("") }
    var scan by remember { mutableStateOf(false) }
    var denied by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var invalid by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    var requestedSearch by rememberSaveable { mutableLongStateOf(0L) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val owner = requestedSearch
        requestedSearch = 0L
        if (owner != 0L && owner == session.searchId) {
            if (allowed && context.granted(Manifest.permission.CAMERA)) scan = true
            else denied = true
        }
    }
    fun join() {
        focus.clearFocus()
        val target = Endpoint.parse(manual)
        if (target == null) invalid = true else session.join(target)
    }
    if (scan) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            if (!context.granted(Manifest.permission.CAMERA)) {
                scan = false
                denied = true
            }
        }
        QrCodeScannerScreen(onScanned = {
            scan = false
            val target = Endpoint.parse(it)
            if (target?.pin != null) session.join(target)
            else error = "Это не QR-код пары. Покажите код из раздела «Создать пару»."
        },onDismiss = { scan = false })
        return
    }
    LifecycleStartEffect(session) {
        session.link.setSearchVisible(true)
        onStopOrDispose { session.link.setSearchVisible(false) }
    }
    Page {
        TopBar("Подключиться",back)
        Heading("Найдите пару", "Подключитесь к тому же Wi-Fi и откройте «Создать пару» на первом телефоне.")
        Action("Сканировать QR-код", Mark.CAMERA) {
            val id = session.searchId
            if (id == 0L || requestedSearch == id) return@Action
            error = null
            denied = false
            if (context.granted(Manifest.permission.CAMERA)) scan = true
            else {
                requestedSearch = id
                try {
                    permission.launch(Manifest.permission.CAMERA)
                } catch (_: RuntimeException) {
                    requestedSearch = 0L
                    denied = true
                }
            }
        }
        if (denied) PermissionHelp(Manifest.permission.CAMERA) { denied = false }
        Notice(error) { error = null }
        Sheet {
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Status(if (search.found.isEmpty()) "Поиск рядом" else "Пары в вашей сети",
                        Mint,search.searching && search.found.isEmpty())
                }
                IconButton(onClick={ session.link.setSearchVisible(true) }) {
                    Icon(Icons.Filled.Refresh,"Обновить список",tint=Mint)
                }
            }
            if (search.found.isEmpty()) Info(search.warning ?: "Если список пуст, введите адрес с первого телефона.")
            search.found.forEach { device ->
                OptionRow(device.name,device.host,Mark.PHONES,Mint,Pine) { session.join(Endpoint(device.host)) }
            }
        }
        Sheet {
            Text("По адресу",fontSize=18.sp,fontWeight=FontWeight.Bold,color=Paper)
            OutlinedTextField(manual, onValueChange={ manual=it.trim().take(128); invalid=false },singleLine=true,
                modifier=Modifier.fillMaxWidth(),label={ Text("IP-адрес") },placeholder={ Text("192.168.1.23") },
                shape=RoundedCornerShape(16.dp),isError=invalid,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,imeAction=ImeAction.Go),
                keyboardActions=KeyboardActions(onGo={ join() }))
            if (invalid) Info("Укажите локальный адрес из четырёх чисел. Например, 192.168.1.23.",Coral)
            Action("Найти телефон",Mark.JOIN,filled=false,enabled=manual.isNotBlank()) { join() }
        }
    }
}
