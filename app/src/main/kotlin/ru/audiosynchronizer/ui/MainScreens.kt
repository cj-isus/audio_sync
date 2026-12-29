package ru.audiosynchronizer.ui

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.audiosynchronizer.BuildConfig
import ru.audiosynchronizer.R
import ru.audiosynchronizer.sync.Role
import ru.audiosynchronizer.sync.SyncSession
import ru.audiosynchronizer.ui.theme.*

@Composable
fun Home(session: SyncSession, message: String?, help: () -> Unit, privacy: () -> Unit) {
    Page {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Symbol(Mark.LOGO, Mint, Modifier.size(32.dp))
            Text("Аудиосинхронизатор", Modifier.weight(1f).semantics { heading() }, color=Paper,
                fontSize=18.sp,lineHeight=22.sp,letterSpacing=(-0.5).sp,fontWeight=FontWeight.Bold)
            IconButton(onClick=help,modifier=Modifier.semantics { contentDescription = "Как это работает" }) {
                Symbol(Mark.QUESTION,Muted)
            }
        }
        Notice(message) { session.player.notice(null) }
        val shape = RoundedCornerShape(28.dp)
        Column(Modifier.fillMaxWidth().clip(shape).background(Color(0xFF0E2427)).border(1.dp,Line,shape)) {
            Box(Modifier.fillMaxWidth().aspectRatio(1.95f)) {
                Image(painterResource(R.drawable.duet), contentDescription=null, modifier=Modifier.fillMaxSize(),
                    alignment=Alignment.TopCenter, contentScale=ContentScale.Crop)
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                    0.6f to Color.Transparent, 1f to Color(0xFF0E2427))))
            }
            Column(Modifier.padding(start=20.dp,end=18.dp,bottom=19.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Text("Один трек на двоих",color=Paper,fontSize=26.sp,lineHeight=31.sp,
                    fontWeight=FontWeight.Bold,letterSpacing=(-0.7).sp)
                Text("Оба телефона в одной сети Wi-Fi",color=Muted,fontSize=15.sp,lineHeight=20.sp)
            }
        }
        OptionRow("Создать пару", "Выбрать трек и управлять", Mark.HOST, Amber,
            Copper, Amber.copy(alpha=0.25f)) { session.open(Role.HOST) }
        OptionRow("Подключиться", "Стать вторым динамиком", Mark.JOIN, Mint,
            Pine, Mint.copy(alpha=0.25f)) { session.open(Role.LISTENER) }
        OptionRow("Проверить звук", "Плеер на одном телефоне", Mark.WAVE, Muted) { session.open(Role.SOLO) }
        Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clip(RoundedCornerShape(16.dp))
            .clickable(role=androidx.compose.ui.semantics.Role.Button,onClick=privacy).padding(horizontal=8.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
            Symbol(Mark.SHIELD,Muted,Modifier.size(18.dp))
            Text("Конфиденциальность",color=Muted,fontSize=14.sp)
        }
    }
}

@Composable
private fun Paragraph(title: String, body: String, tint: Color = Paper) {
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Text(title, Modifier.semantics { heading() }, color=tint,fontSize=18.sp,lineHeight=24.sp,fontWeight=FontWeight.Bold)
        Text(body,color=Muted,fontSize=16.sp,lineHeight=23.sp)
    }
}

