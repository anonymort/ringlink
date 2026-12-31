package io.github.ringlink.ble

import io.github.ringlink.protocol.SessionFailure
import java.util.Locale

enum class LinkPhase {
    DISCONNECTED, CONNECTING, DISCOVERING, SUBSCRIBING, READY, SYNCING, RECONNECTING, BACKOFF
}

/** Elapsed time for scheduling, epoch milliseconds only for persisted timestamps. */
object LinkPolicy {
    /** Called inside the GATT monitor, after taking the operations mutex. Identity, never MAC equality. */
    fun mayWrite(sender: Any, active: Any?, phase: LinkPhase, allowed: () -> Boolean) =
        sender === active && phase == LinkPhase.READY && allowed()

    fun subscribeResult(sender: Any, active: Any?, phase: LinkPhase, success: Boolean): LinkPhase? =
        when {
            sender !== active || phase != LinkPhase.SUBSCRIBING -> null
            success -> LinkPhase.READY
            else -> LinkPhase.BACKOFF
        }


    fun retryMs(failures: Int): Long = (30_000L shl (failures - 1).coerceIn(0, 6)).coerceAtMost(1_800_000L)
    fun staleMs(gap: Long) = (gap * 3).coerceIn(180_000L, 600_000L)
    fun cached(now: Long, lastSeen: Long?, requested: Long?, gap: Long) =
        listOfNotNull(lastSeen, requested).any { now - it in 0 until gap }
    fun watchMs(recovering: Boolean, collecting: Boolean, interval: Long): Long = when {
        !collecting -> 60_000L
        recovering -> 30_000L
        else -> interval.coerceIn(60_000L, 120_000L)
    }
}

/** A late, failed attempt may change the reason and retry time, never the success timestamp. */
data class RingOutcome(
    val connectedAt: Long = 0L,
    val attemptedAt: Long = 0L,
    val successAt: Long = 0L,
    val newestAt: Long = 0L,
    val authenticated: Boolean = false,
    val epochs: Int = 0,
    val sport: Int = 0,
    val pending: Int? = null,
    val failure: String? = null,
    val failures: Int = 0,
    val partial: Boolean = false,
    val compatibility: Boolean = false,
) {
    fun due(now: Long, interval: Long): Boolean {
        if (failures > 0) return now < attemptedAt || now - attemptedAt >= LinkPolicy.retryMs(failures)
        return successAt == 0L || now < successAt || now - successAt >= interval
    }

    fun finish(now: Long, error: String?, vitals: Int, intervals: Int, sample: Long, partialData: Boolean) =
        copy(
            attemptedAt = now, successAt = if (error == null) now else successAt,
            epochs = vitals, sport = intervals, newestAt = maxOf(sample, newestAt),
            failure = error, failures = if (error == null) 0 else failures + 1,
            partial = error != null && partialData,
        )

    val initialTimeout: Boolean get() = failure == "A1 · No initial status reply within 10 seconds" ||
        failure == SessionFailure.NO_REPLY.detail || failure == SessionFailure.OTHER_TRAFFIC.detail
    val sessionFailed: Boolean get() = initialTimeout || SessionFailure.values().any { it.detail == failure }
    val useCompatibility: Boolean get() = compatibility || initialTimeout
    fun rebuildForRetry(manual: Boolean, connected: Boolean) = manual && connected && initialTimeout

    fun summary(): String = buildString {
        append(when {
            failure != null -> (if (partial) "Partial" else "Failed") + " · " + failure
            successAt == 0L -> "No verified sync"
            epochs == 0 && sport == 0 -> "No new samples"
            else -> "Complete"
        })
        append(" · $epochs vital epochs · $sport sport intervals")
        append(" · pending ${pending ?: "unknown"}")
        if (authenticated) append(" · authenticated")
        if (failures >= 3 && !sessionFailed) append(" · check Nearby devices, Bluetooth and the official app")
    }
}

/** In-memory session counters. Rates are withheld on charge or for runs under one hour. */
data class LinkMetrics(
    val wakeups: Int = 0, val retries: Int = 0, val requests: Int = 0,
    val mtu: Int? = null, val gaps: Int = 0, val dropped: Int = 0, val buzzMs: Long? = null,
    val phoneRate: Double? = null, val ringRate: Double? = null,
) {
    private fun rate(value: Double?) = value?.let { String.format(Locale.UK, "%.2f", it) } ?: "–"
    fun summary() = "MTU ${mtu ?: "unknown"} · checks $wakeups · retries $retries · GATT $requests · gaps $gaps · dropped $dropped" +
        " · buzz ${buzzMs?.let { "$it ms" } ?: "–"} · drain (pp/h) phone ${rate(phoneRate)}, ring ${rate(ringRate)}"
}

class DrainMeter {
    private var baseline: Int? = null
    private var at = 0L
    @Synchronized fun sample(time: Long, level: Int, charging: Boolean): Double? {
        if (level !in 0..100 || charging) {
            baseline = null
            return null
        }
        val start = baseline
        if (start == null || level > start || time < at) {
            baseline = level
            at = time
            return null
        }
        return if (time - at < 3_600_000L) null else (start - level) * 3_600_000.0 / (time - at)
    }
}
