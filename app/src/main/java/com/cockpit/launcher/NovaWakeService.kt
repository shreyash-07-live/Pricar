package com.cockpit.launcher

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale

class NovaWakeService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var active = false
    private var paused = false
    private var consecutiveErrors = 0
    private var lastTriggerMs = 0L

    private val wakePattern = Regex("\\b(nova)\\b", RegexOption.IGNORE_CASE)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopWakeService("stopped", "Wake word listening is off.")
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                paused = true
                destroyRecognizer()
                broadcastStatus("paused", "NOVA paused while handling a command.")
                return START_STICKY
            }
            ACTION_RESUME -> {
                paused = false
                if (active) {
                    scheduleRestart(350L)
                }
                return START_STICKY
            }
        }

        if (!hasMicPermission()) {
            broadcastStatus("permission_required", "Microphone permission is required for NOVA wake word.")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            broadcastStatus("unavailable", "Speech recognition engine is not available on this head unit.")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startForegroundWithMicNotification()) {
            broadcastStatus("unavailable", "Foreground microphone service could not start on this Android version.")
            stopSelf()
            return START_NOT_STICKY
        }

        active = true
        paused = false
        consecutiveErrors = 0
        broadcastStatus("listening", "Listening for \"NOVA\" (opt-in foreground mic).")
        scheduleRestart(200L)
        return START_STICKY
    }

    override fun onDestroy() {
        active = false
        handler.removeCallbacksAndMessages(null)
        destroyRecognizer()
        currentState = "stopped"
        super.onDestroy()
    }

    private fun startForegroundWithMicNotification(): Boolean {
        return try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.nova_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.nova_channel_desc)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }

            val openIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            val openPending = PendingIntent.getActivity(
                this,
                REQ_OPEN,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val stopIntent = Intent(this, NovaWakeService::class.java).apply {
                action = ACTION_STOP
            }
            val stopPending = PendingIntent.getService(
                this,
                REQ_STOP,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("NOVA listening")
                .setContentText("Say \"NOVA\" to activate voice commands.")
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(openPending)
                .addAction(0, "Stop", stopPending)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        handler.removeCallbacks(listenRunnable)
        if (!active || paused) return
        handler.postDelayed(listenRunnable, delayMs)
    }

    private val listenRunnable = Runnable {
        if (!active || paused) return@Runnable
        startRecognitionCycle()
    }

    private fun startRecognitionCycle() {
        destroyRecognizer()
        if (!active || paused || !hasMicPermission()) return

        try {
            val sr = SpeechRecognizer.createSpeechRecognizer(this)
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    consecutiveErrors = 0
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onError(error: Int) {
                    if (!active || paused) return
                    when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            stopWakeService("permission_required", "Microphone permission denied.")
                        }
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> {
                            stopWakeService(
                                "unavailable",
                                "Offline speech pack unavailable on this device. Use tap-to-speak instead."
                            )
                        }
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            consecutiveErrors = 0
                            scheduleRestart(350L)
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            scheduleRestart(900L)
                        }
                        else -> {
                            consecutiveErrors++
                            if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                                stopWakeService(
                                    "unavailable",
                                    "Continuous wake-word recognition paused after repeated speech engine errors. Use the NOVA button to speak."
                                )
                            } else {
                                scheduleRestart(1200L + (consecutiveErrors * 600L))
                            }
                        }
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (!active || paused) return
                    val phrases = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    if (!handlePhrases(phrases)) {
                        scheduleRestart(300L)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!active || paused) return
                    val phrases = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    handlePhrases(phrases)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            }
            recognizer = sr
            sr.startListening(intent)
        } catch (_: Throwable) {
            consecutiveErrors++
            if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                stopWakeService("unavailable", "Speech recognition could not stay active. Use the NOVA button.")
            } else {
                scheduleRestart(1500L)
            }
        }
    }

    private fun handlePhrases(phrases: List<String>): Boolean {
        val matchPhrase = phrases.firstOrNull { wakePattern.containsMatchIn(it) } ?: return false
        val now = System.currentTimeMillis()
        if (now - lastTriggerMs < TRIGGER_COOLDOWN_MS) return true
        lastTriggerMs = now

        val match = wakePattern.find(matchPhrase)
        val trailing = if (match != null) {
            matchPhrase.substring(match.range.last + 1)
                .trim(' ', ',', '.', '!', '?')
        } else {
            ""
        }

        // Pause wake listener while MainActivity handles active command / TTS response
        paused = true
        destroyRecognizer()

        val wakeIntent = Intent(ACTION_NOVA_WAKE).apply {
            setPackage(packageName)
            putExtra(EXTRA_COMMAND, trailing)
        }
        sendBroadcast(wakeIntent)
        return true
    }

    private fun stopWakeService(state: String, message: String) {
        active = false
        paused = false
        handler.removeCallbacksAndMessages(null)
        destroyRecognizer()
        broadcastStatus(state, message)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun destroyRecognizer() {
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Throwable) {
        }
        recognizer = null
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun broadcastStatus(state: String, message: String) {
        currentState = state
        currentMessage = message
        val intent = Intent(ACTION_NOVA_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            putExtra(EXTRA_MESSAGE, message)
        }
        sendBroadcast(intent)
    }

    companion object {
        const val ACTION_START = "com.cockpit.launcher.NOVA_START"
        const val ACTION_STOP = "com.cockpit.launcher.NOVA_STOP"
        const val ACTION_PAUSE = "com.cockpit.launcher.NOVA_PAUSE"
        const val ACTION_RESUME = "com.cockpit.launcher.NOVA_RESUME"

        const val ACTION_NOVA_WAKE = "com.cockpit.launcher.ACTION_NOVA_WAKE"
        const val ACTION_NOVA_STATUS = "com.cockpit.launcher.ACTION_NOVA_STATUS"
        const val EXTRA_COMMAND = "command"
        const val EXTRA_STATE = "state"
        const val EXTRA_MESSAGE = "message"

        private const val CHANNEL_ID = "nova_wake_channel"
        private const val NOTIFICATION_ID = 4107
        private const val REQ_OPEN = 4108
        private const val REQ_STOP = 4109
        private const val TRIGGER_COOLDOWN_MS = 2200L
        private const val MAX_CONSECUTIVE_ERRORS = 4

        @Volatile
        var currentState: String = "stopped"
            private set

        @Volatile
        var currentMessage: String = "Wake word listening is off."
            private set
    }
}
