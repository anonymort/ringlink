package io.github.ringlink.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.ringlink.data.DeviceStateEntity
import io.github.ringlink.data.EpochEntity
import io.github.ringlink.health.LocalTrends
import io.github.ringlink.health.Series
import io.github.ringlink.health.Shift
import io.github.ringlink.health.SleepBlock
import io.github.ringlink.health.SleepEdit
import io.github.ringlink.health.band
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private fun time(seconds: Long) = DateTimeFormatter.ofPattern("d MMM HH:mm z")
    .format(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()))

private fun Double?.fmt() = if (this == null) "—" else "%.1f".format(this)

@Composable
private fun Caption(value: String) = Text(value, style = MaterialTheme.typography.bodySmall)

@Composable
internal fun TrendPanels(vm: MainViewModel, rows: List<EpochEntity>, states: List<DeviceStateEntity>) {
    val ui by vm.ui.collectAsState()
    val selected by vm.selectedRing.collectAsState()
    val window by vm.selectedWindow.collectAsState()
    val rings = remember(rows) { rows.map { it.ringId }.distinct() }
    val ring = selected ?: rings.singleOrNull()
    if (ring == null) {
        Text("Select one ring for sleep, shift comparisons and CSV.")
        return
    }
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("sleep-edits", Context.MODE_PRIVATE) }
    var revision by remember(ring) { mutableIntStateOf(0) }
    var trends by remember(ring, window) { mutableStateOf<LocalTrends?>(null) }
    LaunchedEffect(rows, states, revision, ring, window, ui.estimateSleep) {
        val (a, b) = vm.windowBounds()
        val anchor = vm.timeOf(0)
        trends = withContext(Dispatchers.Default) {
            val edits = prefs.all.entries.mapNotNull { (key, value) ->
                if (!key.startsWith("$ring/")) return@mapNotNull null
                val id = key.substringAfter('/').toLongOrNull() ?: return@mapNotNull null
                id to SleepEdit.parse(value as? String)
            }.toMap()
            LocalTrends.build(ring, anchor, a, b, rows, states, edits, ui.estimateSleep)
        }
    }
    val data = trends ?: return
    val last = data.sleep.lastOrNull()
    SectionCard("Morning summary · ${vm.ringOf(ring).shortName}") {
        if (last == null) {
            Text("No estimated sleep in this window.")
        } else {
            Text(last.spans.joinToString("\n") { "${time(it.first)} – ${time(it.last + 1)}" })
            if (last.adequate) {
                Text("${last.hours.fmt()} h estimated sleep · median RMSSD ${last.rmssd.median.fmt()} ms")
                Caption("${last.pulseN} pulse readings · ${last.rmssd.count} RMSSD readings")
            } else Caption("Sparse pulse data. No sleep comparison available for this period.")
        }
        Caption("Local estimates from movement and pulse. No sleep stages, continuous waveform, blood pressure or clinical desaturation index.")
    }
    HourlyTrends(data)
    if (data.sleep.isNotEmpty()) {
        ShiftComparison(data.sleep) { id, edit ->
            prefs.edit().putString("$ring/$id", edit.encode()).apply()
            revision++
        }
    }
    TrendExport(data)
}

@Composable
private fun HourlyTrends(data: LocalTrends) {
    var selected by remember { mutableStateOf(Series.REST) }
    val values = remember(data, selected) { data.hours.map { it.values.getValue(selected) } }
    val newest = values.indexOfLast { it.median != null }.takeIf { it >= 0 } ?: values.lastIndex
    var i by remember(data.ring, selected, values.size) { mutableIntStateOf(newest) }
    val hour = data.hours[i]
    val at = values[i]
    val color = MaterialTheme.colorScheme.primary
    val neutral = MaterialTheme.colorScheme.outline
    SectionCard("Hourly trends") {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Series.entries.forEach { s ->
                FilterChip(selected == s, onClick = { selected = s }, label = { Text(s.label) })
            }
        }
        val limits = values.flatMap { listOfNotNull(it.low, it.median, it.high) }
        if (limits.isNotEmpty()) {
            val lo = limits.min()
            val hi = limits.max()
            Caption("${lo.fmt()} – ${hi.fmt()} ${selected.unit} · median and middle 50% · ${values.count { it.median == null }} h with insufficient data")
            Canvas(Modifier.fillMaxWidth().height(90.dp)) {
                val width = size.width / values.size
                fun y(v: Double): Float = size.height * (0.92f - 0.84f * ((v - lo) / (hi - lo).coerceAtLeast(0.01)).toFloat())
                val xSelected = (i + 0.5f) * width
                drawLine(neutral, Offset(xSelected, 0f), Offset(xSelected, size.height), 1.dp.toPx())
                values.forEachIndexed { j, v ->
                    val x = (j + 0.5f) * width
                    val mid = v.median
                    if (mid != null) {
                        drawLine(color, Offset(x, y(v.low ?: mid)), Offset(x, y(v.high ?: mid)), width.coerceIn(1f, 4f))
                        drawCircle(color, (width / 2).coerceIn(1f, 6f), Offset(x, y(mid)))
                    }
                }
            }
            if (values.size > 1) {
                Slider(i.toFloat(), onValueChange = { i = it.toInt() }, valueRange = 0f..values.lastIndex.toFloat())
            }
        } else {
            Caption("No hourly values meet the sample threshold.")
        }
        Text("${time(hour.start)} · ${at.median.fmt()} ${selected.unit}")
        Caption("n = ${at.count} · ${hour.epochs}/24 epochs · about ${(hour.pulseN * 2.5).coerceAtMost(60.0).fmt()} min with pulse · raw confidence ${hour.confidence.fmt()}")
        if (selected == Series.RESP) Caption("Baseline ${hour.baseline.fmt()} breaths/min. Requires 12 valid prior hours on at least three UTC dates in the past week.")
        if (selected == Series.COVERAGE) Caption("n counts quarters with a warm, undocked reading. Coverage is a proxy for step capture. A missing quarter has no step total.")
        if (selected == Series.RMSSD) Caption("Includes daytime sleep after shifts. Only periods with pulse in at least 70% of expected epochs contribute.")
        Caption("At least five samples per hourly median. Pulse is a proxy for wear. The raw confidence byte has no validated scale. Edge hours can be partial.")
    }
}