@Composable
fun HelpPage(back: () -> Unit, privacy: () -> Unit) {
    Page {
        TopBar("Как это работает",back)
        Heading("Слушайте вместе", "Понадобятся два Android-телефона с этой версией приложения и одна сеть Wi-Fi. Интернет для сеанса не нужен.")
        Sheet {
            Paragraph("1. Создайте пару","На телефоне с аудиофайлом нажмите «Создать пару». Появятся QR-код и адрес.",Amber)
            Paragraph("2. Найдите первый телефон","На втором нажмите «Подключиться». Выберите пару в списке, введите адрес или считайте QR-код из приложения на первом телефоне.",Mint)
            Paragraph("3. Сравните цифры","Если на экранах один и тот же код, подтвердите его на обоих устройствах. Если коды разные, выйдите из сеанса.")
            Paragraph("4. Запустите трек","Выберите файл или проверку ритма на первом телефоне. Когда оба устройства будут готовы, нажмите кнопку воспроизведения.")
        }
        Paragraph("Если рядом нет роутера","На первом телефоне откройте «Создать пару» и нажмите «Создать точку доступа». Подключитесь к ней в настройках Wi-Fi второго телефона. Оставьте сеть активной, даже если Android сообщит об отсутствии интернета.")
        Paragraph("Если вы отказали в доступе","Нажмите «Настройки приложения» и откройте «Разрешения». Для сканирования нужна камера. Для точки доступа на Android 13 и новее нужны «Устройства поблизости», на Android 8–12 — точное местоположение. Вернитесь и повторите нужное действие. В общей сети Wi-Fi можно выбрать пару в списке без этих разрешений.")
        Paragraph("Если пара не находится","Сверьте сеть и адрес. Гостевые сети могут запрещать связь между устройствами. Попробуйте личную точку доступа. QR-код открывает пару, подключиться к Wi-Fi нужно заранее.")
        Paragraph("Если видите «Файл не открыт»","Проверьте, что подключены к нужному телефону. Если во время выбора записи сеанс завершился, создайте пару заново. После подключения выберите запись ещё раз.")
        Paragraph("Если пропала связь","Верните телефоны в одну сеть Wi-Fi. Плееры попробуют восстановить пару. Если появится «Попробовать снова» на обоих экранах, нажмите сначала на первом, затем на втором телефоне. Если файл ещё готовился к передаче, выберите его заново. Для продолжения нажмите кнопку воспроизведения на первом телефоне.")
        Paragraph("Если слышно эхо","Разместите телефоны на одинаковом расстоянии от слушателя. Перед выбором музыки включите проверку ритма и откройте «Настроить звук». Увеличьте сдвиг на телефоне, который звучит раньше. Затем на первом телефоне нажмите «Другой трек».")
        Paragraph("Какие файлы подходят","Локальные WAV, MP3, AAC, M4A, FLAC и другие форматы, поддерживаемые Android. Моно или стерео. Файл до и после декодирования должен помещаться в 384 МиБ. Для стерео 48 кГц это около 35 минут.")
        Action("Конфиденциальность",Mark.SHIELD,filled=false,click=privacy)
    }
}

@Composable
fun PrivacyPage(back: () -> Unit) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    Page {
        TopBar("Конфиденциальность",back)
        Heading("Звук остаётся в паре", "Аудиосинхронизатор · версия ${BuildConfig.VERSION_NAME} · сборка ${BuildConfig.VERSION_CODE}")
        Paragraph("Что передаётся","При создании и восстановлении пары в локальной сети видны адрес, порт и временное имя пары. После сверки кода телефоны передают название выбранной записи, её звук, технические параметры и команды плеера по защищённому соединению TLS.")
        Paragraph("Кто получает данные","Файл выбираете вы. Передавайте записи только доверенному собеседнику и только если у вас есть такое право. Приложение не отправляет аудио разработчику, не содержит рекламы, регистрации и аналитики.")
        Paragraph("Где хранятся записи","Каждый телефон хранит свою временную копию в закрытой папке приложения и удаляет её при замене трека или завершении сеанса. Если связь пропала, завершите сеанс на обоих телефонах. После аварийного закрытия оставшиеся файлы удаляются при следующем запуске. Их также можно очистить в настройках Android.")
        Paragraph("Разрешения","Камера нужна только для считывания QR-кода. Кадры обрабатываются на телефоне. Для точки доступа Android запрашивает устройства поблизости, а до Android 13 — местоположение. Координаты не определяются. Уведомления позволяют управлять плеером в фоне. Микрофон не используется.")
        Paragraph("Внешние сервисы","Если вы выбрали облачный файл, его загрузкой управляет провайдер документов. При открытии ссылки поддержки действуют правила GitHub.")
        Paragraph("Поддержка","Вопросы об обработке данных можно отправить на kopilotise@gmail.com. В письме разработчику будут видны ваш адрес, текст и вложения. Для публичных замечаний есть GitHub. Не публикуйте личные данные и записи.")
        Notice(error)
        Action("Открыть GitHub",Mark.HOST,filled=false) {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, "https://github.com/cj-isus/audio_sync/issues".toUri())) }
                .onFailure { error = "Адрес поддержки — github.com/cj-isus/audio_sync/issues" }
        }
    }
}
