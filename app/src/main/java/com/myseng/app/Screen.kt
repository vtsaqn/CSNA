@file:OptIn(ExperimentalMaterial3Api::class)

package com.myseng.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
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
    apps: List<AppItem>, enabled: Set<String>, ready: Boolean, status: String,
    message: String?, onMessageShown: () -> Unit, onConnect: () -> Unit,
    onToggle: (AppItem, Boolean) -> Unit, onReset: () -> Unit
) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = if (Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else if (dark) darkColorScheme() else lightColorScheme()

    MaterialTheme(colors) {
        var query by remember { mutableStateOf("") }
        var showSystem by remember { mutableStateOf(false) }
        val snack = remember { SnackbarHostState() }
        LaunchedEffect(message) {
            if (message != null) { snack.showSnackbar(message); onMessageShown() }
        }
        val shown = apps.filter {
            (showSystem || !it.system || it.pkg in enabled) &&
                (it.name.contains(query, true) || it.pkg.contains(query, true))
        }.sortedByDescending { it.pkg in enabled }
        Scaffold(
            topBar = {
                TopAppBar(title = { Text("MySeng") }, actions = {
                    TextButton(onReset, enabled = ready) { Text("Đặt lại") }
                })
            },
            bottomBar = {
                if (!ready) Card(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text(status)
                        Button(onConnect, Modifier.padding(top = 8.dp)) { Text("Kết nối Shizuku") }
                    }
                }
            },
            snackbarHost = { SnackbarHost(snack) }
        ) { pad ->
            Column(Modifier.padding(pad)) {
                if (apps.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                OutlinedTextField(query, { query = it },
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    placeholder = { Text("Tìm ứng dụng") },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    singleLine = true, shape = MaterialTheme.shapes.extraLarge)
                FilterChip(showSystem, { showSystem = !showSystem },
                    { Text("Hiện app hệ thống") }, Modifier.padding(horizontal = 16.dp))
                LazyColumn(Modifier.fillMaxSize()) {
                    items(shown, key = { it.pkg }) { app ->
                        AppRow(app, app.pkg in enabled, ready) { onToggle(app, it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppRow(app: AppItem, on: Boolean, ready: Boolean, onChange: (Boolean) -> Unit) {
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
        if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        label = "row")
    ListItem(
        headlineContent = { Text(app.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(app.pkg, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingContent = {
            Box(Modifier.size(40.dp)) { icon?.let { Image(it.asImageBitmap(), null) } }
        },
        trailingContent = {
            Switch(on, onChange, enabled = ready, thumbContent = {
                Icon(if (on) Icons.Default.Check else Icons.Default.Close, null,
                    Modifier.size(SwitchDefaults.IconSize))
            })
        },
        colors = ListItemDefaults.colors(containerColor = background)
    )
}
