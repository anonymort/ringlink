package io.github.ringlink.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import io.github.ringlink.data.Coverage
import io.github.ringlink.data.EpochEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val rows by vm.visibleHistory.collectAsState()
    val rings by vm.ringsInWindow.collectAsState()
    val selectedRing by vm.selectedRing.collectAsState()
    val states by vm.deviceStates.collectAsState()
    val summary by vm.summary.collectAsState()
    val window by vm.selectedWindow.collectAsState()
    val service by vm.service.collectAsState()

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HistoryWindow.entries.forEach { w ->
                FilterChip(
                    selected = w == window,
                    onClick = { vm.selectWindow(w) },
                    label = { Text(w.label) },
                )
            }
        }

        if (rings.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = selectedRing == null,
                    onClick = { vm.selectRing(null) },
                    label = { Text("All rings") },
                )
                rings.forEach { ring ->
                    FilterChip(
                        selected = selectedRing == ring.address,
                        onClick = { vm.selectRing(ring.address) },
                        label = { Text(ring.shortName) },
                    )
                }
            }
        }

        val verified by produceState(false, rows, service.lastSyncAt) { value = vm.verified() }
        if (rows.isNotEmpty() && !verified) {
            Text("Clock unverified. Trends are paused. The original counters remain available in the full CSV.")
            return@Column
        }
        SourcesCard(vm)

        if (rows.isEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("No data in this window", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Sync the ring to pull its history. Note the ring only hands each record " +
                            "over once, so anything the vendor app already collected is gone from " +
                            "the ring.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            return@Column
        }

        TrendPanels(vm, rows, states)

        summary?.let { s ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Summary", style = MaterialTheme.typography.titleMedium)
                    Text("${s.samples} records")
                    s.avgHeartRate?.let {
                        Text("Heart rate  ${it.toInt()} avg  ·  ${s.minHeartRate}–${s.maxHeartRate} bpm")
                    }
                    s.avgHrv?.let { Text("HRV  ${it.toInt()} ms avg") }
                    s.avgSpo2?.let { Text("SpO₂  ${it.toInt()}% avg  ·  low ${s.minSpo2}%") }
                    s.avgRespiratoryRate?.let { Text("Respiratory  ${"%.1f".format(it)} /min avg") }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Sparkline(
                    title = "Heart rate",
                    points = rows.points(vm) { it.heartRate?.toFloat() },
                    unit = "bpm",
                    color = ChartColors.heartRate,
                )
                Sparkline(
                    title = "SpO₂",
                    points = rows.points(vm) { it.spo2?.toFloat() },
                    unit = "%",
                    color = ChartColors.spo2,
                )
                Sparkline(
                    title = "HRV (RMSSD)",
                    points = rows.points(vm) { it.hrvRmssd?.toFloat() },
                    unit = "ms",
                    color = ChartColors.hrv,
                )
                Sparkline(
                    title = "Respiratory rate",
                    points = rows.points(vm) { it.respiratoryRate?.toFloat() },
                    unit = "/min",
                    color = ChartColors.respiratory,
                )
            }
        }

        Text(
            "Blank intervals have no usable samples. The ring does not record every metric in every epoch.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/**
 * Which ring recorded which stretch of the window.
 *
 * Both rings write records all the time, worn or not, so the honest answer is the one the pulse
 * gives: a ring is the source only where it measured one. Drawn on the window's own time axis, one
 * strip per ring, with the most recent stretches spelled out underneath.
 */
@Composable
private fun SourcesCard(vm: MainViewModel) {
    val spans by vm.coverage.collectAsState()
    if (spans.isEmpty()) return
    val ringIds = spans.map { it.ringId }.distinct().sorted()
    val colorOf = { id: String -> ChartColors.rings[ringIds.indexOf(id) % ChartColors.rings.size] }
    val (from, to) = vm.windowBounds()
    val totals = Coverage.totals(spans)
    val format = remember { SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Which ring recorded what", style = MaterialTheme.typography.titleMedium)

            ringIds.forEach { id ->
                val ring = vm.ringOf(id)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(ring.shortName, Modifier.width(56.dp), style = MaterialTheme.typography.bodyMedium)
                    Canvas(
                        Modifier
                            .weight(1f)
                            .height(14.dp),
                    ) {
                        val span = (to - from).coerceAtLeast(1).toFloat()
                        drawRect(color = Color.Gray.copy(alpha = 0.15f), size = size)
                        spans.filter { it.ringId == id }.forEach { s ->
                            val start = vm.timeOf(s.startCounter).coerceIn(from, to)
                            val end = vm.timeOf(s.endCounter).coerceIn(from, to)
                            if (end <= start) return@forEach
                            val x0 = (start - from) / span * size.width
                            val x1 = (end - from) / span * size.width
                            drawRect(
                                color = colorOf(id),
                                topLeft = Offset(x0, 0f),
                                size = Size((x1 - x0).coerceAtLeast(1.5f), size.height),
                            )
                        }
                    }
                    Text(
                        "%d h".format((totals[id] ?: 0L) / 3600),
                        Modifier.width(52.dp).padding(start = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            spans.sortedByDescending { it.startCounter }.take(RECENT_SPANS).forEach { s ->
                val ring = vm.ringOf(s.ringId)
                Text(
                    "${format.format(Date(vm.timeOf(s.startCounter) * 1000))} – " +
                        "${format.format(Date(vm.timeOf(s.endCounter) * 1000))}  ·  " +
                        "${ring.shortName}  ·  %.1f h".format(s.seconds / 3600.0),
                    style = MaterialTheme.typography.bodySmall,
                    color = colorOf(s.ringId),
                )
            }

            Text(
                "A ring counts as the source only where it measured a pulse. A ring in its case " +
                    "or on a table still writes empty records, and those are not shown as data.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private const val RECENT_SPANS = 6

/** Project stored rows onto a chart series, dropping epochs where the field was not measured. */
private inline fun List<EpochEntity>.points(
    vm: MainViewModel,
    select: (EpochEntity) -> Float?,
): List<Point> = mapNotNull { row ->
    select(row)?.let { Point(vm.timeOf(row.counter), it, source = row.ringId) }
}
