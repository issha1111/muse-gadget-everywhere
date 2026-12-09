package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ConversationBadgeTest {

    @Test
    fun awaitingReplyMapsToThinkingRegardlessOfActivation() {
        assertEquals(
            ConversationBadge.THINKING,
            conversationBadgeFor(ConversationState.AWAITING_REPLY, activated = true),
        )
        assertEquals(
            ConversationBadge.THINKING,
            conversationBadgeFor(ConversationState.AWAITING_REPLY, activated = false),
        )
        assertNotEquals(
            conversationBadgeFor(ConversationState.SENDING, activated = true),
            conversationBadgeFor(ConversationState.AWAITING_REPLY, activated = true),
        )
    }

    @Test
    fun standbyAndListeningFollowWakeGateActivation() {
        assertEquals(
            ConversationBadge.STANDBY,
            conversationBadgeFor(ConversationState.STANDBY, activated = false),
        )
        assertEquals(
            ConversationBadge.LISTENING,
            conversationBadgeFor(ConversationState.STANDBY, activated = true),
        )
        assertEquals(
            ConversationBadge.STANDBY,
            conversationBadgeFor(ConversationState.LISTENING, activated = false),
        )
        assertEquals(
            ConversationBadge.LISTENING,
            conversationBadgeFor(ConversationState.LISTENING, activated = true),
        )
    }

    @Test
    fun mapsAllConversationStatesExhaustively() {
        val expectedWhenInactive = mapOf(
            ConversationState.OFF to ConversationBadge.HIDDEN,
            ConversationState.STANDBY to ConversationBadge.STANDBY,
            ConversationState.LISTENING to ConversationBadge.STANDBY,
            ConversationState.SENDING to ConversationBadge.SENDING,
            ConversationState.AWAITING_REPLY to ConversationBadge.THINKING,
            ConversationState.SPEAKING to ConversationBadge.SPEAKING,
            ConversationState.RECOVERING to ConversationBadge.RECOVERING,
            ConversationState.SUSPENDED to ConversationBadge.SUSPENDED,
        )
        val expectedWhenActive = mapOf(
            ConversationState.OFF to ConversationBadge.HIDDEN,
            ConversationState.STANDBY to ConversationBadge.LISTENING,
            ConversationState.LISTENING to ConversationBadge.LISTENING,
            ConversationState.SENDING to ConversationBadge.SENDING,
            ConversationState.AWAITING_REPLY to ConversationBadge.THINKING,
            ConversationState.SPEAKING to ConversationBadge.SPEAKING,
            ConversationState.RECOVERING to ConversationBadge.RECOVERING,
            ConversationState.SUSPENDED to ConversationBadge.SUSPENDED,
        )

        assertEquals(ConversationState.entries.size, expectedWhenInactive.size)
        assertEquals(ConversationState.entries.size, expectedWhenActive.size)

        for (state in ConversationState.entries) {
            assertEquals(
                "inactive mapping for $state",
                expectedWhenInactive[state],
                conversationBadgeFor(state, activated = false),
            )
            assertEquals(
                "active mapping for $state",
                expectedWhenActive[state],
                conversationBadgeFor(state, activated = true),
            )
        }
    }

    @Test
    fun badgeProgressionThroughTurnCoversStandbyListeningSendingThinkingSpeaking() {
        val machine = ConversationMachine()
        assertEquals(
            ConversationBadge.HIDDEN,
            conversationBadgeFor(machine.state, machine.currentSnapshot().activated),
        )

        // ToggleOn -> gated STANDBY -> gated LISTENING (both display STANDBY badge)
        machine.onEvent(
            ConversationEvent.ToggleOn(
                hasAudioPermission = true,
                isRecognitionAvailable = true,
                hasBridge = true,
            ),
            nowMs = 1_000L,
        )
        assertEquals(
            ConversationBadge.STANDBY,
            conversationBadgeFor(machine.state, machine.currentSnapshot().activated),
        )
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = 1_000L)
        assertEquals(
            ConversationBadge.STANDBY,
            conversationBadgeFor(machine.state, machine.currentSnapshot().activated),
        )

        // Wake word + utterance -> activated STANDBY -> flush -> SENDING -> queued -> THINKING -> TtsStart -> SPEAKING
        machine.onEvent(ConversationEvent.Results("よしださん今日の天気を教えて"), nowMs = 2_000L)
        assertEquals(
            ConversationBadge.LISTENING,
            conversationBadgeFor(machine.state, machine.currentSnapshot().activated),
        )
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.SEND_BUFFER), nowMs = 7_000L)
        assertEquals(
            ConversationBadge.SENDING,
            conversationBadgeFor(machine.state, machine.currentSnapshot().activated),
        )
        machine.onEvent(ConversationEvent.SendResult(ok = true, delivery = "queued"), nowMs = 7_100L)
        assertEquals(
            ConversationBadge.THINKING,
            conversationBadgeFor(machine.state, machine.currentSnapshot().activated),
        )
        machine.onEvent(ConversationEvent.TtsStart("u1", "晴れです"), nowMs = 9_000L)
        assertEquals(
            ConversationBadge.SPEAKING,
            conversationBadgeFor(machine.state, machine.currentSnapshot().activated),
        )
    }
}
