package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationMachineTest {

    private fun startToListening(machine: ConversationMachine, nowMs: Long = 1_000L) {
        val toggle = machine.onEvent(
            ConversationEvent.ToggleOn(
                hasAudioPermission = true,
                isRecognitionAvailable = true,
                hasBridge = true,
            ),
            nowMs = nowMs,
        )
        assertEquals(ConversationState.STANDBY, toggle.state)
        assertFalse(machine.currentSnapshot().activated)
        val start = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = nowMs)
        assertEquals(ConversationState.LISTENING, start.state)
        assertFalse(machine.currentSnapshot().activated)
    }

    private fun activateViaWakeWord(machine: ConversationMachine, nowMs: Long = 1_000L) {
        val wake = machine.onEvent(ConversationEvent.Results("よしだ"), nowMs = nowMs)
        assertEquals(ConversationState.STANDBY, wake.state)
        assertTrue(machine.currentSnapshot().activated)
        assertTrue(wake.effects.contains(ConversationEffect.SpeakConfirmation))
        val ttsStart = machine.onEvent(ConversationEvent.TtsStart("wake-confirm", "はい"), nowMs = nowMs + 10L)
        assertEquals(ConversationState.SPEAKING, ttsStart.state)
        val ttsDone = machine.onEvent(ConversationEvent.TtsDone("wake-confirm"), nowMs = nowMs + 20L)
        assertEquals(ConversationState.SPEAKING, ttsDone.state)
        val tail = machine.onEvent(
            ConversationEvent.TimerFired(ConversationTimer.TAIL_GUARD),
            nowMs = nowMs + 20L + machine.config.tailGuardMs,
        )
        assertEquals(ConversationState.STANDBY, tail.state)
        val listening = machine.onEvent(
            ConversationEvent.TimerFired(ConversationTimer.START),
            nowMs = nowMs + 20L + machine.config.tailGuardMs,
        )
        assertEquals(ConversationState.LISTENING, listening.state)
        assertTrue(machine.currentSnapshot().activated)
    }

    private fun startAndActivateToListening(machine: ConversationMachine, nowMs: Long = 1_000L) {
        startToListening(machine, nowMs = nowMs)
        activateViaWakeWord(machine, nowMs = nowMs)
    }

    // --- Row 1: OFF + ToggleOn ---

    @Test
    fun toggleOnFailsPreconditionsAndStaysOff() {
        val noPerm = ConversationMachine()
        val r1 = noPerm.onEvent(
            ConversationEvent.ToggleOn(hasAudioPermission = false, isRecognitionAvailable = true, hasBridge = true),
        )
        assertEquals(ConversationState.OFF, r1.state)
        assertEquals(
            listOf(ConversationEffect.ShowMessage(ConversationMessage.PERMISSION_REQUIRED)),
            r1.effects,
        )

        val noRecog = ConversationMachine()
        val r2 = noRecog.onEvent(
            ConversationEvent.ToggleOn(hasAudioPermission = true, isRecognitionAvailable = false, hasBridge = true),
        )
        assertEquals(ConversationState.OFF, r2.state)
        assertEquals(
            listOf(ConversationEffect.ShowMessage(ConversationMessage.RECOGNIZER_UNAVAILABLE)),
            r2.effects,
        )

        val noBridge = ConversationMachine()
        val r3 = noBridge.onEvent(
            ConversationEvent.ToggleOn(hasAudioPermission = true, isRecognitionAvailable = true, hasBridge = false),
        )
        assertEquals(ConversationState.OFF, r3.state)
        assertEquals(
            listOf(ConversationEffect.ShowMessage(ConversationMessage.SERVICE_NOT_READY)),
            r3.effects,
        )
    }

    @Test
    fun toggleOnSucceedsEntersStandbyAndSchedulesStartAndIdleTimeout() {
        val machine = ConversationMachine()
        val res = machine.onEvent(
            ConversationEvent.ToggleOn(hasAudioPermission = true, isRecognitionAvailable = true, hasBridge = true),
            nowMs = 1_000L,
        )
        assertEquals(ConversationState.STANDBY, res.state)
        assertFalse(machine.currentSnapshot().activated)
        assertEquals(120_000L, machine.config.idleTimeoutMs)
        assertTrue(res.effects.contains(ConversationEffect.SetAvatar(AvatarState.LISTENING)))
        assertTrue(res.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 0L)))
        assertTrue(
            res.effects.contains(
                ConversationEffect.Schedule(ConversationTimer.IDLE_TIMEOUT, machine.config.idleTimeoutMs),
            ),
        )
    }

    // --- Row 2: Any + ToggleOff / UserLeft / Destroyed ---

    @Test
    fun stopEventsFromAnyStateReturnToOffAndResetCounters() {
        val events = listOf(
            ConversationEvent.ToggleOff,
            ConversationEvent.UserLeft,
            ConversationEvent.Destroyed,
        )
        for (stopEvent in events) {
            val machine = ConversationMachine()
            startAndActivateToListening(machine)
            // Accumulate an error before stopping to verify reset.
            machine.onEvent(ConversationEvent.RecognizerError(ConversationErrors.CLIENT))
            assertEquals(ConversationState.RECOVERING, machine.state)
            assertEquals(1, machine.consecutiveErrors)
            assertTrue(machine.currentSnapshot().activated)

            val res = machine.onEvent(stopEvent)
            assertEquals(ConversationState.OFF, res.state)
            assertEquals(0, machine.consecutiveErrors)
            assertFalse(machine.currentSnapshot().activated)
            assertTrue(res.effects.contains(ConversationEffect.CancelRecognizer))
            assertTrue(res.effects.contains(ConversationEffect.CancelTimers))
            assertTrue(res.effects.contains(ConversationEffect.SetAvatar(AvatarState.IDLE)))
        }
    }

    // --- Row 3 & 4: STANDBY + Timer(START) -> LISTENING; ReadyForSpeech cancels watchdog ---

    @Test
    fun standbyStartEntersListeningAndReadyForSpeechCancelsWatchdog() {
        val machine = ConversationMachine()
        machine.onEvent(
            ConversationEvent.ToggleOn(hasAudioPermission = true, isRecognitionAvailable = true, hasBridge = true),
        )
        val listen = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START))
        assertEquals(ConversationState.LISTENING, listen.state)
        assertTrue(listen.effects.contains(ConversationEffect.StartRecognizer))
        assertTrue(
            listen.effects.contains(
                ConversationEffect.Schedule(ConversationTimer.READY_WATCHDOG, 5_000L),
            ),
        )

        val ready = machine.onEvent(ConversationEvent.ReadyForSpeech)
        assertEquals(ConversationState.LISTENING, ready.state)
        assertEquals(
            listOf(ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG)),
            ready.effects,
        )
    }

    // --- Row 5 & 6: LISTENING + Results (valid vs empty/filtered) ---

    @Test
    fun validResultsEnterSendingAndEmitSend() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine, nowMs = 1_000L)
        machine.onEvent(ConversationEvent.ReadyForSpeech, nowMs = 1_900L)

        val res = machine.onEvent(ConversationEvent.Results("  今日の天気を教えて  "), nowMs = 2_000L)
        assertEquals(ConversationState.SENDING, res.state)
        assertTrue(res.effects.contains(ConversationEffect.CancelRecognizer))
        assertTrue(res.effects.contains(ConversationEffect.SetAvatar(AvatarState.THINKING)))
        assertTrue(res.effects.contains(ConversationEffect.Send("今日の天気を教えて")))
        assertTrue(
            res.effects.contains(
                ConversationEffect.Schedule(ConversationTimer.IDLE_TIMEOUT, machine.config.idleTimeoutMs),
            ),
        )
    }

    @Test
    fun emptyOrTooShortResultsRestartQuietlyWithoutErrorCount() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine)

        for (ignored in listOf("", "   ", "あ", "あ。", "!", "a.")) {
            val res = machine.onEvent(ConversationEvent.Results(ignored))
            assertEquals(ConversationState.STANDBY, res.state)
            assertEquals(0, machine.consecutiveErrors)
            assertTrue(res.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 300L)))
            assertEquals(ConversationState.LISTENING, machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START)).state)
        }
    }

    // --- Row 7: Silence errors (6 SPEECH_TIMEOUT / 7 NO_MATCH) do not count ---

    @Test
    fun silenceLoopNeverIncrementsErrorCountOrStops() {
        val machine = ConversationMachine()
        startToListening(machine)

        repeat(20) { idx ->
            val code = if (idx % 2 == 0) ConversationErrors.SPEECH_TIMEOUT else ConversationErrors.NO_MATCH
            val res = machine.onEvent(ConversationEvent.RecognizerError(code), nowMs = idx * 1_000L)
            assertEquals(ConversationState.STANDBY, res.state)
            assertEquals(0, machine.consecutiveErrors)
            assertTrue(res.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 300L)))
            val back = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = idx * 1_000L + 300L)
            assertEquals(ConversationState.LISTENING, back.state)
        }
    }

    // --- Row 8 & §3.4: Error policies, backoff, watchdog, unrecoverable, 5-consecutive stop ---

    @Test
    fun networkErrorsUseExponentialBackoffAndStopOnFifthConsecutiveError() {
        val machine = ConversationMachine()
        startToListening(machine)

        val expectedDelays = listOf(1_000L, 2_000L, 4_000L, 8_000L)
        for ((index, expectedDelay) in expectedDelays.withIndex()) {
            val res = machine.onEvent(ConversationEvent.RecognizerError(ConversationErrors.NETWORK))
            assertEquals(ConversationState.RECOVERING, res.state)
            assertEquals(index + 1, machine.consecutiveErrors)
            assertTrue(res.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, expectedDelay)))
            assertTrue(res.effects.contains(ConversationEffect.SetAvatar(AvatarState.IDLE)))

            val restart = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START))
            assertEquals(ConversationState.LISTENING, restart.state)
            assertTrue(restart.effects.contains(ConversationEffect.StartRecognizer))
        }

        // 5th consecutive error -> automatic OFF with TOO_MANY_ERRORS
        val fifth = machine.onEvent(ConversationEvent.RecognizerError(ConversationErrors.NETWORK_TIMEOUT))
        assertEquals(ConversationState.OFF, fifth.state)
        assertEquals(0, machine.consecutiveErrors)
        assertTrue(fifth.effects.contains(ConversationEffect.CancelRecognizer))
        assertTrue(fifth.effects.contains(ConversationEffect.CancelTimers))
        assertTrue(
            fifth.effects.contains(
                ConversationEffect.ShowMessage(
                    ConversationMessage.TOO_MANY_ERRORS,
                    ConversationErrors.NETWORK_TIMEOUT,
                ),
            ),
        )
    }

    @Test
    fun networkBackoffCapsAt30SecondsWhenMaxErrorsAllowsMoreRetries() {
        val machine = ConversationMachine(ConversationMachine.Config(maxConsecutiveErrors = 10))
        startToListening(machine)

        val expectedDelays = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L)
        for (expectedDelay in expectedDelays) {
            val res = machine.onEvent(ConversationEvent.RecognizerError(ConversationErrors.SERVER))
            assertEquals(ConversationState.RECOVERING, res.state)
            assertTrue(res.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, expectedDelay)))
            machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START))
        }
    }

    @Test
    fun clientBusyAndReadyWatchdogUseSpecifiedDelays() {
        val machine = ConversationMachine()
        startToListening(machine)

        val clientErr = machine.onEvent(ConversationEvent.RecognizerError(ConversationErrors.CLIENT))
        assertEquals(ConversationState.RECOVERING, clientErr.state)
        assertTrue(clientErr.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 500L)))
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START))

        val busyErr = machine.onEvent(ConversationEvent.RecognizerError(ConversationErrors.RECOGNIZER_BUSY))
        assertEquals(ConversationState.RECOVERING, busyErr.state)
        assertTrue(busyErr.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 1_500L)))
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START))

        val watchdog = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.READY_WATCHDOG))
        assertEquals(ConversationState.RECOVERING, watchdog.state)
        assertEquals(ConversationErrors.READY_WATCHDOG, watchdog.recordedErrorCode)
        assertTrue(watchdog.effects.contains(ConversationEffect.CancelRecognizer))
        assertTrue(watchdog.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 2_000L)))
        assertEquals(3, machine.consecutiveErrors)
    }

    @Test
    fun unrecoverableErrorsStopImmediately() {
        for (code in listOf(ConversationErrors.AUDIO, ConversationErrors.INSUFFICIENT_PERMISSIONS)) {
            val machine = ConversationMachine()
            startToListening(machine)
            val res = machine.onEvent(ConversationEvent.RecognizerError(code))
            assertEquals(ConversationState.OFF, res.state)
            assertTrue(res.effects.contains(ConversationEffect.CancelRecognizer))
            assertTrue(res.effects.contains(ConversationEffect.CancelTimers))
            assertTrue(
                res.effects.contains(
                    ConversationEffect.ShowMessage(ConversationMessage.UNRECOVERABLE_ERROR, code),
                ),
            )
        }
    }

    @Test
    fun validResultResetsConsecutiveErrorCounter() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine)

        repeat(4) {
            machine.onEvent(ConversationEvent.RecognizerError(ConversationErrors.NETWORK))
            machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START))
        }
        assertEquals(4, machine.consecutiveErrors)

        val accepted = machine.onEvent(ConversationEvent.Results("こんにちは"))
        assertEquals(ConversationState.SENDING, accepted.state)
        assertEquals(0, machine.consecutiveErrors)
    }

    // --- Row 9, 10, 11: SENDING + SendResult ---

    @Test
    fun sendResultQueuedEntersAwaitingReplyWith45sTimeout() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine)
        machine.onEvent(ConversationEvent.Results("電気をつけて"))
        assertEquals(ConversationState.SENDING, machine.state)

        val res = machine.onEvent(ConversationEvent.SendResult(ok = true, delivery = "queued"))
        assertEquals(ConversationState.AWAITING_REPLY, res.state)
        assertEquals(0, machine.consecutiveErrors)
        assertEquals(
            listOf(ConversationEffect.Schedule(ConversationTimer.REPLY_TIMEOUT, 45_000L)),
            res.effects,
        )
    }

    @Test
    fun sendResultLocalTurnsConversationModeOff() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine)
        machine.onEvent(ConversationEvent.Results("音楽を流して"))

        val res = machine.onEvent(ConversationEvent.SendResult(ok = true, delivery = "local"))
        assertEquals(ConversationState.OFF, res.state)
        assertFalse(machine.currentSnapshot().activated)
        assertTrue(res.effects.contains(ConversationEffect.CancelRecognizer))
        assertTrue(res.effects.contains(ConversationEffect.CancelTimers))
        assertTrue(res.effects.contains(ConversationEffect.ShowMessage(ConversationMessage.FORWARDING_OFF)))
    }

    @Test
    fun sendResultFailureEntersRecoveringWithNetworkBackoff() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine)
        machine.onEvent(ConversationEvent.Results("テスト発話"))

        val res = machine.onEvent(ConversationEvent.SendResult(ok = false, delivery = null))
        assertEquals(ConversationState.RECOVERING, res.state)
        assertEquals(1, machine.consecutiveErrors)
        assertTrue(res.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 1_000L)))
        assertTrue(
            res.effects.contains(
                ConversationEffect.ShowMessage(ConversationMessage.SEND_FAILED, ConversationErrors.SEND_FAILED),
            ),
        )
    }

    // --- Row 12: TtsStart from AWAITING_REPLY / LISTENING / STANDBY / RECOVERING ---

    @Test
    fun ttsStartFromActiveStatesCancelsRecognizerAndEntersSpeaking() {
        // From AWAITING_REPLY
        val m1 = ConversationMachine()
        startAndActivateToListening(m1)
        m1.onEvent(ConversationEvent.Results("おはよう"))
        m1.onEvent(ConversationEvent.SendResult(ok = true, delivery = "queued"))
        val r1 = m1.onEvent(ConversationEvent.TtsStart("u1", "おはようございます"))
        assertEquals(ConversationState.SPEAKING, r1.state)
        assertTrue(r1.effects.contains(ConversationEffect.CancelRecognizer))
        assertTrue(r1.effects.contains(ConversationEffect.CancelTimer(ConversationTimer.REPLY_TIMEOUT)))
        assertTrue(r1.effects.contains(ConversationEffect.SetAvatar(AvatarState.SPEAKING)))
        assertTrue(r1.effects.contains(ConversationEffect.Schedule(ConversationTimer.SPEAKING_SAFETY, 120_000L)))

        // From LISTENING (spontaneous Muse speech)
        val m2 = ConversationMachine()
        startToListening(m2)
        val r2 = m2.onEvent(ConversationEvent.TtsStart("u2", "お知らせです"))
        assertEquals(ConversationState.SPEAKING, r2.state)
        assertTrue(r2.effects.contains(ConversationEffect.CancelRecognizer))

        // From STANDBY
        val m3 = ConversationMachine()
        m3.onEvent(ConversationEvent.ToggleOn(true, true, true))
        val r3 = m3.onEvent(ConversationEvent.TtsStart("u3", "こんにちは"))
        assertEquals(ConversationState.SPEAKING, r3.state)
        assertTrue(r3.effects.contains(ConversationEffect.CancelTimer(ConversationTimer.START)))

        // From RECOVERING
        val m4 = ConversationMachine()
        startToListening(m4)
        m4.onEvent(ConversationEvent.RecognizerError(ConversationErrors.NETWORK))
        assertEquals(ConversationState.RECOVERING, m4.state)
        val r4 = m4.onEvent(ConversationEvent.TtsStart("u4", "復帰中発話"))
        assertEquals(ConversationState.SPEAKING, r4.state)
        assertTrue(r4.effects.contains(ConversationEffect.CancelRecognizer))
    }

    // --- Row 13: AWAITING_REPLY + Timer(REPLY_TIMEOUT) ---

    @Test
    fun replyTimeoutShowsNoReplyAndResumesListening() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine)
        machine.onEvent(ConversationEvent.Results("返事あるかな"))
        machine.onEvent(ConversationEvent.SendResult(ok = true, delivery = "queued"))

        val res = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.REPLY_TIMEOUT))
        assertEquals(ConversationState.STANDBY, res.state)
        assertTrue(res.effects.contains(ConversationEffect.ShowMessage(ConversationMessage.NO_REPLY)))
        assertTrue(res.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 0L)))
    }

    // --- Row 14, 15, 16, 17: SPEAKING + TtsDone/Error/Stop, split TtsStart cancels tailGuard, tailGuard & speakingSafety ---

    @Test
    fun splitTtsResponseCancelsTailGuardAndResumesAfterFinalUtterance() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine, nowMs = 1_000L)
        machine.onEvent(ConversationEvent.Results("天気教えて"), nowMs = 2_000L)
        machine.onEvent(ConversationEvent.SendResult(ok = true, delivery = "queued"), nowMs = 2_100L)

        // First utterance
        machine.onEvent(ConversationEvent.TtsStart("u1", "今日の東京は晴れです。"), nowMs = 5_000L)
        val done1 = machine.onEvent(ConversationEvent.TtsDone("u1"), nowMs = 7_000L)
        assertEquals(ConversationState.SPEAKING, done1.state)
        assertTrue(machine.inTailGuard)
        assertEquals(listOf(ConversationEffect.Schedule(ConversationTimer.TAIL_GUARD, 800L)), done1.effects)

        // Second utterance arrives during tail guard -> cancels tailGuard
        val start2 = machine.onEvent(ConversationEvent.TtsStart("u2", "最高気温は22度です。"), nowMs = 7_400L)
        assertEquals(ConversationState.SPEAKING, start2.state)
        assertFalse(machine.inTailGuard)
        assertTrue(start2.effects.contains(ConversationEffect.CancelTimer(ConversationTimer.TAIL_GUARD)))
        assertTrue(start2.effects.contains(ConversationEffect.Schedule(ConversationTimer.SPEAKING_SAFETY, 120_000L)))

        // Stale tail guard fire should be ignored while second utterance is playing
        val staleTail = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.TAIL_GUARD), nowMs = 7_800L)
        assertEquals(ConversationState.SPEAKING, staleTail.state)
        assertTrue(staleTail.effects.isEmpty())

        // Second utterance finishes -> tail guard expires -> STANDBY
        val done2 = machine.onEvent(ConversationEvent.TtsDone("u2"), nowMs = 9_500L)
        assertTrue(done2.effects.contains(ConversationEffect.Schedule(ConversationTimer.TAIL_GUARD, 800L)))
        val tailExpired = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.TAIL_GUARD), nowMs = 10_300L)
        assertEquals(ConversationState.STANDBY, tailExpired.state)
        assertTrue(tailExpired.effects.contains(ConversationEffect.CancelTimer(ConversationTimer.SPEAKING_SAFETY)))
        assertTrue(tailExpired.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 0L)))
    }

    @Test
    fun ttsErrorAndTtsStopScheduleTailGuardAndIgnoreStaleFlushedUtterance() {
        val m1 = ConversationMachine()
        startToListening(m1)
        m1.onEvent(ConversationEvent.TtsStart("u1", "テスト"))
        val err = m1.onEvent(ConversationEvent.TtsError("u1"))
        assertEquals(ConversationState.SPEAKING, err.state)
        assertTrue(err.effects.contains(ConversationEffect.Schedule(ConversationTimer.TAIL_GUARD, 800L)))

        val m2 = ConversationMachine()
        startToListening(m2)
        m2.onEvent(ConversationEvent.TtsStart("u1", "最初"))
        m2.onEvent(ConversationEvent.TtsStart("u2", "割り込み"))
        // Stale onStop for u1 must not start tailGuard while u2 is speaking
        val staleStop = m2.onEvent(ConversationEvent.TtsStop("u1", interrupted = true))
        assertTrue(staleStop.effects.isEmpty())
        assertFalse(m2.inTailGuard)

        // Stop for active u2 schedules tailGuard
        val activeStop = m2.onEvent(ConversationEvent.TtsStop("u2", interrupted = true))
        assertTrue(activeStop.effects.contains(ConversationEffect.Schedule(ConversationTimer.TAIL_GUARD, 800L)))
        assertTrue(m2.inTailGuard)
    }

    @Test
    fun speakingSafetyTimerRecoversStuckSpeakingState() {
        val machine = ConversationMachine()
        startToListening(machine, nowMs = 1_000L)
        machine.onEvent(ConversationEvent.TtsStart("u1", "終わらない発話"), nowMs = 2_000L)

        val safety = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.SPEAKING_SAFETY), nowMs = 122_000L)
        assertEquals(ConversationState.STANDBY, safety.state)
        assertTrue(safety.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 0L)))
    }

    // --- Row 18 & 19: Covered -> SUSPENDED -> Uncovered -> STANDBY ---

    @Test
    fun coveredSuspendsAndUncoveredResumesAfter500ms() {
        val machine = ConversationMachine()
        startToListening(machine)

        val covered = machine.onEvent(ConversationEvent.Covered)
        assertEquals(ConversationState.SUSPENDED, covered.state)
        assertTrue(covered.effects.contains(ConversationEffect.CancelRecognizer))
        assertTrue(covered.effects.contains(ConversationEffect.CancelTimers))

        // Covered when OFF stays OFF
        val offMachine = ConversationMachine()
        assertEquals(ConversationState.OFF, offMachine.onEvent(ConversationEvent.Covered).state)

        val uncovered = machine.onEvent(ConversationEvent.Uncovered)
        assertEquals(ConversationState.STANDBY, uncovered.state)
        assertTrue(uncovered.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 500L)))
        assertTrue(
            uncovered.effects.contains(
                ConversationEffect.Schedule(ConversationTimer.IDLE_TIMEOUT, machine.config.idleTimeoutMs),
            ),
        )
    }

    // --- Row 20: IdleTimeout (active-mode deactivation only, never OFF) ---

    @Test
    fun idleTimeoutDeactivatesWithoutTurningOffAndIsNoOpWhenGated() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine, nowMs = 1_000L)
        assertTrue(machine.currentSnapshot().activated)

        val res = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.IDLE_TIMEOUT), nowMs = 122_000L)
        assertEquals(ConversationState.LISTENING, res.state)
        assertFalse(machine.currentSnapshot().activated)
        assertTrue(res.effects.isEmpty())

        // Subsequent plain utterance is gated again.
        val gated = machine.onEvent(ConversationEvent.Results("こんにちは"), nowMs = 123_000L)
        assertEquals(ConversationState.STANDBY, gated.state)
        assertFalse(machine.currentSnapshot().activated)
        assertTrue(gated.effects.none { it is ConversationEffect.Send })

        // Explicit IdleTimeout event during SENDING deactivates without disrupting in-flight work.
        val m2 = ConversationMachine()
        startAndActivateToListening(m2, nowMs = 1_000L)
        m2.onEvent(ConversationEvent.Results("天気を教えて"), nowMs = 2_000L)
        assertEquals(ConversationState.SENDING, m2.state)
        val res2 = m2.onEvent(ConversationEvent.IdleTimeout, nowMs = 122_000L)
        assertEquals(ConversationState.SENDING, res2.state)
        assertFalse(m2.currentSnapshot().activated)
        assertTrue(res2.effects.isEmpty())

        // Idle timeout while already gated is a no-op (for both TimerFired and IdleTimeout).
        val m3 = ConversationMachine()
        startToListening(m3, nowMs = 1_000L)
        assertFalse(m3.currentSnapshot().activated)
        val noop1 = m3.onEvent(ConversationEvent.TimerFired(ConversationTimer.IDLE_TIMEOUT), nowMs = 122_000L)
        assertEquals(ConversationState.LISTENING, noop1.state)
        assertFalse(m3.currentSnapshot().activated)
        assertTrue(noop1.effects.isEmpty())

        val noop2 = m3.onEvent(ConversationEvent.IdleTimeout, nowMs = 123_000L)
        assertEquals(ConversationState.LISTENING, noop2.state)
        assertFalse(m3.currentSnapshot().activated)
        assertTrue(noop2.effects.isEmpty())
    }

    // --- §3.5 Self-speech echo rejection ---

    @Test
    fun selfSpeechEchoIsRejectedWithinFiveSecondsAndAcceptedAfter() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine, nowMs = 1_000L)
        machine.onEvent(ConversationEvent.TtsStart("u1", "今日の東京は晴れです。"), nowMs = 2_000L)
        machine.onEvent(ConversationEvent.TtsDone("u1"), nowMs = 5_000L)
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.TAIL_GUARD), nowMs = 5_800L)
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = 5_800L)
        assertEquals(ConversationState.LISTENING, machine.state)

        // Substring echo 2 seconds after resume -> rejected quietly (STANDBY, 0 errors)
        val subEcho = machine.onEvent(ConversationEvent.Results("東京は晴れ"), nowMs = 7_800L)
        assertEquals(ConversationState.STANDBY, subEcho.state)
        assertEquals(0, machine.consecutiveErrors)
        assertTrue(subEcho.effects.contains(ConversationEffect.Schedule(ConversationTimer.START, 300L)))
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = 8_100L)

        // High-similarity echo (>= 0.8) 3 seconds after resume -> rejected quietly
        val simEcho = machine.onEvent(ConversationEvent.Results("今日の東京は晴です"), nowMs = 8_800L)
        assertEquals(ConversationState.STANDBY, simEcho.state)
        assertEquals(0, machine.consecutiveErrors)
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = 9_100L)

        // Different user utterance inside 5s window -> accepted!
        val distinct = machine.onEvent(ConversationEvent.Results("明日の予定を教えて"), nowMs = 9_500L)
        assertEquals(ConversationState.SENDING, distinct.state)
        assertTrue(distinct.effects.contains(ConversationEffect.Send("明日の予定を教えて")))

        // After 5s window expires, even identical text is accepted
        val m2 = ConversationMachine()
        startAndActivateToListening(m2, nowMs = 1_000L)
        m2.onEvent(ConversationEvent.TtsStart("u2", "今日の東京は晴れです"), nowMs = 2_000L)
        m2.onEvent(ConversationEvent.TtsDone("u2"), nowMs = 5_000L)
        m2.onEvent(ConversationEvent.TimerFired(ConversationTimer.TAIL_GUARD), nowMs = 5_800L)
        m2.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = 5_800L)

        val afterWindow = m2.onEvent(ConversationEvent.Results("今日の東京は晴れです"), nowMs = 11_000L)
        assertEquals(ConversationState.SENDING, afterWindow.state)
    }

    // --- Voice stop commands (return to gated STANDBY without sending to Muse) ---

    @Test
    fun stopCommandsReturnToGatedStandbyWithoutSendEffect() {
        val matchingInputs = listOf(
            "停止",
            "とめて",
            "ストップ",
            "終了",
            "停止。",
            " とめて！",
            "ストップ？",
            "  終了。 ",
            "ｽﾄｯﾌﾟ",
        )
        for (input in matchingInputs) {
            assertTrue("Expected stop command match for '$input'", ConversationMachine.isStopCommand(input))

            val machine = ConversationMachine()
            startAndActivateToListening(machine, nowMs = 1_000L)
            // Accumulate a transient error first to confirm counters are reset on return to standby.
            machine.onEvent(ConversationEvent.RecognizerError(ConversationErrors.CLIENT), nowMs = 2_000L)
            machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = 2_500L)
            assertEquals(ConversationState.LISTENING, machine.state)
            assertEquals(1, machine.consecutiveErrors)
            assertTrue(machine.currentSnapshot().activated)

            val res = machine.onEvent(ConversationEvent.Results(input), nowMs = 3_000L)
            assertEquals("Expected STANDBY for '$input'", ConversationState.STANDBY, res.state)
            assertFalse("Expected deactivated after '$input'", machine.currentSnapshot().activated)
            assertEquals(0, machine.consecutiveErrors)
            assertEquals(0, machine.currentSnapshot().networkErrorStreak)
            assertTrue(res.effects.contains(ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG)))
            assertTrue(res.effects.contains(ConversationEffect.CancelRecognizer))
            assertTrue(res.effects.contains(ConversationEffect.CancelTimer(ConversationTimer.IDLE_TIMEOUT)))
            assertTrue(res.effects.contains(ConversationEffect.SetAvatar(AvatarState.LISTENING)))
            assertTrue(res.effects.contains(ConversationEffect.ShowMessage(ConversationMessage.STOPPED_BY_VOICE)))
            assertTrue(
                res.effects.contains(
                    ConversationEffect.Schedule(ConversationTimer.START, machine.config.silenceRestartDelayMs),
                ),
            )
            assertTrue(
                "Stop command '$input' must never emit Send",
                res.effects.none { it is ConversationEffect.Send },
            )

            // Following plain utterance after restarting listening must be gated again.
            val relisten = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = 3_300L)
            assertEquals(ConversationState.LISTENING, relisten.state)
            val followUp = machine.onEvent(ConversationEvent.Results("明日の天気は"), nowMs = 3_800L)
            assertEquals(ConversationState.STANDBY, followUp.state)
            assertFalse(machine.currentSnapshot().activated)
            assertTrue(followUp.effects.none { it is ConversationEffect.Send })
        }
    }

    @Test
    fun partialStopCommandPhrasesAreNotStoppedAndFollowNormalSendPath() {
        val nonMatchingInputs = listOf(
            "停止して",
            "音楽を停止",
            "音楽を停止して",
            "終了します",
        )
        for (input in nonMatchingInputs) {
            assertFalse("Expected non-match for '$input'", ConversationMachine.isStopCommand(input))

            val machine = ConversationMachine()
            startAndActivateToListening(machine, nowMs = 1_000L)
            val res = machine.onEvent(ConversationEvent.Results(input), nowMs = 2_000L)
            assertEquals("Expected SENDING for '$input'", ConversationState.SENDING, res.state)
            assertTrue(res.effects.contains(ConversationEffect.CancelRecognizer))
            assertTrue(res.effects.contains(ConversationEffect.SetAvatar(AvatarState.THINKING)))
            assertTrue(res.effects.contains(ConversationEffect.Send(input)))
            assertTrue(
                "Partial phrase '$input' must not show STOPPED_BY_VOICE",
                res.effects.none { it == ConversationEffect.ShowMessage(ConversationMessage.STOPPED_BY_VOICE) },
            )
        }
    }

    @Test
    fun stopCommandIsCheckedBeforeEchoFilter() {
        val machine = ConversationMachine()
        startAndActivateToListening(machine, nowMs = 1_000L)
        machine.onEvent(ConversationEvent.TtsStart("u1", "停止と言ってください。"), nowMs = 2_000L)
        machine.onEvent(ConversationEvent.TtsDone("u1"), nowMs = 4_000L)
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.TAIL_GUARD), nowMs = 4_800L)
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = 4_800L)
        assertEquals(ConversationState.LISTENING, machine.state)

        // Even within the 5-second post-TTS echo window, an exact stop command returns to gated standby.
        val res = machine.onEvent(ConversationEvent.Results("停止。"), nowMs = 5_500L)
        assertEquals(ConversationState.STANDBY, res.state)
        assertFalse(machine.currentSnapshot().activated)
        assertTrue(res.effects.contains(ConversationEffect.ShowMessage(ConversationMessage.STOPPED_BY_VOICE)))
        assertTrue(res.effects.none { it is ConversationEffect.Send })
    }

    // --- Wake-word standby gate (「よしだ」) ---

    @Test
    fun matchWakeWordMatchesAllPrefixFormsExtractsRemainderAndRejectsNonMatches() {
        val allPrefixes = listOf(
            "おいよしだちゃーん",
            "おいよしだちゃん",
            "おいよしださん",
            "おいよしだ",
            "よしだちゃーん",
            "よしだちゃん",
            "よしださん",
            "よしだ",
            "よしちゃん",
            "よしさん",
        )
        for (prefix in allPrefixes) {
            val match = ConversationMachine.matchWakeWord(listOf(prefix))
            assertNotNull("Expected wake match for '$prefix'", match)
            assertEquals("Expected empty remainder for '$prefix'", "", match!!.remainder)
        }

        // Longest prefix wins before shorter roots.
        val longest = ConversationMachine.matchWakeWord(listOf("おいよしだちゃーんおはよう"))
        assertNotNull(longest)
        assertEquals("おはよう", longest!!.remainder)

        // Remainder extraction preserves raw text and normalizes cleanly.
        val kanjiRemainder = ConversationMachine.matchWakeWord(listOf("よしださん、明日の天気は"))
        assertNotNull(kanjiRemainder)
        assertEquals("、明日の天気は", kanjiRemainder!!.remainder)
        assertEquals("明日の天気は", ConversationMachine.normalizeText(kanjiRemainder.remainder))

        val hiraganaRemainder = ConversationMachine.matchWakeWord(listOf("よしださん、あしたのてんきは"))
        assertNotNull(hiraganaRemainder)
        assertEquals("、あしたのてんきは", hiraganaRemainder!!.remainder)
        assertEquals("あしたのてんきは", ConversationMachine.normalizeText(hiraganaRemainder.remainder))

        val spacedRemainder = ConversationMachine.matchWakeWord(listOf("おい、よしださん 明日の天気は"))
        assertNotNull(spacedRemainder)
        assertEquals("明日の天気は", spacedRemainder!!.remainder)

        // Non-matches: bare よし/吉, prefix-like non-form, mid-utterance, empty/blank, invalid おい/オイ combos.
        assertNull(ConversationMachine.matchWakeWord(listOf("よし")))
        assertNull(ConversationMachine.matchWakeWord(listOf("よしいくか")))
        assertNull(ConversationMachine.matchWakeWord(listOf("あしたはよしださんに会う")))
        assertNull(ConversationMachine.matchWakeWord(emptyList()))
        assertNull(ConversationMachine.matchWakeWord(listOf("", "   ")))
        assertNull(ConversationMachine.matchWakeWord(listOf("おいよしちゃん")))
    }

    @Test
    fun matchWakeWordMatchesKanjiAndKatakanaVariationsAndExtractsRemainder() {
        val kanjiPrefixes = listOf(
            "吉田",
            "吉田さん",
            "吉田ちゃん",
            "吉田ちゃーん",
            "おい吉田",
            "おい吉田さん",
            "おい吉田ちゃん",
            "おい吉田ちゃーん",
            "オイ吉田",
            "オイ吉田さん",
            "オイ吉田ちゃん",
            "オイ吉田ちゃーん",
            "吉さん",
            "吉ちゃん",
        )
        for (prefix in kanjiPrefixes) {
            val match = ConversationMachine.matchWakeWord(listOf(prefix))
            assertNotNull("Expected kanji wake match for '$prefix'", match)
            assertEquals("Expected empty remainder for '$prefix'", "", match!!.remainder)
        }

        val katakanaPrefixes = listOf(
            "ヨシダ",
            "ヨシダさん",
            "ヨシダちゃん",
            "ヨシダちゃーん",
            "おいヨシダ",
            "おいヨシダさん",
            "おいヨシダちゃん",
            "おいヨシダちゃーん",
            "オイヨシダ",
            "オイヨシダさん",
            "オイヨシダちゃん",
            "オイヨシダちゃーん",
            "オイよしだ",
            "オイよしださん",
            "オイよしだちゃん",
            "オイよしだちゃーん",
        )
        for (prefix in katakanaPrefixes) {
            val match = ConversationMachine.matchWakeWord(listOf(prefix))
            assertNotNull("Expected katakana wake match for '$prefix'", match)
            assertEquals("Expected empty remainder for '$prefix'", "", match!!.remainder)
        }

        // Remainder extraction slices by the matched orthography's actual prefix length (not hiragana length).
        assertEquals("明日の天気は", ConversationMachine.matchWakeWord(listOf("吉田さん明日の天気は"))?.remainder)
        assertEquals("明日の天気は", ConversationMachine.matchWakeWord(listOf("吉田明日の天気は"))?.remainder)
        assertEquals("明日の天気は", ConversationMachine.matchWakeWord(listOf("おい吉田さん明日の天気は"))?.remainder)
        assertEquals("明日の天気は", ConversationMachine.matchWakeWord(listOf("おい、吉田さん 明日の天気は"))?.remainder)
        assertEquals("明日の天気は", ConversationMachine.matchWakeWord(listOf("オイ吉田ちゃーん明日の天気は"))?.remainder)
        assertEquals("明日の天気は", ConversationMachine.matchWakeWord(listOf("吉さん明日の天気は"))?.remainder)
        assertEquals("明日の天気は", ConversationMachine.matchWakeWord(listOf("吉ちゃん明日の天気は"))?.remainder)
        assertEquals("明日の天気は", ConversationMachine.matchWakeWord(listOf("ヨシダさん明日の天気は"))?.remainder)
        assertEquals("明日の天気は", ConversationMachine.matchWakeWord(listOf("ﾖｼﾀﾞさん明日の天気は"))?.remainder)

        val punctuatedKanji = ConversationMachine.matchWakeWord(listOf("吉田さん、明日の天気は"))
        assertNotNull(punctuatedKanji)
        assertEquals("、明日の天気は", punctuatedKanji!!.remainder)
        assertEquals("明日の天気は", ConversationMachine.normalizeText(punctuatedKanji.remainder))

        // Non-matches: bare 吉, unsupported suffix 吉くん, mid-utterance kanji/katakana, callout + short stem.
        assertNull(ConversationMachine.matchWakeWord(listOf("吉")))
        assertNull(ConversationMachine.matchWakeWord(listOf("吉くん")))
        assertNull(ConversationMachine.matchWakeWord(listOf("今日は吉田さんに会う")))
        assertNull(ConversationMachine.matchWakeWord(listOf("今日はヨシダさんに会う")))
        assertNull(ConversationMachine.matchWakeWord(listOf("おい吉さん")))
        assertNull(ConversationMachine.matchWakeWord(listOf("オイ吉ちゃん")))
    }

    @Test
    fun kanjiWakeWordsActivateAndRejectNonWakeKanjiInGatedStandby() {
        for (wakeOnly in listOf("吉田さん", "吉田", "おい吉田さん", "吉さん", "吉ちゃん", "ヨシダさん")) {
            val machine = ConversationMachine()
            startToListening(machine, nowMs = 1_000L)
            val res = machine.onEvent(ConversationEvent.Results(wakeOnly), nowMs = 2_000L)
            assertEquals("Expected STANDBY for '$wakeOnly'", ConversationState.STANDBY, res.state)
            assertTrue("Expected activated for '$wakeOnly'", machine.currentSnapshot().activated)
            assertTrue("Expected SpeakConfirmation for '$wakeOnly'", res.effects.contains(ConversationEffect.SpeakConfirmation))
            assertTrue("Expected no Send for '$wakeOnly'", res.effects.none { it is ConversationEffect.Send })
        }

        // Kanji wake + content activates immediately and sends the exact remainder.
        val withContent = ConversationMachine()
        startToListening(withContent, nowMs = 1_000L)
        val sent = withContent.onEvent(ConversationEvent.Results("吉田さん明日の天気は"), nowMs = 2_000L)
        assertEquals(ConversationState.SENDING, sent.state)
        assertTrue(withContent.currentSnapshot().activated)
        assertTrue(sent.effects.contains(ConversationEffect.Send("明日の天気は")))
        assertTrue(sent.effects.none { it == ConversationEffect.SpeakConfirmation })

        // Non-wake kanji phrases stay gated with quiet restart.
        for (ignored in listOf("吉", "吉くん", "今日は吉田さんに会う")) {
            val machine = ConversationMachine()
            startToListening(machine, nowMs = 1_000L)
            val res = machine.onEvent(ConversationEvent.Results(ignored), nowMs = 2_000L)
            assertEquals("Expected STANDBY for '$ignored'", ConversationState.STANDBY, res.state)
            assertFalse("Expected gated for '$ignored'", machine.currentSnapshot().activated)
            assertTrue("Expected no Send for '$ignored'", res.effects.none { it is ConversationEffect.Send })
            assertTrue("Expected no SpeakConfirmation for '$ignored'", res.effects.none { it == ConversationEffect.SpeakConfirmation })
        }
    }

    @Test
    fun gatedStandbyIgnoresPlainAndStopResultsWithQuietRestart() {
        val machine = ConversationMachine()
        startToListening(machine, nowMs = 1_000L)

        val plain = machine.onEvent(ConversationEvent.Results("明日の天気を教えて"), nowMs = 2_000L)
        assertEquals(ConversationState.STANDBY, plain.state)
        assertFalse(machine.currentSnapshot().activated)
        assertEquals(0, machine.consecutiveErrors)
        assertTrue(plain.effects.contains(ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG)))
        assertTrue(plain.effects.contains(ConversationEffect.CancelRecognizer))
        assertTrue(
            plain.effects.contains(
                ConversationEffect.Schedule(ConversationTimer.START, machine.config.silenceRestartDelayMs),
            ),
        )
        assertTrue(plain.effects.none { it is ConversationEffect.Send })
        assertTrue(plain.effects.none { it == ConversationEffect.SpeakConfirmation })

        // Stop words have no effect while gated.
        machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = 2_300L)
        val gatedStop = machine.onEvent(ConversationEvent.Results("停止"), nowMs = 2_800L)
        assertEquals(ConversationState.STANDBY, gatedStop.state)
        assertFalse(machine.currentSnapshot().activated)
        assertTrue(gatedStop.effects.none { it is ConversationEffect.ShowMessage })
        assertTrue(gatedStop.effects.none { it is ConversationEffect.Send })
    }

    @Test
    fun wakeOnlyActivatesWithSpeakConfirmationAndFallbackTimer() {
        val machine = ConversationMachine()
        startToListening(machine, nowMs = 1_000L)

        val wake = machine.onEvent(ConversationEvent.Results("よしだ"), nowMs = 2_000L)
        assertEquals(ConversationState.STANDBY, wake.state)
        assertTrue(machine.currentSnapshot().activated)
        assertEquals(3_000L, machine.config.wakeConfirmFallbackMs)
        assertTrue(wake.effects.contains(ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG)))
        assertTrue(wake.effects.contains(ConversationEffect.CancelRecognizer))
        assertTrue(wake.effects.contains(ConversationEffect.SetAvatar(AvatarState.LISTENING)))
        assertTrue(wake.effects.contains(ConversationEffect.SpeakConfirmation))
        assertTrue(
            wake.effects.contains(
                ConversationEffect.Schedule(ConversationTimer.START, machine.config.wakeConfirmFallbackMs),
            ),
        )
        assertTrue(
            wake.effects.contains(
                ConversationEffect.Schedule(ConversationTimer.IDLE_TIMEOUT, machine.config.idleTimeoutMs),
            ),
        )
        assertTrue(wake.effects.none { it is ConversationEffect.Send })

        // Fallback timer restarts listening in active mode even if TTS never starts.
        val fallback = machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START), nowMs = 5_000L)
        assertEquals(ConversationState.LISTENING, fallback.state)
        assertTrue(machine.currentSnapshot().activated)

        // Wake word with punctuation/too-short remainder also activates only without Send.
        val m2 = ConversationMachine()
        startToListening(m2, nowMs = 1_000L)
        val shortRem = m2.onEvent(ConversationEvent.Results("よしださん、あ"), nowMs = 2_000L)
        assertEquals(ConversationState.STANDBY, shortRem.state)
        assertTrue(m2.currentSnapshot().activated)
        assertTrue(shortRem.effects.contains(ConversationEffect.SpeakConfirmation))
        assertTrue(shortRem.effects.none { it is ConversationEffect.Send })
    }

    @Test
    fun wakeWordWithContentActivatesAndSendsRemainderImmediately() {
        val machine = ConversationMachine()
        startToListening(machine, nowMs = 1_000L)

        val res = machine.onEvent(ConversationEvent.Results("よしださん明日の天気は"), nowMs = 2_000L)
        assertEquals(ConversationState.SENDING, res.state)
        assertTrue(machine.currentSnapshot().activated)
        assertEquals(0, machine.consecutiveErrors)
        assertTrue(res.effects.contains(ConversationEffect.CancelTimer(ConversationTimer.READY_WATCHDOG)))
        assertTrue(res.effects.contains(ConversationEffect.CancelRecognizer))
        assertTrue(res.effects.contains(ConversationEffect.SetAvatar(AvatarState.THINKING)))
        assertTrue(
            res.effects.contains(
                ConversationEffect.Schedule(ConversationTimer.IDLE_TIMEOUT, machine.config.idleTimeoutMs),
            ),
        )
        assertTrue(res.effects.contains(ConversationEffect.Send("明日の天気は")))
        assertTrue(res.effects.none { it == ConversationEffect.SpeakConfirmation })
    }

    @Test
    fun wakeWordMatchOnSecondCandidateActivates() {
        // Confirm 1st candidates do not match so these genuinely exercise 2nd-candidate fallback.
        assertNull(ConversationMachine.matchWakeWord(listOf("よした")))
        assertNull(ConversationMachine.matchWakeWord(listOf("よしたさん明日の天気は")))

        // Wake-only match on 2nd candidate.
        val m1 = ConversationMachine()
        startToListening(m1, nowMs = 1_000L)
        val r1 = m1.onEvent(ConversationEvent.Results(listOf("よした", "よしだ")), nowMs = 2_000L)
        assertEquals(ConversationState.STANDBY, r1.state)
        assertTrue(m1.currentSnapshot().activated)
        assertTrue(r1.effects.contains(ConversationEffect.SpeakConfirmation))
        assertTrue(r1.effects.none { it is ConversationEffect.Send })

        // Wake + content match on 2nd candidate (kanji form).
        val m2 = ConversationMachine()
        startToListening(m2, nowMs = 1_000L)
        val r2 = m2.onEvent(
            ConversationEvent.Results(listOf("よしたさん明日の天気は", "吉田さん明日の天気は")),
            nowMs = 2_000L,
        )
        assertEquals(ConversationState.SENDING, r2.state)
        assertTrue(m2.currentSnapshot().activated)
        assertTrue(r2.effects.contains(ConversationEffect.Send("明日の天気は")))
    }

    // --- Automatic offline speech recognition fallback ---

    @Test
    fun preferOfflineRecognitionDecisionRequiresActiveValidatedInternet() {
        // Online ONLY when active network has both INTERNET and VALIDATED capabilities.
        assertFalse(
            ConversationMachine.shouldPreferOfflineRecognition(
                hasActiveNetwork = true,
                hasInternetCapability = true,
                hasValidatedCapability = true,
            ),
        )

        // All other combinations must prefer offline recognition.
        val offlineCases = listOf(
            Triple(true, true, false),
            Triple(true, false, true),
            Triple(true, false, false),
            Triple(false, true, true),
            Triple(false, true, false),
            Triple(false, false, true),
            Triple(false, false, false),
        )
        for ((active, internet, validated) in offlineCases) {
            assertTrue(
                "Expected preferOffline=true for active=$active, internet=$internet, validated=$validated",
                ConversationMachine.shouldPreferOfflineRecognition(
                    hasActiveNetwork = active,
                    hasInternetCapability = internet,
                    hasValidatedCapability = validated,
                ),
            )
        }
    }

    @Test
    fun offlineErrorShutdownMapsRecognizerErrorsToOfflineUnavailable() {
        // 5 consecutive recognizer errors (including offline/language errors and watchdog) -> OFF.
        val errorSequences = listOf(
            listOf(
                ConversationErrors.NETWORK,
                ConversationErrors.NETWORK,
                ConversationErrors.NETWORK,
                ConversationErrors.NETWORK,
                ConversationErrors.NETWORK,
            ),
            listOf(
                ConversationErrors.CLIENT,
                ConversationErrors.CLIENT,
                ConversationErrors.CLIENT,
                ConversationErrors.CLIENT,
                13, // SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE (API 31+)
            ),
        )
        for (sequence in errorSequences) {
            val machine = ConversationMachine()
            startToListening(machine)
            lateinit var lastStep: ConversationMachine.StepResult
            for ((idx, code) in sequence.withIndex()) {
                lastStep = machine.onEvent(ConversationEvent.RecognizerError(code))
                if (idx < sequence.lastIndex) {
                    assertEquals(ConversationState.RECOVERING, lastStep.state)
                    machine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START))
                }
            }
            assertEquals(ConversationState.OFF, lastStep.state)
            val msgEffect = lastStep.effects.filterIsInstance<ConversationEffect.ShowMessage>().single()
            assertEquals(ConversationMessage.TOO_MANY_ERRORS, msgEffect.message)
            assertEquals(
                ConversationMessage.OFFLINE_UNAVAILABLE,
                ConversationMachine.resolveShutdownMessage(
                    message = msgEffect.message,
                    errorCode = msgEffect.errorCode,
                    nextState = lastStep.state,
                    preferOffline = true,
                ),
            )
            assertEquals(
                ConversationMessage.TOO_MANY_ERRORS,
                ConversationMachine.resolveShutdownMessage(
                    message = msgEffect.message,
                    errorCode = msgEffect.errorCode,
                    nextState = lastStep.state,
                    preferOffline = false,
                ),
            )
        }

        // 5th consecutive error via READY_WATCHDOG in offline mode -> OFFLINE_UNAVAILABLE.
        val watchdogMachine = ConversationMachine()
        startToListening(watchdogMachine)
        repeat(4) {
            watchdogMachine.onEvent(ConversationEvent.TimerFired(ConversationTimer.READY_WATCHDOG))
            watchdogMachine.onEvent(ConversationEvent.TimerFired(ConversationTimer.START))
        }
        val watchdogStop = watchdogMachine.onEvent(ConversationEvent.TimerFired(ConversationTimer.READY_WATCHDOG))
        assertEquals(ConversationState.OFF, watchdogStop.state)
        val watchdogMsg = watchdogStop.effects.filterIsInstance<ConversationEffect.ShowMessage>().single()
        assertEquals(
            ConversationMessage.OFFLINE_UNAVAILABLE,
            ConversationMachine.resolveShutdownMessage(
                message = watchdogMsg.message,
                errorCode = watchdogMsg.errorCode,
                nextState = watchdogStop.state,
                preferOffline = true,
            ),
        )

        // Immediate unrecoverable AUDIO error in offline mode -> OFFLINE_UNAVAILABLE; online keeps UNRECOVERABLE_ERROR.
        val audioMachine = ConversationMachine()
        startToListening(audioMachine)
        val audioStop = audioMachine.onEvent(ConversationEvent.RecognizerError(ConversationErrors.AUDIO))
        assertEquals(ConversationState.OFF, audioStop.state)
        val audioMsg = audioStop.effects.filterIsInstance<ConversationEffect.ShowMessage>().single()
        assertEquals(
            ConversationMessage.OFFLINE_UNAVAILABLE,
            ConversationMachine.resolveShutdownMessage(
                message = audioMsg.message,
                errorCode = audioMsg.errorCode,
                nextState = audioStop.state,
                preferOffline = true,
            ),
        )
        assertEquals(
            ConversationMessage.UNRECOVERABLE_ERROR,
            ConversationMachine.resolveShutdownMessage(
                message = audioMsg.message,
                errorCode = audioMsg.errorCode,
                nextState = audioStop.state,
                preferOffline = false,
            ),
        )
    }

    @Test
    fun offlineShutdownMessageLeavesNonRecognizerErrorsAndNonOffStatesUnchanged() {
        // Permission error stays UNRECOVERABLE_ERROR even in offline mode.
        assertEquals(
            ConversationMessage.UNRECOVERABLE_ERROR,
            ConversationMachine.resolveShutdownMessage(
                message = ConversationMessage.UNRECOVERABLE_ERROR,
                errorCode = ConversationErrors.INSUFFICIENT_PERMISSIONS,
                nextState = ConversationState.OFF,
                preferOffline = true,
            ),
        )

        // Local send failure stays TOO_MANY_ERRORS even in offline mode.
        assertEquals(
            ConversationMessage.TOO_MANY_ERRORS,
            ConversationMachine.resolveShutdownMessage(
                message = ConversationMessage.TOO_MANY_ERRORS,
                errorCode = ConversationErrors.SEND_FAILED,
                nextState = ConversationState.OFF,
                preferOffline = true,
            ),
        )

        // Non-error OFF shutdowns and precondition messages stay unchanged.
        val unchangedMessages = listOf(
            ConversationMessage.STOPPED_BY_VOICE,
            ConversationMessage.IDLE_TIMEOUT,
            ConversationMessage.FORWARDING_OFF,
            ConversationMessage.PERMISSION_REQUIRED,
            ConversationMessage.RECOGNIZER_UNAVAILABLE,
            ConversationMessage.SERVICE_NOT_READY,
        )
        for (msg in unchangedMessages) {
            assertEquals(
                msg,
                ConversationMachine.resolveShutdownMessage(
                    message = msg,
                    errorCode = null,
                    nextState = ConversationState.OFF,
                    preferOffline = true,
                ),
            )
        }

        // Non-OFF transitions never rewrite messages.
        assertEquals(
            ConversationMessage.SEND_FAILED,
            ConversationMachine.resolveShutdownMessage(
                message = ConversationMessage.SEND_FAILED,
                errorCode = ConversationErrors.SEND_FAILED,
                nextState = ConversationState.RECOVERING,
                preferOffline = true,
            ),
        )
        assertEquals(
            ConversationMessage.NO_REPLY,
            ConversationMachine.resolveShutdownMessage(
                message = ConversationMessage.NO_REPLY,
                errorCode = null,
                nextState = ConversationState.STANDBY,
                preferOffline = true,
            ),
        )
    }
}
