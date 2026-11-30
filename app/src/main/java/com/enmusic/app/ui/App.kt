package com.enmusic.app.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.enmusic.app.AppViewModel
import com.enmusic.app.NpSignal
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private val Ease = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)

@Composable
fun App(vm: AppViewModel = viewModel()) {
    var tab by rememberSaveable { mutableIntStateOf(1) }
    var showAdd by remember { mutableStateOf(false) }
    var showDev by remember { mutableStateOf(false) }
    var showNp by rememberSaveable { mutableStateOf(false) }
    var seen by rememberSaveable { mutableIntStateOf(0) }
    var toastText by remember { mutableStateOf("") }
    var toastOn by remember { mutableStateOf(false) }

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.addUris(it) }
    val pickTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { if (it != null) vm.scanTree(it) }
    val notif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notif.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    LaunchedEffect(NpSignal.tick) {
        if (NpSignal.tick != seen) {
            seen = NpSignal.tick
            showNp = true
        }
    }
    LaunchedEffect(vm.toastSeq) {
        if (vm.toastSeq == 0) return@LaunchedEffect
        toastText = vm.toastMsg
        toastOn = true
        delay(3500)
        toastOn = false
    }

    val sc = vm.scan
    val holder = remember { arrayOf(Triple(0, 0, "")) }
    if (sc != null) holder[0] = Triple(sc.first, sc.second, vm.scanName)

    BackHandler(enabled = showAdd) { showAdd = false }

    Box(Modifier.fillMaxSize().background(C.Bg)) {
        when (tab) {
            1 -> LibraryScreen(vm) { showAdd = true }
            else -> Column(Modifier.fillMaxSize()) {
                Header(listOf("Главная", "Медиатека", "Плейлисты", "Поиск")[tab], tab == 0)
            }
        }
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
        ) {
            Box(Modifier.clip(RoundedCornerShape(31.dp)).noRipple { showNp = true }) {
                MiniPlayer(vm)
            }
            if (vm.currentId != null) Spacer(Modifier.height(10.dp))
            TabBar(tab) { tab = it }
        }

        AnimatedVisibility(
            visible = showNp && vm.currentId != null,
            enter = slideInVertically(tween(420, easing = Ease)) { it },
            exit = slideOutVertically(tween(420, easing = Ease)) { it }
        ) {
            NowPlaying(vm, onClose = { showNp = false }, onDevice = { showDev = true })
        }
        BackHandler(enabled = showDev) { showDev = false }

        if (showAdd) {
            Box(Modifier.fillMaxSize().noRipple { showAdd = false })
        }
        AnimatedVisibility(
            visible = showAdd,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(tween(350, easing = Ease)) { (it * 1.3f).toInt() },
            exit = slideOutVertically(tween(350, easing = Ease)) { (it * 1.3f).toInt() }
        ) {
            AddSheet(
                onAll = {
                    showAdd = false
                    pickTree.launch(null)
                },
                onFile = {
                    showAdd = false
                    pickFiles.launch(arrayOf("audio/*"))
                }
            )
        }

        if (showDev) {
            Box(Modifier.fillMaxSize().noRipple { showDev = false })
        }
        AnimatedVisibility(
            visible = showDev,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(tween(350, easing = Ease)) { (it * 1.3f).toInt() },
            exit = slideOutVertically(tween(350, easing = Ease)) { (it * 1.3f).toInt() }
        ) {
            DeviceSheet(vm.devType) {
                vm.chooseDevType(it)
                showDev = false
            }
        }

        AnimatedVisibility(
            visible = sc != null,
            enter = fadeIn(tween(300)),
            exit = fadeOut(tween(300))
        ) {
            ScanOverlay(holder[0].first, holder[0].second, holder[0].third)
        }

        ToastView(toastOn, toastText)
    }
}

@Composable
fun LibraryScreen(vm: AppViewModel, onAdd: () -> Unit) {
    val list = vm.tracks.filter { it.lib }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 170.dp
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottom)) {
        item { Header("Медиатека", false) }
        item {
            Text(
                plr(list.size),
                color = C.Mut,
                fontSize = 16.sp,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp)
            )
        }
        item {
            Row(
                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                PillButton("Добавить музыку", Ic.PLUS, onClick = onAdd)
                PillButton("Перемешать", Ic.SHUFFLE, active = vm.shuffle) { vm.toggleShuffle() }
            }
        }
        itemsIndexed(list, key = { _, t -> t.id }) { i, t ->
            TrackRow(t, i == 0, onPlay = { vm.play(list, t.id) }, onFav = { vm.toggleFav(t.id) })
        }
    }
}

