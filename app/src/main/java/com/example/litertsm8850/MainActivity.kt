package com.example.litertsm8850

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val vm: LiteRtViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* no-op */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationsIfNeeded()
        setContent {
            Surface(color = Lr.BgDeep, modifier = Modifier.fillMaxSize()) {
                LiteRtRoot(vm)
            }
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun LiteRtRoot(vm: LiteRtViewModel) {
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Lr.BgDeep)
    ) {
        // Mockup is a single phone column. On wide Fold: Chat/Bench can add a telemetry rail;
        // Models always stays full-width single column (no half-width card squeeze).
        val wide = maxWidth >= 700.dp
        val twoPane = wide && (vm.tab == AppTab.Chat || vm.tab == AppTab.Bench)
        val shellMod = if (wide && !twoPane) {
            Modifier
                .fillMaxHeight()
                .widthIn(max = 520.dp)
                .align(Alignment.TopCenter)
        } else {
            Modifier.fillMaxSize()
        }
        Column(
            shellMod
                .background(Lr.Bg)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            AppHeader(vm)
            if (twoPane) {
                Row(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                ) {
                    Box(Modifier.weight(1.15f).fillMaxHeight().padding(end = 10.dp)) {
                        when (vm.tab) {
                            AppTab.Chat -> ChatPane(vm)
                            AppTab.Bench -> BenchPane(vm)
                            AppTab.Models -> ModelsPane(vm)
                        }
                    }
                    Box(Modifier.weight(0.85f).fillMaxHeight().padding(start = 6.dp)) {
                        LiveTelemetryPane(vm)
                    }
                }
            } else {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                ) {
                    when (vm.tab) {
                        AppTab.Chat -> ChatPane(vm)
                        AppTab.Bench -> BenchPane(vm)
                        AppTab.Models -> ModelsPane(vm)
                    }
                }
            }
            if (vm.tab == AppTab.Chat) {
                ChatComposer(vm)
            } else if (vm.notice.isNotBlank()) {
                Text(
                    vm.notice,
                    color = Lr.Teal,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }
        if (vm.showSettings) SettingsSheet(vm)
    }
}

