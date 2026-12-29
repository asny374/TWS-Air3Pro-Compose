package com.asny374.twsair3pro.bluetooth

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshAndFindTest {
    @Test
    fun queuedQueriesIgnoreReadbackUntilEachCommandIsFlushed() {
        val tracker = RefreshTracker(setOf(514, 5615, 5616))
        assertEquals(561, RefreshTracker.commandFor(5615))
        assertFalse(tracker.onResponse(514, -1, true, 0, 100L))
        tracker.onWritten(514, 110L)
        tracker.onWritten(5615, 120L)
        tracker.onWritten(5616, 130L)
        tracker.onWritesFinished(1_000L)
        tracker.onResponse(561, 5, true, 0, 120L)
        tracker.onResponse(561, 6, true, 0, 125L)
        val partial = tracker.evaluateTimeout() as RefreshTracker.Outcome.Incomplete
        assertEquals(setOf(514, 5616), partial.missing)
        assertNull(tracker.settleDelayMs(1_200L))
        tracker.onResponse(514, -1, true, 0, 140L)
        tracker.onResponse(561, 6, true, 0, 150L)
        assertTrue(tracker.isComplete())
        assertEquals(0L, tracker.settleDelayMs(1_300L))
    }

    @Test
    fun optionalRejectionSettlesWhenCoreAndWritesAreComplete() {
        val tracker = RefreshTracker(setOf(519), 100L, setOf(525))
        tracker.onResponse(525, -1, true, 1, 110L)
        tracker.onResponse(519, -1, true, 0, 120L)
        assertNull(tracker.settleDelayMs(0L))
        tracker.onWritesFinished(10L)
        assertEquals(0L, tracker.settleDelayMs(10L))
        assertFalse(tracker.isComplete())
        val outcome = tracker.evaluateTimeout() as RefreshTracker.Outcome.ExtensionsMissing
        assertEquals(setOf(525), outcome.rejected)
        assertTrue(outcome.unanswered.isEmpty())
        assertTrue(outcome.failedWrites.isEmpty())
    }

    @Test
    fun silentExtensionHasAShortFixedWindowButCoreStillGetsFullTimeout() {
        val tracker = RefreshTracker(setOf(521), 100L, setOf(630, 533))
        tracker.onWritesFinished(1_000L)
        tracker.onResponse(521, -1, false, 0, 110L)
        tracker.onResponse(521, -1, true, 0, 99L)
        assertNull(tracker.settleDelayMs(1_100L))
        tracker.onResponse(521, -1, true, 0, 120L)
        assertEquals(1_400L, tracker.settleDelayMs(1_100L))
        tracker.onResponse(533, -1, true, 0, 130L)
        assertEquals(300L, tracker.settleDelayMs(2_200L))
        assertEquals(0L, tracker.settleDelayMs(2_500L))
        val outcome = tracker.evaluateTimeout() as RefreshTracker.Outcome.ExtensionsMissing
        assertEquals(setOf(630), outcome.unanswered)
        assertTrue(outcome.rejected.isEmpty())
    }

    @Test
    fun rejectedCoreAndFailedWritesCannotBeHiddenBySuccessfulExtensions() {
        val tracker = RefreshTracker(setOf(515, 593), 100L, setOf(595, 516))
        tracker.onWritesFinished(1_000L)
        tracker.onResponse(515, -1, true, 1, 120L)
        tracker.onResponse(595, -1, true, 0, 120L)
        tracker.markWriteFailed(593)
        tracker.onResponse(593, -1, true, 0, 125L)
        tracker.onResponse(516, -1, true, 0, 130L)
        assertEquals(0L, tracker.settleDelayMs(1_030L))
        val outcome = tracker.evaluateTimeout() as RefreshTracker.Outcome.Incomplete
        assertEquals(setOf(515, 593), outcome.missing)
        assertEquals(setOf(515), outcome.rejected)
        assertEquals(setOf(593), outcome.failedWrites)
    }

    @Test
    fun coreFailureDoesNotWaitForSilentExtensionsOrCountOptionalSuccessAsCore() {
        val version = RefreshTracker(setOf(521), 100L, setOf(630))
        version.onWritesFinished(1_000L)
        version.onResponse(521, -1, true, 1, 120L)
        assertEquals(0L, version.settleDelayMs(1_010L))
        val failed = version.evaluateTimeout() as RefreshTracker.Outcome.Incomplete
        assertEquals(setOf(521), failed.rejected)

        val battery = RefreshTracker(setOf(519), 100L, setOf(525))
        battery.markWriteFailed(519)
        battery.onResponse(525, -1, true, 0, 120L)
        battery.onWritesFinished(1_000L)
        assertEquals(0L, battery.settleDelayMs(1_010L))
        val outcome = battery.evaluateTimeout() as RefreshTracker.Outcome.Incomplete
        assertTrue(outcome.received.isEmpty())
        assertEquals(setOf(519), outcome.failedWrites)
    }

    @Test
    fun optionalWriteFailureIsNotReportedAsUnsupported() {
        val tracker = RefreshTracker(setOf(519), 100L, setOf(525))
        tracker.onWritesFinished(1_000L)
        tracker.markWriteFailed(525)
        tracker.onResponse(519, -1, true, 0, 120L)
        assertEquals(0L, tracker.settleDelayMs(1_020L))
        val outcome = tracker.evaluateTimeout() as RefreshTracker.Outcome.ExtensionsMissing
        assertEquals(setOf(525), outcome.failedWrites)
        assertTrue(outcome.rejected.isEmpty())
        assertTrue(outcome.unanswered.isEmpty())
    }

    private fun stopped() = GaiaResponse(544, true, 0, 1, subCmd = 0)

    @Test
    fun immediateStopReadbackRequiresAllThreeFlushes() = runBlocking {
        val stop = FindStopSequence()
        val sent = mutableListOf<Int>()
        val result = stop.write({ true }) { code, onFlushed ->
            sent += code
            assertFalse(stop.confirms(stopped()))
            onFlushed?.invoke()
            // 模拟 writer 已 flush 而主线程尚未恢复等待协程时，544 已到达。
            assertEquals(code == 0, stop.confirms(stopped()))
            Result.success(Unit)
        }
        assertTrue(result.isSuccess)
        assertEquals(listOf(3, 5, 0), sent)
        assertFalse(stop.confirms(stopped().copy(receivedAt = 1L)))
        assertFalse(stop.confirms(stopped().copy(status = 1)))
        assertFalse(stop.confirms(stopped().copy(subCmd = 2)))
        assertFalse(stop.confirms(stopped().copy(cmd = 288)))
        assertTrue(stop.confirms(stopped().copy(isResp = false)))
    }

    @Test
    fun middleWriteFailureStillAttemptsFinalStopButNeverConfirms() = runBlocking {
        val stop = FindStopSequence()
        val sent = mutableListOf<Int>()
        val result = stop.write({ true }) { code, onFlushed ->
            sent += code
            onFlushed?.invoke()
            if (code == 5) Result.failure(IllegalStateException("busy")) else Result.success(Unit)
        }
        assertEquals(listOf(3, 5, 0), sent)
        assertTrue(result.isFailure)
        assertFalse(stop.confirms(stopped()))
    }

    @Test
    fun changedConnectionAbortsRemainingStopCommands() = runBlocking {
        val sent = mutableListOf<Int>()
        val result = FindStopSequence().write({ sent.isEmpty() }) { code, _ ->
            sent += code
            Result.success(Unit)
        }
        assertTrue(result.isFailure)
        assertEquals(listOf(3), sent)
    }
}
