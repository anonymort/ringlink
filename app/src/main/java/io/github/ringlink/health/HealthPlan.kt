package io.github.ringlink.health

import io.github.ringlink.data.EpochEntity
import io.github.ringlink.protocol.RingClock
import java.time.Instant
import java.time.ZoneId

internal const val HOUR = 3_600_000L
internal const val DAY = 24 * HOUR

internal enum class Metric(val label: String, val key: String) {
    HEART("Heart rate • bpm", "hr"),
    HRV("HRV (RMSSD) • ms", "hrv"),
    OXYGEN("Oxygen saturation • %", "spo2"),
    BREATHS("Respiratory rate • breaths/min", "rr"),
    TEMPERATURE("Finger temperature • Δ°C", "skintemp-h"),
    STEPS("Steps • completed quarters", "steps-q"),
    SLEEP("Estimated sleep • no stages", "sleep");

    companion object {
        val watchComplement = setOf(HRV, OXYGEN, BREATHS, TEMPERATURE)
    }
}

internal data class ExportPlan(
    val metrics: Set<Metric>,
    val since: Long,
    val overnight: Boolean,
) {
    fun supported(temperature: Boolean, sleep: Boolean) = metrics.filterTo(mutableSetOf()) {
        (temperature || it != Metric.TEMPERATURE) && (sleep || it != Metric.SLEEP)
    }

    fun includes(metric: Metric, instant: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        if (metric !in metrics || instant < since) return false
        if (!overnight || metric !in Metric.watchComplement) return true
        return Instant.ofEpochMilli(instant).atZone(zone).hour !in 8..21
    }
}

/**
 * Keep upstream IDs stable across a clock correction. Health Connect scopes these to the app.
 * Sleep uses the raw start counter, steps and temperature the phone's quarter or hour.
 */
internal data class Output(
    val kind: Metric,
    val ring: String,
    val source: Long,
    val start: Long,
    val end: Long = start,
    val value: Double? = null,
    val deltas: List<Pair<Long, Double>> = emptyList(),
) {
    val id: String
        get() = when (kind) {
            Metric.STEPS, Metric.TEMPERATURE, Metric.SLEEP -> "${kind.key}-$ring-$source"
            else -> "epoch-$ring-${kind.key}-$source"
        }

    fun eligible(plan: ExportPlan, until: Long): Boolean =
        ring.isNotBlank() && source > 0 && start >= 1_577_808_000_000L && end in start..until &&
            plan.includes(kind, start)

    fun fingerprint(): String {
        // Compare payloads without keeping a second copy of the measurements.
        val packed = "$start/$end/$value/$deltas"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(packed.toByteArray())
        return java.util.Base64.getEncoder().encodeToString(digest)
    }
}

internal fun epochOutput(row: EpochEntity, kind: Metric, clock: RingClock): Output? {
    if (!clock.isCalibrated() || row.counter !in 1L..0xffff_ffffL) return null
    val value = when (kind) {
        Metric.HEART -> row.heartRate?.takeIf { it in 30..250 }?.toDouble()
        // Health Connect limits RMSSD to 200 ms. Keep higher values locally without
        // allowing a single out-of-range sample to reject an entire insert batch.
        Metric.HRV -> row.hrvRmssd?.takeIf { it in 1..200 }?.toDouble()
        Metric.OXYGEN -> row.spo2?.takeIf { it in 70..100 }?.toDouble()
        Metric.BREATHS -> row.respiratoryRate?.takeIf { it.isFinite() && it > 0 && it <= 100 }
        else -> null
    } ?: return null
    val start = clock.toEpochMillis(row.counter)
    return Output(kind, row.ringId, row.counter, start, if (kind == Metric.HEART) start + 150_000L else start, value)
}

internal data class Receipt(
    val id: String,
    val ring: String,
    val start: Long,
    val end: Long,
    val version: Long,
    val fingerprint: String,
    val samples: Int,
)

internal fun Output.update(previous: Receipt?, now: Long, force: Boolean = false): Receipt? {
    val signature = fingerprint()
    if (!force && previous?.fingerprint == signature) return null
    // An incomplete restore must never replace a richer set of samples from that hour.
    if (previous != null && deltas.size < previous.samples) return null
    return Receipt(id, ring, start, end, maxOf(now, (previous?.version ?: 0L) + 1L), signature, deltas.size)
}

/** Require uninterrupted epochs across an interval, including its boundaries. */
internal fun covered(times: List<Long>, start: Long, end: Long): Boolean {
    if (start >= end || times.isEmpty()) return false
    var prev = start
    for (t in times) {
        if (t < start) continue
        if (t >= end) break
        if (t - prev > 300_000) return false
        prev = t
    }
    return end - prev <= 300_000
}

/** An overlapping, incomplete source window cannot safely split or shorten a saved estimate. */
internal fun safeReplacement(
    output: Output,
    previous: Collection<Receipt>,
    coverage: Map<String, List<Long>>,
    from: Long,
    until: Long,
): Boolean = previous.none { old ->
    old.ring == output.ring &&
        (old.id == output.id || (old.start < output.end && old.end > output.start)) &&
        (old.start < from || old.end > until || !covered(coverage[old.ring].orEmpty(), old.start, old.end))
}

/** Reconcile only our own receipts with overlapping replacements committed in the same scope. */
internal fun obsoleteSleep(
    old: List<Receipt>,
    current: List<Output>,
    coverage: Map<String, List<Long>>,
    from: Long,
    until: Long,
): List<String> {
    val ids = current.mapTo(hashSetOf()) { it.id }
    return old.filter { prior ->
        prior.id !in ids && prior.id.startsWith("sleep-${prior.ring}-") &&
            prior.start >= from && prior.end <= until &&
            covered(coverage[prior.ring].orEmpty(), prior.start, prior.end) &&
            current.any { it.kind == Metric.SLEEP && it.ring == prior.ring && it.start < prior.end && it.end > prior.start }
    }.map { it.id }
}

/** Each permission or insert failure belongs to one metric. A cancelled worker must stop promptly. */
internal suspend fun runMetrics(
    selected: Set<Metric>,
    granted: Set<Metric>,
    run: suspend (Metric) -> Unit,
): Set<Metric> {
    val failures = mutableSetOf<Metric>()
    for (m in selected.intersect(granted)) {
        try {
            run(m)
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (_: Exception) {
            failures += m
        }
    }
    return failures
}
