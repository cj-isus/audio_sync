package ru.audiosynchronizer.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import ru.audiosynchronizer.audio.CheckSignal
import ru.audiosynchronizer.network.PeerState
import ru.audiosynchronizer.protocol.*
import ru.audiosynchronizer.sync.*
import ru.audiosynchronizer.sync.Role
import ru.audiosynchronizer.ui.theme.*
import java.util.Locale
import kotlin.math.*

private fun time(ns: Long): String {
    val sec = ns.coerceAtLeast(0) / SECOND
    return (sec / 60).toString() + ":" + (sec % 60).toString().padStart(2,'0')
}

private fun millis(ns: Long) = if (ns < 0) "Нет данных"
    else String.format(Locale.forLanguageTag("ru"),"%.1f мс", ns / 1e6)

private val Output.label get() = when (this) { Output.BOTH -> "Стерео"; Output.LEFT -> "Левый"; Output.RIGHT -> "Правый" }
private fun delayText(value: Int) = if (value > 0) "+$value мс" else "$value мс"

@Composable
fun PlayerScreen(session: SyncSession, role: Role, player: PlayerState, peer: PeerState,
                 back: () -> Unit, tune: () -> Unit) {
    val control = session.player
    val guest = role == Role.LISTENER
    val paired = role != Role.SOLO
    val tint = if (role == Role.HOST) Amber else Mint
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) session.prepare(uri)
    }
    val choose: () -> Unit = {
        runCatching { picker.launch(arrayOf("audio/*", "application/ogg", "audio/x-wav")) }
            .onFailure { control.notice("Не удалось открыть приложение «Файлы». Проверьте настройки телефона.") }
    }
    val label = when (role) {
        Role.SOLO -> "Мой плеер"
        Role.HOST -> "Первый телефон"
        else -> "Второй телефон"
    }
    Page {
        TopBar(label,back) {
            IconButton(onClick=tune,modifier=Modifier.semantics { contentDescription="Настроить звук" }) {
                Symbol(Mark.TUNE,tint)
            }
        }
        if (paired) Row(Modifier.fillMaxWidth().padding(horizontal=5.dp),verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Status("Пара подключена", Mint) }
            Text("Wi-Fi  ·  " + millis(peer.rttNs), color=Muted, fontSize=13.sp)
        }
        Notice(player.notice) { control.notice(null) }
        when {
            player.phase == Phase.CLEARING -> Sheet { Status("Отменяем передачу",tint,true) }
            player.working -> {
                val text = when (player.phase) {
                    Phase.DECODING -> "Готовим запись"
                    Phase.RECEIVING -> "Получаем звук"
                    else -> if (player.progress >= 1f) "Проверяем запись" else "Передаём звук"
                }
                Sheet {
                    Status(text,tint,true)
                    if (player.phase != Phase.DECODING) player.track?.let { Text(it.title,color=Paper,fontSize=20.sp,fontWeight=FontWeight.Bold,maxLines=2,overflow=TextOverflow.Ellipsis) }
                    LinearProgressIndicator(progress={player.progress},modifier=Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
                        color=tint,trackColor=Line)
                    Text("${(100*player.progress).toInt()} %",color=Paper,fontSize=24.sp,fontWeight=FontWeight.Bold)
                    if (player.phase != Phase.DECODING && player.track != null) {
                        val total = player.track.bytes / (1024.0 * 1024.0)
                        Text(String.format(Locale.forLanguageTag("ru"), "%.1f из %.1f МиБ", total * player.progress, total),
                            color=Muted,fontSize=15.sp)
                    }
                    if (guest) Info("Когда передача завершится, нажмите «Играть» на первом телефоне. Здесь звук начнётся автоматически.")
                    else if (paired) Info("Кнопка запуска появится, когда оба телефона будут готовы.")
                    if (!guest) Action("Отменить",filled=false,tint=Muted) {
                        if (player.phase == Phase.DECODING) session.cancelPreparation() else session.discard()
                    }
                }
            }
            player.track == null -> {
                Sheet {
                    Dial(0f,0f, tint, null, false)
                    val instruction = when (role) {
                        Role.LISTENER -> "Выберите трек и нажмите «Играть» на первом телефоне. Здесь звук начнётся автоматически."
                        Role.SOLO -> "Выберите запись или включите проверку ритма на этом телефоне."
                        else -> "Выберите запись на этом телефоне. Звук и название получит только второй участник."
                    }
                    Heading(if (guest) "Ожидаем трек" else "Что включим?", instruction, true)
                }
                if (!guest) {
                    Action("Выбрать аудиофайл",Mark.NOTES,Amber,click=choose)
                    OptionRow("Проверка ритма","30 секунд коротких импульсов", Mark.WAVE) { session.prepare(null) }
                }
            }
            else -> {
                PlayerCard(control,player,guest,tint)
                if (player.retrySend && !guest) Action("Отправить снова", Mark.AGAIN,Amber) { session.offer() }
                if (!guest) {
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        Action("Другой трек",Mark.NOTES,tint,false,modifier=Modifier.weight(1f),click=choose)
                        if (player.track.title != CheckSignal.TITLE) {
                            IconButton(onClick={session.prepare(null)},modifier=Modifier.size(54.dp).clip(RoundedCornerShape(18.dp))
                                .background(Panel).semantics { contentDescription="Проверка ритма" }) {
                                Symbol(Mark.WAVE,Mint)
                            }
                        }
                    }
                } else if (!player.playing)
                    Info("Запуск и перемотка доступны на первом телефоне. Поставить на паузу можно на любом.")
            }
        }
        if (!player.working) OptionRow("Настроить звук",
            "${player.output.label}  ·  Сдвиг ${delayText(player.delayMs)}", Mark.TUNE,tint,Panel,click=tune)
        TextButton(onClick=back,modifier=Modifier.align(Alignment.CenterHorizontally)) {
            Text(if(paired) "Завершить сеанс" else "Закрыть плеер",color=Muted)
        }
    }
}

