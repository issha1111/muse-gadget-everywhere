package ai.muse.gadgeteverywhere

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import org.json.JSONObject
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Android-bound controller that wires [ConversationMachine] effects to:
 * - [SpeechRecognizer] (strictly on the main thread, destroy -> create every turn)
 * - [Handler] timers on the main Looper
 * - [LocalClient] `events.emit` with `source="conversation_mode"` and `reply_hint="speech.say"` (DESIGN §3.6)
 * - [NativeMedia.speechObserver] for TTS start/done/error/stop notifications (DESIGN §4.3-1)
 *
 * Transcripts are never logged or stored in [ConversationStats].
 */
class ConversationController(
    context: Context,
    private val stats: ConversationStats,
    private val onUiStateChanged: (UiState) -> Unit,
    private val onBecameOff: () -> Unit,
    private val languageTag: String = DEFAULT_LANGUAGE_TAG,
    config: ConversationMachine.Config = ConversationMachine.Config(),
) {
    data class UiState(
        val state: ConversationState = ConversationState.OFF,
        val avatarState: AvatarState = AvatarState.IDLE,
        val activated: Boolean = false,
        val partialTranscript: String = "",
        val rmsDb: Float = 0f,
        val message: ConversationMessage? = null,
        val messageErrorCode: Int? = null,
        val messageSeq: Long = 0L,
    ) {
        val isActive: Boolean
            get() = state != ConversationState.OFF
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val machine = ConversationMachine(config)
    private val timers = EnumMap<ConversationTimer, Runnable>(ConversationTimer::class.java)
    private val audioManager: AudioManager? = try {
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    } catch (_: Exception) {
        null
    }
    private val connectivityManager: ConnectivityManager? = try {
        appContext.getSystemService(ConnectivityManager::class.java)
    } catch (_: Exception) {
        null
    }

    private var recognizer: SpeechRecognizer? = null
    private var thinkingPlayer: MediaPlayer? = null
    private var recognizerGeneration = 0L
    private var sendGeneration = 0L
    private var uiState = UiState()
    private var released = false
    private val mutedStreams = LinkedHashSet<Int>()
    private var currentSessionPreferOffline = false

    private val speechObserver = object : NativeMedia.SpeechObserver {
        override fun onStart(id: String, text: String) {
            onMain {
                if (!released) dispatch(ConversationEvent.TtsStart(id, text), "TtsStart")
            }
        }

        override fun onDone(id: String) {
            onMain {
                if (!released) dispatch(ConversationEvent.TtsDone(id), "TtsDone")
            }
        }

        override fun onError(id: String) {
            onMain {
                if (!released) dispatch(ConversationEvent.TtsError(id), "TtsError")
            }
        }

        override fun onStop(id: String, interrupted: Boolean) {
            onMain {
                if (!released) dispatch(ConversationEvent.TtsStop(id, interrupted), "TtsStop")
            }
        }
    }

    val currentUiState: UiState
        get() = uiState

    fun toggleOn() = onMain {
        if (released) return@onMain
        val hasPerm = appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val recogAvail = SpeechRecognizer.isRecognitionAvailable(appContext)
        val hasBridge = DeviceBridge.current != null
        val step = dispatch(
            ConversationEvent.ToggleOn(
                hasAudioPermission = hasPerm,
                isRecognitionAvailable = recogAvail,
                hasBridge = hasBridge,
            ),
            "ToggleOn",
        )
        if (step.state != ConversationState.OFF) {
            NativeMedia.speechObserver = speechObserver
        } else {
            onBecameOff()
        }
    }

    fun toggleOff() = onMain {
        if (released) return@onMain
        dispatch(ConversationEvent.ToggleOff, "ToggleOff")
    }

    fun notifyUserLeft() = onMain {
        if (released) return@onMain
        dispatch(ConversationEvent.UserLeft, "UserLeft")
    }

    fun notifyCovered() = onMain {
        if (released) return@onMain
        dispatch(ConversationEvent.Covered, "Covered")
    }

    fun notifyUncovered() = onMain {
        if (released) return@onMain
        dispatch(ConversationEvent.Uncovered, "Uncovered")
    }

    fun notifyDestroyed() = onMain {
        if (released) return@onMain
        dispatch(ConversationEvent.Destroyed, "Destroyed")
    }

    /** Force complete cleanup on service teardown. */
    fun release() = onMain {
        if (released) return@onMain
        if (machine.state != ConversationState.OFF) {
            dispatch(ConversationEvent.Destroyed, "Release")
        } else {
            teardownResources()
        }
        released = true
    }

    private fun dispatch(event: ConversationEvent, eventName: String): ConversationMachine.StepResult {
        val nowMs = SystemClock.elapsedRealtime()
        val step = machine.onEvent(event, nowMs)

        if (step.recordedErrorCode != null) {
            stats.recordError(nowMs, step.recordedErrorCode, eventName)
        }
        stats.recordTransition(nowMs, step.previousState, step.state, eventName)
        if (step.previousState != step.state) {
            // Log state transitions only; never log transcripts.
            Log.d(TAG, "state ${step.previousState} -> ${step.state} ($eventName)")
        }

        var nextUi = uiState.copy(
            state = step.state,
            avatarState = step.state.avatarState,
            activated = machine.currentSnapshot().activated,
        )
        if (step.state != ConversationState.LISTENING && step.state != ConversationState.SENDING) {
            nextUi = nextUi.copy(partialTranscript = "", rmsDb = 0f)
        } else if (step.previousState != step.state && step.state == ConversationState.LISTENING) {
            nextUi = nextUi.copy(partialTranscript = "", rmsDb = 0f)
        }

        for (effect in step.effects) {
            when (effect) {
                ConversationEffect.StartRecognizer -> startRecognizer(nowMs)
                ConversationEffect.CancelRecognizer -> destroyRecognizer()
                is ConversationEffect.Send -> sendVoiceText(effect.text)
                is ConversationEffect.Schedule -> scheduleTimer(effect.timer, effect.delayMs)
                is ConversationEffect.CancelTimer -> cancelTimer(effect.timer)
                ConversationEffect.CancelTimers -> cancelAllTimers()
                is ConversationEffect.SetAvatar -> {
                    nextUi = nextUi.copy(avatarState = effect.state)
                }
                is ConversationEffect.ShowMessage -> {
                    val resolvedMessage = ConversationMachine.resolveShutdownMessage(
                        message = effect.message,
                        errorCode = effect.errorCode,
                        nextState = step.state,
                        preferOffline = currentSessionPreferOffline,
                    )
                    nextUi = nextUi.copy(
                        message = resolvedMessage,
                        messageErrorCode = effect.errorCode,
                        messageSeq = messageSeqCounter.incrementAndGet(),
                    )
                }
                ConversationEffect.SpeakConfirmation -> speakConfirmation()
            }
        }

        syncBeepMuteForState(step.state)
        syncThinkingSoundForState(step.state)

        if (step.state == ConversationState.OFF) {
            teardownResources()
        }

        uiState = nextUi
        onUiStateChanged(nextUi)

        if (step.state == ConversationState.OFF && step.previousState != ConversationState.OFF) {
            onBecameOff()
        }
        return step
    }

    private fun startRecognizer(nowMs: Long) {
        muteBeepStreams()
        destroyRecognizer()
        stats.recordRestart(nowMs)
        val generation = recognizerGeneration
        val preferOffline = shouldPreferOfflineRecognition()
        currentSessionPreferOffline = preferOffline
        Log.d(TAG, "startRecognizer preferOffline=$preferOffline")
        try {
            val sr = SpeechRecognizer.createSpeechRecognizer(appContext)
            sr.setRecognitionListener(createListener(generation))
            recognizer = sr
            sr.startListening(buildRecognizerIntent(preferOffline))
        } catch (_: SecurityException) {
            destroyRecognizer()
            mainHandler.post {
                if (!released) {
                    dispatch(
                        ConversationEvent.RecognizerError(ConversationErrors.INSUFFICIENT_PERMISSIONS),
                        "StartSecurityException",
                    )
                }
            }
        } catch (_: Exception) {
            destroyRecognizer()
            mainHandler.post {
                if (!released) {
                    dispatch(
                        ConversationEvent.RecognizerError(ConversationErrors.CLIENT),
                        "StartException",
                    )
                }
            }
        }
    }

    private fun destroyRecognizer() {
        recognizerGeneration += 1L
        val sr = recognizer ?: return
        recognizer = null
        try {
            sr.setRecognitionListener(null)
        } catch (_: Exception) {
            // Ignore OEM teardown quirks.
        }
        try {
            sr.cancel()
        } catch (_: Exception) {
            // Ignore cancel errors on already-stopped recognizer.
        }
        try {
            sr.destroy()
        } catch (_: Exception) {
            // Ignore destroy errors on already-destroyed recognizer.
        }
    }

    /**
     * Check live connectivity via ConnectivityManager at the start of every listening session.
     * Treats the device as online only when the active network has both NET_CAPABILITY_INTERNET
     * and NET_CAPABILITY_VALIDATED; otherwise falls back to offline recognition.
     */
    private fun shouldPreferOfflineRecognition(): Boolean {
        val cm = connectivityManager ?: return true
        return try {
            val network = cm.activeNetwork
            val caps = if (network != null) cm.getNetworkCapabilities(network) else null
            ConversationMachine.shouldPreferOfflineRecognition(
                hasActiveNetwork = network != null,
                hasInternetCapability = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
                hasValidatedCapability = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            )
        } catch (_: Exception) {
            true
        }
    }

    private fun buildRecognizerIntent(preferOffline: Boolean): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
        // Reduce silent-restart frequency; some recognizer implementations ignore these
        // extras (DESIGN §3.4), so multi-stream beep muting is the primary beep countermeasure.
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, SPEECH_INPUT_MINIMUM_LENGTH_MS)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, SPEECH_INPUT_COMPLETE_SILENCE_MS)
        putExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
            SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_MS,
        )
        if (preferOffline) {
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
    }

    private fun createListener(generation: Long): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (released || generation != recognizerGeneration) return
            if (shouldMuteForState(machine.state)) {
                muteBeepStreams()
            }
            dispatch(ConversationEvent.ReadyForSpeech, "ReadyForSpeech")
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
            if (released || generation != recognizerGeneration) return
            if (shouldMuteForState(machine.state)) {
                muteBeepStreams()
            }
            if (machine.state != ConversationState.LISTENING) return
            val clamped = rmsdB.coerceIn(-2f, 12f)
            if (uiState.rmsDb != clamped) {
                uiState = uiState.copy(rmsDb = clamped)
                onUiStateChanged(uiState)
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {}

        override fun onError(error: Int) {
            if (released || generation != recognizerGeneration) return
            dispatch(ConversationEvent.RecognizerError(error), "RecognizerError($error)")
        }

        override fun onResults(results: Bundle) {
            if (released || generation != recognizerGeneration) return
            val candidates = results
                .getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?: emptyList()
            dispatch(ConversationEvent.Results(candidates), "Results")
        }

        override fun onPartialResults(partialResults: Bundle) {
            if (released || generation != recognizerGeneration) return
            if (machine.state != ConversationState.LISTENING) return
            val text = partialResults
                .getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
            if (text != uiState.partialTranscript) {
                uiState = uiState.copy(partialTranscript = text)
                onUiStateChanged(uiState)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun sendVoiceText(text: String) {
        val generation = ++sendGeneration
        val data = JSONObject()
            .put("text", text)
            .put("source", SOURCE_CONVERSATION_MODE)
            .put("reply_hint", REPLY_HINT_SPEECH_SAY)
        val params = JSONObject()
            .put("type", "voice.text")
            .put("data", data)
            .put("notify", true)
            .put("ttl_s", 300)

        LocalClient.execute(appContext, "events.emit", params) { result ->
            if (released || generation != sendGeneration) return@execute
            val ok = result.optBoolean("ok", false)
            val payload = result.optJSONObject("payload")
            val delivery = payload?.optString("delivery", "")?.ifEmpty { null }
                ?: if (payload?.optString("status") == "deduplicated") "queued" else null
            dispatch(ConversationEvent.SendResult(ok = ok && delivery != null, delivery = delivery), "SendResult")
        }
    }

    private fun speakConfirmation() {
        try {
            val params = JSONObject()
                .put("text", WAKE_CONFIRMATION_TEXT)
                .put("language", languageTag)
            LocalClient.execute(appContext, "speech.say", params) {}
        } catch (_: Exception) {
            // If bridge/TTS is unavailable, the machine's fallback START timer restarts listening.
        }
    }

    private fun scheduleTimer(timer: ConversationTimer, delayMs: Long) {
        cancelTimer(timer)
        val runnable = Runnable {
            timers.remove(timer)
            if (!released) {
                dispatch(ConversationEvent.TimerFired(timer), "Timer(${timer.name})")
            }
        }
        timers[timer] = runnable
        if (delayMs <= 0L) {
            mainHandler.post(runnable)
        } else {
            mainHandler.postDelayed(runnable, delayMs)
        }
    }

    private fun cancelTimer(timer: ConversationTimer) {
        timers.remove(timer)?.let { mainHandler.removeCallbacks(it) }
    }

    private fun cancelAllTimers() {
        for (runnable in timers.values) {
            mainHandler.removeCallbacks(runnable)
        }
        timers.clear()
    }

    /**
     * Muted states: STANDBY, LISTENING, SENDING, RECOVERING (recognizer active or restarting).
     * Unmuted states: AWAITING_REPLY (recognizer already destroyed in SENDING; thinking chime
     * plays on STREAM_MUSIC), SPEAKING (TTS playback), SUSPENDED, OFF.
     */
    private fun shouldMuteForState(state: ConversationState): Boolean = when (state) {
        ConversationState.STANDBY,
        ConversationState.LISTENING,
        ConversationState.SENDING,
        ConversationState.RECOVERING,
        -> true

        ConversationState.AWAITING_REPLY,
        ConversationState.SPEAKING,
        ConversationState.SUSPENDED,
        ConversationState.OFF,
        -> false
    }

    private fun syncBeepMuteForState(state: ConversationState) {
        if (shouldMuteForState(state)) {
            muteBeepStreams()
        } else {
            restoreBeepStreams()
        }
    }

    private fun syncThinkingSoundForState(state: ConversationState) {
        if (state == ConversationState.AWAITING_REPLY) {
            startThinkingSound()
        } else {
            stopThinkingSound()
        }
    }

    private fun startThinkingSound() {
        if (thinkingPlayer != null) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        var lastError: Exception? = null
        for (attempt in 1..THINKING_SOUND_MAX_ATTEMPTS) {
            var player: MediaPlayer? = null
            try {
                val mp: MediaPlayer? = MediaPlayer.create(appContext, R.raw.thinking_chime)
                if (mp == null) {
                    lastError = null
                    Log.w(TAG, "thinking sound create returned null (attempt $attempt/$THINKING_SOUND_MAX_ATTEMPTS)")
                    continue
                }
                player = mp
                mp.setAudioAttributes(attrs)
                mp.isLooping = true
                mp.setOnErrorListener { erroredPlayer, what, extra ->
                    Log.w(TAG, "thinking sound playback error: what=$what extra=$extra")
                    if (thinkingPlayer === erroredPlayer) {
                        thinkingPlayer = null
                    }
                    try {
                        erroredPlayer.release()
                    } catch (e: Exception) {
                        Log.w(TAG, "thinking sound release failed after error", e)
                    }
                    true
                }
                thinkingPlayer = mp
                mp.start()
                if (thinkingPlayer === mp) {
                    Log.d(TAG, "thinking sound started")
                    return
                }
                lastError = null
                Log.w(TAG, "thinking sound aborted during start (attempt $attempt/$THINKING_SOUND_MAX_ATTEMPTS)")
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "thinking sound start failed (attempt $attempt/$THINKING_SOUND_MAX_ATTEMPTS)", e)
                thinkingPlayer = null
                try {
                    player?.release()
                } catch (releaseErr: Exception) {
                    Log.w(TAG, "thinking sound release failed after start error", releaseErr)
                }
            }
        }
        if (lastError != null) {
            Log.e(TAG, "thinking sound failed after $THINKING_SOUND_MAX_ATTEMPTS attempts", lastError)
        } else {
            Log.e(TAG, "thinking sound failed after $THINKING_SOUND_MAX_ATTEMPTS attempts: player unavailable")
        }
    }

    private fun stopThinkingSound() {
        val player = thinkingPlayer ?: return
        thinkingPlayer = null
        try {
            if (player.isPlaying) {
                player.stop()
            }
        } catch (e: Exception) {
            Log.w(TAG, "thinking sound stop failed", e)
        }
        try {
            player.release()
        } catch (e: Exception) {
            Log.w(TAG, "thinking sound release failed", e)
        }
        Log.d(TAG, "thinking sound stopped")
    }

    private fun muteBeepStreams() {
        val am = audioManager ?: return
        for (stream in BEEP_STREAMS) {
            try {
                if (!am.isStreamMute(stream)) {
                    am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                    mutedStreams.add(stream)
                }
            } catch (_: Exception) {
                // Ignore OEM AudioManager quirks per stream so other streams still mute.
            }
        }
    }

    private fun restoreBeepStreams() {
        if (mutedStreams.isEmpty()) return
        val streamsToRestore = mutedStreams.toList()
        mutedStreams.clear()
        val am = audioManager ?: return
        for (stream in streamsToRestore) {
            try {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            } catch (_: Exception) {
                // Ignore OEM AudioManager quirks per stream so other streams still restore.
            }
        }
    }

    private fun teardownResources() {
        sendGeneration += 1L
        currentSessionPreferOffline = false
        destroyRecognizer()
        stopThinkingSound()
        cancelAllTimers()
        if (NativeMedia.speechObserver === speechObserver) {
            NativeMedia.speechObserver = null
        }
        restoreBeepStreams()
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    companion object {
        private const val TAG = "ConversationController"
        private val messageSeqCounter = AtomicLong(0L)
        const val DEFAULT_LANGUAGE_TAG = "ja-JP"
        const val SOURCE_CONVERSATION_MODE = "conversation_mode"
        const val REPLY_HINT_SPEECH_SAY = "speech.say"
        private const val WAKE_CONFIRMATION_TEXT = "はい"
        private const val THINKING_SOUND_MAX_ATTEMPTS = 2
        private const val SPEECH_INPUT_MINIMUM_LENGTH_MS = 15_000L
        private const val SPEECH_INPUT_COMPLETE_SILENCE_MS = 4_000L
        private const val SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_MS = 3_000L
        // Streams that may carry SpeechRecognizer start/stop beeps on Android 9/10+.
        // Only STREAM_ALARM is intentionally excluded so alarms are never silenced.
        private val BEEP_STREAMS: IntArray = if (Build.VERSION.SDK_INT >= 26) {
            intArrayOf(
                AudioManager.STREAM_MUSIC,
                AudioManager.STREAM_NOTIFICATION,
                AudioManager.STREAM_SYSTEM,
                AudioManager.STREAM_RING,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.STREAM_ACCESSIBILITY,
                AudioManager.STREAM_DTMF,
            )
        } else {
            intArrayOf(
                AudioManager.STREAM_MUSIC,
                AudioManager.STREAM_NOTIFICATION,
                AudioManager.STREAM_SYSTEM,
                AudioManager.STREAM_RING,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.STREAM_DTMF,
            )
        }
    }
}
