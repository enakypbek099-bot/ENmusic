package com.enmusic.app.ui

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.compose.viewModel
import com.enmusic.app.AppViewModel
import com.enmusic.app.NpSignal

@Composable
fun App(vm: AppViewModel = viewModel()) {
    val ctx = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(1) }
    var showAdd by remember { mutableStateOf(false) }
    var showNp by rememberSaveable { mutableStateOf(false) }
    var seen by rememberSaveable { mutableIntStateOf(0) }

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
    LaunchedEffect(vm.message) {
        vm.message?.let {
            Toast.makeText(ctx, it, Toast.LENGTH_SHORT).show()
            vm.message = null
        }
    }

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
            Box(Modifier.clip(RoundedCornerShape(31.dp)).clickable { showNp = true }) {
                MiniPlayer(vm)
            }
            if (vm.currentId != null) Spacer(Modifier.height(10.dp))
            TabBar(tab) { tab = it }
        }

        AnimatedVisibility(
            visible = showNp && vm.currentId != null,
            enter = slideInVertically(tween(420)) { it },
            exit = slideOutVertically(tween(420)) { it }
        ) {
            NowPlaying(vm) { showNp = false }
        }
    }

    if (showAdd) {
        AddSheet(
            onAll = {
                showAdd = false
                pickTree.launch(null)
            },
            onFile = {
                showAdd = false
                pickFiles.launch(arrayOf("audio/*"))
            },
            onDismiss = { showAdd = false }
        )
    }

    vm.scan?.let { (d, n) -> ScanDialog(d, n, vm.scanName) }
}

@Composable
fun LibraryScreen(vm: AppViewModel, onAdd: () -> Unit) {
    val list = vm.tracks.filter { it.lib }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 190.dp)) {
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
fun AddSheet(onAll: () -> Unit, onFile: () -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(C.Sheet)
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Text("Добавить музыку", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            SheetRow("Выбрать все", Ic.LIST, onAll)
            SheetRow("Добавить файл", Ic.PLUS, onFile)
        }
    }
}

@Composable
fun SheetRow(text: String, icon: List<String>, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 15.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SvgIcon(icon, 24.dp, Color.White)
        Spacer(Modifier.width(16.dp))
        Text(text, color = Color.White, fontSize = 17.sp)
    }
}

@Composable
fun ScanDialog(done: Int, total: Int, name: String) {
    val p = if (total > 0) done.toFloat() / total else 1f
    Dialog(
        onDismissRequest = { },
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(C.Sheet)
                .padding(start = 22.dp, end = 22.dp, top = 26.dp, bottom = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Сканирование музыки", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
            Spacer(Modifier.height(14.dp))
            Text("${(p * 100).toInt()}%", color = Color.White, fontSize = 56.sp, fontWeight = FontWeight.ExtraBold)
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
                        .fillMaxWidth(p)
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.White)
                )
            }
            Spacer(Modifier.height(14.dp))
            Text("$done из $total", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text(name, color = Color(0xFF8E8E93), fontSize = 13.sp, maxLines = 1)
        }
    }
}
