package ai.muse.gadgeteverywhere

import java.text.Normalizer
import java.util.Locale

/** States of the conversation mode state machine (DESIGN §3.2). */
enum class ConversationState(val avatarState: AvatarState) {
    OFF(AvatarState.IDLE),
    STANDBY(AvatarState.LISTENING),
    LISTENING(AvatarState.LISTENING),
    SENDING(AvatarState.THINKING),
    AWAITING_REPLY(AvatarState.THINKING),
    SPEAKING(AvatarState.SPEAKING),
    RECOVERING(AvatarState.IDLE),
    SUSPENDED(AvatarState.IDLE),
}

/** Named timers managed by the controller on behalf of ConversationMachine (DESIGN §3.3, §3.4). */
enum class ConversationTimer {
    START,
    READY_WATCHDOG,
    REPLY_TIMEOUT,
    TAIL_GUARD,
    SPEAKING_SAFETY,
    IDLE_TIMEOUT,
    SEND_BUFFER,
}

/** User-visible message keys mapped to localized string resources by the UI layer. */
enum class ConversationMessage {
    PERMISSION_REQUIRED,
    RECOGNIZER_UNAVAILABLE,
    SERVICE_NOT_READY,
    FORWARDING_OFF,
    NO_REPLY,
    SEND_FAILED,
    UNRECOVERABLE_ERROR,
    TOO_MANY_ERRORS,
    IDLE_TIMEOUT,
    STOPPED_BY_VOICE,
    OFFLINE_UNAVAILABLE,
}

/**
 * SpeechRecognizer error codes (matching android.speech.SpeechRecognizer.ERROR_* values)
 * plus synthetic internal error codes for watchdog and send failures.
 */
object ConversationErrors {
    const val NETWORK_TIMEOUT = 1
    const val NETWORK = 2
    const val AUDIO = 3
    const val SERVER = 4
    const val CLIENT = 5
    const val SPEECH_TIMEOUT = 6
    const val NO_MATCH = 7
    const val RECOGNIZER_BUSY = 8
    const val INSUFFICIENT_PERMISSIONS = 9
    const val READY_WATCHDOG = -1
    const val SEND_FAILED = -2
}

/** Input events processed by [ConversationMachine.reduce] (DESIGN §3.3). */
sealed class ConversationEvent {
    data class ToggleOn(
        val hasAudioPermission: Boolean,
        val isRecognitionAvailable: Boolean,
        val hasBridge: Boolean,
    ) : ConversationEvent()

    data object ToggleOff : ConversationEvent()
    data object UserLeft : ConversationEvent()
    data object Destroyed : ConversationEvent()
    data class TimerFired(val timer: ConversationTimer) : ConversationEvent()
    data object ReadyForSpeech : ConversationEvent()
    data class Results(val candidates: List<String>) : ConversationEvent() {
        constructor(text: String) : this(listOf(text))
    }
    data class RecognizerError(val errorCode: Int) : ConversationEvent()
    data class SendResult(val ok: Boolean, val delivery: String? = null) : ConversationEvent()
    data class TtsStart(val id: String, val text: String = "") : ConversationEvent()
    data class TtsDone(val id: String) : ConversationEvent()
    data class TtsError(val id: String) : ConversationEvent()
    data class TtsStop(val id: String, val interrupted: Boolean = true) : ConversationEvent()
    data object Covered : ConversationEvent()
    data object Uncovered : ConversationEvent()
    data object IdleTimeout : ConversationEvent()
}

/** Side effects emitted by [ConversationMachine.reduce] for execution by ConversationController. */
sealed class ConversationEffect {
    data object StartRecognizer : ConversationEffect()
    data object CancelRecognizer : ConversationEffect()
    data class Send(val text: String) : ConversationEffect()
    data class Schedule(val timer: ConversationTimer, val delayMs: Long) : ConversationEffect()
    data class CancelTimer(val timer: ConversationTimer) : ConversationEffect()
    data object CancelTimers : ConversationEffect()
    data class SetAvatar(val state: AvatarState) : ConversationEffect()
    data class ShowMessage(val message: ConversationMessage, val errorCode: Int? = null) : ConversationEffect()
    data object SpeakConfirmation : ConversationEffect()
}

/**
 * Pure Kotlin, Android-independent state machine for continuous conversation mode
 * implementing DESIGN §3.2–§3.5.
 */
