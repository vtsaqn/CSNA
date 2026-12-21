@file:OptIn(ExperimentalMaterial3Api::class)

package com.myseng.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun MySengScreen(
    apps: List<AppItem>, angle: Set<String>, game: Set<String>, fixed: Boolean,
    ready: Boolean, status: String, message: String?,
    onMessageShown: () -> Unit, onConnect: () -> Unit,
    onAngle: (AppItem, Boolean) -> Unit, onGame: (AppItem, Boolean) -> Unit,
    onFixed: (Boolean) -> Unit, onReset: () -> Unit
) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = if (Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else if (dark) darkColorScheme() else lightColorScheme()

    MaterialTheme(colors) {
        var tab by remember { mutableIntStateOf(0) }
        var query by remember { mutableStateOf("") }
        var showSystem by remember { mutableStateOf(false) }
        val log by ShellLog.lines.collectAsState()
        val clipboard = LocalClipboardManager.current
        val snack = remember { SnackbarHostState() }
        LaunchedEffect(message) {
            if (message != null) { snack.showSnackbar(message); onMessageShown() }
        }
        val active = angle + game
        val shown = apps.filter {
            (showSystem || !it.system || it.pkg in active) &&
                (it.name.contains(query, true) || it.pkg.contains(query, true))
        }.sortedByDescending { it.pkg in active }

        Scaffold(
            topBar = {
                TopAppBar(title = { Text(if (tab == 0) "MySeng" else "Log") }, actions = {
                    if (tab == 0) TextButton(onReset, enabled = ready) { Text("Đặt lại") }
                    else {
                        TextButton({ clipboard.setText(AnnotatedString(log.joinToString("\n"))) }) { Text("Sao chép") }
                        TextButton({ ShellLog.lines.value = emptyList() }) { Text("Xóa") }
                    }
                })
            },
            bottomBar = {
                Column {
                    if (!ready) Card(Modifier.fillMaxWidth().padding(12.dp)) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(status, Modifier.weight(1f))
                            Button(onConnect) { Text("Kết nối") }
                        }
                    }
                    NavigationBar {
                        NavigationBarItem(tab == 0, { tab = 0 },
                            { Icon(Icons.Default.Home, null) }, label = { Text("Ứng dụng") })
                        NavigationBarItem(tab == 1, { tab = 1 },
                            { Icon(Icons.Default.List, null) }, label = { Text("Log") })
                    }
                }
            },
            snackbarHost = { SnackbarHost(snack) }
        ) { pad ->
            if (tab == 1) SelectionContainer(Modifier.padding(pad)) {
                Text(if (log.isEmpty()) "Chưa có lệnh nào" else log.joinToString("\n\n"),
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            } else Column(Modifier.padding(pad)) {
                if (apps.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                OutlinedTextField(query, { query = it },
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    placeholder = { Text("Tìm ứng dụng") },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    singleLine = true, shape = MaterialTheme.shapes.extraLarge)
                FilterChip(showSystem, { showSystem = !showSystem },
                    { Text("Hiện app hệ thống") }, Modifier.padding(horizontal = 16.dp))
                LazyColumn(Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Card(colors = CardDefaults.cardColors(MaterialTheme.colorScheme.tertiaryContainer)) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Fixed performance", style = MaterialTheme.typography.titleMedium)
                                    Text("Áp dụng cho cả máy", style = MaterialTheme.typography.bodySmall)
                                }
                                Toggle(fixed, ready, onFixed)
                            }
                        }
                    }
                    items(shown, key = { it.pkg }) { app ->
                        Box(Modifier.animateItem()) {
                            AppCard(app, app.pkg in angle, app.pkg in game, ready,
                                { onAngle(app, it) }, { onGame(app, it) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Toggle(on: Boolean, ready: Boolean, onChange: (Boolean) -> Unit) {
    Switch(on, onChange, enabled = ready, thumbContent = {
        Icon(if (on) Icons.Default.Check else Icons.Default.Close, null,
            Modifier.size(SwitchDefaults.IconSize))
    })
}

@Composable
private fun AppCard(
    app: AppItem, angle: Boolean, game: Boolean, ready: Boolean,
    onAngle: (Boolean) -> Unit, onGame: (Boolean) -> Unit
) {
    val pm = LocalContext.current.packageManager
    val icon by produceState<Bitmap?>(null, app.pkg) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val d = pm.getApplicationIcon(app.pkg)
                Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).also {
                    d.setBounds(0, 0, 96, 96)
                    d.draw(Canvas(it))
                }
            }.getOrNull()
        }
    }
    val background by animateColorAsState(
        if (angle || game) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceVariant, label = "card")
    Card(colors = CardDefaults.cardColors(background)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp)) { icon?.let { Image(it.asImageBitmap(), null) } }
                Column(Modifier.padding(start = 12.dp)) {
                    Text(app.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium)
                    Text(app.pkg, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            listOf(Triple("ANGLE (Vulkan)", angle, onAngle), Triple("Game mode performance", game, onGame))
                .forEach { (label, on, change) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f))
                        Toggle(on, ready, change)
                    }
                }
        }
    }
}
