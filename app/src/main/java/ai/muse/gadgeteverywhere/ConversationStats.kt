package ai.muse.gadgeteverywhere

import java.util.Locale

/**
 * In-memory diagnostic statistics for conversation mode (DESIGN §3.4, M3-5).
 * Pure Kotlin (JVM-testable) and strictly transcript-free: only state transitions,
 * error codes, recognizer restarts, and uptime are recorded in a bounded ring buffer.
 */
class ConversationStats(
    private val maxEntries: Int = MAX_ENTRIES,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    enum class EntryKind {
        TRANSITION,
        ERROR,
        RESTART,
    }

    data class Entry(
        val timestampMs: Long,
        val kind: EntryKind,
        val fromState: ConversationState? = null,
        val toState: ConversationState? = null,
        val eventName: String = "",
        val errorCode: Int? = null,
    )

    data class Snapshot(
        val currentState: ConversationState,
        val totalTransitions: Long,
        val totalRestarts: Long,
        val totalErrors: Long,
        val errorCounts: Map<Int, Int>,
        val activeUptimeMs: Long,
        val currentSessionUptimeMs: Long,
        val sessionsStarted: Int,
        val bufferedEntries: List<Entry>,
    )

    private val lock = Any()
    private val ring = ArrayDeque<Entry>(maxEntries)
    private var currentState: ConversationState = ConversationState.OFF
    private var totalTransitions: Long = 0L
    private var totalRestarts: Long = 0L
    private var totalErrors: Long = 0L
    private val errorCounts = linkedMapOf<Int, Int>()
    private var completedUptimeMs: Long = 0L
    private var sessionStartMs: Long? = null
    private var sessionsStarted: Int = 0

    fun recordTransition(
        nowMs: Long,
        from: ConversationState,
        to: ConversationState,
        eventName: String,
    ) = synchronized(lock) {
        if (from == ConversationState.OFF && to != ConversationState.OFF) {
            if (sessionStartMs == null) {
                sessionStartMs = nowMs
                sessionsStarted += 1
            }
        } else if (from != ConversationState.OFF && to == ConversationState.OFF) {
            val started = sessionStartMs
            if (started != null) {
                completedUptimeMs += (nowMs - started).coerceAtLeast(0L)
                sessionStartMs = null
            }
        }
        currentState = to
        if (from != to) {
            totalTransitions += 1L
            appendLocked(
                Entry(
                    timestampMs = nowMs,
                    kind = EntryKind.TRANSITION,
                    fromState = from,
                    toState = to,
                    eventName = eventName,
                ),
            )
        }
    }

    fun recordError(nowMs: Long, errorCode: Int, eventName: String = "error") = synchronized(lock) {
        totalErrors += 1L
        errorCounts[errorCode] = (errorCounts[errorCode] ?: 0) + 1
        appendLocked(
            Entry(
                timestampMs = nowMs,
                kind = EntryKind.ERROR,
                eventName = eventName,
                errorCode = errorCode,
            ),
        )
    }

    fun recordRestart(nowMs: Long) = synchronized(lock) {
        totalRestarts += 1L
        appendLocked(
            Entry(
                timestampMs = nowMs,
                kind = EntryKind.RESTART,
                eventName = "start_recognizer",
            ),
        )
    }

    fun reset() = synchronized(lock) {
        ring.clear()
        totalTransitions = 0L
        totalRestarts = 0L
        totalErrors = 0L
        errorCounts.clear()
        completedUptimeMs = 0L
        sessionStartMs = null
        sessionsStarted = 0
    }

    fun snapshot(nowMs: Long): Snapshot = synchronized(lock) {
        val currentSession = sessionStartMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
        Snapshot(
            currentState = currentState,
            totalTransitions = totalTransitions,
            totalRestarts = totalRestarts,
            totalErrors = totalErrors,
            errorCounts = LinkedHashMap(errorCounts),
            activeUptimeMs = completedUptimeMs + currentSession,
            currentSessionUptimeMs = currentSession,
            sessionsStarted = sessionsStarted,
            bufferedEntries = ring.toList(),
        )
    }

    fun formatSummary(nowMs: Long, maxRecentEntries: Int = 20): String {
        val snap = snapshot(nowMs)
        val sb = StringBuilder()
        sb.append("State: ").append(snap.currentState.name).append('\n')
        sb.append("Sessions: ").append(snap.sessionsStarted).append('\n')
        sb.append("Active uptime: ").append(formatDuration(snap.activeUptimeMs)).append('\n')
        sb.append("Current session: ").append(formatDuration(snap.currentSessionUptimeMs)).append('\n')
        sb.append("Transitions: ").append(snap.totalTransitions).append('\n')
        sb.append("Recognizer starts: ").append(snap.totalRestarts).append('\n')
        sb.append("Errors: ").append(snap.totalErrors).append('\n')
        if (snap.errorCounts.isNotEmpty()) {
            sb.append("Error breakdown:\n")
            for ((code, count) in snap.errorCounts.entries.sortedBy { it.key }) {
                sb.append("  ").append(errorLabel(code)).append(": ").append(count).append('\n')
            }
        }
        sb.append("Ring buffer: ").append(snap.bufferedEntries.size).append('/').append(maxEntries).append('\n')
        val recent = snap.bufferedEntries.takeLast(maxRecentEntries).asReversed()
        if (recent.isNotEmpty()) {
            sb.append("\nRecent events (newest first):\n")
            for (entry in recent) {
                val ageSec = ((nowMs - entry.timestampMs).coerceAtLeast(0L)) / 1000L
                sb.append("  -").append(ageSec).append("s ")
                when (entry.kind) {
                    EntryKind.TRANSITION -> sb.append(entry.fromState?.name)
                        .append(" -> ").append(entry.toState?.name)
                        .append(" (").append(entry.eventName).append(')')
                    EntryKind.ERROR -> sb.append("ERR ")
                        .append(errorLabel(entry.errorCode ?: 0))
                        .append(" (").append(entry.eventName).append(')')
                    EntryKind.RESTART -> sb.append("RESTART")
                }
                sb.append('\n')
            }
        }
        return sb.toString().trimEnd()
    }

    private fun appendLocked(entry: Entry) {
        while (ring.size >= maxEntries) {
            ring.removeFirst()
        }
        ring.addLast(entry)
    }

    companion object {
        const val MAX_ENTRIES: Int = 500

        fun formatDuration(ms: Long): String {
            val totalSeconds = ms.coerceAtLeast(0L) / 1000L
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L
            return String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
        }

        fun errorLabel(code: Int): String = when (code) {
            ConversationErrors.NETWORK_TIMEOUT -> "1(NETWORK_TIMEOUT)"
            ConversationErrors.NETWORK -> "2(NETWORK)"
            ConversationErrors.AUDIO -> "3(AUDIO)"
            ConversationErrors.SERVER -> "4(SERVER)"
            ConversationErrors.CLIENT -> "5(CLIENT)"
            ConversationErrors.SPEECH_TIMEOUT -> "6(SPEECH_TIMEOUT)"
            ConversationErrors.NO_MATCH -> "7(NO_MATCH)"
            ConversationErrors.RECOGNIZER_BUSY -> "8(RECOGNIZER_BUSY)"
            ConversationErrors.INSUFFICIENT_PERMISSIONS -> "9(INSUFFICIENT_PERMISSIONS)"
            ConversationErrors.READY_WATCHDOG -> "WATCHDOG"
            ConversationErrors.SEND_FAILED -> "SEND_FAILED"
            else -> "CODE($code)"
        }
    }
}