@Composable
private fun ColumnScope.Dial(fraction: Float, beat: Float, tint: Color, countdown: Long?, live: Boolean) {
    Box(Modifier.align(Alignment.CenterHorizontally).size(154.dp),contentAlignment=Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2
            val rim = r * .93f
            drawCircle(Brush.radialGradient(listOf(tint.copy(.18f),Ink,Color(0xFF071114)), center, r),rim)
            val groove = Brush.sweepGradient(listOf(tint.copy(.06f),tint.copy(.42f),tint.copy(.08f),
                Color(0xFF061113),tint.copy(.55f),tint.copy(.05f),tint.copy(.06f)))
            for (i in 0..15) drawCircle(groove,r*(.39f+i*.033f),style=Stroke(r*.012f))
            drawCircle(tint.copy(.10f+beat*.12f),r*(.32f+beat*.075f))
            drawCircle(tint.copy(.55f),r*.32f,style=Stroke(1.2.dp.toPx()))
            drawCircle(Line,r*.975f,style=Stroke(2.dp.toPx()))
            if (fraction > 0f) drawArc(tint,-90f,360f*fraction,false,
                topLeft = Offset(r*.025f,r*.025f), size = size*.975f, style=Stroke(3.dp.toPx(),cap=StrokeCap.Round))
        }
        if (countdown != null && countdown > 0) Text(ceil(countdown.toDouble()/SECOND).toInt().toString(),
            color=tint,fontSize=22.sp,fontWeight=FontWeight.Bold)
        else Symbol(if (live) Mark.WAVE else Mark.PHONES,tint,Modifier.size(26.dp))
    }
}