@Composable
private fun AppHeader(vm: LiteRtViewModel) {
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(if (vm.boundState) Lr.Green else Lr.Amber)
            )
            Spacer(Modifier.width(8.dp))
            Text("LiteRT-LM", color = Lr.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Text("  •  ", color = Color(0xFF4B6074), fontSize = 15.sp)
            Text("SM8850", color = Lr.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Spacer(Modifier.width(8.dp))
            StatusPill(
                if (vm.boundState) "Alive" else "Down",
                if (vm.boundState) Lr.Green else Lr.Amber,
                if (vm.boundState) Lr.GreenBg else Lr.AmberBg
            )
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { vm.showSettings = true }) {
                Icon(Icons.Default.Settings, contentDescription = "Settings", tint = Color(0xFFB9C9D6))
            }
        }
        Text(
            vm.tab.label,
            color = Lr.Text,
            fontWeight = FontWeight.Bold,
            fontSize = 28.sp,
            modifier = Modifier.padding(top = 12.dp)
        )
        Text(
            "On-device AI Benchmark",
            color = Lr.Muted,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 4.dp)
        )
        Row(
            Modifier
                .padding(top = 16.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Lr.Surface)
                .padding(4.dp)
        ) {
            AppTab.entries.forEach { t ->
                val selected = vm.tab == t
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (selected) Lr.Teal else Color.Transparent)
                        .clickable { vm.selectTab(t) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        t.label,
                        color = if (selected) Lr.TealDark else Color(0xFF8FA3B2),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatPane(vm: LiteRtViewModel) {
    val listState = rememberLazyListState()
    val lastText = vm.messages.lastOrNull()?.text?.length ?: 0
    // Snap (not animate) while streaming to avoid cancel/restart jitter every 24ms flush.
    LaunchedEffect(vm.messages.size, vm.sending, lastText) {
        if (vm.messages.isEmpty()) return@LaunchedEffect
        val last = vm.messages.lastIndex
        val nearBottom = !listState.canScrollForward ||
            listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index == last
        if (nearBottom || vm.sending) {
            listState.scrollToItem(last)
        }
    }
    Column(Modifier.fillMaxSize()) {
        ActiveModelCard(vm)
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(top = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 8.dp)
        ) {
            if (vm.messages.isEmpty()) {
                item {
                    Text(
                        "Chat cleared.",
                        color = Lr.Faint,
                        fontSize = 13.sp,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp)
                    )
                }
            }
            items(vm.messages, key = { it.id }) { m ->
                if (m.role == MsgRole.User) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Text(
                            m.text,
                            color = Lr.TealDark,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .widthIn(max = 320.dp)
                                .clip(RoundedCornerShape(16.dp, 16.dp, 5.dp, 16.dp))
                                .background(Lr.Teal)
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        )
                    }
                } else {
                    Column(
                        Modifier
                            .widthIn(max = 360.dp)
                            .clip(RoundedCornerShape(16.dp, 16.dp, 16.dp, 5.dp))
                            .background(Lr.Surface)
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Text(m.text, color = Color(0xFFEAF1F4), fontSize = 14.sp, lineHeight = 21.sp)
                        if (!m.meta.isNullOrBlank()) {
                            Text(
                                m.meta!!,
                                color = Lr.Muted,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(top = 10.dp)
                            )
                        }
                    }
                }
            }
            if (vm.sending) {
                item {
                    val label = if (vm.stressActive && vm.stressTotal > 0) {
                        "Stress ${vm.stressTurn}/${vm.stressTotal}…"
                    } else "Thinking on-device…"
                    Text(label, color = Lr.Muted, fontSize = 12.sp)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatChip(Icons.Default.Bolt, String.format(Locale.US, "%.1f", vm.tokPerSec), "tok/s", Modifier.weight(1f))
            StatChip(
                Icons.Default.Timer,
                if (vm.ttftMs >= 0) vm.ttftMs.toString() else "—",
                "ms TTFT",
                Modifier.weight(1f)
            )
            StatChip(Icons.Default.Memory, vm.rssMb.toString(), "MB", Modifier.weight(1f))
        }
    }
}

@Composable
private fun ActiveModelCard(vm: LiteRtViewModel) {
    val kv = vm.kvTokens
    val max = vm.maxTokens.coerceAtLeast(1)
    val kvPct = (kv / max.toFloat()).coerceIn(0f, 1f)
    val downloading = vm.modelCards.firstOrNull { it.mode == ModelMode.Downloading }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Lr.CardRadius))
            .background(Lr.Surface)
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        vm.activeModelName,
                        color = Lr.Text,
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(Modifier.width(8.dp))
                    StatusPill(
                        if (vm.modelLoaded) "Loaded on ${vm.resolvedBackend}" else "Not loaded",
                        if (vm.modelLoaded) Lr.Green else Color(0xFFD6B26A),
                        if (vm.modelLoaded) Lr.GreenBg else Color(0xFF2A2530)
                    )
                }
                Text(
                    "Backend: ${vm.selectedBackend.wire}  →  Running on ${vm.resolvedBackend}",
                    color = Lr.Muted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
            Pill(if (vm.modelLoaded) "Change" else "Load", outlined = true) {
                if (vm.modelLoaded) vm.goToModels() else vm.loadModel()
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("KV usage", color = Lr.Muted, fontSize = 11.sp)
            Text("$kv / $max tokens", color = Lr.Text, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        }
        Box(
            Modifier
                .padding(top = 8.dp)
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0xFF0B131B))
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(kvPct.coerceAtLeast(0.01f))
                    .clip(RoundedCornerShape(999.dp))
                    .background(Lr.Teal)
            )
        }
        if (downloading != null) {
            Row(
                Modifier
                    .padding(top = 16.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF101A23))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(28.dp).clip(CircleShape).background(Lr.AmberBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Download, null, tint = Lr.Amber, modifier = Modifier.size(14.dp))
                }
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            "${downloading.name}  downloading",
                            color = Lr.Text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            "${(downloading.progress * 100).toInt()}%",
                            color = Lr.Amber,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    LinearProgressIndicator(
                        progress = { downloading.progress },
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = Lr.Amber,
                        trackColor = Color(0xFF0B131B)
                    )
                }
                val pauseLabel = if (downloading.supportsResume) "Pause" else "Cancel"
                Text(
                    pauseLabel,
                    color = Lr.Amber,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable {
                        downloading.preset?.let { vm.startDownload(it) }
                    }
                )
            }
        }
    }
}