@Composable
private fun ShiftComparison(periods: List<SleepBlock>, save: (Long, SleepEdit) -> Unit) {
    var selected by remember { mutableStateOf<Long?>(null) }
    val block = periods.firstOrNull { it.id == selected } ?: periods.last()
    val edit = block.edit
    SectionCard("Sleep and shifts") {
        Caption("Local annotations only. Raw readings and Health Connect stay unchanged. Assign a shift label to compare periods.")
        for (kind in Shift.entries.drop(1)) {
            val group = periods.filter { it.edit.shift == kind && it.adequate }
            val duration = band(group.map { it.hours }, 3)
            val rmssd = band(group.mapNotNull { it.rmssd.median }, 3)
            Caption("${kind.label} · n = ${duration.count} · ${duration.median.fmt()} h · ${rmssd.median.fmt()} ms RMSSD (n = ${rmssd.count})")
        }
        Caption("Medians need three periods per group. Differences do not establish a cause.")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            periods.asReversed().forEach { p ->
                FilterChip(selected = p.id == block.id, onClick = { selected = p.id }, label = { Text(time(p.spans.first().first)) })
            }
        }
        Text(block.spans.joinToString("\n") { "${time(it.first)} – ${time(it.last + 1)}" })
        Caption("${block.hours.fmt()} h · ${block.pulseN} pulse samples · ${block.rmssd.count} RMSSD samples")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Shift.entries.forEach { kind ->
                FilterChip(selected = edit.shift == kind, onClick = { save(block.id, edit.copy(shift = kind)) }, label = { Text(kind.label) })
            }
        }
        val duration = block.spans.last().last + 1 - block.spans.first().first
        fun update(next: SleepEdit) = save(block.id, next)
        Adjust("Start", true, duration > 1800) { update(edit.copy(startDelta = edit.startDelta + it)) }
        Adjust("End", duration > 1800, true) { update(edit.copy(endDelta = edit.endDelta + it)) }
        if (block.spans.size > 1) {
            Adjust("Break start", edit.splitAfter > 900, edit.splitAfter + edit.awake <= duration - 1800) {
                update(edit.copy(splitAfter = edit.splitAfter + it))
            }
            Adjust("Awake time", edit.awake > 900, edit.splitAfter + edit.awake <= duration - 1800) {
                update(edit.copy(awake = edit.awake + it))
            }
            TextButton(onClick = { update(edit.copy(splitAfter = 0, awake = 1800)) }) { Text("Join periods") }
        } else if (duration >= 3600) {
            TextButton(onClick = { update(edit.copy(splitAfter = (duration - 1800) / 2, awake = 1800)) }) { Text("Split around a waking break") }
        }
        TextButton(onClick = { update(SleepEdit()) }) { Text("Reset this estimate") }
    }
}

@Composable
private fun Adjust(label: String, earlier: Boolean, later: Boolean, change: (Long) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        TextButton(onClick = { change(-900) }, enabled = earlier) { Text("−15 min") }
        TextButton(onClick = { change(900) }, enabled = later) { Text("+15 min") }
    }
}

private data class CsvSelection(val data: LocalTrends, val raw: Boolean, val series: Set<Series>)

@Composable
private fun TrendExport(data: LocalTrends) {
    var raw by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<Series>()) }
    var pending by remember { mutableStateOf<CsvSelection?>(null) }
    var status by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val request = pending
        pending = null
        if (uri != null && request != null) scope.launch {
            status = withContext(Dispatchers.IO) {
                runCatching {
                    requireNotNull(resolver.openOutputStream(uri, "wt")).bufferedWriter().use { out ->
                        request.data.writeCsv(out, request.raw, request.series)
                    }
                }.fold({ "CSV saved" }, { "Export incomplete. Check the destination." })
            }
        }
    }
    SectionCard("Export this ring and period") {
        Caption("Plaintext CSV contains personal health data and a ring suffix. Choose a private location. Sleep RMSSD includes period and shift labels.")
        FilterChip(selected = raw, onClick = { raw = !raw }, label = { Text("Original readings and counters") })
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Series.entries.forEach { s ->
                FilterChip(s in selected, onClick = { selected = if (s in selected) selected - s else selected + s }, label = { Text(s.label) })
            }
        }
        Button(onClick = {
            pending = CsvSelection(data, raw, selected)
            picker.launch("ringlink-selection-${System.currentTimeMillis()}.csv")
        }, enabled = pending == null && (raw || selected.isNotEmpty())) { Text("Choose CSV destination") }
        if (status.isNotEmpty()) Caption(status)
    }
}
