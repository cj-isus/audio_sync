package ru.audiosynchronizer.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.audiosynchronizer.ui.theme.*
import ru.audiosynchronizer.ui.theme.Surface as Deck

enum class Mark { LOGO, HOST, JOIN, WAVE, WIFI, NOTES, CAMERA, TUNE, PLAY, PAUSE, BACK, NEXT, AGAIN, STOP, SHIELD, QUESTION, COPY, PHONES, QR }

@Composable
fun Symbol(mark: Mark, tint: Color, modifier: Modifier = Modifier.size(24.dp)) {
    Canvas(modifier) {
        val width = size.minDimension / 24f
        scale(width, width, Offset.Zero) {
            val stroke = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun line(x: Float, y: Float, x2: Float, y2: Float, w: Float = 1.8f, color: Color = tint) =
                drawLine(color, Offset(x, y), Offset(x2, y2), w, StrokeCap.Round)
            fun path(vararg points: Int, fill: Boolean = false) {
                val p = Path()
                p.moveTo(points[0].toFloat(), points[1].toFloat())
                for (i in 2 until points.size step 2) p.lineTo(points[i].toFloat(), points[i+1].toFloat())
                if (fill) { p.close(); drawPath(p, tint) } else drawPath(p, tint, style = stroke)
            }
            fun rect(x: Float, y: Float, w: Float, h: Float, r: Float = 2f) =
                drawRoundRect(tint, Offset(x,y), Size(w,h), androidx.compose.ui.geometry.CornerRadius(r), style = stroke)
            when (mark) {
                Mark.LOGO, Mark.WAVE -> {
                    val heights = intArrayOf(2, 6, 9, 7, 4, 1)
                    heights.forEachIndexed { index, h ->
                        val x = 2f + 4f * index
                        line(x, 12f-h, x, 12f+h, 2.5f, if (mark == Mark.WAVE) tint else if (index < 3) Amber else Mint)
                    }
                }
                Mark.HOST -> { path(5,19,19,5); path(7,5,19,5,19,17) }
                Mark.JOIN -> { path(19,5,5,19); path(5,7,5,19,17,19) }
                Mark.WIFI -> {
                    for (r in listOf(5f, 9f, 13f)) drawArc(tint, 225f, 90f, false, Offset(12f-r,19f-r), Size(r*2,r*2), style = stroke)
                    drawCircle(tint, 1.6f, Offset(12f,19f))
                }
                Mark.NOTES -> {
                    path(8,17,8,6,20,3,20,14); path(8,10,20,7)
                    drawOval(tint, Offset(2f,15f), Size(7f,6f))
                    drawOval(tint, Offset(14f,12f), Size(7f,6f))
                }
                Mark.TUNE -> {
                    for ((x,y) in listOf(8 to 5,16 to 12,10 to 19)) {
                        line(3f,y.toFloat(),x-2f,y.toFloat())
                        line(x+2f,y.toFloat(),21f,y.toFloat())
                        drawCircle(tint,2f,Offset(x.toFloat(), y.toFloat()),style=stroke)
                    }
                }
                Mark.CAMERA -> {
                    path(3,8,3,4,8,4); path(16,4,21,4,21,8)
                    path(3,16,3,20,8,20); path(16,20,21,20,21,16)
                    path(6,12,18,12)
                }
                Mark.PLAY -> path(7,4,20,12,7,20,fill=true)
                Mark.PAUSE -> { line(8f,5f,8f,19f,4f); line(16f,5f,16f,19f,4f) }
                Mark.BACK, Mark.NEXT -> {
                    if (mark == Mark.BACK) {
                        path(19,5,10,12,19,19,fill=true); path(11,5,2,12,11,19,fill=true)
                    } else {
                        path(5,5,14,12,5,19,fill=true); path(13,5,22,12,13,19,fill=true)
                    }
                }
                Mark.AGAIN -> {
                    drawArc(tint, -130f, 280f, false, Offset(4f,4f), Size(16f,16f), style=stroke)
                    path(7,2,6,7,11,7)
                }
                Mark.STOP -> drawRoundRect(tint,Offset(5f,5f),Size(14f,14f),androidx.compose.ui.geometry.CornerRadius(2f))
                Mark.SHIELD -> { path(12,2,20,5,20,11,18,17,12,22,6,17,4,11,4,5,12,2); path(9,12,11,14,15,10) }
                Mark.QUESTION -> {
                    drawCircle(tint,9.5f,Offset(12f,12f),style=stroke)
                    val q = Path().apply {
                        moveTo(9f,9f); cubicTo(9f,5f,15.5f,5f,15.5f,9f)
                        cubicTo(15.5f,11.8f,12f,11f,12f,14f)
                    }
                    drawPath(q, tint, style=stroke)
                    drawCircle(tint,1.1f,Offset(12f,17.4f))
                }
                Mark.COPY -> { rect(8f,8f,12f,13f); path(5,16,4,16,4,3,16,3,16,5) }
                Mark.PHONES -> { rect(1.5f,4f,9f,16f); rect(13.5f,4f,9f,16f); path(5,17,7,17);path(17,17,19,17) }
                Mark.QR -> { rect(3f,3f,7f,7f,1f);rect(14f,3f,7f,7f,1f);rect(3f,14f,7f,7f,1f);path(14,14,17,14,17,18,21,18,21,21);path(14,18,14,21) }
            }
        }
    }
}

