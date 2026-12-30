package io.github.ringlink.health

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.health.connect.client.PermissionController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private data class Preview(val plan: ExportPlan, val until: Long, val details: String)

@Composable
fun HealthControls(
    exporter: HealthExporter,
    enabled: Boolean,
    setEnabled: (Boolean) -> Unit,
    estimateSleep: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    DisposableEffect(exporter) {
        val close = exporter.observe { refresh++ }
        onDispose { close() }
    }
    var granted by remember { mutableStateOf(emptySet<String>()) }
    var available by remember { mutableStateOf(exporter.isAvailable()) }
    var temperature by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var draft by remember(exporter) { mutableStateOf(exporter.plan.metrics) }
    var overnight by remember(exporter) { mutableStateOf(exporter.plan.overnight) }
    var duration by remember { mutableStateOf(0L) }
    var preview by remember(estimateSleep, temperature) { mutableStateOf<Preview?>(null) }
    val active = remember(refresh, exporter) { exporter.plan }
    val supported = ExportPlan(draft, 0, overnight).supported(temperature, estimateSleep)
    val launcher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        refresh++
        exporter.retry()
        message = "Only permitted types will be written. Check each type below."
    }
    LaunchedEffect(refresh) {
        available = exporter.isAvailable()
        temperature = available && exporter.temperatureAvailable()
        granted = try {
            exporter.granted()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = "Could not read permissions. Check Health Connect settings."
            emptySet()
        }
    }

    Text(if (enabled) "Export enabled for the saved selection" else "Export off · data stays in RingLink")
    if (enabled) {
        OutlinedButton(onClick = { setEnabled(false); preview = null; message = "" }) {
            Text("Stop all exports")
        }
    }
    if (!available) {
        Text("Health Connect unavailable on this device.")
        return
    }
    Hint("Source: RingLink • RingConn ring. Samsung Health may display only some of these records. " +
        "Keep Samsung Health primary for steps, workouts, GPS and sleep stages. " +
        "Only activity and sleep aggregates use app priority. Avoid overlapping vital signs from Samsung Health or RingConn.")
    OutlinedButton(
        enabled = !busy,
        onClick = {
            draft = Metric.watchComplement.filterTo(mutableSetOf()) { it != Metric.TEMPERATURE || temperature }
            overnight = true
            preview = null
        },
    ) { Text("Suggest overnight metrics for Galaxy Watch") }
    Hint("Edits apply after preview and confirmation. Turning a metric off leaves past records in place.")
    for (m in Metric.values()) {
        val supportedHere = (m != Metric.TEMPERATURE || temperature) && (m != Metric.SLEEP || estimateSleep)
        val status = when {
            m == Metric.TEMPERATURE && !temperature -> "Unavailable on this device"
            m == Metric.SLEEP && !estimateSleep -> "Enable local sleep estimates first"
            !enabled || m !in active.metrics -> "Off"
            exporter.permission(m) !in granted -> "Permission missing · held locally"
            else -> exporter.status(m) ?: "Waiting for verified data"
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = m in draft && supportedHere, enabled = supportedHere && !busy,
                onCheckedChange = { on -> draft = if (on) draft + m else draft - m; preview = null },
            )
            Text("${m.label}\n$status", style = MaterialTheme.typography.bodySmall)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = overnight, enabled = !busy, onCheckedChange = { overnight = it; preview = null })
        Text("Only 22:00 to 08:00 locally for HRV, SpO₂, breathing and temperature")
    }
    Hint("For day sleep after nights, leave this filter off. Heart rate is a separate, all-day choice.")
    Text("Export selected types from")
    for ((period, label) in listOf(0L to "Now", DAY to "24 hours ago", 7 * DAY to "7 days ago", 30 * DAY to "30 days ago")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = duration == period, enabled = !busy, onClick = { duration = period; preview = null })
            Text(label)
        }
    }
    Hint("This sets the start for every selected type, including retries. Earlier pending records stay local. " +
        "Choose a past date to backfill or correct that period. No ring connection is needed.")
    Button(
        modifier = Modifier.fillMaxWidth(),
        enabled = !busy && supported.isNotEmpty(),
        onClick = {
            val now = System.currentTimeMillis()
            val p = ExportPlan(supported, now - duration, overnight)
            message = ""
            busy = true
            preview = null
            scope.launch {
                try {
                    preview = Preview(p, now, exporter.preview(p, now))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    message = "Preview failed. No selection changes were saved."
                } finally {
                    busy = false
                }
            }
        },
    ) { Text(if (busy) "Checking local history…" else "Preview selection") }
    preview?.let { review ->
        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        Text("Eligible local records · ${fmt.format(Date(review.plan.since))} to ${fmt.format(Date(review.until))}")
        Hint(review.details)
        Hint("Includes future readings until stopped. Matching IDs are updated. " +
            "A replaced sleep estimate can be retired only after its replacement succeeds.")
        Button(onClick = {
            val missing = review.plan.metrics.mapTo(mutableSetOf()) { exporter.permission(it) } - granted
            exporter.applyPlan(review.plan)
            setEnabled(true)
            preview = null
            message = "Saved. Export queued for authorised types."
            if (missing.isEmpty()) {
                exporter.retry()
            } else {
                try {
                    launcher.launch(missing)
                } catch (_: Exception) {
                    message = "Check app permissions in Health Connect. Granted types will still export."
                    exporter.retry()
                }
            }
        }) { Text("Save selection and allow export") }
    }
    if (enabled) {
        OutlinedButton(onClick = {
            val missing = exporter.permissions - granted
            if (missing.isNotEmpty()) {
                runCatching { launcher.launch(missing) }.onFailure {
                    message = "Check app permissions in Health Connect."
                }
            }
            refresh++
            exporter.retry()
        }) { Text("Retry saved selection from local data") }
    }
    if (message.isNotBlank()) Hint(message)
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall)
}
