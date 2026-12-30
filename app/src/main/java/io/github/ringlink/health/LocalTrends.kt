package io.github.ringlink.health

import io.github.ringlink.data.DeviceStateEntity
import io.github.ringlink.data.EpochEntity
import java.io.Writer
import java.time.Instant
import java.time.ZoneId

internal enum class Series(val label: String, val unit: String) {
    REST("Resting pulse (still epochs)", "bpm"),
    RMSSD("Sleep RMSSD", "ms"),
    OXYGEN("Oxygen saturation", "%"),
    RESP("Breathing vs prior baseline", "breaths/min"),
    TEMP("Warm finger temperature", "°C"),
    MOVE("Movement", "counts/epoch"),
    COVERAGE("Step coverage", "%"),
}

internal enum class Shift(val label: String) {
    UNLABELLED("Unlabelled"), NORMAL("Normal day"), NIGHT("Night shift"), AFTER("Day sleep after nights"),
}

internal data class SleepEdit(
    val startDelta: Long = 0,
    val endDelta: Long = 0,
    val shift: Shift = Shift.UNLABELLED,
    val splitAfter: Long = 0,
    val awake: Long = 1800,
) {
    fun encode() = listOf(startDelta, endDelta, shift.name, splitAfter, awake).joinToString(",")
    companion object {
        fun parse(s: String?) = runCatching {
            val f = requireNotNull(s).split(',')
            SleepEdit(f[0].toLong(), f[1].toLong(), Shift.valueOf(f[2]), f[3].toLong(), f[4].toLong())
        }.getOrDefault(SleepEdit())
    }
}

internal data class Band(val count: Int, val low: Double?, val median: Double?, val high: Double?)
internal fun band(values: List<Double>, min: Int = 5): Band {
    val v = values.filter { it.isFinite() }.sorted()
    if (v.size < min) return Band(v.size, null, null, null)
    fun quantile(q: Double): Double {
        val index = (v.size - 1) * q
        val lower = index.toInt()
        return v[lower] + (v[minOf(lower + 1, v.lastIndex)] - v[lower]) * (index - lower)
    }
    return Band(v.size, quantile(0.25), quantile(0.5), quantile(0.75))
}

internal data class SleepBlock(
    val id: Long,
    val edit: SleepEdit,
    val spans: List<LongRange>,
    val pulseN: Int,
    val rmssd: Band,
) {
    val hours get() = spans.sumOf { it.last + 1 - it.first } / 3600.0
    val adequate get() = hours > 0 && pulseN * 150 >= hours * 3600 * 0.7
}

internal data class TrendHour(
    val start: Long,
    val values: Map<Series, Band>,
    val epochs: Int,
    val pulseN: Int,
    val confidence: Double?,
    val baseline: Double?,
)