class ConversationMachine(
    val config: Config = Config(),
) {
    data class Config(
        val silenceRestartDelayMs: Long = 300L,
        val clientErrorDelayMs: Long = 500L,
        val busyErrorDelayMs: Long = 1_500L,
        val readyWatchdogMs: Long = 5_000L,
        val readyWatchdogDelayMs: Long = 2_000L,
        val networkBaseBackoffMs: Long = 1_000L,
        val networkMaxBackoffMs: Long = 30_000L,
        val replyTimeoutMs: Long = 45_000L,
        val tailGuardMs: Long = 800L,
        val speakingSafetyMs: Long = 120_000L,
        val uncoveredRestartDelayMs: Long = 500L,
        /** Active-mode idle timeout; firing deactivates the wake gate back to standby (never turns OFF). */
        val idleTimeoutMs: Long = 120_000L,
        val wakeConfirmFallbackMs: Long = 3_000L,
        /** Wait duration after a recognized fragment before flushing merged utterance text. */
        val sendBufferMs: Long = 5_000L,
        /** Maximum buffer hold duration before force-flushing on the next arriving fragment. */
        val sendBufferForceFlushMs: Long = 30_000L,
        val maxConsecutiveErrors: Int = 5,
        val minTranscriptLength: Int = 2,
        val echoWindowMs: Long = 5_000L,
        val echoSimilarityThreshold: Double = 0.8,
    )

    data class Snapshot(
        val state: ConversationState = ConversationState.OFF,
        val consecutiveErrors: Int = 0,
        val networkErrorStreak: Int = 0,
        val activeUtteranceId: String? = null,
        val inTailGuard: Boolean = false,
        val lastSpokenUtterances: List<String> = emptyList(),
        val echoWindowStartMs: Long? = null,
        val activated: Boolean = false,
        val pendingText: String = "",
        val pendingSinceMs: Long? = null,
    )

    /** Result of matching a wake-word prefix against recognition candidates. */
    data class WakeMatch(val remainder: String)

    data class StepResult(
        val previousState: ConversationState,
        val state: ConversationState,
        val effects: List<ConversationEffect>,
        val recordedErrorCode: Int? = null,
    )

    private var snapshot = Snapshot()

    val state: ConversationState
        get() = snapshot.state

    val consecutiveErrors: Int
        get() = snapshot.consecutiveErrors

    val inTailGuard: Boolean
        get() = snapshot.inTailGuard

    fun currentSnapshot(): Snapshot = snapshot

    /** Advance the machine with [event] at monotonic timestamp [nowMs] and return emitted effects. */
    fun onEvent(event: ConversationEvent, nowMs: Long = 0L): StepResult {
        val (next, result) = reduce(snapshot, event, nowMs, config)
        snapshot = next
        return result
    }

    companion object {
        private const val MAX_LEVENSHTEIN_CHARS = 512
        private val STOP_COMMANDS = setOf("停止", "とめて", "ストップ", "終了")
        // Normalized wake-word prefixes (hiragana, katakana, kanji), sorted longest-first
        // so suffixed forms match before shorter roots.
        private val WAKE_PREFIXES = buildList {
            val callouts = listOf("", "おい", "オイ")
            val fullStems = listOf("よしだ", "ヨシダ", "吉田")
            val suffixes = listOf("", "さん", "ちゃん", "ちゃーん")
            for (callout in callouts) {
                for (stem in fullStems) {
                    for (suffix in suffixes) {
                        add(callout + stem + suffix)
                    }
                }
            }
            // Short-stem forms require a suffix (bare "よし"/"吉" and callout+short-stem are rejected).
            val shortStems = listOf("よし", "吉")
            val shortSuffixes = listOf("さん", "ちゃん")
            for (stem in shortStems) {
                for (suffix in shortSuffixes) {
                    add(stem + suffix)
                }
            }
        }.sortedByDescending { it.length }

        /** Pure state transition function: (snapshot, event, nowMs, config) -> (nextSnapshot, StepResult). */
        fun reduce(
            current: Snapshot,
            event: ConversationEvent,
            nowMs: Long = 0L,
            config: Config = Config(),
        ): Pair<Snapshot, StepResult> {
            val prevState = current.state

            fun transition(
                next: Snapshot,
                effects: List<ConversationEffect>,
                recordedErrorCode: Int? = null,
            ): Pair<Snapshot, StepResult> = next to StepResult(
                previousState = prevState,
                state = next.state,
                effects = effects,
                recordedErrorCode = recordedErrorCode,
            )

            fun shutdownToOff(
                message: ConversationMessage? = null,
                errorCode: Int? = null,
                recordedErrorCode: Int? = null,
            ): Pair<Snapshot, StepResult> {
                val next = Snapshot(
                    state = ConversationState.OFF,
                    consecutiveErrors = 0,
                    networkErrorStreak = 0,
                    activeUtteranceId = null,
                    inTailGuard = false,
                    lastSpokenUtterances = emptyList(),
                    echoWindowStartMs = null,
                    activated = false,
                    pendingText = "",
                    pendingSinceMs = null,
                )
                val effects = buildList {
                    add(ConversationEffect.CancelRecognizer)
                    add(ConversationEffect.CancelTimers)
                    add(ConversationEffect.SetAvatar(AvatarState.IDLE))
                    if (message != null) add(ConversationEffect.ShowMessage(message, errorCode))
                }
                return transition(next, effects, recordedErrorCode)
            }

            fun enterRecovering(
                errorCode: Int,
                delayMs: Long,
                incrementNetworkStreak: Boolean,
                extraMessage: ConversationMessage? = null,
            ): Pair<Snapshot, StepResult> {
                val nextConsecutive = current.consecutiveErrors + 1
                val nextNetStreak = if (incrementNetworkStreak) current.networkErrorStreak + 1 else current.networkErrorStreak
                if (nextConsecutive >= config.maxConsecutiveErrors) {
                    return shutdownToOff(
                        message = ConversationMessage.TOO_MANY_ERRORS,
                        errorCode = errorCode,
                        recordedErrorCode = errorCode,
                    )
                }
                val computedDelay = if (incrementNetworkStreak) {
                    networkBackoffMs(nextNetStreak, config)
                } else {
                    delayMs
                }
                val next = current.copy(
                    state = ConversationState.RECOVERING,
                    consecutiveErrors = nextConsecutive,
                    networkErrorStreak = nextNetStreak,
                )
                val effects = buildList {
                    add(ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG))
                    add(ConversationEffect.CancelRecognizer)
                    add(ConversationEffect.SetAvatar(AvatarState.IDLE))
                    if (extraMessage != null) add(ConversationEffect.ShowMessage(extraMessage, errorCode))
                    add(ConversationEffect.Schedule(ConversationTimer.START, computedDelay))
                }
                return transition(next, effects, recordedErrorCode = errorCode)
            }

            return when (event) {
                is ConversationEvent.ToggleOff,
                is ConversationEvent.UserLeft,
                is ConversationEvent.Destroyed,
                -> shutdownToOff()

                is ConversationEvent.IdleTimeout -> {
                    if (prevState != ConversationState.OFF && current.activated) {
                        val next = current.copy(
                            activated = false,
                            pendingText = "",
                            pendingSinceMs = null,
                        )
                        transition(next, listOf(ConversationEffect.CancelTimer(ConversationTimer.SEND_BUFFER)))
                    } else {
                        transition(current, emptyList())
                    }
                }

                is ConversationEvent.Covered -> {
                    if (prevState == ConversationState.OFF || prevState == ConversationState.SUSPENDED) {
                        transition(current, emptyList())
                    } else {
                        val next = current.copy(
                            state = ConversationState.SUSPENDED,
                            activeUtteranceId = null,
                            inTailGuard = false,
                            pendingText = "",
                            pendingSinceMs = null,
                        )
                        transition(
                            next,
                            listOf(
                                ConversationEffect.CancelRecognizer,
                                ConversationEffect.CancelTimers,
                                ConversationEffect.SetAvatar(AvatarState.IDLE),
                            ),
                        )
                    }
                }

                is ConversationEvent.Uncovered -> {
                    if (prevState != ConversationState.SUSPENDED) {
                        transition(current, emptyList())
                    } else {
                        val next = current.copy(state = ConversationState.STANDBY)
                        transition(
                            next,
                            listOf(
                                ConversationEffect.SetAvatar(AvatarState.LISTENING),
                                ConversationEffect.Schedule(ConversationTimer.START, config.uncoveredRestartDelayMs),
                                ConversationEffect.Schedule(ConversationTimer.IDLE_TIMEOUT, config.idleTimeoutMs),
                            ),
                        )
                    }
                }

                is ConversationEvent.ToggleOn -> {
                    if (prevState != ConversationState.OFF) {
                        transition(current, emptyList())
                    } else if (!event.hasAudioPermission) {
                        transition(current, listOf(ConversationEffect.ShowMessage(ConversationMessage.PERMISSION_REQUIRED)))
                    } else if (!event.isRecognitionAvailable) {
                        transition(current, listOf(ConversationEffect.ShowMessage(ConversationMessage.RECOGNIZER_UNAVAILABLE)))
                    } else if (!event.hasBridge) {
                        transition(current, listOf(ConversationEffect.ShowMessage(ConversationMessage.SERVICE_NOT_READY)))
                    } else {
                        val next = Snapshot(
                            state = ConversationState.STANDBY,
                            consecutiveErrors = 0,
                            networkErrorStreak = 0,
                            activated = false,
                        )
                        transition(
                            next,
                            listOf(
                                ConversationEffect.SetAvatar(AvatarState.LISTENING),
                                ConversationEffect.Schedule(ConversationTimer.START, 0L),
                                ConversationEffect.Schedule(ConversationTimer.IDLE_TIMEOUT, config.idleTimeoutMs),
                            ),
                        )
                    }
                }

                is ConversationEvent.TimerFired -> handleTimer(
                    current = current,
                    timer = event.timer,
                    nowMs = nowMs,
                    config = config,
                    transition = { next, effects, err -> transition(next, effects, err) },
                    enterRecovering = { err, delay, net, msg -> enterRecovering(err, delay, net, msg) },
                )

                is ConversationEvent.ReadyForSpeech -> {
                    if (prevState != ConversationState.LISTENING) {
                        transition(current, emptyList())
                    } else {
                        transition(current, listOf(ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG)))
                    }
                }

                is ConversationEvent.Results -> {
                    if (prevState != ConversationState.LISTENING) {
                        transition(current, emptyList())
                    } else if (!current.activated) {
                        val wakeMatch = matchWakeWord(event.candidates)
                        if (wakeMatch == null) {
                            // Gated standby: ignore non-wake utterances quietly without incrementing error count.
                            val next = current.copy(state = ConversationState.STANDBY)
                            transition(
                                next,
                                listOf(
                                    ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                                    ConversationEffect.CancelRecognizer,
                                    ConversationEffect.Schedule(ConversationTimer.START, config.silenceRestartDelayMs),
                                ),
                            )
                        } else if (normalizeText(wakeMatch.remainder).isNotEmpty()) {
                            if (isStopCommand(wakeMatch.remainder)) {
                                // Stop word in wake remainder: never buffer, send, or activate; quiet restart in gated standby.
                                val next = current.copy(state = ConversationState.STANDBY)
                                transition(
                                    next,
                                    listOf(
                                        ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                                        ConversationEffect.CancelRecognizer,
                                        ConversationEffect.Schedule(ConversationTimer.START, config.silenceRestartDelayMs),
                                    ),
                                )
                            } else {
                                // Wake + content: buffer remainder and defer shouldAcceptTranscript until flush.
                                val bufferedRemainder = appendPendingFragment("", wakeMatch.remainder)
                                val next = current.copy(
                                    state = ConversationState.STANDBY,
                                    activated = true,
                                    pendingText = bufferedRemainder,
                                    pendingSinceMs = nowMs,
                                )
                                transition(
                                    next,
                                    listOf(
                                        ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                                        ConversationEffect.CancelRecognizer,
                                        ConversationEffect.SetAvatar(AvatarState.LISTENING),
                                        ConversationEffect.Schedule(ConversationTimer.START, config.silenceRestartDelayMs),
                                        ConversationEffect.Schedule(ConversationTimer.SEND_BUFFER, config.sendBufferMs),
                                        ConversationEffect.Schedule(ConversationTimer.IDLE_TIMEOUT, config.idleTimeoutMs),
                                    ),
                                )
                            }
                        } else {
                            val next = current.copy(
                                state = ConversationState.STANDBY,
                                activated = true,
                            )
                            transition(
                                next,
                                listOf(
                                    ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                                    ConversationEffect.CancelRecognizer,
                                    ConversationEffect.SetAvatar(AvatarState.LISTENING),
                                    ConversationEffect.SpeakConfirmation,
                                    ConversationEffect.Schedule(ConversationTimer.START, config.wakeConfirmFallbackMs),
                                    ConversationEffect.Schedule(ConversationTimer.IDLE_TIMEOUT, config.idleTimeoutMs),
                                ),
                            )
                        }
                    } else {
                        val fragment = event.candidates.firstOrNull().orEmpty().trim()
                        if (isStopCommand(fragment)) {
                            // Stop words execute immediately without waiting for SEND_BUFFER, discarding any pending buffer.
                            val next = current.copy(
                                state = ConversationState.STANDBY,
                                activated = false,
                                consecutiveErrors = 0,
                                networkErrorStreak = 0,
                                pendingText = "",
                                pendingSinceMs = null,
                            )
                            transition(
                                next,
                                listOf(
                                    ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                                    ConversationEffect.CancelRecognizer,
                                    ConversationEffect.CancelTimer(ConversationTimer.IDLE_TIMEOUT),
                                    ConversationEffect.CancelTimer(ConversationTimer.SEND_BUFFER),
                                    ConversationEffect.SetAvatar(AvatarState.LISTENING),
                                    ConversationEffect.ShowMessage(ConversationMessage.STOPPED_BY_VOICE),
                                    ConversationEffect.Schedule(ConversationTimer.START, config.silenceRestartDelayMs),
                                ),
                            )
                        } else if (fragment.isEmpty()) {
                            // Empty result: restart quietly without disturbing any buffered fragment or SEND_BUFFER.
                            val next = current.copy(state = ConversationState.STANDBY)
                            transition(
                                next,
                                listOf(
                                    ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                                    ConversationEffect.CancelRecognizer,
                                    ConversationEffect.Schedule(ConversationTimer.START, config.silenceRestartDelayMs),
                                ),
                            )
                        } else {
                            val sinceMs = if (current.pendingText.isEmpty()) nowMs else (current.pendingSinceMs ?: nowMs)
                            val mergedPending = appendPendingFragment(current.pendingText, fragment)
                            if (shouldForceFlushBuffer(sinceMs, nowMs, config)) {
                                flushPendingBuffer(
                                    current = current,
                                    mergedText = mergedPending,
                                    pendingSinceMs = sinceMs,
                                    nowMs = nowMs,
                                    config = config,
                                    transition = { next, effects, err -> transition(next, effects, err) },
                                )
                            } else {
                                val next = current.copy(
                                    state = ConversationState.STANDBY,
                                    pendingText = mergedPending,
                                    pendingSinceMs = sinceMs,
                                )
                                transition(
                                    next,
                                    listOf(
                                        ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                                        ConversationEffect.CancelRecognizer,
                                        ConversationEffect.Schedule(ConversationTimer.START, config.silenceRestartDelayMs),
                                        ConversationEffect.Schedule(ConversationTimer.SEND_BUFFER, config.sendBufferMs),
                                    ),
                                )
                            }
                        }
                    }
                }

                is ConversationEvent.RecognizerError -> {
                    if (prevState != ConversationState.LISTENING) {
                        transition(current, emptyList())
                    } else {
                        when (event.errorCode) {
                            ConversationErrors.SPEECH_TIMEOUT,
                            ConversationErrors.NO_MATCH,
                            -> {
                                val next = current.copy(state = ConversationState.STANDBY)
                                transition(
                                    next,
                                    listOf(
                                        ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                                        ConversationEffect.CancelRecognizer,
                                        ConversationEffect.Schedule(ConversationTimer.START, config.silenceRestartDelayMs),
                                    ),
                                )
                            }

                            ConversationErrors.AUDIO,
                            ConversationErrors.INSUFFICIENT_PERMISSIONS,
                            -> shutdownToOff(
                                message = ConversationMessage.UNRECOVERABLE_ERROR,
                                errorCode = event.errorCode,
                                recordedErrorCode = event.errorCode,
                            )

                            ConversationErrors.CLIENT -> enterRecovering(
                                errorCode = event.errorCode,
                                delayMs = config.clientErrorDelayMs,
                                incrementNetworkStreak = false,
                            )

                            ConversationErrors.RECOGNIZER_BUSY -> enterRecovering(
                                errorCode = event.errorCode,
                                delayMs = config.busyErrorDelayMs,
                                incrementNetworkStreak = false,
                            )

                            ConversationErrors.NETWORK_TIMEOUT,
                            ConversationErrors.NETWORK,
                            ConversationErrors.SERVER,
                            -> enterRecovering(
                                errorCode = event.errorCode,
                                delayMs = config.networkBaseBackoffMs,
                                incrementNetworkStreak = true,
                            )

                            else -> enterRecovering(
                                errorCode = event.errorCode,
                                delayMs = config.networkBaseBackoffMs,
                                incrementNetworkStreak = true,
                            )
                        }
                    }
                }

                is ConversationEvent.SendResult -> {
                    if (prevState != ConversationState.SENDING) {
                        transition(current, emptyList())
                    } else if (event.ok && event.delivery == "local") {
                        shutdownToOff(message = ConversationMessage.FORWARDING_OFF)
                    } else if (event.ok && event.delivery == "queued") {
                        val next = current.copy(
                            state = ConversationState.AWAITING_REPLY,
                            consecutiveErrors = 0,
                            networkErrorStreak = 0,
                        )
                        transition(
                            next,
                            listOf(ConversationEffect.Schedule(ConversationTimer.REPLY_TIMEOUT, config.replyTimeoutMs)),
                        )
                    } else {
                        enterRecovering(
                            errorCode = ConversationErrors.SEND_FAILED,
                            delayMs = config.networkBaseBackoffMs,
                            incrementNetworkStreak = true,
                            extraMessage = ConversationMessage.SEND_FAILED,
                        )
                    }
                }

                is ConversationEvent.TtsStart -> {
                    when (prevState) {
                        ConversationState.AWAITING_REPLY,
                        ConversationState.LISTENING,
                        ConversationState.STANDBY,
                        ConversationState.RECOVERING,
                        ConversationState.SENDING,
                        -> {
                            val spoken = if (event.text.isNotBlank()) listOf(event.text) else emptyList()
                            val next = current.copy(
                                state = ConversationState.SPEAKING,
                                activeUtteranceId = event.id.ifEmpty { null },
                                inTailGuard = false,
                                lastSpokenUtterances = spoken,
                                echoWindowStartMs = null,
                                pendingText = "",
                                pendingSinceMs = null,
                            )
                            transition(
                                next,
                                listOf(
                                    ConversationEffect.CancelTimer(ConversationTimer.START),
                                    ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                                    ConversationEffect.CancelTimer(ConversationTimer.REPLY_TIMEOUT),
                                    ConversationEffect.CancelTimer(ConversationTimer.TAIL_GUARD),
                                    ConversationEffect.CancelTimer(ConversationTimer.SEND_BUFFER),
                                    ConversationEffect.CancelRecognizer,
                                    ConversationEffect.SetAvatar(AvatarState.SPEAKING),
                                    ConversationEffect.Schedule(ConversationTimer.SPEAKING_SAFETY, config.speakingSafetyMs),
                                ),
                            )
                        }

                        ConversationState.SPEAKING -> {
                            val updatedUtterances = if (event.text.isNotBlank()) {
                                (current.lastSpokenUtterances + event.text).takeLast(8)
                            } else {
                                current.lastSpokenUtterances
                            }
                            val next = current.copy(
                                activeUtteranceId = event.id.ifEmpty { current.activeUtteranceId },
                                inTailGuard = false,
                                lastSpokenUtterances = updatedUtterances,
                            )
                            transition(
                                next,
                                listOf(
                                    ConversationEffect.CancelTimer(ConversationTimer.TAIL_GUARD),
                                    ConversationEffect.Schedule(ConversationTimer.SPEAKING_SAFETY, config.speakingSafetyMs),
                                ),
                            )
                        }

                        ConversationState.OFF,
                        ConversationState.SUSPENDED,
                        -> transition(current, emptyList())
                    }
                }

                is ConversationEvent.TtsDone -> handleTtsFinished(current, event.id, config) { next, effects, err ->
                    transition(next, effects, err)
                }
                is ConversationEvent.TtsError -> handleTtsFinished(current, event.id, config) { next, effects, err ->
                    transition(next, effects, err)
                }
                is ConversationEvent.TtsStop -> handleTtsFinished(current, event.id, config) { next, effects, err ->
                    transition(next, effects, err)
                }
            }
        }

        private fun handleTimer(
            current: Snapshot,
            timer: ConversationTimer,
            nowMs: Long,
            config: Config,
            transition: (Snapshot, List<ConversationEffect>, Int?) -> Pair<Snapshot, StepResult>,
            enterRecovering: (Int, Long, Boolean, ConversationMessage?) -> Pair<Snapshot, StepResult>,
        ): Pair<Snapshot, StepResult> {
            return when (timer) {
                ConversationTimer.IDLE_TIMEOUT -> {
                    if (current.state != ConversationState.OFF && current.activated) {
                        val next = current.copy(
                            activated = false,
                            pendingText = "",
                            pendingSinceMs = null,
                        )
                        transition(
                            next,
                            listOf(ConversationEffect.CancelTimer(ConversationTimer.SEND_BUFFER)),
                            null,
                        )
                    } else {
                        transition(current, emptyList(), null)
                    }
                }

                ConversationTimer.SEND_BUFFER -> {
                    val canFlushState = current.state == ConversationState.STANDBY ||
                        current.state == ConversationState.LISTENING ||
                        current.state == ConversationState.RECOVERING
                    if (canFlushState && current.pendingText.isNotEmpty()) {
                        flushPendingBuffer(
                            current = current,
                            mergedText = current.pendingText,
                            pendingSinceMs = current.pendingSinceMs,
                            nowMs = nowMs,
                            config = config,
                            transition = transition,
                        )
                    } else {
                        transition(current, emptyList(), null)
                    }
                }

                ConversationTimer.START -> {
                    if (current.state == ConversationState.STANDBY || current.state == ConversationState.RECOVERING) {
                        val next = current.copy(state = ConversationState.LISTENING)
                        transition(
                            next,
                            listOf(
                                ConversationEffect.SetAvatar(AvatarState.LISTENING),
                                ConversationEffect.StartRecognizer,
                                ConversationEffect.Schedule(ConversationTimer.READY_WATCHDOG, config.readyWatchdogMs),
                            ),
                            null,
                        )
                    } else {
                        transition(current, emptyList(), null)
                    }
                }

                ConversationTimer.READY_WATCHDOG -> {
                    if (current.state == ConversationState.LISTENING) {
                        enterRecovering(
                            ConversationErrors.READY_WATCHDOG,
                            config.readyWatchdogDelayMs,
                            false,
                            null,
                        )
                    } else {
                        transition(current, emptyList(), null)
                    }
                }

                ConversationTimer.REPLY_TIMEOUT -> {
                    if (current.state == ConversationState.AWAITING_REPLY) {
                        val next = current.copy(state = ConversationState.STANDBY)
                        transition(
                            next,
                            listOf(
                                ConversationEffect.ShowMessage(ConversationMessage.NO_REPLY),
                                ConversationEffect.SetAvatar(AvatarState.LISTENING),
                                ConversationEffect.Schedule(ConversationTimer.START, 0L),
                            ),
                            null,
                        )
                    } else {
                        transition(current, emptyList(), null)
                    }
                }

                ConversationTimer.TAIL_GUARD -> {
                    if (current.state == ConversationState.SPEAKING && current.inTailGuard) {
                        val next = current.copy(
                            state = ConversationState.STANDBY,
                            activeUtteranceId = null,
                            inTailGuard = false,
                            echoWindowStartMs = nowMs,
                        )
                        transition(
                            next,
                            listOf(
                                ConversationEffect.CancelTimer(ConversationTimer.SPEAKING_SAFETY),
                                ConversationEffect.SetAvatar(AvatarState.LISTENING),
                                ConversationEffect.Schedule(ConversationTimer.START, 0L),
                            ),
                            null,
                        )
                    } else {
                        transition(current, emptyList(), null)
                    }
                }

                ConversationTimer.SPEAKING_SAFETY -> {
                    if (current.state == ConversationState.SPEAKING) {
                        val next = current.copy(
                            state = ConversationState.STANDBY,
                            activeUtteranceId = null,
                            inTailGuard = false,
                            echoWindowStartMs = nowMs,
                        )
                        transition(
                            next,
                            listOf(
                                ConversationEffect.CancelTimer(ConversationTimer.TAIL_GUARD),
                                ConversationEffect.SetAvatar(AvatarState.LISTENING),
                                ConversationEffect.Schedule(ConversationTimer.START, 0L),
                            ),
                            null,
                        )
                    } else {
                        transition(current, emptyList(), null)
                    }
                }
            }
        }

        private fun flushPendingBuffer(
            current: Snapshot,
            mergedText: String,
            pendingSinceMs: Long?,
            nowMs: Long,
            config: Config,
            transition: (Snapshot, List<ConversationEffect>, Int?) -> Pair<Snapshot, StepResult>,
        ): Pair<Snapshot, StepResult> {
            val merged = mergedText.trim()
            val transcriptTimeMs = pendingSinceMs ?: nowMs
            return if (shouldAcceptTranscript(merged, current, transcriptTimeMs, config)) {
                val next = current.copy(
                    state = ConversationState.SENDING,
                    consecutiveErrors = 0,
                    networkErrorStreak = 0,
                    pendingText = "",
                    pendingSinceMs = null,
                )
                transition(
                    next,
                    listOf(
                        ConversationEffect.CancelTimer(ConversationTimer.START),
                        ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                        ConversationEffect.CancelTimer(ConversationTimer.SEND_BUFFER),
                        ConversationEffect.CancelRecognizer,
                        ConversationEffect.SetAvatar(AvatarState.THINKING),
                        ConversationEffect.Schedule(ConversationTimer.IDLE_TIMEOUT, config.idleTimeoutMs),
                        ConversationEffect.Send(merged),
                    ),
                    null,
                )
            } else {
                // Empty, too short, or self-speech echo: clear buffer and restart quietly, keeping activated.
                val next = current.copy(
                    state = ConversationState.STANDBY,
                    pendingText = "",
                    pendingSinceMs = null,
                )
                transition(
                    next,
                    listOf(
                        ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG),
                        ConversationEffect.CancelTimer(ConversationTimer.SEND_BUFFER),
                        ConversationEffect.CancelRecognizer,
                        ConversationEffect.SetAvatar(AvatarState.LISTENING),
                        ConversationEffect.Schedule(ConversationTimer.START, config.silenceRestartDelayMs),
                    ),
                    null,
                )
            }
        }

        private fun handleTtsFinished(
            current: Snapshot,
            id: String,
            config: Config,
            transition: (Snapshot, List<ConversationEffect>, Int?) -> Pair<Snapshot, StepResult>,
        ): Pair<Snapshot, StepResult> {
            if (current.state != ConversationState.SPEAKING) {
                return transition(current, emptyList(), null)
            }
            val activeId = current.activeUtteranceId
            if (activeId != null && id.isNotEmpty() && id != activeId) {
                // Ignore stale onStop/onDone from an earlier flushed utterance.
                return transition(current, emptyList(), null)
            }
            val next = current.copy(inTailGuard = true)
            return transition(
                next,
                listOf(ConversationEffect.Schedule(ConversationTimer.TAIL_GUARD, config.tailGuardMs)),
                null,
            )
        }

        /**
         * Concatenate a newly recognized speech fragment onto the buffered pending text.
         * Trims fragments and joins without a separator (Japanese-first assumption).
         * Blank fragments leave the existing buffer unchanged.
         */
        fun appendPendingFragment(existing: String, fragment: String): String {
            val base = existing.trim()
            val addition = fragment.trim()
            if (addition.isEmpty()) return base
            return base + addition
        }

        /**
         * Returns true when buffered fragments have been held for at least
         * [Config.sendBufferForceFlushMs] and should be flushed immediately.
         */
        fun shouldForceFlushBuffer(
            pendingSinceMs: Long?,
            nowMs: Long,
            config: Config = Config(),
        ): Boolean = pendingSinceMs != null && (nowMs - pendingSinceMs) >= config.sendBufferForceFlushMs

        /** Exponential backoff: 1s -> 2s -> 4s -> 8s -> 16s -> 30s (capped). */
        fun networkBackoffMs(streak: Int, config: Config = Config()): Long {
            val shift = (streak - 1).coerceIn(0, 10)
            val delay = config.networkBaseBackoffMs shl shift
            return delay.coerceAtMost(config.networkMaxBackoffMs)
        }

        /** Normalize text for length and echo matching (NFKC, lowercase, strip whitespace & punctuation). */
        fun normalizeText(raw: String): String {
            if (raw.isBlank()) return ""
            val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            val sb = StringBuilder(nfkc.length)
            for (ch in nfkc) {
                if (Character.isLetterOrDigit(ch)) {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        /**
         * Returns true iff [normalizeText] of [rawText] exactly matches one of the local
         * voice stop commands ("停止", "とめて", "ストップ", "終了"). Partial matches do not match.
         */
        fun isStopCommand(rawText: String): Boolean = normalizeText(rawText) in STOP_COMMANDS

        /**
         * Match the first recognition candidate whose normalized text starts with a wake-word
         * prefix (tested longest-first). Returns a [WakeMatch] containing the trimmed raw
         * remainder after the matched prefix, or null if no candidate matches.
         */
        fun matchWakeWord(candidates: List<String>): WakeMatch? {
            for (candidate in candidates) {
                val normalized = normalizeText(candidate)
                if (normalized.isEmpty()) continue
                val matchedPrefix = WAKE_PREFIXES.firstOrNull { normalized.startsWith(it) } ?: continue
                return WakeMatch(extractWakeRemainder(candidate, matchedPrefix))
            }
            return null
        }

        private fun extractWakeRemainder(raw: String, matchedPrefix: String): String {
            for (endIdx in 1..raw.length) {
                val prefixNorm = normalizeText(raw.substring(0, endIdx))
                if (prefixNorm == matchedPrefix) {
                    return raw.substring(endIdx).trim()
                }
                if (prefixNorm.length > matchedPrefix.length) {
                    return ""
                }
            }
            return ""
        }

        /**
         * Decide whether speech recognition should prefer on-device offline recognition.
         * Prefers online recognition (returns false) only when an active network exists and
         * reports both NET_CAPABILITY_INTERNET and NET_CAPABILITY_VALIDATED; otherwise returns
         * true so RecognizerIntent.EXTRA_PREFER_OFFLINE is enabled.
         */
        fun shouldPreferOfflineRecognition(
            hasActiveNetwork: Boolean,
            hasInternetCapability: Boolean,
            hasValidatedCapability: Boolean,
        ): Boolean = !(hasActiveNetwork && hasInternetCapability && hasValidatedCapability)

        /**
         * When the machine shuts down to [ConversationState.OFF] on a recognizer error while the
         * current listening session was started with EXTRA_PREFER_OFFLINE, map the generic error
         * message to [ConversationMessage.OFFLINE_UNAVAILABLE]. Non-error shutdowns, non-OFF
         * transitions, permission errors, and local send failures are returned unchanged.
         */
        fun resolveShutdownMessage(
            message: ConversationMessage,
            errorCode: Int?,
            nextState: ConversationState,
            preferOffline: Boolean,
        ): ConversationMessage {
            if (!preferOffline || nextState != ConversationState.OFF) return message
            return when (message) {
                ConversationMessage.TOO_MANY_ERRORS ->
                    if (errorCode == ConversationErrors.SEND_FAILED) message else ConversationMessage.OFFLINE_UNAVAILABLE
                ConversationMessage.UNRECOVERABLE_ERROR ->
                    if (errorCode == ConversationErrors.INSUFFICIENT_PERMISSIONS) message else ConversationMessage.OFFLINE_UNAVAILABLE
                else -> message
            }
        }

        /** Check minimum length and 5-second post-TTS self-speech echo filter (DESIGN §3.5). */
        fun shouldAcceptTranscript(
            rawText: String,
            snapshot: Snapshot,
            nowMs: Long,
            config: Config = Config(),
        ): Boolean {
            val normalized = normalizeText(rawText)
            if (normalized.length < config.minTranscriptLength) return false

            val echoStart = snapshot.echoWindowStartMs
            if (echoStart != null && nowMs - echoStart <= config.echoWindowMs && snapshot.lastSpokenUtterances.isNotEmpty()) {
                val combined = normalizeText(snapshot.lastSpokenUtterances.joinToString(" "))
                if (isSelfSpeechEcho(normalized, combined, config.echoSimilarityThreshold)) {
                    return false
                }
                for (utterance in snapshot.lastSpokenUtterances) {
                    val normSpoken = normalizeText(utterance)
                    if (isSelfSpeechEcho(normalized, normSpoken, config.echoSimilarityThreshold)) {
                        return false
                    }
                }
            }
            return true
        }

        fun isSelfSpeechEcho(
            normalizedCandidate: String,
            normalizedSpoken: String,
            similarityThreshold: Double = 0.8,
        ): Boolean {
            if (normalizedCandidate.isEmpty() || normalizedSpoken.isEmpty()) return false
            if (normalizedSpoken.contains(normalizedCandidate)) return true
            return similarity(normalizedCandidate, normalizedSpoken) >= similarityThreshold
        }

        fun similarity(a: String, b: String): Double {
            if (a.isEmpty() && b.isEmpty()) return 1.0
            if (a.isEmpty() || b.isEmpty()) return 0.0
            val left = if (a.length > MAX_LEVENSHTEIN_CHARS) a.substring(0, MAX_LEVENSHTEIN_CHARS) else a
            val right = if (b.length > MAX_LEVENSHTEIN_CHARS) b.substring(0, MAX_LEVENSHTEIN_CHARS) else b
            val maxLen = maxOf(left.length, right.length)
            val dist = levenshteinDistance(left, right)
            return 1.0 - (dist.toDouble() / maxLen.toDouble())
        }

        private fun levenshteinDistance(a: String, b: String): Int {
            if (a == b) return 0
            if (a.isEmpty()) return b.length
            if (b.isEmpty()) return a.length
            var prev = IntArray(b.length + 1) { it }
            var curr = IntArray(b.length + 1)
            for (i in 1..a.length) {
                curr[0] = i
                val ca = a[i - 1]
                for (j in 1..b.length) {
                    val cost = if (ca == b[j - 1]) 0 else 1
                    curr[j] = minOf(
                        curr[j - 1] + 1,
                        prev[j] + 1,
                        prev[j - 1] + cost,
                    )
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[b.length]
        }
    }
}
