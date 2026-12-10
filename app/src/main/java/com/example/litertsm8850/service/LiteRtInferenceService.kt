package com.example.litertsm8850.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import androidx.core.app.NotificationCompat
import com.example.litertsm8850.R
import com.example.litertsm8850.ipc.AiServiceContract
import com.example.litertsm8850.ipc.IpcKeys
import com.example.litertsm8850.litert.EngineKind
import com.example.litertsm8850.litert.EngineLifecycleController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

class LiteRtInferenceService : Service() {
    private val serviceJob = SupervisorJob()
    /** UI-facing work (deliveries); engine work goes through controller.dispatcher. */
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)
    private val clients = mutableSetOf<Messenger>()
    @Volatile private var lastClient: Messenger? = null
    private var telemetryJob: Job? = null

    private val engineController by lazy {
        EngineLifecycleController(applicationContext)
    }

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            msg.replyTo?.let { reply ->
                lastClient = reply
                clients += reply
                ensureTelemetryLoop()
            }
            when (msg.what) {
                IpcKeys.MSG_REGISTER_CLIENT -> {
                    msg.replyTo?.let { clients += it }
                    serviceScope.launch(Dispatchers.IO) {
                        val snap = engineController.snapshotTelemetry()
                        withContext(Dispatchers.Main) { broadcastTelemetry(snap) }
                    }
                }
                IpcKeys.MSG_UNREGISTER_CLIENT -> {
                    msg.replyTo?.let { clients -= it }
                    if (lastClient == msg.replyTo) lastClient = clients.firstOrNull()
                    if (clients.isEmpty() && lastClient == null) {
                        telemetryJob?.cancel()
                        telemetryJob = null
                    }
                }
                IpcKeys.MSG_MODEL_STATE, IpcKeys.MSG_REQUEST_TELEMETRY -> {
                    serviceScope.launch(Dispatchers.IO) {
                        val snap = engineController.snapshotTelemetry()
                        withContext(Dispatchers.Main) { broadcastTelemetry(snap) }
                    }
                }
                IpcKeys.MSG_LOAD_MODEL -> {
                    val path = msg.data.getString(IpcKeys.KEY_MODEL_PATH) ?: return
                    val backend = msg.data.getString(IpcKeys.KEY_BACKEND)
                    val engine = msg.data.getString(IpcKeys.KEY_ENGINE) ?: EngineKind.LITERT
                    val maxTok = msg.data.getInt(IpcKeys.KEY_MAX_TOKENS, EngineLifecycleController.DEFAULT_MAX_TOKENS)
                    serviceScope.launch {
                        engineController.loadModel(path, backend, ::broadcastStatus, maxTok, engine)
                    }
                }
                IpcKeys.MSG_RESET_KV -> {
                    serviceScope.launch {
                        engineController.resetKvCache(::broadcastStatus)
                    }
                }
                IpcKeys.MSG_PROMPT -> {
                    val prompt = msg.data.getString(IpcKeys.KEY_PROMPT) ?: return
                    val imagePath = msg.data.getString(IpcKeys.KEY_IMAGE_PATH)
                    serviceScope.launch {
                        engineController.streamPrompt(prompt, ::broadcastStatus, imagePath)
                    }
                }
                IpcKeys.MSG_RUN_STRESS_TEST -> {
                    val turns = msg.data.getInt(IpcKeys.KEY_STRESS_TURNS, 10)
                    val prompt = msg.data.getString(IpcKeys.KEY_PROMPT)
                    val keepKv = msg.data.getBoolean(IpcKeys.KEY_STRESS_KEEP_KV, true)
                    serviceScope.launch {
                        engineController.runStressTest(turns, prompt, keepKv, ::broadcastStatus)
                    }
                }
                IpcKeys.MSG_RUN_HW_PROBE -> {
                    serviceScope.launch {
                        engineController.runHwProbe(::broadcastStatus)
                    }
                }
                IpcKeys.MSG_RUN_KERNEL_BENCH -> {
                    val rows = msg.data.getInt(IpcKeys.KEY_KERNEL_ROWS, 128)
                    val cols = msg.data.getInt(IpcKeys.KEY_KERNEL_COLS, 1024)
                    val reps = msg.data.getInt(IpcKeys.KEY_KERNEL_REPS, 100)
                    val warmup = msg.data.getInt(IpcKeys.KEY_KERNEL_WARMUP, 10)
                    serviceScope.launch {
                        engineController.runKernelBench(rows, cols, reps, warmup, ::broadcastStatus)
                    }
                }
                IpcKeys.MSG_STOP_AND_PURGE -> {
                    stopAndPurge()
                }
                IpcKeys.MSG_CANCEL -> {
                    serviceScope.launch {
                        engineController.cancelStreaming()
                    }
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onCreate() {
        super.onCreate()
        startForegroundWithNotification()
        engineController.telemetryCallback = ::broadcastTelemetry
        ensureTelemetryLoop()
    }

    override fun onDestroy() {
        telemetryJob?.cancel()
        serviceScope.cancel()
        engineController.close()
        super.onDestroy()
    }

    private fun ensureTelemetryLoop() {
        if (telemetryJob?.isActive == true) return
        telemetryJob = serviceScope.launch {
            while (isActive) {
                if (clients.isEmpty() && lastClient == null) {
                    delay(1_000L)
                    continue
                }
                val snap = withContext(Dispatchers.IO) { engineController.snapshotTelemetry() }
                broadcastTelemetry(snap)
                delay(1_000L)
            }
        }
    }

    private fun startForegroundWithNotification() {
        val channelId = "litertlm_inference"
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (notificationManager.getNotificationChannel(channelId) == null) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun broadcastStatus(bundle: Bundle) {
        bundle.classLoader = javaClass.classLoader
        deliver(AiServiceContract.MSG_STATUS, bundle)
    }

    private fun broadcastTelemetry(bundle: Bundle) {
        bundle.classLoader = javaClass.classLoader
        deliver(AiServiceContract.MSG_TELEMETRY, bundle)
    }

    private fun deliver(what: Int, bundle: Bundle) {
        val targets = if (clients.isNotEmpty()) clients.toList() else listOfNotNull(lastClient)
        if (targets.isEmpty()) {
            Timber.w("No IPC clients for msg %d", what)
            return
        }
        val dead = mutableListOf<Messenger>()
        targets.forEach { client ->
            try {
                client.send(Message.obtain(null, what).apply { data = Bundle(bundle) })
            } catch (e: RemoteException) {
                Timber.w(e, "Failed to send IPC what=%d", what)
                dead += client
            }
        }
        clients.removeAll(dead.toSet())
        if (lastClient in dead) lastClient = clients.firstOrNull()
    }

    private fun stopAndPurge() {
        serviceScope.launch {
            engineController.closeGracefully(timeoutMs = 1_500L)
            broadcastStatus(Bundle().apply {
                putString(IpcKeys.KEY_STATUS, "Unloaded")
                putString(IpcKeys.KEY_BACKEND_RESOLVED, "none")
                putString(IpcKeys.KEY_ENGINE, EngineKind.LITERT)
                putInt(IpcKeys.KEY_KV_TOKENS, 0)
                putInt(IpcKeys.KEY_MAX_TOKENS, EngineLifecycleController.DEFAULT_MAX_TOKENS)
            })
            // Non-blocking yield so Binder can flush Unloaded before process death.
            // Never SystemClock.sleep on Main.immediate — that freezes the :ai looper.
            delay(80)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 42
    }
}
