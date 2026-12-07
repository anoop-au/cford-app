package com.example.litertsm8850

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.Download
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.litertsm8850.data.MODEL_PRESETS
import com.example.litertsm8850.data.ModelPreset
import com.example.litertsm8850.data.ModelRepository
import com.example.litertsm8850.ipc.IpcKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class MainActivity : ComponentActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val repo by lazy { ModelRepository(contentResolver, filesDir) }
    private val idGen = AtomicLong(1)

    private val tab = mutableStateOf(AppTab.Chat)
    private val notice = mutableStateOf("")
    private val boundState = mutableStateOf(false)
    private val modelLoaded = mutableStateOf(false)
    private val activeModelName = mutableStateOf("No model")
    private val activeModelPath = mutableStateOf("")
    private val selectedBackend = mutableStateOf(UiBackend.AUTO)
    private val resolvedBackend = mutableStateOf("-")
    private val kvTokens = mutableIntStateOf(0)
    private val coldLoadMs = mutableLongStateOf(-1L)
    private val ttftMs = mutableLongStateOf(-1L)
    private val tokPerSec = mutableFloatStateOf(0f)
    private val rssMb = mutableLongStateOf(0L)
    private val nativeHeapMb = mutableLongStateOf(0L)
    private val sending = mutableStateOf(false)
    private val draft = mutableStateOf("")
    private val benchRepeat = mutableStateOf(10)
    private val messages = mutableStateListOf<ChatMsg>()
    private val history = mutableStateListOf<BenchHistory>()
    private val tpsSamples = mutableStateListOf<Float>()
    private val modelCards = mutableStateListOf<ModelCardState>()
    private val downloadJobs = mutableMapOf<String, Job>()
    private var streamingAssistantId: Long? = null
    private var streamStartedAtNs = 0L
    private var streamChunkCount = 0

    private var outbound: Messenger? = null
    private var bound = false

    private val incoming = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val d = msg.data ?: return
            d.classLoader = classLoader
            when (msg.what) {
                IpcKeys.MSG_STATUS -> onStatus(d)
                IpcKeys.MSG_TELEMETRY -> onTelemetry(d)
                IpcKeys.MSG_ERROR -> {
                    notice.value = "Error: ${d.getString(IpcKeys.KEY_ERROR)}"
                    sending.value = false
                    streamingAssistantId = null
                }
            }
        }
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            outbound = Messenger(service)
            bound = true
            boundState.value = true
            sendIpc(IpcKeys.MSG_REGISTER_CLIENT, Bundle.EMPTY)
            notice.value = "Engine connected"
            refreshModels()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            outbound = null
            bound = false
            boundState.value = false
            modelLoaded.value = false
            resolvedBackend.value = "none"
            kvTokens.intValue = 0
            notice.value = "Engine purged"
            refreshModels()
        }
    }

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        scope.launch {
            val name = "imported-${System.currentTimeMillis()}.litertlm"
            runCatching { withContext(Dispatchers.IO) { repo.importFromUri(uri, name) } }
                .onSuccess { file ->
                    activeModelPath.value = file.absolutePath
                    activeModelName.value = file.name
                    notice.value = "Imported ${file.name}"
                    refreshModels()
                    loadModel(file.absolutePath)
                }
                .onFailure { notice.value = "Import failed: ${it.message}" }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        refreshModels()
        setContent {
            Surface(color = Lr.BgDeep, modifier = Modifier.fillMaxSize()) {
                LiteRtRoot()
            }
        }
        bindEngine()
    }

    override fun onDestroy() {
        runCatching {
            outbound?.send(Message.obtain(null, IpcKeys.MSG_UNREGISTER_CLIENT).apply { replyTo = incoming })
        }
        if (bound) runCatching { unbindService(connection) }
        bound = false
        outbound = null
        downloadJobs.values.forEach { it.cancel() }
        scope.cancel()
        super.onDestroy()
    }

    @Composable
    private fun LiteRtRoot() {
        val currentTab by tab
        Column(
            Modifier
                .fillMaxSize()
                .background(Lr.Bg)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            AppHeader(currentTab)
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                when (currentTab) {
                    AppTab.Chat -> ChatPane()
                    AppTab.Bench -> BenchPane()
                    AppTab.Models -> ModelsPane()
                }
            }
            if (currentTab == AppTab.Chat) {
                ChatComposer()
            } else if (notice.value.isNotBlank()) {
                Text(
                    notice.value,
                    color = Lr.Teal,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }
    }

    @Composable
    private fun AppHeader(currentTab: AppTab) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (boundState.value) Lr.Green else Lr.Amber)
                )
                Spacer(Modifier.width(8.dp))
                Text("LiteRT-LM", color = Lr.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text("  •  ", color = Color(0xFF4B6074), fontSize = 15.sp)
                Text("SM8850", color = Lr.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Spacer(Modifier.width(8.dp))
                StatusPill(
                    if (boundState.value) "Alive" else "Down",
                    if (boundState.value) Lr.Green else Lr.Amber,
                    if (boundState.value) Lr.GreenBg else Lr.AmberBg
                )
                Spacer(Modifier.weight(1f))
                IconButton(onClick = {
                    selectedBackend.value = when (selectedBackend.value) {
                        UiBackend.AUTO -> UiBackend.GPU
                        UiBackend.GPU -> UiBackend.CPU
                        UiBackend.CPU -> UiBackend.NPU
                        UiBackend.NPU -> UiBackend.AUTO
                    }
                    notice.value = "Backend preference: ${selectedBackend.value.wire}"
                }) {
                    Icon(Icons.Default.Settings, contentDescription = "Settings", tint = Color(0xFFB9C9D6))
                }
            }
            Text(
                currentTab.label,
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
                    val selected = currentTab == t
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) Lr.Teal else Color.Transparent)
                            .clickable {
                                tab.value = t
                                notice.value = ""
                                if (t == AppTab.Models) refreshModels()
                            }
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
    private fun ChatPane() {
        val listState = rememberLazyListState()
        LaunchedEffect(messages.size, sending.value) {
            if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
        }
        Column(Modifier.fillMaxSize()) {
            ActiveModelCard()
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 8.dp)
            ) {
                if (messages.isEmpty()) {
                    item {
                        Text(
                            "Chat cleared.",
                            color = Lr.Faint,
                            fontSize = 13.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 32.dp)
                        )
                    }
                }
                items(messages, key = { it.id }) { m ->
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
                                    m.meta,
                                    color = Lr.Muted,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(top = 10.dp)
                                )
                            }
                        }
                    }
                }
                if (sending.value) {
                    item { Text("Thinking on-device…", color = Lr.Muted, fontSize = 12.sp) }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatChip(Icons.Default.Bolt, String.format(Locale.US, "%.1f", tokPerSec.floatValue), "tok/s", Modifier.weight(1f))
                StatChip(
                    Icons.Default.Timer,
                    if (ttftMs.longValue >= 0) ttftMs.longValue.toString() else "—",
                    "ms TTFT",
                    Modifier.weight(1f)
                )
                StatChip(Icons.Default.Memory, rssMb.longValue.toString(), "MB", Modifier.weight(1f))
            }
        }
    }

    @Composable
    private fun ActiveModelCard() {
        val kv = kvTokens.intValue
        val kvPct = (kv / 2048f).coerceIn(0f, 1f)
        val downloading = modelCards.firstOrNull { it.mode == ModelMode.Downloading }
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
                            activeModelName.value,
                            color = Lr.Text,
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(8.dp))
                        StatusPill(
                            if (modelLoaded.value) "Loaded on ${resolvedBackend.value}" else "Not loaded",
                            if (modelLoaded.value) Lr.Green else Color(0xFFD6B26A),
                            if (modelLoaded.value) Lr.GreenBg else Color(0xFF2A2530)
                        )
                    }
                    Text(
                        "Backend: ${selectedBackend.value.wire}  →  Running on ${resolvedBackend.value}",
                        color = Lr.Muted,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
                Pill(
                    if (modelLoaded.value) "Change" else "Load",
                    outlined = true
                ) { unloadOrChange() }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("KV usage", color = Lr.Muted, fontSize = 11.sp)
                Text("$kv / 2048 tokens", color = Lr.Text, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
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
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(Lr.AmberBg),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Download, null, tint = Lr.Amber, modifier = Modifier.size(14.dp))
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                "${downloading.preset.name}  downloading",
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
                    Text(
                        "Pause",
                        color = Lr.Amber,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { startDownload(downloading.preset) }
                    )
                }
            }
        }
    }

    @Composable
    private fun ChatComposer() {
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
                    val selected = benchRepeat.value == n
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
                                benchRepeat.value = n
                                notice.value = "Benchmark repeat set to ${n}x."
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Tiny("Load Model") { loadModel() }
                Tiny("Reset KV") { resetKv() }
                Tiny("Stop & Purge", danger = true) { stopAndPurge() }
            }
            if (notice.value.isNotBlank()) {
                Text(notice.value, color = Lr.Teal, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            }
            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.Bottom) {
                TextField(
                    value = draft.value,
                    onValueChange = { draft.value = it },
                    placeholder = { Text("Ask on-device AI…", color = Color(0xFF64798A)) },
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp)),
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
                Row(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (draft.value.isBlank() || sending.value) Lr.Teal.copy(alpha = 0.35f) else Lr.Teal)
                        .clickable(enabled = draft.value.isNotBlank() && !sending.value) { sendPrompt() }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("SEND", color = Lr.TealDark, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.AutoMirrored.Filled.Send, null, tint = Lr.TealDark, modifier = Modifier.size(15.dp))
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Runs locally · ${benchRepeat.value}x repeat", color = Lr.Faint, fontSize = 10.sp)
                Text(
                    "SM8850 · ${selectedBackend.value.wire}",
                    color = Lr.Faint,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }

    @Composable
    private fun BenchPane() {
        val scroll = rememberScrollState()
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Metric("VmRSS", "${rssMb.longValue} MB", "Resident memory", Icons.Default.Memory, Modifier.weight(1f))
                Metric("Native Heap", "${nativeHeapMb.longValue} MB", "Allocated native", Icons.Default.Storage, Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Metric(
                    "Cold Load",
                    if (coldLoadMs.longValue >= 0) "${coldLoadMs.longValue} ms" else "—",
                    "Model to ready",
                    Icons.Default.Timer,
                    Modifier.weight(1f)
                )
                Metric(
                    "TTFT",
                    if (ttftMs.longValue >= 0) "${ttftMs.longValue} ms" else "—",
                    "First token",
                    Icons.Default.Bolt,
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
                                String.format(Locale.US, "%.1f", tokPerSec.floatValue),
                                color = Lr.Text,
                                fontSize = 26.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(" tok/s", color = Lr.Muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 4.dp))
                        }
                    }
                    StatusPill("Stable", Lr.Green, Lr.GreenBg)
                }
                Sparkline(tpsSamples.toList(), Modifier.fillMaxWidth().height(56.dp).padding(top = 16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    listOf("0s", "30s", "60s").forEach {
                        Text(it, color = Lr.Faint, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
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
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("History", color = Lr.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text("Live", color = Lr.Teal, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                if (history.isEmpty()) {
                    Text("Run a prompt to record history.", color = Lr.Faint, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
                }
                history.forEach { h ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF16222D)),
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
    private fun ModelsPane() {
        val scroll = rememberScrollState()
        LaunchedEffect(Unit) { refreshModels() }
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("On-device models", color = Lr.Muted, fontSize = 13.sp)
                Text("${modelCards.size} models", color = Lr.Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            }
            modelCards.forEach { m -> ModelCard(m) }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF101A23))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.Memory, null, tint = Lr.Teal, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(8.dp))
                Text("Downloads run in the background while you chat.", color = Lr.Muted, fontSize = 12.sp)
            }
            Pill("Import .litertlm", filled = false, modifier = Modifier.fillMaxWidth()) {
                pickModel.launch(arrayOf("*/*"))
            }
        }
    }

    @Composable
    private fun ModelCard(m: ModelCardState) {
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
            ModelMode.Downloading -> "Pause"
            ModelMode.Ready -> "Load"
            ModelMode.Needs -> "Download"
        }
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
                        Text(m.preset.name, color = Lr.Text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Spacer(Modifier.width(8.dp))
                        StatusPill(m.status, statusColor, statusBg)
                    }
                    Text(
                        "${m.preset.description.substringBefore('(').trim()} · ${m.detail}",
                        color = Lr.Muted,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                when (m.mode) {
                    ModelMode.Loaded -> Pill(action, outlined = true) { stopAndPurge() }
                    ModelMode.Needs, ModelMode.Downloading -> Pill(action, filled = true) { startDownload(m.preset) }
                    ModelMode.Ready -> Pill(action) {
                        val path = repo.resolveModelPath(m.preset.fileName).absolutePath
                        activeModelPath.value = path
                        activeModelName.value = m.preset.name
                        loadModel(path)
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
                    Text("Requires ${formatSize(m.preset.approximateBytes)} free space", color = Lr.Muted, fontSize = 11.sp)
                }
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
            val max = (samples.maxOrNull() ?: 1f).coerceAtLeast(1f)
            val min = samples.minOrNull() ?: 0f
            val range = (max - min).coerceAtLeast(0.1f)
            val stepX = size.width / (samples.size - 1).coerceAtLeast(1)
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

    /* ── IPC / model ops ──────────────────────────────────────────── */

    private fun onStatus(d: Bundle) {
        d.getString(IpcKeys.KEY_STATUS)?.let {
            if (it.contains("Model loaded", ignoreCase = true)) {
                modelLoaded.value = true
                refreshModels()
            }
            if (it.equals("Unloaded", ignoreCase = true)) modelLoaded.value = false
            notice.value = it
        }
        d.getString(IpcKeys.KEY_BACKEND_RESOLVED)?.let { resolvedBackend.value = it }
        if (d.containsKey(IpcKeys.KEY_KV_TOKENS)) kvTokens.intValue = d.getInt(IpcKeys.KEY_KV_TOKENS)
        if (d.containsKey(IpcKeys.KEY_COLD_LOAD_MS) && !d.containsKey(IpcKeys.KEY_TTFT_MS)) {
            coldLoadMs.longValue = d.getLong(IpcKeys.KEY_COLD_LOAD_MS)
        }
        if (d.containsKey(IpcKeys.KEY_TTFT_MS)) ttftMs.longValue = d.getLong(IpcKeys.KEY_TTFT_MS)
        d.getString(IpcKeys.KEY_STREAM_TEXT)?.takeIf { it.isNotEmpty() }?.let { appendStreamChunk(it) }
        if (d.containsKey(IpcKeys.KEY_STREAM_FINAL)) finishStream(d)
        d.getString(IpcKeys.KEY_ERROR)?.let {
            notice.value = "Error: $it"
            sending.value = false
            streamingAssistantId = null
        }
    }

    private fun onTelemetry(d: Bundle) {
        d.getString(IpcKeys.KEY_BACKEND_RESOLVED)?.let { resolvedBackend.value = it }
        if (d.containsKey(IpcKeys.KEY_KV_TOKENS)) kvTokens.intValue = d.getInt(IpcKeys.KEY_KV_TOKENS)
        if (d.containsKey(IpcKeys.KEY_COLD_LOAD_MS) && d.getLong(IpcKeys.KEY_COLD_LOAD_MS) >= 0) {
            coldLoadMs.longValue = d.getLong(IpcKeys.KEY_COLD_LOAD_MS)
        }
        if (d.containsKey(IpcKeys.KEY_TTFT_MS) && d.getLong(IpcKeys.KEY_TTFT_MS) >= 0) {
            ttftMs.longValue = d.getLong(IpcKeys.KEY_TTFT_MS)
        }
        if (d.containsKey(IpcKeys.KEY_VM_RSS_MB)) rssMb.longValue = d.getLong(IpcKeys.KEY_VM_RSS_MB)
        if (d.containsKey(IpcKeys.KEY_NATIVE_HEAP_MB)) nativeHeapMb.longValue = d.getLong(IpcKeys.KEY_NATIVE_HEAP_MB)
    }

    private fun appendStreamChunk(chunk: String) {
        val id = streamingAssistantId
        if (id == null) {
            val newId = idGen.getAndIncrement()
            streamingAssistantId = newId
            streamStartedAtNs = System.nanoTime()
            streamChunkCount = 1
            messages.add(ChatMsg(newId, MsgRole.Assistant, chunk))
        } else {
            streamChunkCount++
            val idx = messages.indexOfLast { it.id == id }
            if (idx >= 0) messages[idx] = messages[idx].copy(text = messages[idx].text + chunk)
        }
    }

    private fun finishStream(d: Bundle) {
        sending.value = false
        val id = streamingAssistantId
        streamingAssistantId = null
        val elapsedMs = ((System.nanoTime() - streamStartedAtNs) / 1_000_000L).coerceAtLeast(1L)
        val chunks = if (d.containsKey(IpcKeys.KEY_DECODE_TOKS_PER_SEC)) d.getInt(IpcKeys.KEY_DECODE_TOKS_PER_SEC) else streamChunkCount
        val ttft = if (d.containsKey(IpcKeys.KEY_TTFT_MS)) d.getLong(IpcKeys.KEY_TTFT_MS) else ttftMs.longValue
        val tps = chunks * 1000f / elapsedMs
        tokPerSec.floatValue = tps
        if (tps > 0f) {
            tpsSamples.add(tps)
            while (tpsSamples.size > 24) tpsSamples.removeAt(0)
        }
        val meta = buildString {
            append(String.format(Locale.US, "%.1f tok/s", tps))
            if (ttft >= 0) append(" • TTFT ${ttft}ms")
            append(" • $chunks chunks")
        }
        if (id != null) {
            val idx = messages.indexOfLast { it.id == id }
            if (idx >= 0) messages[idx] = messages[idx].copy(meta = meta)
        }
        val whenLabel = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        history.add(
            0,
            BenchHistory(
                run = "${activeModelName.value} · prompt",
                whenLabel = "Today, $whenLabel",
                speed = String.format(Locale.US, "%.1f tok/s", tps),
                ttft = if (ttft >= 0) "$ttft ms" else "—",
                note = "${resolvedBackend.value} · ${selectedBackend.value.wire}"
            )
        )
        while (history.size > 20) history.removeAt(history.lastIndex)
    }

    private fun loadModel(path: String = activeModelPath.value) {
        if (path.isBlank()) {
            notice.value = "Pick or download a model first."
            return
        }
        activeModelPath.value = path
        activeModelName.value = File(path).nameWithoutExtension.ifBlank { File(path).name }
        notice.value = "Loading ${activeModelName.value}…"
        sendIpc(
            IpcKeys.MSG_LOAD_MODEL,
            Bundle().apply {
                putString(IpcKeys.KEY_MODEL_PATH, path)
                putString(IpcKeys.KEY_BACKEND, selectedBackend.value.wire)
            }
        )
    }

    private fun unloadOrChange() {
        if (modelLoaded.value) {
            sendIpc(IpcKeys.MSG_STOP_AND_PURGE, Bundle.EMPTY)
            modelLoaded.value = false
            notice.value = "Model unloaded / purge requested."
            unbindAndRebindLater()
        } else loadModel()
    }

    private fun resetKv() {
        sendIpc(IpcKeys.MSG_RESET_KV, Bundle.EMPTY)
        kvTokens.intValue = 0
        notice.value = "KV cache cleared — 0 / 2048 tokens."
    }

    private fun stopAndPurge() {
        messages.clear()
        kvTokens.intValue = 0
        modelLoaded.value = false
        notice.value = "Chat cleared and model purged from memory."
        sendIpc(IpcKeys.MSG_STOP_AND_PURGE, Bundle.EMPTY)
        unbindAndRebindLater()
    }

    private fun sendPrompt() {
        val text = draft.value.trim()
        if (text.isEmpty() || sending.value) return
        if (!modelLoaded.value) {
            notice.value = "Load a model first."
            return
        }
        notice.value = ""
        draft.value = ""
        messages.add(ChatMsg(idGen.getAndIncrement(), MsgRole.User, text))
        sending.value = true
        streamingAssistantId = null
        streamChunkCount = 0
        streamStartedAtNs = System.nanoTime()
        val turns = benchRepeat.value
        if (turns > 1) {
            sendIpc(IpcKeys.MSG_RUN_STRESS_TEST, Bundle().apply { putInt(IpcKeys.KEY_STRESS_TURNS, turns) })
        } else {
            sendIpc(IpcKeys.MSG_PROMPT, Bundle().apply { putString(IpcKeys.KEY_PROMPT, text) })
        }
    }

    private fun startDownload(preset: ModelPreset) {
        if (downloadJobs[preset.fileName]?.isActive == true) {
            downloadJobs[preset.fileName]?.cancel()
            downloadJobs.remove(preset.fileName)
            notice.value = "${preset.name} download paused."
            refreshModels()
            return
        }
        notice.value = "${preset.name} download started."
        val job = scope.launch {
            runCatching {
                repo.download(preset) { p -> updateModelProgress(preset.fileName, p) }
            }.onSuccess { file ->
                activeModelPath.value = file.absolutePath
                notice.value = "Downloaded ${preset.fileName}"
                refreshModels()
            }.onFailure {
                notice.value = if (it is kotlinx.coroutines.CancellationException) {
                    "${preset.name} download paused."
                } else {
                    "Download failed: ${it.message}"
                }
                refreshModels()
            }
            downloadJobs.remove(preset.fileName)
        }
        downloadJobs[preset.fileName] = job
        refreshModels()
    }

    private fun updateModelProgress(fileName: String, progress: Float) {
        val idx = modelCards.indexOfFirst { it.preset.fileName == fileName }
        if (idx < 0) return
        val m = modelCards[idx]
        val bytes = (progress * m.preset.approximateBytes).toLong()
        val total = m.preset.approximateBytes
        val detail = if (total >= 1_000_000_000L) {
            String.format(Locale.US, "%.0f%% · %.2f GB of %.2f GB", progress * 100, bytes / 1e9, total / 1e9)
        } else {
            String.format(Locale.US, "%.0f%% · %d MB of %d MB", progress * 100, bytes / 1_000_000, total / 1_000_000)
        }
        modelCards[idx] = m.copy(
            mode = ModelMode.Downloading,
            status = "Downloading",
            detail = detail,
            progress = progress.coerceIn(0f, 1f)
        )
    }

    private fun refreshModels() {
        val installed = repo.installedModels().associateBy { it.name }
        if (activeModelPath.value.isBlank()) {
            installed.values.firstOrNull()?.let {
                activeModelPath.value = it.absolutePath
                activeModelName.value = it.nameWithoutExtension
            }
        }
        val cards = MODEL_PRESETS.map { preset ->
            val file = installed[preset.fileName]
            val downloading = downloadJobs[preset.fileName]?.isActive == true
            when {
                downloading -> {
                    val existing = modelCards.find { it.preset.fileName == preset.fileName }
                    ModelCardState(preset, ModelMode.Downloading, "Downloading", existing?.detail ?: "Starting…", existing?.progress ?: 0f)
                }
                file != null && activeModelPath.value == file.absolutePath && modelLoaded.value ->
                    ModelCardState(preset, ModelMode.Loaded, "Loaded", "Ready on ${resolvedBackend.value}", 1f)
                file != null ->
                    ModelCardState(preset, ModelMode.Ready, "Ready to load", "On device · ${file.length() / 1_000_000} MB", 1f)
                else ->
                    ModelCardState(preset, ModelMode.Needs, "Needs download", formatSize(preset.approximateBytes) + " · Not on device", 0f)
            }
        }
        modelCards.clear()
        modelCards.addAll(cards)
    }

    private fun formatSize(bytes: Long): String =
        if (bytes >= 1_000_000_000L) String.format(Locale.US, "%.2f GB", bytes / 1e9)
        else "${bytes / 1_000_000} MB"

    private fun sendIpc(what: Int, data: Bundle) {
        val m = outbound ?: run {
            notice.value = "Engine process not bound"
            return
        }
        try {
            m.send(Message.obtain(null, what).apply {
                this.data = data
                replyTo = incoming
            })
        } catch (e: RemoteException) {
            notice.value = "IPC failed: ${e.message}"
            bound = false
            boundState.value = false
        }
    }

    private fun bindEngine() {
        val intent = Intent(this, com.example.litertsm8850.service.LiteRtInferenceService::class.java)
        startService(intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun unbindAndRebindLater() {
        if (bound) runCatching { unbindService(connection) }
        bound = false
        boundState.value = false
        outbound = null
        resolvedBackend.value = "none"
        Handler(Looper.getMainLooper()).postDelayed({
            if (!isFinishing && !isDestroyed) {
                bindEngine()
                refreshModels()
            }
        }, 1500)
    }
}

data class ModelCardState(
    val preset: ModelPreset,
    val mode: ModelMode,
    val status: String,
    val detail: String,
    val progress: Float
)