@Composable
private fun PlayerCard(control: PlaybackController, s: PlayerState, guest: Boolean, tint: Color) {
    val track = s.track ?: return
    val label = when (s.phase) {
        Phase.PRIMING -> "Готовим динамики"
        Phase.COUNTDOWN -> "Старт через мгновение"
        Phase.PLAYING -> "Играет"
        Phase.PAUSED -> "На паузе"
        Phase.ENDED -> "Трек завершён"
        else -> if (s.retrySend) "Передача прервана" else "Готово к запуску"
    }
    val live = s.phase == Phase.PLAYING
    var drag by remember(track.hash) { mutableStateOf<Float?>(null) }
    val fraction = drag ?: (s.positionNs.toDouble()/s.durationNs.coerceAtLeast(1)).toFloat().coerceIn(0f,1f)
    val demo = track.title == CheckSignal.TITLE
    val beat = if (!live) 0f else if (demo) (1f - (s.positionNs % SECOND) / 370000000f).coerceAtLeast(0f)
        else s.peaks.getOrNull((fraction*s.peaks.size).toInt()) ?: 0f
    Sheet {
        Box(Modifier.align(Alignment.CenterHorizontally)) { Status(label,tint,s.phase==Phase.PRIMING) }
        Dial(fraction,beat,tint,s.countdownNs,live)
        Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(track.title,color=Paper,textAlign=TextAlign.Center,maxLines=2,overflow=TextOverflow.Ellipsis,
                fontWeight=FontWeight.Bold,fontSize=21.sp,lineHeight=25.sp)
            val hz = if (track.rate % 1000 == 0) (track.rate/1000).toString() else String.format(Locale.forLanguageTag("ru"),"%.1f",track.rate/1000.0)
            Text((if (track.channels==1) "Моно" else "Стерео") + "  ·  $hz кГц",color=Muted,fontSize=14.sp)
        }
        Column {
            Box(Modifier.fillMaxWidth().height(48.dp),contentAlignment=Alignment.Center) {
                Canvas(Modifier.fillMaxWidth().height(36.dp).padding(horizontal=10.dp)) {
                    val n = if (demo) 60 else s.peaks.size
                    if (n == 0) return@Canvas
                    val step = size.width/n
                    repeat(n) { i ->
                        val level = if (demo) (if(i%2==0) .72f else .09f) else s.peaks[i]
                        val h = max(.08f,level)*size.height*.45f
                        val x = (i+.5f)*step
                        drawLine(if (x < size.width*fraction) tint else Muted.copy(.43f),
                            Offset(x,center.y-h),Offset(x,center.y+h), step*.56f,StrokeCap.Round)
                    }
                }
                if (!guest && !s.retrySend) Slider(value=fraction,onValueChange={drag=it},
                    onValueChangeFinished={drag?.let { control.seek((it.toDouble()*s.durationNs).roundToLong()) };drag=null},
                    modifier=Modifier.fillMaxWidth().semantics {contentDescription="Позиция трека"},
                    colors=SliderDefaults.colors(thumbColor=tint,activeTrackColor=Color.Transparent,
                        inactiveTrackColor=Color.Transparent, inactiveTickColor=Color.Transparent),
                    enabled=s.phase!=Phase.PRIMING)
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                Text(time(if (drag == null) s.positionNs else (fraction.toDouble()*s.durationNs).toLong()),color=Paper,fontSize=13.sp)
                Text(time(s.durationNs),color=Muted,fontSize=13.sp)
            }
        }
        if (!s.retrySend && (!guest || s.playing)) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly,verticalAlignment=Alignment.CenterVertically) {
                if (!guest) Skip(-10, s.phase!=Phase.PRIMING) { control.seek(s.positionNs - 10*SECOND) }
                val desc = if (s.playing) "Пауза" else if (s.phase == Phase.ENDED) "Сначала" else "Играть"
                Box(Modifier.size(68.dp).clip(CircleShape).background(tint)
                    .semantics { contentDescription=desc }
                    .clickable(role=androidx.compose.ui.semantics.Role.Button) { if (s.playing) control.pause() else control.play() },
                    contentAlignment=Alignment.Center) {
                    Symbol(if (s.playing) Mark.PAUSE else if (s.phase==Phase.ENDED) Mark.AGAIN else Mark.PLAY,Ink,Modifier.size(34.dp))
                }
                if (!guest) Skip(10, s.phase!=Phase.PRIMING) { control.seek(s.positionNs + 10*SECOND) }
            }
        }
    }
}

