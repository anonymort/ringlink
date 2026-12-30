package io.github.ringlink.data

import java.time.*
import org.junit.Assert.*
import org.junit.Test

class ProtectedTimeTest {
    private fun london(value: String) = LocalDateTime.parse(value).atZone(ZoneId.of("Europe/London"))

    @Test fun ukClockChangesAndExit() {
        val normal = ProtectedTime(23,9,false)
        for (day in listOf("2026-03-29","2026-10-25")) {
            val before = london(day+"T00:45")
            assertTrue(normal.active(before))
            assertEquals(london(day+"T09:00"), normal.nextChange(before))
            assertFalse(normal.active(london(day+"T09:00")))
        }
    }

    @Test fun manualAlwaysWinsAndEqualHoursDisable() {
        val morning = london("2026-11-13T10:22")
        assertTrue(ProtectedTime(9,17,false).active(morning))
        assertFalse(ProtectedTime(9,9,false).active(morning))
        assertNull(ProtectedTime(9,9,true).nextChange(morning))
        assertTrue(ProtectedTime(9,9,true).active(morning))
    }

    @Test fun overlappingShiftsDoNotResumeEarly() {
        val start = london("2026-11-14T08:00")
        val t = start.toInstant().toEpochMilli()
        val policy = ProtectedTime(23,9,false,listOf(t to t+7200000, t+3600000 to t+10800000))
        assertEquals(start.plusHours(3),policy.nextChange(start))
        assertFalse(policy.active(start.plusHours(3)))
    }
}
