package io.github.ringlink.protocol

/**
 * The sync-open cursor and a record counter are separate wire fields. The Gen 3 captures disagree
 * about the record origin (see docs/PROTOCOL.md). Preserve the configured origin, even on upgrade.
 * A stale reading, a clock change or a different ring must never move the entire archive.
 *
 * All calculations are UTC seconds. The display layer alone converts to Europe/London or local time.
 */
class RingClock(
    private val epochSeconds: Long = DEFAULT_EPOCH,
    @Volatile private var calibrated: Boolean = false,
) {
    fun epoch(): Long = epochSeconds
    fun isCalibrated(): Boolean = calibrated

    fun toUnixSeconds(counter: Long): Long = counter + epochSeconds
    fun toEpochMillis(counter: Long): Long = toUnixSeconds(counter) * 1000L
    fun recordCounterForNow(nowUnixSeconds: Long): Long = nowUnixSeconds - epochSeconds
    fun cursorForNow(nowUnixSeconds: Long): Long = nowUnixSeconds - CURSOR_EPOCH

    /**
     * Only a fresh vital reading can corroborate the *existing* origin. Even a known four-hour
     * offset could be a corrupt counter or a genuine gap. Confirmation is also checked per ring
     * against the archived evidence before export, including after a restore or a restart.
     */
    fun evidence(counter: Long, receivedSeconds: Long): String {
        if (counter !in 1..0xffff_ffffL) return INVALID
        if (epochSeconds != DEFAULT_EPOCH && epochSeconds != ALTERNATE_EPOCH) return UNKNOWN
        val age = receivedSeconds - toUnixSeconds(counter)
        return when {
            age < -FUTURE_TOLERANCE -> FUTURE
            age in 0..FRESH_SECONDS -> CORROBORATED
            else -> UNVERIFIED
        }
    }

    /** True only if this call newly verified the configured anchor. No re-anchoring. */
    fun calibrate(newestCounter: Long, nowUnixSeconds: Long): Boolean {
        if (calibrated || evidence(newestCounter, nowUnixSeconds) != CORROBORATED) return false
        calibrated = true
        return true
    }

    companion object {
        const val CURSOR_EPOCH = 1_577_808_000L
        const val DEFAULT_EPOCH = 1_577_808_000L
        const val ALTERNATE_EPOCH = 1_577_793_600L
        const val CORROBORATED = "recent-vital"
        const val UNVERIFIED = "unconfirmed"
        const val INVALID = "invalid-counter"
        const val UNKNOWN = "unknown-anchor"
        const val FUTURE = "future-counter"
        const val EXCLUDED = "not-vital"
        private const val FUTURE_TOLERANCE = 300L
        private const val FRESH_SECONDS = 600L
    }
}