@Composable
private fun Skip(amount: Int, enabled: Boolean, action: () -> Unit) {
    val label = if(amount < 0) "Назад на 10 секунд" else "Вперёд на 10 секунд"
    Column(Modifier.size(58.dp).clip(CircleShape).clickable(enabled=enabled,role=androidx.compose.ui.semantics.Role.Button,onClick=action)
        .semantics(mergeDescendants=true) { contentDescription=label },
        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
        Symbol(if(amount < 0) Mark.BACK else Mark.NEXT,Muted,Modifier.size(23.dp))
        Text(if(amount < 0) "−10" else "+10",color=Muted,fontSize=12.sp,lineHeight=14.sp)
    }
}

@Composable
fun TuningPage(session: SyncSession, role: Role, state: PlayerState, peer: PeerState, back: () -> Unit) {
    val player = session.player
    val context = LocalContext.current
    val paired = role != Role.SOLO
    var asked by remember { mutableStateOf(false) }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { asked = true }
    Page {
        TopBar("Настроить звук",back)
        Heading("Этот телефон", "Настройки действуют до выхода из сеанса.")
        Sheet {
            Text("Канал",color=Paper,fontSize=18.sp,fontWeight=FontWeight.Bold)
            val large = LocalDensity.current.fontScale > 1.18f
            @Composable fun Choice(output: Output, mod: Modifier) {
                val selected = state.output == output
                Box(mod.heightIn(min=48.dp).clip(RoundedCornerShape(14.dp)).background(if(selected) Mint else Panel)
                    .semantics { this.selected=selected }.clickable { player.configure(output=output) }
                    .padding(6.dp),contentAlignment=Alignment.Center) {
                    Text(output.label,color=if(selected) Ink else Paper,textAlign=TextAlign.Center,fontSize=14.sp,fontWeight=FontWeight.SemiBold)
                }
            }
            if (large) Output.entries.forEach { Choice(it, Modifier.fillMaxWidth()) }
            else Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Output.entries.forEach { Choice(it,Modifier.weight(1f)) }
            }
            Info("Для стереопары выберите левый канал на одном телефоне и правый на другом. Для моно оба звучат одинаково.")
        }
        Sheet {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text("Сдвиг звука",Modifier.weight(1f),color=Paper,fontSize=18.sp,fontWeight=FontWeight.Bold)
                Text(delayText(state.delayMs),color=Mint,fontSize=20.sp,fontWeight=FontWeight.Bold)
            }
            Slider(value=state.delayMs.toFloat(),onValueChange={player.configure(delayMs=it.roundToInt())},
                valueRange=-250f..250f,modifier=Modifier.semantics {contentDescription="Сдвиг звука в миллисекундах"})
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                TextButton(onClick={player.configure(state.delayMs-1)},enabled=state.delayMs > -250) {Text("−1 мс")}
                TextButton(onClick={player.configure(0)}) {Text("Сбросить")}
                TextButton(onClick={player.configure(state.delayMs+1)},enabled=state.delayMs < 250) {Text("+1 мс")}
            }
            Info("Если этот телефон играет раньше, сдвиньте вправо. Если позже — влево. Для проверки включите ритм.")
            if (state.playing) Action("Пауза",Mark.PAUSE,filled=false) { player.pause() }
        }
        Sheet {
            Text("Диагностика",color=Paper,fontSize=18.sp,fontWeight=FontWeight.Bold)
            if (paired) {
                Measurement("Путь туда и обратно",millis(peer.rttNs))
                Measurement("Разброс времени",millis(peer.jitterNs))
            }
            Measurement("Буфер вывода",millis(state.stats.latencyNs))
            Measurement("Сбои буфера",state.stats.xruns.takeIf { it >= 0 }?.toString() ?: "Нет данных")
            Info("Задержка сети и оценка аудиовыхода помогают настроить пару. Для измерения разницы между динамиками нужна внешняя запись.")
        }
        if (Build.VERSION.SDK_INT >= 33 && !asked && ContextCompat.checkSelfPermission(context,Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            Action("Показывать уведомления",filled=false) { notify.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
}

@Composable
private fun Measurement(label: String, value: String) {
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        Text(label,Modifier.weight(1f),color=Muted,fontSize=15.sp)
        Text(value,color=Paper,fontSize=15.sp,fontWeight=FontWeight.SemiBold)
    }
}
