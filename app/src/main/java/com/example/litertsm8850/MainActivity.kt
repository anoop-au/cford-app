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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class UiBackend(val wire: String, val label: String) {
    AUTO("AUTO", "AUTO"),
    GPU("GPU", "GPU"),
    CPU("CPU", "CPU"),
    NPU("NPU", "NPU")
}

class MainActivity : ComponentActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val repo by lazy { ModelRepository(contentResolver, filesDir) }

    private val status = mutableStateOf("Connecting to engine process...")
    private val backend = mutableStateOf("-")
    private val kvText = mutableStateOf("KV 0")
    private val coldLoad = mutableStateOf("cold -")
    private val ttft = mutableStateOf("ttft -")
    private val tps = mutableStateOf("tps -")
    private val rssText = mutableStateOf("rss -")
    private val installed = mutableStateOf<List<String>>(emptyList())
    private val streamText = mutableStateOf("")
    private val downloadPct = mutableStateOf(-1f)
    private val downloading = mutableStateOf<String?>(null)
    private val busy = mutableStateOf(false)
    /** Absolute path auto-filled after download/import; also editable. */
    private val modelPath = mutableStateOf("")
    /** User-selected backend; default AUTO (GPU for non-sm8850, NPU only for *sm8850*). */
    private val selectedBackend = mutableStateOf(UiBackend.AUTO)

    private var outbound: Messenger? = null
    private var bound = false

    private val incoming = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val d: Bundle = msg.data ?: return
            d.classLoader = javaClass.classLoader
            when (msg.what) {
                IpcKeys.MSG_STATUS -> {
                    d.getString(IpcKeys.KEY_STATUS)?.let { status.value = it }
                    d.getString(IpcKeys.KEY_BACKEND_RESOLVED)?.let { backend.value = it }
                    d.getString(IpcKeys.KEY_STREAM_TEXT)?.let { streamText.value += it }
                    if (d.containsKey(IpcKeys.KEY_STREAM_FINAL)) busy.value = false
                    if (d.containsKey(IpcKeys.KEY_COLD_LOAD_MS) && !d.containsKey(IpcKeys.KEY_TTFT_MS)) {
                        coldLoad.value = "cold load ${d.getLong(IpcKeys.KEY_COLD_LOAD_MS)}ms"
                    }
                    if (d.containsKey(IpcKeys.KEY_TTFT_MS)) {
                        ttft.value = "ttft ${d.getLong(IpcKeys.KEY_TTFT_MS)}ms"
                    }
                    if (d.containsKey(IpcKeys.KEY_DECODE_TOKS_PER_SEC)) {
                        tps.value = "chunks ${d.getInt(IpcKeys.KEY_DECODE_TOKS_PER_SEC)}"
                    }
                    if (d.containsKey(IpcKeys.KEY_KV_TOKENS)) {
                        kvText.value = "KV ${d.getInt(IpcKeys.KEY_KV_TOKENS)}"
                    }
                    d.getString(IpcKeys.KEY_ERROR)?.let {
                        status.value = "Error: $it"
                        busy.value = false
                    }
                }
                IpcKeys.MSG_TELEMETRY -> {
                    d.getString(IpcKeys.KEY_BACKEND_RESOLVED)?.let { backend.value = it }
                    if (d.containsKey(IpcKeys.KEY_KV_TOKENS)) {
                        kvText.value = "KV ${d.getInt(IpcKeys.KEY_KV_TOKENS)}"
                    }
                    if (d.containsKey(IpcKeys.KEY_COLD_LOAD_MS) && d.getLong(IpcKeys.KEY_COLD_LOAD_MS) >= 0) {
                        coldLoad.value = "cold load ${d.getLong(IpcKeys.KEY_COLD_LOAD_MS)}ms"
                    }
                    if (d.containsKey(IpcKeys.KEY_TTFT_MS) && d.getLong(IpcKeys.KEY_TTFT_MS) >= 0) {
                        ttft.value = "ttft ${d.getLong(IpcKeys.KEY_TTFT_MS)}ms"
                    }
                    if (d.containsKey(IpcKeys.KEY_DECODE_TOKS_PER_SEC)) {
                        tps.value = "chunks ${d.getInt(IpcKeys.KEY_DECODE_TOKS_PER_SEC)}"
                    }
                    val rss = d.getLong(IpcKeys.KEY_VM_RSS_MB, -1L)
                    val native = d.getLong(IpcKeys.KEY_NATIVE_HEAP_MB, -1L)
                    if (rss >= 0 || native >= 0) {
                        rssText.value = "rss ${rss}MB native ${native}MB"
                    }
                    d.getString(IpcKeys.KEY_ERROR)?.let {
                        status.value = "Error: $it"
                        busy.value = false
                    }
                }
                IpcKeys.MSG_ERROR -> {
                    status.value = "Error: ${d.getString(IpcKeys.KEY_ERROR)}"
                    busy.value = false
                }
            }
        }
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            outbound = Messenger(service)
            bound = true
            send(IpcKeys.MSG_REGISTER_CLIENT, Bundle.EMPTY)
            status.value = "Engine process connected. Pick a model."
            refreshInstalled()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            outbound = null
            bound = false
            backend.value = "none"
            busy.value = false
            kvText.value = "KV 0"
            rssText.value = "rss -"
            status.value = "Engine process purged. Not bound."
        }
    }

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            busy.value = true
            scope.launch {
                val name = "imported-" + System.currentTimeMillis() + ".litertlm"
                runCatching {
                    withContext(Dispatchers.IO) { repo.importFromUri(uri, name) }
                }.onSuccess { file ->
                    modelPath.value = file.absolutePath
                    status.value = "Imported ${file.name}"
                    refreshInstalled()
                    loadModel(file.absolutePath)
                }.onFailure {
                    status.value = "Import failed: ${it.message}"
                    busy.value = false
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val darkScheme = darkColorScheme(
                background = Color(0xFF121016),
                surface = Color(0xFF1A1820),
                onSurface = Color(0xFFE8E4F0),
                onSurfaceVariant = Color(0xFFB0A8C0),
                primary = Color(0xFFB39DFF)
            )
            MaterialTheme(colorScheme = darkScheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                    contentColor = MaterialTheme.colorScheme.onBackground
                ) {
                    val scroll = rememberScrollState()
                    // verticalScroll + system bar padding keeps Stop & Purge reachable.
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            .verticalScroll(scroll)
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .padding(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "LiteRT-LM SM8850 stress bench",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(status.value, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
                        Text(
                            "backend: ${backend.value}  ${kvText.value}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text(coldLoad.value, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(ttft.value, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(tps.value, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(rssText.value, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

                        HorizontalDivider()
                        Text(
                            "Engine control",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        OutlinedTextField(
                            value = modelPath.value,
                            onValueChange = { modelPath.value = it },
                            label = { Text("Model path") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            "Backend",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            UiBackend.entries.forEach { opt ->
                                val selected = selectedBackend.value == opt
                                FilterChip(
                                    selected = selected,
                                    onClick = { selectedBackend.value = opt },
                                    label = { Text(opt.label, fontSize = 12.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f),
                                        selectedLabelColor = MaterialTheme.colorScheme.onSurface,
                                        containerColor = Color(0xFF2A2634),
                                        labelColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                )
                            }
                        }
                        Text(
                            when (selectedBackend.value) {
                                UiBackend.AUTO -> "AUTO: *sm8850* → NPU, else GPU→CPU (never NPU on generic packs)"
                                UiBackend.GPU -> "Force GPU, fall back to CPU"
                                UiBackend.CPU -> "Force CPU (4 threads)"
                                UiBackend.NPU -> "Force NPU first (SM8850 packs only recommended)"
                            },
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = bound && modelPath.value.isNotBlank(),
                                onClick = { loadModel(modelPath.value.trim()) }
                            ) { Text("Load path") }
                        }

                        if (installed.value.isEmpty()) {
                            Text(
                                "No models installed. Download a preset or import a .litertlm file.",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        installed.value.forEach { name ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    name,
                                    modifier = Modifier.weight(1f),
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.MiddleEllipsis,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Button(onClick = {
                                    val path = repo.resolveModelPath(name).absolutePath
                                    modelPath.value = path
                                    loadModel(path)
                                }) { Text("Load", fontSize = 11.sp) }
                            }
                        }

                        HorizontalDivider()
                        Text("Download presets", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                        MODEL_PRESETS.forEach { preset -> PresetRow(preset) }
                        if (downloadPct.value >= 0f) {
                            LinearProgressIndicator(
                                progress = { downloadPct.value },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                "Downloading ${downloading.value} - ${(downloadPct.value * 100).toInt()}%",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(onClick = { pickModel.launch(arrayOf("*/*")) }) {
                            Text("Import .litertlm from device")
                        }

                        HorizontalDivider()
                        Text("Run", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                        var prompt by remember { mutableStateOf("Hello! Reply in one short sentence.") }
                        OutlinedTextField(
                            value = prompt,
                            onValueChange = { prompt = it },
                            label = { Text("Prompt") },
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = bound,
                                onClick = {
                                    streamText.value = ""
                                    busy.value = true
                                    send(
                                        IpcKeys.MSG_PROMPT,
                                        Bundle().apply { putString(IpcKeys.KEY_PROMPT, prompt) }
                                    )
                                }
                            ) { Text("Send") }
                            Button(
                                enabled = bound,
                                onClick = {
                                    streamText.value = ""
                                    busy.value = true
                                    send(
                                        IpcKeys.MSG_RUN_STRESS_TEST,
                                        Bundle().apply { putInt(IpcKeys.KEY_STRESS_TURNS, 10) }
                                    )
                                }
                            ) { Text("Stress x10") }
                            OutlinedButton(
                                enabled = bound,
                                onClick = { send(IpcKeys.MSG_RESET_KV, Bundle.EMPTY) }
                            ) { Text("Reset KV") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                send(IpcKeys.MSG_CANCEL, Bundle.EMPTY)
                                busy.value = false
                            }) { Text("Cancel") }
                            Button(
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error
                                ),
                                onClick = {
                                    status.value = "Purging :ai process... (rebinding shortly)"
                                    send(IpcKeys.MSG_STOP_AND_PURGE, Bundle.EMPTY)
                                    busy.value = false
                                    unbindAndRebindLater()
                                }
                            ) { Text("Stop & purge RAM") }
                        }

                        // Response Output directly under the action buttons
                        ResponseOutputCard(streamText.value)

                        Spacer(Modifier.padding(bottom = 8.dp))
                    }
                }
            }
        }
        bindEngine()
        refreshInstalled()
        installed.value.firstOrNull()?.let { name ->
            if (modelPath.value.isBlank()) {
                modelPath.value = repo.resolveModelPath(name).absolutePath
            }
        }
    }

    override fun onDestroy() {
        runCatching {
            outbound?.send(
                Message.obtain(null, IpcKeys.MSG_UNREGISTER_CLIENT).apply { replyTo = incoming }
            )
        }
        if (bound) runCatching { unbindService(connection) }
        bound = false
        outbound = null
        scope.cancel()
        super.onDestroy()
    }

    @Composable
    private fun ResponseOutputCard(text: String) {
        val shape = RoundedCornerShape(10.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 120.dp)
                .border(1.dp, Color(0xFF3A3548), shape)
                .background(Color(0xFF16141C), shape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                "Response output",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text.ifBlank { "—" },
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = if (text.isBlank()) {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    @Composable
    private fun PresetRow(preset: ModelPreset) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(preset.name, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface)
                Text(preset.description, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedButton(
                enabled = downloading.value == null,
                onClick = {
                    downloading.value = preset.name
                    downloadPct.value = 0f
                    scope.launch {
                        runCatching {
                            repo.download(preset) { p -> downloadPct.value = p }
                        }.onSuccess { file ->
                            modelPath.value = file.absolutePath
                            status.value = "Downloaded ${preset.fileName}"
                            refreshInstalled()
                        }.onFailure {
                            status.value = "Download failed: ${it.message}"
                        }
                        downloading.value = null
                        downloadPct.value = -1f
                    }
                }
            ) { Text("Get", fontSize = 11.sp) }
        }
    }

    private fun loadModel(path: String) {
        if (path.isBlank()) return
        busy.value = true
        streamText.value = ""
        send(
            IpcKeys.MSG_LOAD_MODEL,
            Bundle().apply {
                putString(IpcKeys.KEY_MODEL_PATH, path)
                putString(IpcKeys.KEY_BACKEND, selectedBackend.value.wire)
            }
        )
    }

    private fun refreshInstalled() {
        installed.value = repo.installedModels().map { it.name }
        if (modelPath.value.isBlank()) {
            installed.value.firstOrNull()?.let { name ->
                modelPath.value = repo.resolveModelPath(name).absolutePath
            }
        }
    }

    /** Every outbound message carries replyTo so the :ai service can answer. */
    private fun send(what: Int, data: Bundle) {
        val m = outbound ?: run {
            status.value = "Engine process not bound"
            return
        }
        try {
            m.send(
                Message.obtain(null, what).apply {
                    this.data = data
                    replyTo = incoming
                }
            )
        } catch (e: RemoteException) {
            status.value = "IPC failed: ${e.message}"
            bound = false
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
        outbound = null
        backend.value = "none"
        Handler(Looper.getMainLooper()).postDelayed({
            if (!isFinishing && !isDestroyed) {
                bindEngine()
                refreshInstalled()
            }
        }, 1500)
    }
}
