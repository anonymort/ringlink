package io.github.ringlink.bridge

import org.junit.Assert.*
import org.junit.Test

class AccessWindowTest {
    @Test fun exactCallerScopeAndLifetimeRequired() {
        val fields = setOf("battery")
        assertTrue(AccessWindow.permits("client","client","battery",fields,100,101))
        assertFalse(AccessWindow.permits("client","client","buzz",fields,100,101))
        assertFalse(AccessWindow.permits("client","client","battery",fields,101,101))
        assertFalse(AccessWindow.permits("client","other","battery",fields,100,101))
        assertFalse(AccessWindow.permits("client","client","battery",fields,100,86400101))
        assertFalse(AccessWindow.permits("client",null,"battery",emptySet(),100,101))
    }

    @Test fun grantIsForOneConfiguredRingOnly() {
        assertTrue(AccessWindow.matchesRing("a","a"))
        assertFalse(AccessWindow.matchesRing("a","b"))
        assertFalse(AccessWindow.matchesRing(null,null))
        assertFalse(AccessWindow.matchesRing(null,"a"))
        assertFalse(AccessWindow.matchesRing("a",null))
    }

    @Test fun shortLivedBoundedRemindersOnly() {
        val now = 90000L
        assertNull(AccessWindow.alert(now,now+15000,0,0))
        assertEquals("duplicate",AccessWindow.alert(now,now+100,now+5000,now-100))
        assertEquals("expired",AccessWindow.alert(now,now,0,0))
        assertEquals("expired",AccessWindow.alert(now,now+15001,0,0))
        assertEquals("suppressed",AccessWindow.alert(now,now+1,0,now-1))
        assertEquals("suppressed",AccessWindow.alert(now,now+1,0,now+1))
    }
}
