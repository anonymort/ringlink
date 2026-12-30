package io.github.ringlink.ble

import io.github.ringlink.data.ProtectedTime
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class HandoverTest {
    val night = ZonedDateTime.parse("2026-12-30T23:28:00Z")
    @Test fun sleepNeedsExplicitTemporaryAccess() {
        val p = ProtectedTime(23, 9, false)
        assertFalse(p.permits(night,false))
        assertTrue(p.permits(night,true))
        assertFalse(p.permits(night.plusMinutes(10),false))
        assertTrue(p.permits(night.plusHours(10),false))
    }
    @Test fun manualAndImportedHoldsAlwaysWin() {
        val t = night.toInstant().toEpochMilli()
        assertFalse(ProtectedTime(23,9,true).permits(night,true))
        assertFalse(ProtectedTime(23,9,false,listOf(t to t+5000)).permits(night,true))
    }
    @Test fun preferAdvertisedNameOverStaleAlias() {
        assertEquals("RingConn Gen3",Handover.advertised("Other","RingConn Gen3",false))
        assertEquals("RingConn",Handover.advertised(null,null,true))
        assertTrue(Handover.named(" ringconn gen 3"))
        assertNull(Handover.advertised("Bud",null,false))
    }
    @Test fun onlyBackoffAndPendingBackgroundLinksMayBeReset() {
        assertEquals(setOf(LinkPhase.BACKOFF,LinkPhase.RECONNECTING),LinkPhase.values().filter(Handover::retryable).toSet())
    }
}
