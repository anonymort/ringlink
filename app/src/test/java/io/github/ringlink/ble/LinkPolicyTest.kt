package io.github.ringlink.ble

import org.junit.Assert.*
import org.junit.Test

class LinkPolicyTest {
    @Test fun alpha03TimeoutSelectsCompatibilityOnNextLink() {
        val last = RingOutcome(failure = "A1 · No initial status reply within 10 seconds")
        assertTrue(last.useCompatibility)
        assertTrue(last.rebuildForRetry(manual = true, connected = true))
        assertFalse(last.rebuildForRetry(manual = false, connected = true))
        assertFalse(last.rebuildForRetry(manual = true, connected = false))
    }

    @Test fun otherFailuresAndHealthyLinksAreLeftAlone() {
        for (reason in listOf(null, "Ring unreachable", "A3 · No session confirmation within 10 seconds",
                "A2 · Incomplete initial status reply", "Missing channel reply")) {
            val last = RingOutcome(failure = reason)
            assertFalse(last.useCompatibility)
            assertFalse(last.rebuildForRetry(manual = true, connected = true))
        }
    }

    @Test fun compatibleLinkSurvivesSuccessfulSyncWithoutForcedReconnection() {
        val result = RingOutcome(compatibility = true).finish(123L, null, 1, 0, 100L, false)
        assertTrue(result.useCompatibility)
        assertFalse(result.rebuildForRetry(manual = true, connected = true))
    }

    @Test fun failedSubscriptionAndDelayedCallbacksCannotActivateANewerLink() {
        val first = Any()
        val second = Any()
        assertEquals(LinkPhase.BACKOFF, LinkPolicy.subscribeResult(first, first, LinkPhase.SUBSCRIBING, false))
        assertNull(LinkPolicy.subscribeResult(first, second, LinkPhase.SUBSCRIBING, true))
        assertNull(LinkPolicy.subscribeResult(first, null, LinkPhase.SUBSCRIBING, true))
        assertNull(LinkPolicy.subscribeResult(second, second, LinkPhase.DISCOVERING, true))
        assertEquals(LinkPhase.READY, LinkPolicy.subscribeResult(second, second, LinkPhase.SUBSCRIBING, true))
        assertNull(LinkPolicy.subscribeResult(second, second, LinkPhase.READY, true))
    }

    @Test fun queuedCommandsCheckTheLivePolicyAndLinkIdentityAtDispatch() {
        val original = Any()
        var link: Any? = original
        var collecting = true
        var writes = 0
        fun send(phase: LinkPhase) {
            if (LinkPolicy.mayWrite(original, link, phase) { collecting }) writes++
        }
        LinkPhase.values().forEach(::send)
        assertEquals(1, writes)
        val waiting = { send(LinkPhase.READY) }
        collecting = false
        waiting()
        link = null
        collecting = true
        waiting()
        link = Any()
        waiting()
        assertEquals(1, writes)
    }

    @Test fun aPartialOrFailedTransferNeverAdvancesSuccessForAnotherRing() {
        val interval = 6 * 3_600_000L
        val first = RingOutcome().finish(10_000, null, 7, 2, 8_000, true)
        val partial = RingOutcome(successAt = 1).finish(10_000, "No end", 3, 1, 7_000, true)
        val failed = partial.finish(40_000, "Authentication failed", 0, 0, 0, false)
        assertEquals(10_000L, first.successAt)
        assertEquals(1L, partial.successAt)
        assertEquals(1L, failed.successAt)
        assertTrue(partial.partial)
        assertFalse(failed.partial)
        assertEquals(7_000L, failed.newestAt)
        assertFalse(first.due(40_000, interval))
        assertTrue(partial.due(40_000, interval))
        assertFalse(failed.due(40_000, interval))
        assertTrue(failed.due(100_000, interval))
        val empty = failed.finish(100_000, null, 0, 0, 0, false)
        assertEquals(100_000L, empty.successAt)
        assertEquals(0, empty.failures)
        assertNull(empty.failure)
        assertTrue(empty.summary().startsWith("No new samples"))
        assertEquals(1_800_000L, LinkPolicy.retryMs(200))
    }

    @Test fun syntheticScreenWakeAndWidgetRequestsAreCoalesced() {
        fun requests(gap: Long): Int {
            var requested: Long? = null
            var count = 0
            for (now in 0L until 600_000L step 1_000L) {
                if (!LinkPolicy.cached(now, null, requested, gap)) {
                    requested = now
                    count++
                }
            }
            return count
        }
        assertEquals(60, requests(10_000))
        assertEquals(10, requests(60_000))
        assertEquals(5, requests(120_000))
        assertTrue(LinkPolicy.cached(51_000, 49_000, null, 60_000))
        assertFalse(LinkPolicy.cached(500, 500_000, null, 60_000))
        assertTrue(LinkPolicy.watchMs(true, true, 120_000) < LinkPolicy.watchMs(false, true, 120_000))
    }

    @Test fun drainOnlyUsesLongUnpluggedPeriods() {
        val meter = DrainMeter()
        assertNull(meter.sample(1000, 95, false))
        assertNull(meter.sample(2_000_000, 94, false))
        assertEquals(1.5, meter.sample(7_201_000, 92, false)!!, 0.001)
        assertNull(meter.sample(8_000_000, 98, true))
        assertNull(meter.sample(10_000_000, 100, false))
    }
}
