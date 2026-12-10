package com.example.litertsm8850

import android.app.Application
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.litertsm8850.data.MODEL_PRESETS
import com.example.litertsm8850.data.ModelPreset
import com.example.litertsm8850.data.ModelRepository
import com.example.litertsm8850.ipc.IpcKeys
import com.example.litertsm8850.service.LiteRtInferenceService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class LiteRtViewModel(app: Application) : AndroidViewModel(app) {
    private val repo: ModelRepository = LiteRtApp.from(app).modelRepository
    private val idGen = AtomicLong(1)
    private val mainHandler = Handler(Looper.getMainLooper())

    var tab by mutableStateOf(AppTab.Chat)
    var notice by mutableStateOf("")
    var boundState by mutableStateOf(false)
    var modelLoaded by mutableStateOf(false)
    var activeModelName by mutableStateOf("No model")
    var activeModelPath by mutableStateOf("")
    var selectedBackend by mutableStateOf(UiBackend.AUTO)
    var selectedEngine by mutableStateOf(UiEngine.LITERT)
    var resolvedBackend by mutableStateOf("-")
    var resolvedEngine by mutableStateOf(UiEngine.LITERT.wire)
    var kvTokens by mutableIntStateOf(0)
    var maxTokens by mutableIntStateOf(2048)
    var coldLoadMs by mutableLongStateOf(-1L)
    var ttftMs by mutableLongStateOf(-1L)
    var tokPerSec by mutableFloatStateOf(0f)
    var prefillTokPerSec by mutableFloatStateOf(0f)
    var promptTokens by mutableIntStateOf(0)
    var generatedTokens by mutableIntStateOf(0)
    var decodeMs by mutableLongStateOf(-1L)
    var rssMb by mutableLongStateOf(0L)
    var nativeHeapMb by mutableLongStateOf(0L)
    var peakRssMb by mutableLongStateOf(0L)
    var peakNativeMb by mutableLongStateOf(0L)
    var thermalStatus by mutableIntStateOf(0)
    var batteryTempC by mutableFloatStateOf(-1f)
    var batteryTempBeforeC by mutableFloatStateOf(-1f)
    var batteryTempAfterC by mutableFloatStateOf(-1f)
    var throttled by mutableStateOf(false)
    var lastProbeJson by mutableStateOf("")
    val probeLog = mutableStateListOf<String>()
    var sending by mutableStateOf(false)
    var stressActive by mutableStateOf(false)
    var stressTurn by mutableIntStateOf(0)
    var stressTotal by mutableIntStateOf(0)
    var draft by mutableStateOf("")
    var benchRepeat by mutableIntStateOf(10)
    var stressKeepKv by mutableStateOf(true)
    var longPrefillTokens by mutableIntStateOf(0) // 0=off, 512/1024/1536
    var settingsMaxTokens by mutableIntStateOf(2048)
    var showSettings by mutableStateOf(false)
    /** Content URI of an attached image (shown in composer; cleared after send). */
    var pendingImageUri by mutableStateOf<Uri?>(null)
    var pendingImageLabel by mutableStateOf<String?>(null)

    val messages = mutableStateListOf<ChatMsg>()
    val history = mutableStateListOf<BenchHistory>()
    val tpsSamples = mutableStateListOf<Float>()
    val modelCards = mutableStateListOf<ModelCardState>()
    val matrixResults = mutableStateListOf<MatrixRow>()
    val purgeLoopLog = mutableStateListOf<String>()
    @Volatile private var matrixActive = false
    @Volatile private var purgeLoopActive = false

    private val downloadJobs = mutableMapOf<String, Job>()
    /** Per-file HTTP Range support; defaults true until headers arrive. */
    private val resumeByFile = mutableMapOf<String, Boolean>()
    private var outbound: Messenger? = null
    private var bound = false

    // Stream coalescing
    private var streamingAssistantId: Long? = null
    private var streamBuf = StringBuilder()
    private var streamFlushJob: Job? = null
    private var streamStartedAtNs = 0L
    private var streamChunkCount = 0
    private var pendingImageCachePath: String? = null

    private val incoming = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val d = msg.data ?: return
            d.classLoader = getApplication<Application>().classLoader
            when (msg.what) {
                IpcKeys.MSG_STATUS -> onStatus(d)
                IpcKeys.MSG_TELEMETRY -> onTelemetry(d)
                IpcKeys.MSG_ERROR -> {
                    notice = "Error: ${d.getString(IpcKeys.KEY_ERROR)}"
                    sending = false
                    stressActive = false
                    streamingAssistantId = null
                    streamBuf.clear()
                }
            }
        }
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            outbound = Messenger(service)
            bound = true
            boundState = true
            sendIpc(IpcKeys.MSG_REGISTER_CLIENT, Bundle.EMPTY)
            notice = "Engine connected"
            refreshModels()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            outbound = null
            bound = false
            boundState = false
            modelLoaded = false
            resolvedBackend = "none"
            kvTokens = 0
            sending = false
            stressActive = false
            notice = "Engine purged"
            refreshModels()
        }
    }

    init {
        refreshModels()
        bindEngine()
    }

    override fun onCleared() {
        runCatching {
            outbound?.send(Message.obtain(null, IpcKeys.MSG_UNREGISTER_CLIENT).apply { replyTo = incoming })
        }
        if (bound) runCatching {
            getApplication<Application>().unbindService(connection)
        }
        bound = false
        outbound = null
        // Downloads survive Activity death via ViewModel; cancel only when process dies.
        downloadJobs.values.forEach { it.cancel() }
        super.onCleared()
    }

    fun cycleBackend() {
        selectedBackend = when (selectedBackend) {
            UiBackend.AUTO -> UiBackend.GPU
            UiBackend.GPU -> UiBackend.CPU
            UiBackend.CPU -> UiBackend.NPU
            UiBackend.NPU -> UiBackend.AUTO
        }
        notice = "Backend preference: ${selectedBackend.wire}"
    }

    fun selectTab(t: AppTab) {
        tab = t
        notice = ""
        if (t == AppTab.Models) refreshModels()
    }

    fun goToModels() {
        tab = AppTab.Models
        notice = "Pick a model to load."
        refreshModels()
    }

    fun loadModel(path: String = activeModelPath) {
        if (path.isBlank()) {
            notice = "Pick or download a model first."
            return
        }
        activeModelPath = path
        activeModelName = File(path).nameWithoutExtension.ifBlank { File(path).name }
        notice = "Loading $activeModelName via ${selectedEngine.label}…"
        sendIpc(
            IpcKeys.MSG_LOAD_MODEL,
            Bundle().apply {
                putString(IpcKeys.KEY_MODEL_PATH, path)
                putString(IpcKeys.KEY_BACKEND, selectedBackend.wire)
                putString(IpcKeys.KEY_ENGINE, selectedEngine.wire)
                putInt(IpcKeys.KEY_MAX_TOKENS, settingsMaxTokens)
            }
        )
    }

    fun runHwProbe() {
        notice = "M1 hardware probe…"
        sendIpc(IpcKeys.MSG_RUN_HW_PROBE, Bundle.EMPTY)
    }

    fun runKernelBench(rows: Int = 128, cols: Int = 1024, reps: Int = 100, warmup: Int = 10) {
        notice = "M2 kernel bench…"
        sendIpc(
            IpcKeys.MSG_RUN_KERNEL_BENCH,
            Bundle().apply {
                putInt(IpcKeys.KEY_KERNEL_ROWS, rows)
                putInt(IpcKeys.KEY_KERNEL_COLS, cols)
                putInt(IpcKeys.KEY_KERNEL_REPS, reps)
                putInt(IpcKeys.KEY_KERNEL_WARMUP, warmup)
            }
        )
    }

    fun resetKv() {
        sendIpc(IpcKeys.MSG_RESET_KV, Bundle.EMPTY)
        kvTokens = 0
        notice = "KV cache cleared — 0 / $maxTokens tokens."
    }

    fun stopAndPurge() {
        messages.clear()
        kvTokens = 0
        modelLoaded = false
        sending = false
        stressActive = false
        notice = "Chat cleared and model purged from memory."
        sendIpc(IpcKeys.MSG_STOP_AND_PURGE, Bundle.EMPTY)
        unbindAndRebindLater()
    }

    fun cancelGeneration() {
        sendIpc(IpcKeys.MSG_CANCEL, Bundle.EMPTY)
        notice = "Cancel requested…"
    }

    fun setPendingImage(uri: Uri?) {
        pendingImageUri = uri
        pendingImageLabel = uri?.lastPathSegment
        pendingImageCachePath = null
        notice = if (uri != null) {
            "Image attached: ${uri.lastPathSegment ?: "image"} (sent with next prompt)"
        } else {
            "Image cleared"
        }
    }

    fun clearPendingImage() {
        pendingImageUri = null
        pendingImageLabel = null
        pendingImageCachePath?.let { runCatching { File(it).delete() } }
        pendingImageCachePath = null
    }

    fun sendPrompt() {
        val text = draft.trim()
        if ((text.isEmpty() && pendingImageUri == null) || sending) return
        if (!modelLoaded) {
            notice = "Load a model first."
            return
        }
        notice = ""
        draft = ""
        val imageUri = pendingImageUri
        val imageLabel = pendingImageLabel
        pendingImageUri = null
        pendingImageLabel = null
        val prompt = if (longPrefillTokens > 0) {
            buildString {
                append(if (text.isBlank()) "Describe the image." else text)
                append("\n\n")
                // ~4 chars/token padding for long-prefill probe
                val pad = "lorem ".repeat((longPrefillTokens * 4) / 6)
                append(pad.take(longPrefillTokens * 4))
            }
        } else {
            if (text.isBlank()) "Describe the image." else text
        }
        val userShown = buildString {
            append(if (text.isBlank()) "Describe the image." else text)
            if (imageLabel != null) append("\n[image: $imageLabel]")
        }
        messages.add(ChatMsg(idGen.getAndIncrement(), MsgRole.User, userShown))
        sending = true
        streamingAssistantId = null
        streamBuf.clear()
        streamChunkCount = 0
        streamStartedAtNs = System.nanoTime()
        val turns = benchRepeat
        if (turns > 1) {
            // Multimodal stress not supported — text-only stress path
            stressActive = true
            stressTurn = 0
            stressTotal = turns
            sendIpc(
                IpcKeys.MSG_RUN_STRESS_TEST,
                Bundle().apply {
                    putInt(IpcKeys.KEY_STRESS_TURNS, turns)
                    putString(IpcKeys.KEY_PROMPT, prompt)
                    putBoolean(IpcKeys.KEY_STRESS_KEEP_KV, stressKeepKv)
                }
            )
        } else {
            stressActive = false
            viewModelScope.launch {
                val imagePath = imageUri?.let { cacheImageForIpc(it) }
                pendingImageCachePath = imagePath
                sendIpc(
                    IpcKeys.MSG_PROMPT,
                    Bundle().apply {
                        putString(IpcKeys.KEY_PROMPT, prompt)
                        if (imagePath != null) putString(IpcKeys.KEY_IMAGE_PATH, imagePath)
                    }
                )
            }
        }
    }

    /** Copy content URI into app cache so :ai can open it as ImageFile. */
    private suspend fun cacheImageForIpc(uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(getApplication<Application>().cacheDir, "prompt_images").apply { mkdirs() }
            val out = File(dir, "img_${System.currentTimeMillis()}.bin")
            getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            } ?: return@runCatching null
            out.absolutePath
        }.getOrNull()
    }

    fun startDownload(preset: ModelPreset) {
        if (downloadJobs[preset.fileName]?.isActive == true) {
            downloadJobs[preset.fileName]?.cancel()
            downloadJobs.remove(preset.fileName)
            val supports = resumeByFile[preset.fileName] ?: true
            if (!supports) {
                repo.deletePartial(preset.fileName)
                notice = "${preset.name} download cancelled."
            } else {
                notice = "${preset.name} download paused."
            }
            refreshModels()
            return
        }
        notice = "${preset.name} download started."
        // Optimistic default until headers arrive
        resumeByFile[preset.fileName] = true
        val job = viewModelScope.launch {
            runCatching {
                val result = repo.download(
                    preset = preset,
                    onProgress = { p ->
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            updateModelProgress(preset.fileName, p)
                        }
                    },
                    onSupportsResume = { supports ->
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            resumeByFile[preset.fileName] = supports
                            updateModelSupportsResume(preset.fileName, supports)
                        }
                    }
                )
                resumeByFile[preset.fileName] = result.supportsResume
                activeModelPath = result.file.absolutePath
                notice = "Downloaded ${preset.fileName}"
                refreshModels()
            }.onFailure {
                notice = if (it is kotlinx.coroutines.CancellationException) {
                    val supports = resumeByFile[preset.fileName] ?: true
                    if (!supports) {
                        repo.deletePartial(preset.fileName)
                        "${preset.name} download cancelled."
                    } else {
                        "${preset.name} download paused."
                    }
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

    fun importModel(uri: Uri) {
        viewModelScope.launch {
            val name = "imported-${System.currentTimeMillis()}.litertlm"
            runCatching { withContext(Dispatchers.IO) { repo.importFromUri(uri, name) } }
                .onSuccess { file ->
                    activeModelPath = file.absolutePath
                    activeModelName = file.name
                    notice = "Imported ${file.name}"
                    refreshModels()
                    loadModel(file.absolutePath)
                }
                .onFailure { notice = "Import failed: ${it.message}" }
        }
    }

    fun deleteModel(fileName: String) {
        val f = repo.resolveModelPath(fileName)
        if (repo.delete(f)) {
            if (activeModelPath == f.absolutePath) {
                activeModelPath = ""
                activeModelName = "No model"
                modelLoaded = false
            }
            notice = "Deleted $fileName"
            refreshModels()
        }
    }

    fun loadPreset(preset: ModelPreset) {
        val path = repo.resolveModelPath(preset.fileName).absolutePath
        activeModelPath = path
        activeModelName = preset.name
        loadModel(path)
    }

    fun exportBenchCsv(): String {
        val sb = StringBuilder()
        sb.appendLine(
            "run,when,engine,backend,speed,prefill_tps,decode_tps,prompt_tokens,generated_tokens," +
                "ttft,battery_before,battery_after,throttled,note"
        )
        history.forEach { h ->
            sb.appendLine(
                listOf(
                    h.run,
                    h.whenLabel,
                    h.engine.ifBlank { "—" },
                    h.backend.ifBlank { "—" },
                    h.speed,
                    String.format(java.util.Locale.US, "%.2f", h.prefillTps),
                    String.format(java.util.Locale.US, "%.2f", h.decodeTps),
                    h.promptTokens.toString(),
                    h.generatedTokens.toString(),
                    h.ttft,
                    if (h.batteryBeforeC >= 0f) {
                        String.format(java.util.Locale.US, "%.1f", h.batteryBeforeC)
                    } else {
                        "—"
                    },
                    if (h.batteryAfterC >= 0f) {
                        String.format(java.util.Locale.US, "%.1f", h.batteryAfterC)
                    } else {
                        "—"
                    },
                    h.throttled.toString(),
                    h.note
                ).joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" }
            )
        }
        if (matrixResults.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("backend,cold_ms,ttft_ms,decode_tps,peak_rss_mb,peak_native_mb,note")
            matrixResults.forEach { r ->
                sb.appendLine("${r.backend},${r.coldMs},${r.ttftMs},${r.decodeTps},${r.peakRss},${r.peakNative},${r.note}")
            }
        }
        if (probeLog.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("probe_log")
            probeLog.forEach { line ->
                sb.appendLine("\"${line.replace("\"", "\"\"")}\"")
            }
        }
        return sb.toString()
    }

    /** One-tap NPU→GPU→CPU matrix on the active model (LiteRT only). */
    fun runBackendMatrix() {
        if (activeModelPath.isBlank()) {
            notice = "Load or select a model first."
            return
        }
        if (sending || stressActive) {
            notice = "Wait for current generation to finish."
            return
        }
        if (selectedEngine != UiEngine.LITERT) {
            notice = "Backend matrix requires LiteRT-LM — switch engine in Settings."
            return
        }
        viewModelScope.launch {
            matrixResults.clear()
            matrixActive = true
            notice = "Backend matrix starting…"
            val path = activeModelPath
            val savedEngine = selectedEngine
            selectedEngine = UiEngine.LITERT
            val order = listOf(UiBackend.NPU, UiBackend.GPU, UiBackend.CPU)
            try {
            for (be in order) {
                if (!isActive) break
                selectedBackend = be
                // Clear stale metrics so a failed run cannot inherit prior tok/s.
                ttftMs = -1L
                tokPerSec = 0f
                prefillTokPerSec = 0f
                promptTokens = 0
                generatedTokens = 0
                decodeMs = -1L
                val rebound = purgeAndAwaitRebind(timeoutMs = 12_000)
                if (!rebound) {
                    matrixResults.add(MatrixRow(be.wire, -1, -1, 0f, 0, 0, "rebind failed"))
                    continue
                }
                val loadDone = waitForStatus({ modelLoaded }, timeoutMs = 120_000) {
                    loadModel(path)
                }
                if (!loadDone) {
                    matrixResults.add(MatrixRow(be.wire, -1, -1, 0f, 0, 0, "load failed"))
                    continue
                }
                val cold = coldLoadMs
                sending = true
                streamStartedAtNs = System.nanoTime()
                streamingAssistantId = null
                streamBuf.clear()
                sendIpc(
                    IpcKeys.MSG_PROMPT,
                    Bundle().apply { putString(IpcKeys.KEY_PROMPT, "Matrix probe: reply with one short sentence.") }
                )
                val finished = waitForStatus({ !sending }, timeoutMs = 120_000) {}
                val rowTps = tokPerSec
                val rowTtft = ttftMs
                matrixResults.add(
                    MatrixRow(
                        backend = be.wire,
                        coldMs = cold,
                        ttftMs = rowTtft,
                        decodeTps = rowTps,
                        peakRss = peakRssMb,
                        peakNative = peakNativeMb,
                        note = when {
                            !finished -> "timeout"
                            rowTps <= 0f && rowTtft < 0 -> "no metrics"
                            else -> "ok"
                        }
                    )
                )
                // History row is written once by finishStream while matrixActive.
            }
            } finally {
                matrixActive = false
                selectedEngine = savedEngine
            }
            notice = "Backend matrix complete (${matrixResults.size} runs)."
            tab = AppTab.Bench
        }
    }

    /** N-cycle Load → Infer → Purge → Rebind leak probe. */
    fun runPurgeLoop(cycles: Int = 3) {
        if (activeModelPath.isBlank()) {
            notice = "Select a model path first."
            return
        }
        if (sending || stressActive) {
            notice = "Wait for current generation to finish."
            return
        }
        viewModelScope.launch {
            purgeLoopLog.clear()
            purgeLoopActive = true
            val path = activeModelPath
            try {
            repeat(cycles) { i ->
                notice = "Purge loop ${i + 1}/$cycles — load"
                if (!boundState) {
                    val ok = waitForStatus({ boundState }, 10_000) { bindEngine() }
                    if (!ok) {
                        purgeLoopLog.add(0, "cycle ${i + 1}: bind failed")
                        return@repeat
                    }
                }
                modelLoaded = false
                val loaded = waitForStatus({ modelLoaded }, 90_000) { loadModel(path) }
                if (!loaded) {
                    purgeLoopLog.add(0, "cycle ${i + 1}: load failed")
                    return@repeat
                }
                val beforeRss = rssMb
                sending = true
                sendIpc(IpcKeys.MSG_PROMPT, Bundle().apply {
                    putString(IpcKeys.KEY_PROMPT, "Purge-loop probe turn ${i + 1}. One short sentence.")
                })
                val finished = waitForStatus({ !sending }, 90_000) {}
                val midRss = rssMb
                notice = "Purge loop ${i + 1}/$cycles — purge"
                val rebound = purgeAndAwaitRebind(timeoutMs = 12_000)
                val line =
                    "cycle ${i + 1}: beforeRss=$beforeRss midRss=$midRss peakRss=$peakRssMb " +
                        "peakNat=$peakNativeMb finished=$finished rebound=$rebound"
                purgeLoopLog.add(0, line)
                history.add(
                    0,
                    BenchHistory(
                        run = "Purge loop ${i + 1}",
                        whenLabel = nowLabel(),
                        speed = "—",
                        ttft = "—",
                        note = line,
                        engine = resolvedEngine.ifBlank { selectedEngine.wire },
                        backend = resolvedBackend
                    )
                )
            }
            } finally {
                purgeLoopActive = false
            }
            notice = "Purge loop done — see Bench history."
            tab = AppTab.Bench
        }
    }

    /**
     * Stop & purge with explicit unbind + delayed rebind (same as [stopAndPurge]),
     * clearing [modelLoaded] first so waiters never succeed on a stale true.
     */
    private suspend fun purgeAndAwaitRebind(timeoutMs: Long): Boolean {
        modelLoaded = false
        sending = false
        stressActive = false
        sendIpc(IpcKeys.MSG_STOP_AND_PURGE, Bundle.EMPTY)
        unbindAndRebindLater()
        return waitForStatus({ boundState }, timeoutMs) {}
    }

    private suspend fun waitForStatus(
        predicate: () -> Boolean,
        timeoutMs: Long,
        kick: () -> Unit
    ): Boolean {
        kick()
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (predicate()) return true
            delay(200)
        }
        return predicate()
    }

    private fun onStatus(d: Bundle) {
        d.getString(IpcKeys.KEY_STATUS)?.let {
            if (it.contains("Model loaded", ignoreCase = true)) {
                modelLoaded = true
                refreshModels()
            }
            if (it.equals("Unloaded", ignoreCase = true)) modelLoaded = false
            notice = it
        }
        d.getString(IpcKeys.KEY_BACKEND_RESOLVED)?.let { resolvedBackend = it }
        d.getString(IpcKeys.KEY_ENGINE)?.let { resolvedEngine = it }
        if (d.containsKey(IpcKeys.KEY_KV_TOKENS)) kvTokens = d.getInt(IpcKeys.KEY_KV_TOKENS)
        if (d.containsKey(IpcKeys.KEY_MAX_TOKENS)) maxTokens = d.getInt(IpcKeys.KEY_MAX_TOKENS)
        if (d.containsKey(IpcKeys.KEY_COLD_LOAD_MS) && !d.containsKey(IpcKeys.KEY_TTFT_MS)) {
            coldLoadMs = d.getLong(IpcKeys.KEY_COLD_LOAD_MS)
        }
        if (d.containsKey(IpcKeys.KEY_TTFT_MS)) ttftMs = d.getLong(IpcKeys.KEY_TTFT_MS)
        if (d.containsKey(IpcKeys.KEY_DECODE_MS)) decodeMs = d.getLong(IpcKeys.KEY_DECODE_MS)
        if (d.containsKey(IpcKeys.KEY_PREFILL_TOKS_PER_SEC)) {
            prefillTokPerSec = d.getFloat(IpcKeys.KEY_PREFILL_TOKS_PER_SEC)
        }
        if (d.containsKey(IpcKeys.KEY_PROMPT_TOKENS)) promptTokens = d.getInt(IpcKeys.KEY_PROMPT_TOKENS)
        if (d.containsKey(IpcKeys.KEY_GENERATED_TOKENS)) generatedTokens = d.getInt(IpcKeys.KEY_GENERATED_TOKENS)
        if (d.containsKey(IpcKeys.KEY_BATTERY_TEMP_C_BEFORE)) {
            batteryTempBeforeC = d.getFloat(IpcKeys.KEY_BATTERY_TEMP_C_BEFORE)
        }
        if (d.containsKey(IpcKeys.KEY_BATTERY_TEMP_C_AFTER)) {
            batteryTempAfterC = d.getFloat(IpcKeys.KEY_BATTERY_TEMP_C_AFTER)
        }
        if (d.containsKey(IpcKeys.KEY_THROTTLED)) throttled = d.getBoolean(IpcKeys.KEY_THROTTLED)
        d.getString(IpcKeys.KEY_PROBE_JSON)?.let { json ->
            lastProbeJson = json
            val short = if (json.length > 180) json.take(180) + "…" else json
            probeLog.add(0, "${nowLabel()} · $short")
            while (probeLog.size > 20) probeLog.removeAt(probeLog.lastIndex)
            val isM1 = json.contains("\"m1_hw\"") || json.contains("m1_hw")
            val eng = d.getString(IpcKeys.KEY_ENGINE)
                ?: resolvedEngine.ifBlank { UiEngine.JACKFRUIT_C.wire }
            history.add(
                0,
                BenchHistory(
                    run = if (isM1) "M1 HW probe" else "M2 kernel bench",
                    whenLabel = nowLabel(),
                    speed = "—",
                    ttft = "—",
                    note = short,
                    engine = eng,
                    backend = if (isM1) "hw_probe" else "int8_gemv",
                    batteryBeforeC = if (d.containsKey(IpcKeys.KEY_BATTERY_TEMP_C_BEFORE)) {
                        d.getFloat(IpcKeys.KEY_BATTERY_TEMP_C_BEFORE)
                    } else {
                        -1f
                    },
                    batteryAfterC = if (d.containsKey(IpcKeys.KEY_BATTERY_TEMP_C_AFTER)) {
                        d.getFloat(IpcKeys.KEY_BATTERY_TEMP_C_AFTER)
                    } else {
                        -1f
                    },
                    throttled = d.getBoolean(IpcKeys.KEY_THROTTLED, false)
                )
            )
        }
        if (d.containsKey(IpcKeys.KEY_STRESS_TURN)) stressTurn = d.getInt(IpcKeys.KEY_STRESS_TURN)
        if (d.containsKey(IpcKeys.KEY_STRESS_TOTAL)) {
            stressTotal = d.getInt(IpcKeys.KEY_STRESS_TOTAL)
            if (stressTotal > 0) stressActive = true
        }
        d.getString(IpcKeys.KEY_STREAM_TEXT)?.takeIf { it.isNotEmpty() }?.let { enqueueStreamChunk(it) }
        if (d.containsKey(IpcKeys.KEY_STREAM_FINAL)) finishStream(d)
        if (d.getBoolean(IpcKeys.KEY_STRESS_FINAL, false)) {
            stressActive = false
            sending = false
        }
        d.getString(IpcKeys.KEY_ERROR)?.let {
            notice = "Error: $it"
            sending = false
            stressActive = false
            streamingAssistantId = null
            streamBuf.clear()
        }
    }

    private fun onTelemetry(d: Bundle) {
        d.getString(IpcKeys.KEY_BACKEND_RESOLVED)?.let { resolvedBackend = it }
        d.getString(IpcKeys.KEY_ENGINE)?.let { resolvedEngine = it }
        if (d.containsKey(IpcKeys.KEY_KV_TOKENS)) kvTokens = d.getInt(IpcKeys.KEY_KV_TOKENS)
        if (d.containsKey(IpcKeys.KEY_MAX_TOKENS)) maxTokens = d.getInt(IpcKeys.KEY_MAX_TOKENS)
        if (d.containsKey(IpcKeys.KEY_COLD_LOAD_MS) && d.getLong(IpcKeys.KEY_COLD_LOAD_MS) >= 0) {
            coldLoadMs = d.getLong(IpcKeys.KEY_COLD_LOAD_MS)
        }
        if (d.containsKey(IpcKeys.KEY_TTFT_MS) && d.getLong(IpcKeys.KEY_TTFT_MS) >= 0) {
            ttftMs = d.getLong(IpcKeys.KEY_TTFT_MS)
        }
        if (d.containsKey(IpcKeys.KEY_DECODE_TOKS_PER_SEC)) {
            val tps = d.getFloat(IpcKeys.KEY_DECODE_TOKS_PER_SEC)
            if (tps > 0f) tokPerSec = tps
        }
        if (d.containsKey(IpcKeys.KEY_PREFILL_TOKS_PER_SEC)) {
            val p = d.getFloat(IpcKeys.KEY_PREFILL_TOKS_PER_SEC)
            if (p > 0f) prefillTokPerSec = p
        }
        if (d.containsKey(IpcKeys.KEY_PROMPT_TOKENS)) promptTokens = d.getInt(IpcKeys.KEY_PROMPT_TOKENS)
        if (d.containsKey(IpcKeys.KEY_GENERATED_TOKENS)) generatedTokens = d.getInt(IpcKeys.KEY_GENERATED_TOKENS)
        if (d.containsKey(IpcKeys.KEY_VM_RSS_MB)) rssMb = d.getLong(IpcKeys.KEY_VM_RSS_MB)
        if (d.containsKey(IpcKeys.KEY_NATIVE_HEAP_MB)) nativeHeapMb = d.getLong(IpcKeys.KEY_NATIVE_HEAP_MB)
        if (d.containsKey(IpcKeys.KEY_PEAK_VM_RSS_MB)) peakRssMb = d.getLong(IpcKeys.KEY_PEAK_VM_RSS_MB)
        if (d.containsKey(IpcKeys.KEY_PEAK_NATIVE_HEAP_MB)) peakNativeMb = d.getLong(IpcKeys.KEY_PEAK_NATIVE_HEAP_MB)
        if (d.containsKey(IpcKeys.KEY_THERMAL_STATUS)) thermalStatus = d.getInt(IpcKeys.KEY_THERMAL_STATUS)
        if (d.containsKey(IpcKeys.KEY_BATTERY_TEMP_C)) batteryTempC = d.getFloat(IpcKeys.KEY_BATTERY_TEMP_C)
        if (d.containsKey(IpcKeys.KEY_BATTERY_TEMP_C_BEFORE)) {
            batteryTempBeforeC = d.getFloat(IpcKeys.KEY_BATTERY_TEMP_C_BEFORE)
        }
        if (d.containsKey(IpcKeys.KEY_BATTERY_TEMP_C_AFTER)) {
            batteryTempAfterC = d.getFloat(IpcKeys.KEY_BATTERY_TEMP_C_AFTER)
        }
        if (d.containsKey(IpcKeys.KEY_THROTTLED)) throttled = d.getBoolean(IpcKeys.KEY_THROTTLED)
    }

    private fun enqueueStreamChunk(chunk: String) {
        if (streamingAssistantId == null) {
            val newId = idGen.getAndIncrement()
            streamingAssistantId = newId
            streamStartedAtNs = System.nanoTime()
            streamChunkCount = 0
            streamBuf.clear()
            messages.add(ChatMsg(newId, MsgRole.Assistant, ""))
        }
        streamChunkCount++
        streamBuf.append(chunk)
        if (streamFlushJob?.isActive != true) {
            streamFlushJob = viewModelScope.launch {
                delay(24)
                flushStreamBuf()
            }
        }
    }

    private fun flushStreamBuf() {
        val id = streamingAssistantId ?: return
        if (streamBuf.isEmpty()) return
        val add = streamBuf.toString()
        streamBuf.clear()
        val idx = messages.indexOfLast { it.id == id }
        if (idx >= 0) {
            val cur = messages[idx]
            messages[idx] = cur.copy(text = cur.text + add)
        }
    }

    private fun finishStream(d: Bundle) {
        streamFlushJob?.cancel()
        flushStreamBuf()
        val isStressFinal = d.getBoolean(IpcKeys.KEY_STRESS_FINAL, !stressActive)
        val turn = d.getInt(IpcKeys.KEY_STRESS_TURN, -1)
        val total = d.getInt(IpcKeys.KEY_STRESS_TOTAL, -1)
        val finalKind = d.getString(IpcKeys.KEY_STREAM_FINAL).orEmpty()
        val ok = finalKind == "done"
        // Keep sending=true across intermediate stress turns
        if (stressActive && total > 0 && turn in 1 until total && !isStressFinal) {
            // intermediate turn finished — stay in sending state
        } else if (isStressFinal || !stressActive) {
            sending = false
            stressActive = false
        }

        val id = streamingAssistantId
        streamingAssistantId = null
        val eng = d.getString(IpcKeys.KEY_ENGINE)
            ?: resolvedEngine.ifBlank { selectedEngine.wire }
        val be = d.getString(IpcKeys.KEY_BACKEND_RESOLVED)
            ?: resolvedBackend.ifBlank { selectedBackend.wire }

        if (!ok) {
            // Failed / cancelled Jackfruit or LiteRT run — never inherit prior TTFT/tok/s.
            val err = d.getString(IpcKeys.KEY_ERROR)?.takeIf { it.isNotBlank() } ?: finalKind
            if (id != null) {
                val idx = messages.indexOfLast { it.id == id }
                if (idx >= 0) {
                    messages[idx] = messages[idx].copy(meta = "failed · $eng · $err")
                }
            }
            // Purge loop writes its own summary row; skip the failed prompt duplicate.
            if (!purgeLoopActive) {
                val runLabel = when {
                    matrixActive -> "Matrix · ${selectedBackend.wire}"
                    turn > 0 -> "$activeModelName · stress $turn/$total"
                    else -> "$activeModelName · prompt"
                }
                history.add(
                    0,
                    BenchHistory(
                        run = runLabel,
                        whenLabel = nowLabel(),
                        speed = "0.0 tok/s",
                        ttft = "—",
                        note = "$eng · $be · $finalKind · $err",
                        engine = eng,
                        backend = be
                    )
                )
                while (history.size > 40) history.removeAt(history.lastIndex)
            }
            return
        }

        val chunks = if (d.containsKey(IpcKeys.KEY_DECODE_CHUNKS)) {
            d.getInt(IpcKeys.KEY_DECODE_CHUNKS)
        } else streamChunkCount
        val ttft = if (d.containsKey(IpcKeys.KEY_TTFT_MS)) d.getLong(IpcKeys.KEY_TTFT_MS) else -1L
        val rowPrefill = if (d.containsKey(IpcKeys.KEY_PREFILL_TOKS_PER_SEC)) {
            d.getFloat(IpcKeys.KEY_PREFILL_TOKS_PER_SEC)
        } else {
            0f
        }
        val rowPromptTok = if (d.containsKey(IpcKeys.KEY_PROMPT_TOKENS)) {
            d.getInt(IpcKeys.KEY_PROMPT_TOKENS)
        } else {
            0
        }
        val rowGenTok = if (d.containsKey(IpcKeys.KEY_GENERATED_TOKENS)) {
            d.getInt(IpcKeys.KEY_GENERATED_TOKENS)
        } else {
            0
        }
        val rowBattB = if (d.containsKey(IpcKeys.KEY_BATTERY_TEMP_C_BEFORE)) {
            d.getFloat(IpcKeys.KEY_BATTERY_TEMP_C_BEFORE)
        } else {
            -1f
        }
        val rowBattA = if (d.containsKey(IpcKeys.KEY_BATTERY_TEMP_C_AFTER)) {
            d.getFloat(IpcKeys.KEY_BATTERY_TEMP_C_AFTER)
        } else {
            -1f
        }
        val rowThrot = d.getBoolean(IpcKeys.KEY_THROTTLED, false)
        prefillTokPerSec = rowPrefill
        promptTokens = rowPromptTok
        generatedTokens = rowGenTok
        batteryTempBeforeC = rowBattB
        batteryTempAfterC = rowBattA
        throttled = rowThrot
        if (ttft >= 0) ttftMs = ttft
        val tps = if (d.containsKey(IpcKeys.KEY_DECODE_TOKS_PER_SEC)) {
            d.getFloat(IpcKeys.KEY_DECODE_TOKS_PER_SEC)
        } else {
            val decode = if (d.containsKey(IpcKeys.KEY_DECODE_MS)) d.getLong(IpcKeys.KEY_DECODE_MS) else 0L
            if (decode > 0) (chunks - 1).coerceAtLeast(1) * 1000f / decode else 0f
        }
        if (tps > 0f) {
            tokPerSec = tps
            tpsSamples.add(tps)
            while (tpsSamples.size > 24) tpsSamples.removeAt(0)
        }
        if (d.containsKey(IpcKeys.KEY_DECODE_MS)) decodeMs = d.getLong(IpcKeys.KEY_DECODE_MS)
        val meta = buildString {
            append(String.format(Locale.US, "%.1f tok/s", tps))
            if (rowPrefill > 0f) {
                append(String.format(Locale.US, " • prefill %.1f", rowPrefill))
            }
            if (ttft >= 0) append(" • TTFT ${ttft}ms")
            append(" • $chunks chunks")
            if (rowPromptTok > 0 || rowGenTok > 0) {
                append(" • p$rowPromptTok/g$rowGenTok")
            }
            if (turn > 0 && total > 0) append(" • stress $turn/$total")
            if (rowThrot) append(" • THROTTLED")
        }
        if (id != null) {
            val idx = messages.indexOfLast { it.id == id }
            if (idx >= 0) messages[idx] = messages[idx].copy(meta = meta)
        }
        history.add(
            0,
            BenchHistory(
                run = when {
                    matrixActive -> "Matrix · ${selectedBackend.wire}"
                    turn > 0 -> "$activeModelName · stress $turn/$total"
                    else -> "$activeModelName · prompt"
                },
                whenLabel = nowLabel(),
                speed = String.format(Locale.US, "%.1f tok/s", tps),
                ttft = if (ttft >= 0) "$ttft ms" else "—",
                note = "$eng · $be · ${selectedBackend.wire}",
                engine = eng,
                backend = be,
                prefillTps = rowPrefill,
                decodeTps = tps,
                promptTokens = rowPromptTok,
                generatedTokens = rowGenTok,
                batteryBeforeC = rowBattB,
                batteryAfterC = rowBattA,
                throttled = rowThrot
            )
        )
        // Purge loop adds its own summary; drop the intermediate prompt row.
        if (purgeLoopActive && history.isNotEmpty() && history[0].run.endsWith("· prompt")) {
            history.removeAt(0)
        }
        while (history.size > 40) history.removeAt(history.lastIndex)
    }

    private fun updateModelProgress(fileName: String, progress: Float) {
        val idx = modelCards.indexOfFirst { it.fileName == fileName }
        if (idx < 0) return
        val m = modelCards[idx]
        val bytes = (progress * m.approximateBytes).toLong()
        val total = m.approximateBytes
        val detail = if (total >= 1_000_000_000L) {
            String.format(Locale.US, "%.0f%% · %.2f GB of %.2f GB", progress * 100, bytes / 1e9, total / 1e9)
        } else {
            String.format(Locale.US, "%.0f%% · %d MB of %d MB", progress * 100, bytes / 1_000_000, total / 1_000_000)
        }
        modelCards[idx] = m.copy(
            mode = ModelMode.Downloading,
            status = "Downloading",
            detail = detail,
            progress = progress.coerceIn(0f, 1f),
            supportsResume = resumeByFile[fileName] ?: m.supportsResume
        )
    }

    private fun updateModelSupportsResume(fileName: String, supports: Boolean) {
        val idx = modelCards.indexOfFirst { it.fileName == fileName }
        if (idx < 0) return
        modelCards[idx] = modelCards[idx].copy(supportsResume = supports)
    }

    fun refreshModels() {
        val installed = repo.installedModels().associateBy { it.name }
        if (activeModelPath.isBlank()) {
            installed.values.firstOrNull()?.let {
                activeModelPath = it.absolutePath
                activeModelName = it.nameWithoutExtension
            }
        }
        val cards = mutableListOf<ModelCardState>()
        val presetNames = MODEL_PRESETS.map { it.fileName }.toSet()
        MODEL_PRESETS.forEach { preset ->
            val file = installed[preset.fileName]
            val downloading = downloadJobs[preset.fileName]?.isActive == true
            cards += when {
                downloading -> {
                    val existing = modelCards.find { it.fileName == preset.fileName }
                    ModelCardState(
                        key = preset.fileName,
                        name = preset.name,
                        fileName = preset.fileName,
                        description = preset.description,
                        approximateBytes = preset.approximateBytes,
                        preset = preset,
                        mode = ModelMode.Downloading,
                        status = "Downloading",
                        detail = existing?.detail ?: "Starting…",
                        progress = existing?.progress ?: 0f,
                        custom = false,
                        supportsResume = resumeByFile[preset.fileName]
                            ?: existing?.supportsResume
                            ?: true
                    )
                }
                file != null && activeModelPath == file.absolutePath && modelLoaded ->
                    ModelCardState(
                        key = preset.fileName,
                        name = preset.name,
                        fileName = preset.fileName,
                        description = preset.description,
                        approximateBytes = preset.approximateBytes,
                        preset = preset,
                        mode = ModelMode.Loaded,
                        status = "Loaded",
                        detail = "Ready on $resolvedBackend",
                        progress = 1f,
                        custom = false
                    )
                file != null ->
                    ModelCardState(
                        key = preset.fileName,
                        name = preset.name,
                        fileName = preset.fileName,
                        description = preset.description,
                        approximateBytes = preset.approximateBytes,
                        preset = preset,
                        mode = ModelMode.Ready,
                        status = "Ready to load",
                        detail = "On device · ${file.length() / 1_000_000} MB",
                        progress = 1f,
                        custom = false
                    )
                else ->
                    ModelCardState(
                        key = preset.fileName,
                        name = preset.name,
                        fileName = preset.fileName,
                        description = preset.description,
                        approximateBytes = preset.approximateBytes,
                        preset = preset,
                        mode = ModelMode.Needs,
                        status = "Needs download",
                        detail = formatSize(preset.approximateBytes) + " · Not on device",
                        progress = 0f,
                        custom = false
                    )
            }
        }
        // Imported / non-preset .litertlm files
        installed.values.filter { it.name !in presetNames }.forEach { file ->
            val loaded = activeModelPath == file.absolutePath && modelLoaded
            cards += ModelCardState(
                key = file.name,
                name = file.nameWithoutExtension,
                fileName = file.name,
                description = "Imported model",
                approximateBytes = file.length(),
                preset = null,
                mode = if (loaded) ModelMode.Loaded else ModelMode.Ready,
                status = if (loaded) "Loaded" else "Ready to load",
                detail = "Imported · ${file.length() / 1_000_000} MB",
                progress = 1f,
                custom = true
            )
        }
        modelCards.clear()
        modelCards.addAll(cards)
    }

    fun formatSize(bytes: Long): String =
        if (bytes >= 1_000_000_000L) String.format(Locale.US, "%.2f GB", bytes / 1e9)
        else "${bytes / 1_000_000} MB"

    fun absoluteModelPath(fileName: String): String = repo.resolveModelPath(fileName).absolutePath

    private fun sendIpc(what: Int, data: Bundle) {
        val m = outbound ?: run {
            notice = "Engine process not bound"
            return
        }
        try {
            m.send(Message.obtain(null, what).apply {
                this.data = data
                replyTo = incoming
            })
        } catch (e: RemoteException) {
            notice = "IPC failed: ${e.message}"
            bound = false
            boundState = false
        }
    }

    private fun bindEngine() {
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, LiteRtInferenceService::class.java)
        ctx.startService(intent)
        ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun unbindAndRebindLater() {
        val ctx = getApplication<Application>()
        if (bound) runCatching { ctx.unbindService(connection) }
        bound = false
        boundState = false
        outbound = null
        resolvedBackend = "none"
        mainHandler.postDelayed({
            bindEngine()
            refreshModels()
        }, 1500)
    }

    private fun nowLabel(): String {
        val t = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        return "Today, $t"
    }
}

data class ModelCardState(
    val key: String,
    val name: String,
    val fileName: String,
    val description: String,
    val approximateBytes: Long,
    val preset: ModelPreset?,
    val mode: ModelMode,
    val status: String,
    val detail: String,
    val progress: Float,
    val custom: Boolean,
    /** Per-download: false when server returned HTTP 200 (no Range) — show Cancel not Pause. */
    val supportsResume: Boolean = true
)

data class MatrixRow(
    val backend: String,
    val coldMs: Long,
    val ttftMs: Long,
    val decodeTps: Float,
    val peakRss: Long,
    val peakNative: Long,
    val note: String
)