@Composable
fun Page(maxWidth: Dp = 540.dp, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().background(Ink).safeDrawingPadding().imePadding(), Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = maxWidth).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content
        )
    }
}

@Composable
fun TopBar(title: String, onBack: () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад", tint = Paper) }
        Text(title, Modifier.weight(1f).padding(horizontal = 4.dp).semantics { heading() },
            fontSize=20.sp, lineHeight=25.sp, fontWeight=FontWeight.Bold, color=Paper)
        trailing()
    }
}

@Composable
fun Heading(title: String, sub: String? = null, center: Boolean = false) {
    val align = if (center) TextAlign.Center else TextAlign.Start
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, Modifier.fillMaxWidth().semantics { heading() }, color = Paper, fontSize=27.sp,
            fontWeight=FontWeight.Bold, lineHeight=32.sp, letterSpacing=(-0.6).sp, textAlign=align)
        if (sub != null) Text(sub, Modifier.fillMaxWidth(), color=Muted, fontSize=15.sp, lineHeight=21.sp, textAlign=align)
    }
}

@Composable
fun Sheet(color: Color = Deck, edge: Color = Color.Transparent, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(color).border(1.dp, edge, shape).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
fun Action(text: String, icon: Mark? = null, tint: Color = Mint, filled: Boolean = true,
           enabled: Boolean = true, modifier: Modifier = Modifier.fillMaxWidth(), click: () -> Unit) {
    val color = if (filled) Ink else tint
    Button(onClick=click, modifier=modifier.heightIn(min=54.dp), enabled=enabled,
        colors=ButtonDefaults.buttonColors(containerColor=if(filled) tint else tint.copy(alpha=0.11f), contentColor=color),
        contentPadding=PaddingValues(horizontal = 14.dp, vertical = 13.dp), shape=RoundedCornerShape(18.dp)) {
        if (icon != null) {
            Symbol(icon, if (enabled) color else Muted, Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, fontWeight=FontWeight.Bold, fontSize=16.sp, lineHeight=20.sp, textAlign=TextAlign.Center)
    }
}

@Composable
fun OptionRow(label: String, sub: String? = null, icon: Mark, tint: Color = Mint,
              color: Color = Deck, outline: Color = Color.Transparent, click: () -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(color).border(1.dp,outline,shape)
        .clickable(role=androidx.compose.ui.semantics.Role.Button,onClick=click).padding(15.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(13.dp)) {
        Box(Modifier.size(46.dp).background(tint.copy(alpha=0.115f), RoundedCornerShape(15.dp)),Alignment.Center) {
            Symbol(icon,tint,Modifier.size(25.dp))
        }
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
            Text(label, color=Paper, fontSize=18.sp,lineHeight=22.sp, fontWeight=FontWeight.Bold)
            if (sub != null) Text(sub, color=Muted, fontSize=14.sp,lineHeight=19.sp)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint=tint, modifier=Modifier.size(24.dp))
    }
}

@Composable
fun Info(text: String, color: Color = Muted) {
    Text(text, color=color, fontSize=14.sp, lineHeight=20.sp)
}

@Composable
fun Notice(text: String?, dismiss: (() -> Unit)? = null) {
    if (text == null) return
    Row(Modifier.fillMaxWidth().background(Color(0xFF372821), RoundedCornerShape(17.dp)).padding(start=15.dp,end=8.dp)
        .semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment=Alignment.CenterVertically) {
        Text(text, color=Coral, fontSize=15.sp, lineHeight=21.sp, modifier=Modifier.weight(1f).padding(vertical=14.dp))
        if (dismiss != null) IconButton(onClick=dismiss) { Icon(Icons.Filled.Close, "Скрыть сообщение", tint=Coral) }
    }
}

@Composable
fun Status(text: String, color: Color = Mint, waiting: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        if (waiting) CircularProgressIndicator(modifier=Modifier.size(14.dp), strokeWidth=2.dp, color=color)
        else Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(text, color=color, fontSize=14.sp, lineHeight=19.sp, fontWeight=FontWeight.SemiBold)
    }
}
