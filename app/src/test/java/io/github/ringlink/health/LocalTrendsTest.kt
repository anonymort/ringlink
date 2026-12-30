package io.github.ringlink.health

import io.github.ringlink.data.EpochEntity
import java.io.StringWriter
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class LocalTrendsTest {
    private val anchor = 1_577_808_000L
    private val from = Instant.parse("2026-10-25T00:00:00Z").epochSecond
    private fun row(index: Int, asleep: Boolean = false) = EpochEntity("ring1", from - anchor + index * 150L,
        0, "vitals", if (asleep) 55 else 80, 40, 88, 14.0, 98, if (asleep) 5 else 90)
    private fun build(rows: List<EpochEntity>, edits: Map<Long, SleepEdit> = emptyMap()) =
        LocalTrends.build("ring1", anchor, from, from + 24 * 3600, rows, emptyList(), edits, true)

    @Test fun duplicatesNullsRawOutliersAndEmptyHoursStayDistinct() {
        val rows = (0..10).map { row(it) }
        val result = build(rows + rows + row(12).copy(spo2 = 255) + row(13).copy(spo2 = null) + row(14).copy(ringId = "ring2"))
        assertEquals(13, result.epochs.size)
        assertEquals(11, result.hours.first().values.getValue(Series.OXYGEN).count)
        assertNull(result.hours.last().values.getValue(Series.OXYGEN).median)
        assertNull(result.hours.first().values.getValue(Series.RESP).median)
        assertNull(result.hours.first().values.getValue(Series.COVERAGE).median)
        assertNull(band(listOf(90.0, 99.0)).median)
    }

    @Test fun sleepNeverBridgesAnUnobservedHour() {
        val rows = (0 until 24 * 24).filter { it !in 96..119 }.map { row(it, it in 48..171) }
        val result = build(rows)
        assertEquals(2, result.sleep.size)
        assertTrue(result.sleep.all { it.hours < 3.0 })
    }

    @Test fun splitAndDayShiftEditsOnlyChangeLocalAnalysis() {
        val rows = (0 until 24 * 24).map { row(it, it in 48..191) }
        val block = build(rows).sleep.single()
        val edit = SleepEdit(900, -900, Shift.AFTER, 3600, 1800)
        val result = build(rows, mapOf(block.id to SleepEdit.parse(edit.encode())))
        assertEquals(2, result.sleep.single().spans.size)
        assertEquals(block.hours - 1.0, result.sleep.single().hours, 0.001)
        assertEquals(Shift.AFTER, result.sleep.single().edit.shift)
        assertEquals(rows, result.epochs)
    }

    @Test fun repeatedAutumnHourHasSeparateOffsetsAndCsvProvenance() {
        val result = build((0..47).map { row(it) })
        val csv = StringWriter()
        result.writeCsv(csv, true, setOf(Series.OXYGEN), ZoneId.of("Europe/London"))
        assertTrue(csv.toString().contains("2026-10-25T01:00+01:00"))
        assertTrue(csv.toString().contains("2026-10-25T01:00Z"))
        assertTrue(csv.toString().contains(",${row(0).counter},$anchor,heart_rate,bpm,80"))
        assertFalse(csv.toString().contains(",REST,"))
    }
}