internal data class LocalTrends(
    val ring: String,
    val anchor: Long,
    val epochs: List<EpochEntity>,
    val devices: List<DeviceStateEntity>,
    val hours: List<TrendHour>,
    val sleep: List<SleepBlock>,
) {
    companion object {
        fun build(
            ring: String, anchor: Long, from: Long, to: Long,
            rows: List<EpochEntity>, states: List<DeviceStateEntity>,
            edits: Map<Long, SleepEdit>, estimate: Boolean,
        ): LocalTrends {
            val epochs = rows.asSequence().filter {
                it.ringId == ring && it.counter in 1L..0xffff_ffffL && it.counter + anchor in from..to
            }.distinctBy { it.counter }.sortedBy { it.counter }.toList()
            val devices = states.asSequence().filter {
                it.ringId == ring && it.recordedAt / 1000 in from..to
            }.distinctBy { it.recordedAt }.sortedBy { it.recordedAt }.toList()
            val detected = if (estimate) SleepDetector.detect(
                epochs.map { SleepInput(it.counter, it.heartRate?.takeIf { v -> v in 30..250 }, it.motionSum) },
            ) else emptyList()
            val sleep = detected.mapIndexedNotNull { i, period ->
                val e = edits[period.startCounter] ?: SleepEdit()
                // Midpoints keep adjacent user edits disjoint. Labels always derive from the
                // corrected instants and include both dates when a sleep crosses midnight.
                val earliest = detected.getOrNull(i - 1)?.let {
                    anchor + (it.endCounter + period.startCounter) / 2
                } ?: from
                val latest = detected.getOrNull(i + 1)?.let {
                    anchor + (it.startCounter + period.endCounter) / 2
                } ?: to
                val a = maxOf(earliest, anchor + period.startCounter + e.startDelta)
                val b = minOf(latest, anchor + period.endCounter + e.endDelta)
                if (b - a < 900) return@mapIndexedNotNull null
                val spans = if (e.splitAfter >= 900 && e.awake >= 300 && e.splitAfter + e.awake <= b - a - 900)
                    listOf(a until (a + e.splitAfter), (a + e.splitAfter + e.awake) until b)
                else listOf(a until b)
                val inside = epochs.filter { r -> spans.any { anchor + r.counter in it } && (r.heartRate ?: 0) in 30..250 }
                SleepBlock(period.startCounter, e, spans, inside.size, band(inside.validHrv()))
            }
            val byHour = epochs.groupBy { (anchor + it.counter) / 3600 }
            val live = devices.groupBy { it.recordedAt / HOUR }
            // Previous seven complete days, by elapsed time. DST cannot merge two autumn hours.
            val prior = mutableListOf<Pair<Long, Double>>()
            val hours = (from / 3600..to / 3600).map { hour ->
                val rowsHere = byHour[hour].orEmpty()
                val worn = rowsHere.filter { (it.heartRate ?: 0) in 30..250 }
                val temp = live[hour].orEmpty().filter { !it.onCharger && it.skinTempA in 30.0..42.0 }
                val quarters = temp.map { it.recordedAt / (HOUR / 4) }.distinct().size
                val rest = worn.filter { it.motionSum in 1..6 }.map { requireNotNull(it.heartRate).toDouble() }
                val sleepRows = worn.filter { r -> sleep.any { block -> block.adequate &&
                    block.spans.any { anchor + r.counter in it } } }
                val rr = worn.mapNotNull { it.respiratoryRate?.takeIf { n -> n in 1.0..60.0 } }
                prior.removeAll { it.first < hour - 168 }
                val baseline = if (prior.map { it.first / 24 }.distinct().size >= 3)
                    band(prior.map { it.second }, 12).median else null
                band(rr).median?.let { prior += hour to it }
                val diff = if (baseline == null) Band(rr.size, null, null, null)
                    else band(rr.map { it - baseline })
                TrendHour(
                    hour * 3600, mapOf(
                        Series.REST to band(rest),
                        Series.RMSSD to band(sleepRows.validHrv()),
                        Series.OXYGEN to band(worn.mapNotNull { it.spo2?.takeIf { v -> v in 70..100 }?.toDouble() }),
                        Series.RESP to diff,
                        Series.TEMP to band(temp.map { it.skinTempA }),
                        Series.MOVE to band(worn.mapNotNull { it.motionSum.takeIf { v -> v in 1..1275 }?.toDouble() }),
                        Series.COVERAGE to Band(quarters, null, if (quarters == 0) null else quarters * 25.0, null),
                    ), rowsHere.size, worn.size, band(worn.map { it.confidence.toDouble() }, 1).median, baseline,
                )
            }
            return LocalTrends(ring, anchor, epochs, devices, hours, sleep)
        }

        private fun List<EpochEntity>.validHrv() =
            mapNotNull { it.hrvRmssd?.takeIf { n -> n in 1..250 }?.toDouble() }
    }

    /** One schema for original readings, annotations and derived series. Input IDs stay local. */
    fun writeCsv(out: Writer, raw: Boolean, series: Set<Series>, zone: ZoneId = ZoneId.systemDefault()) {
        out.write("ring_suffix,origin,time_utc,time_local,counter,anchor_s,field,unit,value,n,q25,q75,confidence_raw\n")
        val ringSuffix = ring.filter { it.isLetterOrDigit() }.takeLast(4)
        fun record(origin: String, atMillis: Long, counter: Long?, field: String, unit: String, value: Any?,
                   count: Int? = null, low: Double? = null, high: Double? = null, confidence: Number? = null) {
            val instant = Instant.ofEpochMilli(atMillis)
            out.write(listOf(ringSuffix, origin, instant, instant.atZone(zone).toOffsetDateTime(), counter,
                anchor, field, unit, value, count, low, high, confidence).joinToString(",") { it?.toString().orEmpty() } + "\n")
        }
        if (raw) {
            for (e in epochs) {
                fun epoch(field: String, unit: String, value: Number?) = record("ring_epoch_ch${e.channel}",
                    (e.counter + anchor) * 1000, e.counter, field, unit, value, confidence = e.confidence)
                epoch("heart_rate", "bpm", e.heartRate)
                epoch("rmssd", "ms", e.hrvRmssd)
                epoch("spo2", "%", e.spo2)
                epoch("respiratory_rate", "breaths/min", e.respiratoryRate)
                epoch("movement", "counts/epoch", e.motionSum)
            }
            for (s in devices) {
                record("descriptor", s.recordedAt, null, "skin_a", "°C", s.skinTempA)
                record("descriptor", s.recordedAt, null, "skin_b", "°C", s.skinTempB)
                record("descriptor", s.recordedAt, null, "quarter_steps", "steps", s.steps)
                record("descriptor", s.recordedAt, null, "on_charger", "boolean", s.onCharger)
            }
        }
        for (hour in hours) for (s in series) {
            val v = hour.values.getValue(s)
            record("hourly", hour.start * 1000, null, s.name, s.unit, v.median, v.count, v.low, v.high, hour.confidence)
            if (s == Series.RESP) record("hourly", hour.start * 1000, null, "baseline", s.unit, hour.baseline)
        }
        if (Series.RMSSD in series) for (block in sleep) for (span in block.spans) {
            val origin = if (block.edit == SleepEdit()) "estimated" else "edited"
            record(origin, span.first * 1000, block.id, "sleep_${block.edit.shift.name}", "seconds", span.last + 1 - span.first)
        }
    }
}
