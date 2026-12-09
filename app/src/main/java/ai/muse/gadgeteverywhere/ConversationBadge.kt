package ai.muse.gadgeteverywhere

/**
 * Overlay badge kinds displayed on [AvatarActivity] for conversation mode states.
 */
enum class ConversationBadge {
    HIDDEN,
    STANDBY,
    LISTENING,
    SENDING,
    THINKING,
    SPEAKING,
    RECOVERING,
    SUSPENDED,
}

/**
 * Pure mapping from ([ConversationState], [activated]) to the overlay [ConversationBadge].
 *
 * Both [ConversationState.STANDBY] and [ConversationState.LISTENING] map to
 * [ConversationBadge.STANDBY] while gated (`activated == false`) and to
 * [ConversationBadge.LISTENING] once wake-activated (`activated == true`), keeping the
 * standby/listening overlay consistent across recognizer restart cycles.
 * [ConversationState.AWAITING_REPLY] maps to [ConversationBadge.THINKING] so the UI can
 * display "Thinking…" independently from the [ConversationBadge.SENDING] dot animation.
 */
fun conversationBadgeFor(state: ConversationState, activated: Boolean): ConversationBadge = when (state) {
    ConversationState.OFF -> ConversationBadge.HIDDEN
    ConversationState.STANDBY, ConversationState.LISTENING ->
        if (activated) ConversationBadge.LISTENING else ConversationBadge.STANDBY
    ConversationState.SENDING -> ConversationBadge.SENDING
    ConversationState.AWAITING_REPLY -> ConversationBadge.THINKING
    ConversationState.SPEAKING -> ConversationBadge.SPEAKING
    ConversationState.RECOVERING -> ConversationBadge.RECOVERING
    ConversationState.SUSPENDED -> ConversationBadge.SUSPENDED
}