@Composable
private fun ChatComposer(vm: LiteRtViewModel) {
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        vm.setPendingImage(uri)
    }
    Column(
        Modifier
            .fillMaxWidth()
            .border(1.dp, Color(0xFF1E2C39))
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("BENCHMARK", color = Lr.Faint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            listOf(1, 10, 100).forEach { n ->
                val selected = vm.benchRepeat == n
                Text(
                    "${n}x",
                    color = if (selected) Lr.TealDark else Color(0xFF9FB0BE),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(end = 6.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (selected) Lr.Teal else Lr.Surface)
                        .clickable {
                            vm.benchRepeat = n
                            vm.notice = "Benchmark repeat set to ${n}x."
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
            Spacer(Modifier.weight(1f))
            Tiny("Load Model") { vm.loadModel() }
            Tiny("Reset KV") { vm.resetKv() }
            Tiny("Stop & Purge", danger = true) { vm.stopAndPurge() }
        }
        if (vm.notice.isNotBlank()) {
            Text(vm.notice, color = Lr.Teal, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        }
        if (vm.pendingImageUri != null) {
            Row(
                Modifier.padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.Image, null, tint = Lr.Teal, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    vm.pendingImageLabel ?: "image",
                    color = Lr.Muted,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "Clear",
                    color = Lr.Danger,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clickable { vm.clearPendingImage() }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
        Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.Bottom) {
            IconButton(onClick = { pickImage.launch("image/*") }) {
                Icon(Icons.Default.Image, contentDescription = "Attach image", tint = Color(0xFF9FB0BE))
            }
            TextField(
                value = vm.draft,
                onValueChange = { vm.draft = it },
                placeholder = {
                    Text(
                        if (vm.pendingImageUri != null) "Caption or ask about the image…"
                        else "Ask on-device AI…",
                        color = Color(0xFF64798A)
                    )
                },
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(14.dp)),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Lr.Surface,
                    unfocusedContainerColor = Lr.Surface,
                    disabledContainerColor = Lr.Surface,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    cursorColor = Lr.Teal,
                    focusedTextColor = Lr.Text,
                    unfocusedTextColor = Lr.Text
                ),
                maxLines = 4
            )
            Spacer(Modifier.width(8.dp))
            if (vm.sending) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(Lr.Danger.copy(alpha = 0.25f))
                        .clickable { vm.cancelGeneration() }
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Close, null, tint = Lr.Danger, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("STOP", color = Lr.Danger, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            } else {
                val canSend = vm.draft.isNotBlank() || vm.pendingImageUri != null
                Row(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (!canSend) Lr.Teal.copy(alpha = 0.35f) else Lr.Teal)
                        .clickable(enabled = canSend) { vm.sendPrompt() }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("SEND", color = Lr.TealDark, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.AutoMirrored.Filled.Send, null, tint = Lr.TealDark, modifier = Modifier.size(15.dp))
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "Runs locally · ${vm.benchRepeat}x · ${if (vm.stressKeepKv) "keep KV" else "reset KV"}",
                color = Lr.Faint,
                fontSize = 10.sp
            )
            Text(
                "SM8850 · ${vm.selectedEngine.wire} · ${vm.selectedBackend.wire} · max ${vm.settingsMaxTokens}",
                color = Lr.Faint,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun BenchPane(vm: LiteRtViewModel) {
    val scroll = rememberScrollState()
    val ctx = LocalContext.current
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("Backend matrix", filled = true) { vm.runBackendMatrix() }
            Pill("Purge loop ×3", outlined = true) { vm.runPurgeLoop(3) }
            Pill("Export", outlined = true) {
                val csv = vm.exportBenchCsv()
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/csv"
                    putExtra(Intent.EXTRA_SUBJECT, "LiteRT bench export")
                    putExtra(Intent.EXTRA_TEXT, csv)
                }
                ctx.startActivity(Intent.createChooser(send, "Export bench CSV"))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("M1 HW probe", filled = true) { vm.runHwProbe() }
            Pill("M2 kernel", outlined = true) { vm.runKernelBench() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Metric("VmRSS", "${vm.rssMb} MB", "peak ${vm.peakRssMb}", Icons.Default.Memory, Modifier.weight(1f))
            Metric("Native Heap", "${vm.nativeHeapMb} MB", "peak ${vm.peakNativeMb}", Icons.Default.Storage, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Metric(
                "Cold Load",
                if (vm.coldLoadMs >= 0) "${vm.coldLoadMs} ms" else "—",
                "Model to ready",
                Icons.Default.Timer,
                Modifier.weight(1f)
            )
            Metric(
                "TTFT",
                if (vm.ttftMs >= 0) "${vm.ttftMs} ms" else "—",
                if (vm.decodeMs >= 0) "decode ${vm.decodeMs} ms" else "First token",
                Icons.Default.Bolt,
                Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Metric(
                "Thermal",
                thermalLabel(vm.thermalStatus) + if (vm.throttled) " ⚠" else "",
                if (vm.batteryTempC >= 0) String.format(Locale.US, "%.1f°C batt", vm.batteryTempC) else "PowerManager",
                Icons.Default.Speed,
                Modifier.weight(1f)
            )
            Metric(
                "Decode",
                String.format(Locale.US, "%.1f", vm.tokPerSec),
                "tok/s (1st→last)",
                Icons.Default.Bolt,
                Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Metric(
                "Prefill",
                String.format(Locale.US, "%.1f", vm.prefillTokPerSec),
                "tok/s (prompt/ttft)",
                Icons.Default.Timer,
                Modifier.weight(1f)
            )
            Metric(
                "Tokens",
                "${vm.promptTokens}/${vm.generatedTokens}",
                "prompt / generated",
                Icons.Default.Memory,
                Modifier.weight(1f)
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Lr.CardRadius))
                .background(Lr.Surface)
                .padding(16.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column {
                    Text("Decode speed", color = Lr.Muted, fontSize = 12.sp)
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            String.format(Locale.US, "%.1f", vm.tokPerSec),
                            color = Lr.Text,
                            fontSize = 26.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(" tok/s", color = Lr.Muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 4.dp))
                    }
                }
                StatusPill("Live", Lr.Green, Lr.GreenBg)
            }
            Sparkline(vm.tpsSamples.toList(), Modifier.fillMaxWidth().height(56.dp).padding(top = 16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val n = vm.tpsSamples.size
                val labels = when {
                    n <= 1 -> listOf("#1", "", "")
                    n == 2 -> listOf("#1", "", "#2")
                    else -> listOf("#1", "#${n / 2 + 1}", "#$n")
                }
                labels.forEach {
                    Text(it, color = Lr.Faint, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
        if (vm.matrixResults.isNotEmpty()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Lr.CardRadius))
                    .background(Lr.Surface)
                    .padding(12.dp)
            ) {
                Text("Backend matrix", color = Lr.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth()) {
                    listOf("BE", "Cold", "TTFT", "tok/s", "RSS").forEach {
                        Text(it, color = Lr.Muted, fontSize = 11.sp, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                    }
                }
                vm.matrixResults.forEach { r ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text(r.backend, color = Lr.Text, fontSize = 12.sp, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                        Text("${r.coldMs}", color = Lr.Text, fontSize = 12.sp, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                        Text("${r.ttftMs}", color = Lr.Text, fontSize = 12.sp, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                        Text(String.format(Locale.US, "%.1f", r.decodeTps), color = Lr.Text, fontSize = 12.sp, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                        Text("${r.peakRss}", color = Lr.Text, fontSize = 12.sp, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Lr.CardRadius))
                .background(Lr.Surface)
                .padding(8.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("History", color = Lr.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("Live", color = Lr.Teal, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            if (vm.history.isEmpty()) {
                Text("Run a prompt to record history.", color = Lr.Faint, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
            }
            vm.history.forEach { h ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(36.dp).clip(CircleShape).background(Color(0xFF16222D)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Speed, null, tint = Lr.Teal, modifier = Modifier.size(16.dp))
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(h.run, color = Lr.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${h.whenLabel} · ${h.note}", color = Lr.Faint, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(h.speed, color = Lr.Text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
                        Text("${h.ttft} TTFT", color = Lr.Muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveTelemetryPane(vm: LiteRtViewModel) {
    Column(
        Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(Lr.CardRadius))
            .background(Lr.Surface)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Live telemetry", color = Lr.Text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        Text("Backend ${vm.resolvedBackend}", color = Lr.Muted, fontSize = 12.sp)
        Text("KV ${vm.kvTokens}/${vm.maxTokens}", color = Lr.Text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        Text("VmRSS ${vm.rssMb} MB (peak ${vm.peakRssMb})", color = Lr.Text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        Text("Native ${vm.nativeHeapMb} MB (peak ${vm.peakNativeMb})", color = Lr.Text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        Text("TTFT ${if (vm.ttftMs >= 0) vm.ttftMs else "—"} ms", color = Lr.Text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        Text("Decode ${String.format(Locale.US, "%.1f", vm.tokPerSec)} tok/s", color = Lr.Text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        Text("Thermal ${thermalLabel(vm.thermalStatus)}", color = Lr.Text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        if (vm.batteryTempC >= 0) {
            Text(String.format(Locale.US, "Battery %.1f°C", vm.batteryTempC), color = Lr.Text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        }
        Sparkline(vm.tpsSamples.toList(), Modifier.fillMaxWidth().height(80.dp).padding(top = 8.dp))
    }
}

@Composable
private fun ModelsPane(vm: LiteRtViewModel) {
    val scroll = rememberScrollState()
    val pickModel = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) vm.importModel(uri)
    }
    LaunchedEffect(Unit) { vm.refreshModels() }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("On-device models", color = Lr.Muted, fontSize = 13.sp)
            Text(
                "${vm.modelCards.size} models",
                color = Lr.Muted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        vm.modelCards.forEach { m -> ModelCard(vm, m) }
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF101A23))
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Memory, null, tint = Lr.Teal, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                "Downloads run in the background while you chat.",
                color = Lr.Muted,
                fontSize = 12.sp
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .border(1.dp, Color(0xFF2A3B4B), RoundedCornerShape(14.dp))
                .clickable { pickModel.launch(arrayOf("*/*")) }
                .padding(vertical = 14.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "Import .litertlm",
                color = Lr.Text,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun ModelCard(vm: LiteRtViewModel, m: ModelCardState) {
    val statusColor = when (m.mode) {
        ModelMode.Loaded -> Lr.Green
        ModelMode.Downloading -> Lr.Amber
        ModelMode.Ready -> Lr.Teal
        ModelMode.Needs -> Color(0xFFD6B26A)
    }
    val statusBg = when (m.mode) {
        ModelMode.Loaded -> Lr.GreenBg
        ModelMode.Downloading -> Lr.AmberBg
        ModelMode.Ready -> Color(0xFF122B2B)
        ModelMode.Needs -> Color(0xFF252228)
    }
    val action = when (m.mode) {
        ModelMode.Loaded -> "Unload"
        ModelMode.Downloading -> if (m.supportsResume) "Pause" else "Cancel"
        ModelMode.Ready -> "Load"
        ModelMode.Needs -> "Download"
    }
    val sizeLabel = modelSizeLabel(m)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Lr.CardRadius))
            .background(Lr.Surface)
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        displayModelName(m),
                        color = Lr.Text,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    StatusPill(m.status, statusColor, statusBg)
                }
                Text(
                    "$sizeLabel · ${m.detail}",
                    color = Lr.Muted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            when (m.mode) {
                ModelMode.Loaded -> Pill(action, outlined = true) { vm.stopAndPurge() }
                ModelMode.Needs, ModelMode.Downloading -> {
                    if (m.preset != null) Pill(action, filled = true) { vm.startDownload(m.preset) }
                    else if (m.custom) {
                        Text(
                            "Delete",
                            color = Lr.Danger,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { vm.deleteModel(m.fileName) }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                }
                ModelMode.Ready -> Pill(action) {
                    if (m.preset != null) vm.loadPreset(m.preset)
                    else {
                        vm.activeModelPath = vm.absoluteModelPath(m.fileName)
                        vm.activeModelName = m.name
                        vm.loadModel(vm.activeModelPath)
                    }
                }
            }
        }
        if (m.mode == ModelMode.Downloading || m.mode == ModelMode.Loaded) {
            Box(
                Modifier
                    .padding(top = 14.dp)
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xFF0B131B))
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(m.progress.coerceAtLeast(0.02f))
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (m.mode == ModelMode.Downloading) Lr.Amber else Lr.Green)
                )
            }
        }
        if (m.mode == ModelMode.Needs) {
            Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Storage, null, tint = Lr.Muted, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    "Requires ${vm.formatSize(m.approximateBytes)} free space",
                    color = Lr.Muted,
                    fontSize = 11.sp
                )
            }
        }
        if (m.custom && m.mode != ModelMode.Needs) {
            Text(
                "Delete",
                color = Lr.Danger,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .padding(top = 10.dp)
                    .clickable { vm.deleteModel(m.fileName) }
            )
        }
    }
}

private fun displayModelName(m: ModelCardState): String {
    val raw = m.name
        .removeSuffix(" SM8850")
        .removeSuffix(" sm8850")
    return raw
}

private fun modelSizeLabel(m: ModelCardState): String {
    val desc = m.description.lowercase()
    return when {
        "vision" in desc || m.fileName.contains("FastVLM", ignoreCase = true) ->
            "0.5B · Vision"
        m.fileName.contains("Qwen", ignoreCase = true) ->
            "0.8B · Text"
        m.fileName.contains("gemma", ignoreCase = true) || m.fileName.contains("E2B", ignoreCase = true) ->
            "2B · Text"
        m.custom -> "Imported · ${formatBytesShort(m.approximateBytes)}"
        else -> formatBytesShort(m.approximateBytes)
    }
}

private fun formatBytesShort(bytes: Long): String =
    if (bytes >= 1_000_000_000L) String.format(Locale.US, "%.2f GB", bytes / 1e9)
    else "${bytes / 1_000_000} MB"

@Composable
private fun SettingsSheet(vm: LiteRtViewModel) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xCC05080C))
            .clickable { vm.showSettings = false }
    ) {
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .background(Lr.Surface)
                .clickable(enabled = false) {}
                .padding(20.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Settings", color = Lr.Text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                IconButton(onClick = { vm.showSettings = false }) {
                    Icon(Icons.Default.Close, null, tint = Lr.Muted)
                }
            }
            Text("maxNumTokens", color = Lr.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1024, 2048, 4096).forEach { n ->
                    val sel = vm.settingsMaxTokens == n
                    Text(
                        n.toString(),
                        color = if (sel) Lr.TealDark else Lr.Text,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (sel) Lr.Teal else Color(0xFF1E2D3B))
                            .clickable { vm.settingsMaxTokens = n }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
            Text("Inference engine", color = Lr.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 16.dp))
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                UiEngine.entries.forEach { eng ->
                    val sel = vm.selectedEngine == eng
                    Text(
                        eng.label,
                        color = if (sel) Lr.TealDark else Lr.Text,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (sel) Lr.Teal else Color(0xFF1E2D3B))
                            .clickable { vm.selectedEngine = eng }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
            Text("Backend preference", color = Lr.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 16.dp))
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                UiBackend.entries.forEach { be ->
                    val sel = vm.selectedBackend == be
                    Text(
                        be.wire,
                        color = if (sel) Lr.TealDark else Lr.Text,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (sel) Lr.Teal else Color(0xFF1E2D3B))
                            .clickable { vm.selectedBackend = be }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
            Text("Stress KV policy", color = Lr.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 16.dp))
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(true to "Keep KV", false to "Reset each turn").forEach { (keep, label) ->
                    val sel = vm.stressKeepKv == keep
                    Text(
                        label,
                        color = if (sel) Lr.TealDark else Lr.Text,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (sel) Lr.Teal else Color(0xFF1E2D3B))
                            .clickable { vm.stressKeepKv = keep }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
            Text("Long prefill probe", color = Lr.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 16.dp))
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0, 512, 1024, 1536).forEach { n ->
                    val sel = vm.longPrefillTokens == n
                    val label = if (n == 0) "Off" else "$n"
                    Text(
                        label,
                        color = if (sel) Lr.TealDark else Lr.Text,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (sel) Lr.Teal else Color(0xFF1E2D3B))
                            .clickable { vm.longPrefillTokens = n }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
            Text(
                "Temperature / topK / topP wire through when EngineConfig exposes sampling knobs on this pin.",
                color = Lr.Faint,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)
            )
        }
    }
}

@Composable
private fun Metric(label: String, value: String, sub: String, icon: ImageVector, modifier: Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(Lr.CardRadius))
            .background(Lr.Surface)
            .padding(14.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = Lr.Muted, fontSize = 12.sp)
            Icon(icon, null, tint = Lr.Teal, modifier = Modifier.size(16.dp))
        }
        Text(
            value,
            color = Lr.Text,
            fontSize = 22.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(top = 8.dp)
        )
        Text(sub, color = Lr.Faint, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun StatChip(icon: ImageVector, value: String, unit: String, modifier: Modifier) {
    Row(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Lr.Surface)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = Lr.Teal, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(6.dp))
        Text(value, color = Lr.Text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.width(4.dp))
        Text(unit, color = Lr.Muted, fontSize = 10.sp)
    }
}

@Composable
private fun Sparkline(samples: List<Float>, modifier: Modifier) {
    val teal = Lr.Teal
    Canvas(modifier) {
        if (samples.isEmpty()) return@Canvas
        if (samples.size == 1) {
            val y = size.height * 0.5f
            val x = size.width * 0.5f
            drawLine(teal.copy(alpha = 0.35f), Offset(0f, y), Offset(size.width, y), strokeWidth = 1.5.dp.toPx())
            drawCircle(teal, radius = 4.dp.toPx(), center = Offset(x, y))
            return@Canvas
        }
        val max = (samples.maxOrNull() ?: 1f).coerceAtLeast(1f)
        val min = samples.minOrNull() ?: 0f
        val range = (max - min).coerceAtLeast(0.1f)
        val stepX = size.width / (samples.size - 1)
        val path = Path()
        val area = Path()
        samples.forEachIndexed { i, v ->
            val x = i * stepX
            val y = size.height - ((v - min) / range) * size.height * 0.85f - size.height * 0.05f
            if (i == 0) {
                path.moveTo(x, y)
                area.moveTo(x, size.height)
                area.lineTo(x, y)
            } else {
                path.lineTo(x, y)
                area.lineTo(x, y)
            }
        }
        area.lineTo(size.width, size.height)
        area.close()
        drawPath(area, color = teal.copy(alpha = 0.14f))
        drawPath(path, color = teal, style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        val lastY = size.height - ((samples.last() - min) / range) * size.height * 0.85f - size.height * 0.05f
        drawCircle(teal, radius = 3.5.dp.toPx(), center = Offset(size.width, lastY))
    }
}

@Composable
private fun StatusPill(text: String, fg: Color, bg: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(fg))
        Spacer(Modifier.width(4.dp))
        Text(text, color = fg, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun Pill(
    label: String,
    outlined: Boolean = false,
    filled: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val bg = when {
        filled -> Lr.Teal
        outlined -> Color.Transparent
        else -> Color(0xFF1E2D3B)
    }
    val fg = if (filled) Lr.TealDark else Lr.Text
    Text(
        label,
        color = fg,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .then(if (outlined) Modifier.border(1.dp, Color(0xFF2A3B4B), RoundedCornerShape(999.dp)) else Modifier)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    )
}

@Composable
private fun Tiny(label: String, danger: Boolean = false, onClick: () -> Unit) {
    Text(
        label,
        color = if (danger) Lr.Danger else Color(0xFFA9BCCB),
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    )
}

private fun thermalLabel(status: Int): String = when (status) {
    PowerManager.THERMAL_STATUS_NONE -> "NONE"
    PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
    PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
    PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
    PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
    PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
    PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
    else -> status.toString()
}