@Composable
private fun SheetFrame(content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(28.dp)
    val edge = Brush.linearGradient(
        colorStops = arrayOf(
            0f to Color(0x4DFFFFFF),
            0.38f to Color.Transparent,
            0.62f to Color.Transparent,
            1f to Color(0x2EFFFFFF)
        )
    )
    Column(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
            .clip(shape)
            .background(C.Sheet)
            .border(1.dp, edge, shape)
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        content()
    }
}

@Composable
fun AddSheet(onAll: () -> Unit, onFile: () -> Unit) {
    SheetFrame {
        Text("Добавить музыку", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        SheetRow("Выбрать все", Ic.LIST, onAll)
        SheetRow("Добавить файл", Ic.PLUS, onFile)
    }
}

@Composable
fun DeviceSheet(cur: String?, onPick: (String?) -> Unit) {
    val rows = listOf(
        null to "Определять автоматически",
        "headphones" to "Наушники",
        "speaker" to "Динамик",
        "car" to "Автомобильный комплект",
        "hearing" to "Слуховой аппарат",
        "other" to "Прочее"
    )
    SheetFrame {
        Text("Тип аудиоустройства", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        rows.forEach { (k, label) ->
            val src = remember { MutableInteractionSource() }
            val pressed by src.collectIsPressedAsState()
            Column(
                Modifier
                    .fillMaxWidth()
                    .alpha(if (pressed) 0.6f else 1f)
                    .clickable(interactionSource = src, indication = null) { onPick(k) }
            ) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(C.SheetLine))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 15.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioMark(k == cur)
                    Spacer(Modifier.width(16.dp))
                    Text(label, color = Color.White, fontSize = 17.sp)
                }
            }
        }
    }
}

@Composable
private fun RadioMark(on: Boolean) {
    Canvas(Modifier.size(24.dp)) {
        val s = this.size.width / 24f
        val col = if (on) Color(0xFF4D8DFF) else Color(0xFF8E8E93)
        scale(s, s, pivot = Offset.Zero) {
            drawCircle(col, 9f, Offset(12f, 12f), style = Stroke(width = 2f))
            if (on) drawCircle(col, 5f, Offset(12f, 12f))
        }
    }
}

@Composable
fun SheetRow(text: String, icon: List<String>, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    Column(
        Modifier
            .fillMaxWidth()
            .alpha(if (pressed) 0.6f else 1f)
            .clickable(interactionSource = src, indication = null, onClick = onClick)
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(C.SheetLine))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SvgIcon(icon, 24.dp, Color.White)
            Spacer(Modifier.width(16.dp))
            Text(text, color = Color.White, fontSize = 17.sp)
        }
    }
}

@Composable
private fun ShimmerPercent(text: String) {
    val tr = rememberInfiniteTransition(label = "shm")
    val ph by tr.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart),
        label = "ph"
    )
    val brush = object : ShaderBrush() {
        override fun createShader(size: Size): Shader {
            val w = size.width
            val c = (-0.78f + 2.56f * ph) * w
            return LinearGradientShader(
                Offset(c - 0.65f * w, 0f),
                Offset(c + 0.65f * w, 0f),
                listOf(Color(0x59FFFFFF), Color.White, Color(0x59FFFFFF)),
                null,
                TileMode.Clamp
            )
        }
    }
    BasicText(
        text,
        style = TextStyle(
            brush = brush,
            fontSize = 56.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.01).em,
            fontFeatureSettings = "tnum"
        )
    )
}

@Composable
private fun ScanOverlay(done: Int, total: Int, name: String) {
    val pct = if (total > 0) (done * 100f / total).roundToInt() else 100
    val fill by animateFloatAsState(pct / 100f, tween(150, easing = LinearEasing), label = "scanfill")
    val shape = RoundedCornerShape(28.dp)
    BackHandler { }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(C.Scrim)
            .pointerInput(Unit) { detectTapGestures { } },
        contentAlignment = Alignment.Center
    ) {
        val w = if (maxWidth * 0.86f < 360.dp) maxWidth * 0.86f else 360.dp
        Column(
            Modifier
                .width(w)
                .clip(shape)
                .background(C.Card)
                .border(1.dp, C.CardLine, shape)
                .padding(start = 22.dp, end = 22.dp, top = 26.dp, bottom = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Сканирование музыки", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
            Spacer(Modifier.height(14.dp))
            ShimmerPercent("$pct%")
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color(0x29FFFFFF))
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(fill)
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.White)
                )
            }
            Spacer(Modifier.height(14.dp))
            Text("$done из $total", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                name,
                color = Color(0xFF8E8E93),
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun BoxScope.ToastView(visible: Boolean, text: String) {
    AnimatedVisibility(
        visible = visible,
        modifier = Modifier.align(Alignment.BottomCenter),
        enter = fadeIn(tween(250)),
        exit = fadeOut(tween(250))
    ) {
        Box(
            Modifier
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 150.dp)
                .widthIn(max = 448.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(C.Toast)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
                text,
                color = Color.White,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
