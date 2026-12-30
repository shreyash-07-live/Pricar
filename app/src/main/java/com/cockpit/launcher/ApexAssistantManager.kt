package com.cockpit.launcher

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class ApexAssistantManager(
    private val context: Context,
    private val onEvent: (String) -> Unit
) {
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var speechFeedbackEnabled = true
    private var lastRmsEmitMs = 0L

    fun init() {
        if (tts != null) return
        try {
            tts = TextToSpeech(context) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    runCatching {
                        tts?.language = Locale.getDefault()
                        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                if (utteranceId == "pricar_reply") {
                                    emit("speaking", "", "")
                                }
                            }

                            override fun onDone(utteranceId: String?) {
                                if (utteranceId == "pricar_reply") {
                                    emit("spoke_done", "", "")
                                }
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                if (utteranceId == "pricar_reply") {
                                    emit("spoke_done", "", "")
                                }
                            }
                        })
                    }
                }
            }
        } catch (_: Throwable) {
            ttsReady = false
        }
    }

    fun setSpeechFeedbackEnabled(enabled: Boolean) {
        speechFeedbackEnabled = enabled
        if (!enabled) {
            runCatching { tts?.stop() }
        }
    }

    fun playWakeChime() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 42)
            tg.startTone(ToneGenerator.TONE_PROP_ACK, 120)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching { tg.release() }
            }, 220L)
        } catch (_: Throwable) {
        }
    }

    fun speak(message: String) {
        if (!speechFeedbackEnabled || !ttsReady || message.isBlank()) return
        runCatching {
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0.88f)
            }
            tts?.setSpeechRate(0.96f)
            tts?.setPitch(1.0f)
            tts?.speak(message, TextToSpeech.QUEUE_FLUSH, params, "pricar_reply")
        }
    }

    fun speakAnnouncement(
        message: String,
        voiceName: String,
        rate: Float,
        pitch: Float,
        volume: Float,
        skipIfAudioActive: Boolean
    ): Boolean {
        if (!ttsReady || message.isBlank()) return false
        if (skipIfAudioActive) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am?.isMusicActive == true) return false
        }
        return try {
            val engine = tts ?: return false
            if (voiceName.isNotBlank()) {
                val chosen = engine.voices?.firstOrNull { it.name == voiceName }
                if (chosen != null) {
                    engine.voice = chosen
                }
            }
            engine.setSpeechRate(rate.coerceIn(0.6f, 1.4f))
            engine.setPitch(pitch.coerceIn(0.6f, 1.4f))
            val bundle = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0f, 1f))
            }
            engine.speak(message, TextToSpeech.QUEUE_FLUSH, bundle, "pricar_welcome")
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun stopSpeaking() {
        runCatching { tts?.stop() }
    }

    fun getVoicesJson(): String {
        val array = JSONArray()
        val engine = tts ?: return array.toString()
        if (!ttsReady) return array.toString()
        runCatching {
            val list = engine.voices.orEmpty()
                .filter { it.locale != null && it.locale.language.startsWith("en") }
                .sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.name }))
                .take(28)
            for (v in list) {
                val lower = v.name.lowercase(Locale.ROOT)
                val gender = when {
                    lower.contains("female") || lower.contains("woman") || lower.contains("-sfg") || lower.contains("-tpf") -> "Female"
                    lower.contains("male") || lower.contains("man") || lower.contains("-sfb") || lower.contains("-tpd") -> "Male"
                    else -> "Voice"
                }
                val offline = !v.isNetworkConnectionRequired
                array.put(
                    JSONObject().apply {
                        put("name", v.name)
                        put("locale", v.locale.toLanguageTag())
                        put("offline", offline)
                        put("gender", gender)
                        put("label", "${v.locale.displayCountry.ifBlank { v.locale.language }} · $gender${if (offline) " (Offline)" else " (Online)"}")
                    }
                )
            }
        }
        return array.toString()
    }

    fun hasOfflineVoice(): Boolean {
        val engine = tts ?: return false
        if (!ttsReady) return false
        return runCatching {
            engine.voices.orEmpty().any {
                !it.isNetworkConnectionRequired && (it.locale?.language?.startsWith("en") == true)
            }
        }.getOrDefault(false)
    }

    fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isRecognizerAvailable(): Boolean {
        return try {
            SpeechRecognizer.isRecognitionAvailable(context)
        } catch (_: Throwable) {
            false
        }
    }

    fun startSingleListen() {
        if (!hasMicPermission()) {
            emit("permission_required", "", "Microphone permission is required for NOVA voice input.")
            return
        }
        if (!isRecognizerAvailable()) {
            emit("unavailable", "", "Speech recognition is not installed on this device.")
            return
        }

        stopListen()
        try {
            recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        listening = true
                        emit("listening", "", "Yes, I'm listening.")
                    }

                    override fun onBeginningOfSpeech() {}

                    override fun onRmsChanged(rmsdB: Float) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastRmsEmitMs < 80L) return
                        lastRmsEmitMs = now
                        val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        val payload = JSONObject().apply {
                            put("type", "level")
                            put("level", norm)
                            put("listening", listening)
                        }.toString()
                        onEvent(payload)
                    }

                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        listening = false
                        emit("processing", "", "Processing...")
                    }

                    override fun onError(error: Int) {
                        listening = false
                        val detail = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH -> "No command recognized."
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Listening timed out."
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission needed."
                            SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error."
                            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Offline voice pack unavailable."
                            else -> "Speech engine unavailable."
                        }
                        emit("error", "", detail)
                    }

                    override fun onResults(results: Bundle?) {
                        listening = false
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val phrase = matches?.firstOrNull()?.trim().orEmpty()
                        if (phrase.isNotEmpty()) {
                            emit("result", phrase, phrase)
                        } else {
                            emit("error", "", "No command recognized.")
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val phrase = matches?.firstOrNull()?.trim().orEmpty()
                        if (phrase.isNotEmpty()) {
                            emit("partial", phrase, phrase)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            recognizer?.startListening(intent)
        } catch (_: Throwable) {
            listening = false
            emit("error", "", "Could not start voice recognition.")
        }
    }

    fun stopListen() {
        listening = false
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Throwable) {
        }
        recognizer = null
    }

    fun release() {
        stopListen()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        tts = null
        ttsReady = false
    }

    fun capabilitiesJson(): String {
        return JSONObject().apply {
            put("micPermission", hasMicPermission())
            put("speechAvailable", isRecognizerAvailable())
            put("ttsReady", ttsReady)
            put("offlineVoice", hasOfflineVoice())
            put("listening", listening)
            put("wakeState", NovaWakeService.currentState)
            put("wakeMessage", NovaWakeService.currentMessage)
        }.toString()
    }

    private fun emit(type: String, transcript: String, message: String) {
        val payload = JSONObject().apply {
            put("type", type)
            put("transcript", transcript)
            put("message", message)
            put("listening", listening)
        }.toString()
        onEvent(payload)
    }
}
