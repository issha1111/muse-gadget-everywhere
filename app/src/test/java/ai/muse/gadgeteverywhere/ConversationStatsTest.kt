package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationStatsTest {

    @Test
    fun tracksTransitionsErrorsRestartsAndUptimeAcrossSessions() {
        val stats = ConversationStats()

        stats.recordTransition(1_000L, ConversationState.OFF, ConversationState.STANDBY, "ToggleOn")
        stats.recordTransition(1_000L, ConversationState.STANDBY, ConversationState.LISTENING, "Timer(START)")
        stats.recordRestart(1_000L)
        stats.recordError(2_500L, ConversationErrors.NETWORK, "RecognizerError")
        stats.recordTransition(2_500L, ConversationState.LISTENING, ConversationState.RECOVERING, "RecognizerError")
        stats.recordTransition(6_000L, ConversationState.RECOVERING, ConversationState.OFF, "ToggleOff")

        val snap1 = stats.snapshot(nowMs = 10_000L)
        assertEquals(ConversationState.OFF, snap1.currentState)
        assertEquals(1, snap1.sessionsStarted)
        assertEquals(5_000L, snap1.activeUptimeMs)
        assertEquals(0L, snap1.currentSessionUptimeMs)
        assertEquals(4L, snap1.totalTransitions)
        assertEquals(1L, snap1.totalRestarts)
        assertEquals(1L, snap1.totalErrors)
        assertEquals(mapOf(ConversationErrors.NETWORK to 1), snap1.errorCounts)

        // Second session active for 3 seconds
        stats.recordTransition(20_000L, ConversationState.OFF, ConversationState.STANDBY, "ToggleOn")
        val snap2 = stats.snapshot(nowMs = 23_000L)
        assertEquals(2, snap2.sessionsStarted)
        assertEquals(8_000L, snap2.activeUptimeMs)
        assertEquals(3_000L, snap2.currentSessionUptimeMs)
    }

    @Test
    fun ringBufferCapsAt500EntriesAndDropsOldest() {
        val stats = ConversationStats()
        for (i in 0 until 650) {
            stats.recordRestart(i.toLong() * 100L)
        }

        val snap = stats.snapshot(nowMs = 70_000L)
        assertEquals(650L, snap.totalRestarts)
        assertEquals(ConversationStats.MAX_ENTRIES, snap.bufferedEntries.size)
        assertEquals(150L * 100L, snap.bufferedEntries.first().timestampMs)
        assertEquals(649L * 100L, snap.bufferedEntries.last().timestampMs)
    }

    @Test
    fun formatSummaryContainsDiagnosticsAndNoTranscriptField() {
        val stats = ConversationStats()
        stats.recordTransition(1_000L, ConversationState.OFF, ConversationState.STANDBY, "ToggleOn")
        stats.recordRestart(1_100L)
        stats.recordError(2_000L, ConversationErrors.RECOGNIZER_BUSY, "RecognizerError")

        val text = stats.formatSummary(nowMs = 66_000L)
        assertTrue(text.contains("State: STANDBY"))
        assertTrue(text.contains("Active uptime: 00:01:05"))
        assertTrue(text.contains("Recognizer starts: 1"))
        assertTrue(text.contains("8(RECOGNIZER_BUSY): 1"))
        assertTrue(text.contains("Ring buffer: 3/500"))
        assertFalse(text.contains("transcript", ignoreCase = true))
    }

    @Test
    fun resetClearsCountersAndBuffer() {
        val stats = ConversationStats()
        stats.recordTransition(1_000L, ConversationState.OFF, ConversationState.STANDBY, "ToggleOn")
        stats.recordRestart(1_000L)
        stats.recordError(2_000L, ConversationErrors.CLIENT)
        stats.reset()

        val snap = stats.snapshot(nowMs = 5_000L)
        assertEquals(0L, snap.totalTransitions)
        assertEquals(0L, snap.totalRestarts)
        assertEquals(0L, snap.totalErrors)
        assertEquals(0L, snap.activeUptimeMs)
        assertTrue(snap.errorCounts.isEmpty())
        assertTrue(snap.bufferedEntries.isEmpty())
    }
}
