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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.litertsm8850.data.MODEL_PRESETS
import com.example.litertsm8850.data.ModelPreset
import com.example.litertsm8850.data.ModelRepository
import com.example.litertsm8850.ipc.AiServiceContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val repo by lazy { ModelRepository(contentResolver, filesDir) }

    private val status = mutableStateOf("Connecting to engine process...")
    private val backend = mutableStateOf("-")
    private val kvText = mutableStateOf("KV 0")
    private val coldLoad = mutableStateOf("cold -")
    private val ttft = mutableStateOf("ttft -")
    private val tps = mutableStateOf("tps -")
    private val installed = mutableStateOf<List<String>>(emptyList())
    private val streamText = mutableStateOf("")
    private val downloadPct = mutableStateOf(-1f)
    private val downloading = mutableStateOf<String?>(null)
    private val busy = mutableStateOf(false)

    private var outbound: Messenger? = null
    private var bound = false

    private val incoming = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val d: Bundle = msg.data ?: return
            d.classLoader = javaClass.classLoader
            when (msg.what) {
                AiServiceContract.MSG_STATUS -> {
                    d.getString(AiServiceContract.KEY_STATUS)?.let { status.value = it }
                    d.getString(AiServiceContract.KEY_BACKEND_RESOLVED)?.let { backend.value = it }
                    d.getString(AiServiceContract.KEY_STREAM_TEXT)?.let { streamText.value += it }
                    if (d.containsKey(AiServiceContract.KEY_STREAM_FINAL)) busy.value = false
                    if (d.containsKey(AiServiceContract.KEY_COLD_LOAD_MS)) {
                        val ms = d.getLong(AiServiceContract.KEY_COLD_LOAD_MS)
                        if (d.containsKey(AiServiceContract.KEY_TTFT_MS)) {
                            ttft.value = "ttft ${ms}ms"
                            coldLoad.value = "total ${ms}ms"
                        } else {
                            coldLoad.value = "cold load ${ms}ms"
                        }
                    }
                    if (d.containsKey(AiServiceContract.KEY_TTFT_MS)) ttft.value = "ttft ${d.getLong(AiServiceContract.KEY_TTFT_MS)}ms"
                    if (d.containsKey(AiServiceContract.KEY_DECODE_TOKS_PER_SEC)) tps.value = "chunks ${d.getInt(AiServiceContract.KEY_DECODE_TOKS_PER_SEC)}"
                    if (d.containsKey(AiServiceContract.KEY_KV_TOKENS)) kvText.value = "KV ${d.getInt(AiServiceContract.KEY_KV_TOKENS)}"
                }
                AiServiceContract.MSG_TELEMETRY -> {
                    d.getString(AiServiceContract.KEY_BACKEND_RESOLVED)?.let { backend.value = it }
                    d.getInt(AiServiceContract.KEY_KV_TOKENS, 0).let { kvText.value = "KV $it" }
                    d.getString(AiServiceContract.KEY_ERROR)?.let { status.value = "Error: $it"; busy.value = false }
                }
                AiServiceContract.MSG_ERROR -> {
                    status.value = "Error: ${d.getString(AiServiceContract.KEY_ERROR)}"
                    busy.value = false
                }
            }
        }
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            outbound = Messenger(service)
            bound = true
            runCatching {
                outbound?.send(Message.obtain(null, AiServiceContract.MSG_REGISTER_CLIENT).apply { replyTo = incoming })
            }
            status.value = "Engine process connected. Pick a model."
            refreshInstalled()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            outbound = null
            bound = false
            backend.value = "none"
            busy.value = false
            status.value = "Engine process purged. Not bound."
        }
    }

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            busy.value = true
            scope.launch {
                val name = "imported-" + System.currentTimeMillis() + ".litertlm"
                val file = withContext(Dispatchers.IO) { repo.importFromUri(uri, name) }
                busy.value = false
                status.value = "Imported ${file.name}"
                refreshInstalled()
                send(AiServiceContract.MSG_LOAD_MODEL, Bundle().apply {
                    putString(AiServiceContract.KEY_MODEL_PATH, file.absolutePath)
                    putString(AiServiceContract.KEY_BACKEND, null)
                })
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
        val darkScheme = darkColorScheme(
        background = Color(0xFF121016),
        surface = Color(0xFF121016)
        )
        MaterialTheme(colorScheme = darkScheme) {
        Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground
        ) {
        val scroll = rememberScrollState()
        Column(
        modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
        Text("LiteRT-LM SM8850 stress bench", fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurface)
                    Text(status.value, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
                    Text("backend: ${backend.value} ${kvText.value}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(coldLoad.value, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(ttft.value, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(tps.value, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }

                    if (installed.value.isEmpty()) {
                    Text("No models installed. Download a preset or import a .litertlm file.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    installed.value.forEach { name ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Text(name, modifier = Modifier.weight(1f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, color = MaterialTheme.colorScheme.onSurface)
                            Button(onClick = {
                                send(AiServiceContract.MSG_LOAD_MODEL, Bundle().apply {
                                    putString(AiServiceContract.KEY_MODEL_PATH, repo.resolveModelPath(name).absolutePath)
                                    putString(AiServiceContract.KEY_BACKEND, null)
                                })
                                busy.value = true
                            }) { Text("Load", fontSize = 11.sp) }
                        }
                    }

                    HorizontalDivider()
                    Text("Download presets", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                    MODEL_PRESETS.forEach { preset -> PresetRow(preset) }
                    if (downloadPct.value >= 0f) {
                    LinearProgressIndicator(progress = { downloadPct.value }, modifier = Modifier.fillMaxWidth())
                    Text("Downloading ${downloading.value} - ${(downloadPct.value * 100).toInt()}%", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(onClick = { pickModel.launch(arrayOf("*/*")) }) { Text("Import .litertlm from device") }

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
                        Button(enabled = bound, onClick = {
                            streamText.value = ""
                            busy.value = true
                            send(AiServiceContract.MSG_PROMPT, Bundle().apply { putString(AiServiceContract.KEY_PROMPT, prompt) })
                        }) { Text("Send") }
                        Button(enabled = bound, onClick = {
                            busy.value = true
                            send(AiServiceContract.MSG_RUN_STRESS_TEST, Bundle().apply { putInt(AiServiceContract.KEY_STRESS_TURNS, 10) })
                        }) { Text("Stress x10") }
                        OutlinedButton(onClick = { send(AiServiceContract.MSG_RESET_KV, Bundle.EMPTY) }) { Text("Reset KV") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            send(AiServiceContract.MSG_CANCEL, Bundle.EMPTY)
                            busy.value = false
                        }) { Text("Cancel") }
                        Button(colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error), onClick = {
                            status.value = "Purging :ai process... (rebinding shortly)"
                            send(AiServiceContract.MSG_STOP_AND_PURGE, Bundle.EMPTY)
                            busy.value = false
                            unbindAndRebindLater()
                        }) { Text("Stop & purge RAM") }
                    }

                    if (streamText.value.isNotEmpty()) {
                    HorizontalDivider()
                    Text(streamText.value, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    }
                    }
                    }
                    }
        bindEngine()
    }

    override fun onDestroy() {
        runCatching {
            outbound?.send(Message.obtain(null, AiServiceContract.MSG_UNREGISTER_CLIENT).apply { replyTo = incoming })
        }
        if (bound) runCatching { unbindService(connection) }
        bound = false
        outbound = null
        scope.cancel()
        super.onDestroy()
    }

    @Composable
    private fun PresetRow(preset: ModelPreset) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(preset.name, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface)
                Text(preset.description, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedButton(enabled = downloading.value == null, onClick = {
                downloading.value = preset.name
                downloadPct.value = 0f
                scope.launch {
                    runCatching {
                        repo.download(preset) { p -> downloadPct.value = p }
                    }.onSuccess {
                        status.value = "Downloaded ${preset.fileName}"
                        refreshInstalled()
                    }.onFailure {
                        status.value = "Download failed: ${it.message}"
                    }
                    downloading.value = null
                    downloadPct.value = -1f
                }
            }) { Text("Get", fontSize = 11.sp) }
        }
    }

    private fun refreshInstalled() {
        installed.value = repo.installedModels().map { it.name }
    }

    private fun send(what: Int, data: Bundle) {
        val m = outbound ?: run {
            status.value = "Engine process not bound"
            return
        }
        try {
            m.send(Message.obtain(null, what).apply { this.data = data })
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
