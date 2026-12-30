package io.github.ringlink.health

import io.github.ringlink.data.EpochEntity
import io.github.ringlink.protocol.RingClock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class HealthPlanTest {
    private val now = Instant.parse("2026-11-24T01:00:00Z").toEpochMilli()
    private val row = EpochEntity("ring", 200_000_000, 0, "vitals", 69, 46, 1, 14.125, 95, 5)
    private val clock = RingClock(calibrated = true)
    private val all = Metric.values().toSet()
    private val plan = ExportPlan(all, 0, false)
    private val oldSleep = Output(Metric.SLEEP, "ring", 1, now - 7 * HOUR, now - HOUR)
    private val receipt = oldSleep.update(null, now)!!
    private val times = (now - DAY..now step 150_000L).toList()

    @Test fun hrvOnlyWithOtherPermissionsDenied() = runTest {
        val seen = mutableListOf<Metric>()
        val selected = plan.supported(temperature = false, sleep = false)
        assertFalse(Metric.TEMPERATURE in selected)
        assertFalse(Metric.SLEEP in selected)
        assertTrue(runMetrics(selected, setOf(Metric.HRV)) { seen += it }.isEmpty())
        assertEquals(listOf(Metric.HRV), seen)
        assertTrue(runMetrics(selected, emptySet()) { error("denied") }.isEmpty())
        assertEquals(setOf(Metric.HRV), plan.copy(metrics = setOf(Metric.HRV)).supported(false, false))
    }

    @Test fun onlyOneMetricStallsOnFailure() = runTest {
        val done = mutableSetOf<Metric>()
        val failed = runMetrics(all, all) {
            if (it == Metric.HRV) throw SecurityException("revoked")
            done += it
        }
        assertEquals(setOf(Metric.HRV), failed)
        assertEquals(all - Metric.HRV, done)
        assertTrue(runMetrics(failed, all) { done += it }.isEmpty())
        assertEquals(all, done)
    }

    @Test fun hrvExportRespectsHealthConnectRangeWithoutClampingLocalValues() {
        val source = listOf(0, 1, 200, 201, 250, 45).map { row.copy(hrvRmssd = it) }
        val records = source.mapNotNull { epochOutput(it, Metric.HRV, clock)?.value }
        assertEquals(listOf(1.0, 200.0, 45.0), records)
        assertEquals(listOf(0, 1, 200, 201, 250, 45), source.map { it.hrvRmssd })
    }

    @Test fun validateUnitsBoundariesAndMissing() {
        assertEquals(46.0, epochOutput(row, Metric.HRV, clock)!!.value)
        assertEquals(14.125, epochOutput(row, Metric.BREATHS, clock)!!.value)
        assertEquals(95.0, epochOutput(row, Metric.OXYGEN, clock)!!.value)
        assertNull(epochOutput(row.copy(spo2 = 101), Metric.OXYGEN, clock))
        assertNull(epochOutput(row.copy(heartRate = 0), Metric.HEART, clock))
        assertNull(epochOutput(row.copy(hrvRmssd = null), Metric.HRV, clock))
        assertNull(epochOutput(row.copy(respiratoryRate = Double.NaN), Metric.BREATHS, clock))
        assertNull(epochOutput(row, Metric.HRV, RingClock()))
        assertFalse(epochOutput(row, Metric.HRV, clock)!!.eligible(plan, 1L))
        assertFalse(epochOutput(row, Metric.HRV, clock)!!.eligible(plan.copy(since = now), now))
    }

    @Test fun clockCorrectionKeepsSourceIdentityAndUpdatesVersion() {
        val a = epochOutput(row, Metric.HRV, clock)!!
        val b = epochOutput(row, Metric.HRV, RingClock(RingClock.ALTERNATE_EPOCH, true))!!
        val saved = a.update(null, now)!!
        assertNull(a.update(saved, now + 1))
        assertEquals(a.id, b.id)
        assertNotEquals(a.start, b.start)
        assertTrue(b.update(saved, now - 1)!!.version > saved.version)
        assertNotEquals(a.id, a.copy(ring = "other").id)
        assertNotEquals(a.id, epochOutput(row, Metric.HEART, clock)!!.id)
    }

    @Test fun retryAfterFailedBatchUpsertsOnlyMissingIds() = runTest {
        val records = (1L..550L).map { epochOutput(row.copy(counter = row.counter + it), Metric.HRV, clock)!! }
        val ledger = mutableMapOf<String, Receipt>()
        val service = mutableMapOf<String, Output>()
        suspend fun pass(abort: Boolean) = runMetrics(setOf(Metric.HRV), all) {
            for ((index, batch) in records.chunked(200).withIndex()) {
                val pending = batch.mapNotNull { record ->
                    record.update(ledger[record.id], now)?.let { record to it }
                }
                pending.forEach { (record, _) -> service[record.id] = record }
                if (index == 1 && abort) error("interrupted after writing to Health Connect")
                pending.forEach { (_, saved) -> ledger[saved.id] = saved }
            }
        }
        assertEquals(setOf(Metric.HRV), pass(true))
        assertEquals(200, ledger.size)
        assertEquals(400, service.size)
        assertTrue(pass(false).isEmpty())
        assertEquals(550, service.size)
        assertEquals(ledger.keys, service.keys)
        assertTrue(records.all { it.update(ledger[it.id], now + 1000) == null })
    }

    @Test fun splitSleepOnlyReconcilesAppOwnedCoveredInterval() {
        val split = listOf(oldSleep.copy(source = 2, end = now - 5 * HOUR),
            oldSleep.copy(source = 3, start = now - 4 * HOUR))
        val old = listOf(receipt, receipt.copy(id = "unrelated"), receipt.copy(id = "sleep-other-1", ring = "other"),
            receipt.copy(id = "sleep-ring-99", start = now - 35 * DAY, end = now - 34 * DAY))
        fun obsolete(t: List<Long>) = obsoleteSleep(old, split, mapOf("ring" to t), now - 30 * DAY, now)
        assertEquals(listOf(oldSleep.id), obsolete(times))
        assertTrue(obsolete(times.filter { it > now - 3 * HOUR }).isEmpty())
        assertTrue(obsolete(times.filter { it !in (now - 4 * HOUR)..(now - 3 * HOUR) }).isEmpty())
        assertTrue(obsolete(emptyList()).isEmpty())
        assertTrue(obsoleteSleep(old, emptyList(), mapOf("ring" to times), now - DAY, now).isEmpty())
        assertTrue(obsoleteSleep(old, listOf(oldSleep), mapOf("ring" to times), now - DAY, now).isEmpty())
    }

    @Test fun cannotRewritePartOfAnExistingNightAcrossAnUnobservedGap() {
        val partial = oldSleep.copy(end = now - 4 * HOUR)
        val history = listOf(receipt)
        assertTrue(safeReplacement(partial, history, mapOf("ring" to times), now - DAY, now))
        assertFalse(safeReplacement(partial, history, mapOf("ring" to times), now - 5 * HOUR, now))
        val truncated = times.filter { it < now - 3 * HOUR }
        assertFalse(safeReplacement(partial, history, mapOf("ring" to truncated), now - DAY, now))
        assertFalse(safeReplacement(partial.copy(source = 3), history, mapOf("ring" to truncated), now - DAY, now))
    }

    @Test fun temperatureCannotLoseSamplesThroughPartialRestore() {
        val hour = Output(Metric.TEMPERATURE, "ring", now - HOUR, now - HOUR, now,
            31.5, listOf(now - 10L to 0.0, now - 1L to 0.5))
        val saved = hour.update(null, now)!!
        assertNull(hour.copy(deltas = hour.deltas.take(1)).update(saved, now + 1, force = true))
    }

    @Test fun overnightProfileDoesNotEnableWatchMetricsAndUsesLocalTime() {
        assertEquals(setOf(Metric.HRV, Metric.BREATHS, Metric.OXYGEN, Metric.TEMPERATURE), Metric.watchComplement)
        val zone = ZoneId.of("Europe/London")
        val night = plan.copy(overnight = true)
        fun inScope(iso: String, m: Metric) = night.includes(m, Instant.parse(iso).toEpochMilli(), zone)
        // British Summer Time. Start included, end excluded.
        assertTrue(inScope("2026-07-10T21:00:00Z", Metric.HRV))
        assertFalse(inScope("2026-07-10T07:00:00Z", Metric.HRV))
        assertTrue(inScope("2026-07-10T11:00:00Z", Metric.HEART))
    }
}
