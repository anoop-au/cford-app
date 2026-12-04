package com.example.litertsm8850.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.*
import androidx.core.app.NotificationCompat
import com.example.litertsm8850.R
import com.example.litertsm8850.ipc.AiServiceContract
import com.example.litertsm8850.litert.EngineLifecycleController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

class LiteRtInferenceService : Service() {
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main)
    private val clients = mutableSetOf<Messenger>()
    private val engineController by lazy {
        EngineLifecycleController(applicationContext)
    }

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                AiServiceContract.MSG_REGISTER_CLIENT -> {
                    clients += msg.replyTo
                }
                AiServiceContract.MSG_UNREGISTER_CLIENT -> {
                    clients -= msg.replyTo
                }
                AiServiceContract.MSG_LOAD_MODEL -> {
                    val path = msg.data.getString(AiServiceContract.KEY_MODEL_PATH) ?: return
                    val backend = msg.data.getString(AiServiceContract.KEY_BACKEND)
                    serviceScope.launch {
                        engineController.loadModel(path, backend, ::broadcastStatus)
                    }
                }
                AiServiceContract.MSG_RESET_KV -> {
                    serviceScope.launch {
                        engineController.resetKvCache(::broadcastStatus)
                    }
                }
                AiServiceContract.MSG_PROMPT -> {
                    val prompt = msg.data.getString(AiServiceContract.KEY_PROMPT) ?: return
                    serviceScope.launch {
                        engineController.streamPrompt(prompt, ::broadcastStatus)
                    }
                }
                AiServiceContract.MSG_RUN_STRESS_TEST -> {
                    val turns = msg.data.getInt(AiServiceContract.KEY_STRESS_TURNS, 10)
                    serviceScope.launch {
                        engineController.runStressTest(turns, ::broadcastStatus)
                    }
                }
                AiServiceContract.MSG_STOP_AND_PURGE -> {
                    stopAndPurge()
                }
                AiServiceContract.MSG_CANCEL -> {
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
    }

    override fun onDestroy() {
        serviceScope.cancel()
        engineController.close()
        super.onDestroy()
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
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun broadcastStatus(bundle: Bundle) {
        bundle.classLoader = javaClass.classLoader
        clients.forEach { client ->
            try {
                client.send(Message.obtain(null, AiServiceContract.MSG_STATUS).apply { data = bundle })
            } catch (e: RemoteException) {
                Timber.w(e, "Failed to send status")
            }
        }
    }

    private fun broadcastTelemetry(bundle: Bundle) {
        bundle.classLoader = javaClass.classLoader
        clients.forEach { client ->
            try {
                client.send(Message.obtain(null, AiServiceContract.MSG_TELEMETRY).apply { data = bundle })
            } catch (e: RemoteException) {
                Timber.w(e, "Failed to send telemetry")
            }
        }
    }

    private fun stopAndPurge() {
        serviceScope.launch {
            engineController.close()
            broadcastStatus(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Unloaded")
            })
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 42
    }
}
