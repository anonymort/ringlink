package io.github.ringlink.ui

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Instances
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.github.ringlink.ble.RingService
import io.github.ringlink.data.CollectionPolicy
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

private const val DAY = 86400000L
private fun calendars(c: Context) = buildList {
    c.contentResolver.query(Calendars.CONTENT_URI, arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME),
        "visible=1", null, null)?.use { rows ->
        while (rows.moveToNext()) add(rows.getLong(0) to (rows.getString(1) ?: "Calendar"))
    }
}

private fun preview(c: Context, id: Long, minHours: Int, delay: Int, hours: Int) = buildList {
    val now = System.currentTimeMillis()
    val uri = Instances.CONTENT_URI.buildUpon()
    ContentUris.appendId(uri, now - DAY)
    ContentUris.appendId(uri, now + 14 * DAY)
    c.contentResolver.query(uri.build(), arrayOf(Instances.BEGIN, Instances.END),
        "calendar_id=? AND allDay=0 AND (${Instances.STATUS} IS NULL OR ${Instances.STATUS}!=2)", arrayOf(id.toString()), "begin ASC")?.use { rows ->
        while (rows.moveToNext()) {
            val start = rows.getLong(0)
            val end = rows.getLong(1)
            if (end-start !in minHours*3600000L..DAY) continue
            val from = end + delay*60000L
            val to = from + hours*3600000L
            if (to > now) add(from to to)
        }
    }
}.distinct().take(50)

@Composable
internal fun CalendarControls() {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val p = remember { CollectionPolicy(c) }
    var choices by remember { mutableStateOf(emptyList<Pair<Long,String>>()) }
    var selected by remember { mutableStateOf<Long?>(null) }
    var minimum by remember { mutableIntStateOf(8) }
    var delay by remember { mutableIntStateOf(60) }
    var length by remember { mutableIntStateOf(7) }
    var saved by remember { mutableStateOf(p.shifts()) }
    var pending by remember { mutableStateOf<List<Pair<Long,Long>>?>(null) }
    var note by remember { mutableStateOf("") }
    fun load() {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { calendars(c) } }
                .onSuccess { choices = it; note = if (it.isEmpty()) "No visible calendars" else "Choose a rota calendar" }
                .onFailure { note = "Calendar unavailable. Manual protection still works." }
        }
    }
    val grant = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) load() else note = "No access. Use manual sleep instead."
    }
    fun apply(windows: List<Pair<Long,Long>>) {
        p.shifts(windows)
        saved = p.shifts()
        pending = null
        choices = emptyList()
        selected = null
        RingService.applyPolicy(c)
        note = if (windows.isEmpty()) "Removed locally" else "Saved locally. Refresh after swaps or cancellations."
    }
    fun label(v: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(v))
    SectionCard("Sleep after a shift") {
        Text("Read a rota calendar on this phone. Preview the next 14 days. Only selected protection times are kept. These one-off holds add to your normal schedule and do not update automatically.")
        if (saved.isNotEmpty()) {
            Text("Next hold: ${label(saved.first().first)} – ${label(saved.first().second)}")
            TextButton(onClick = { apply(emptyList()) }) { Text("Disconnect and clear ${saved.size} holds") }
        }
        TextButton(onClick = {
            if (c.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) load()
            else grant.launch(Manifest.permission.READ_CALENDAR)
        }) { Text("Read local calendars") }
        Text(note)
        choices.forEach { (id, title) ->
            TextButton(onClick = { selected = id; pending = null }) { Text(if (selected == id) "Selected · $title" else title) }
        }
        selected?.let { id ->
            StepChoice("Shift at least", "$minimum h") { minimum = (minimum+it).coerceIn(1,20); pending=null }
            StepChoice("After shift", "$delay min") { delay = (delay+15*it).coerceIn(0,240); pending=null }
            StepChoice("Protect for", "$length h") { length = (length+it).coerceIn(1,16); pending=null }
            OutlinedButton(onClick = {
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { preview(c,id,minimum,delay,length) } }
                        .onSuccess { pending = it; note = if (it.isEmpty()) "No matching shifts" else "Remove any unwanted holds before saving." }
                        .onFailure { pending = null; note = "Cannot read shifts. Check calendar permission." }
                }
            }) { Text("Preview after-shift holds") }
        }
        pending?.let { windows ->
            if (windows.zipWithNext().any { it.first.second > it.second.first }) Text("Overlaps will be protected together.")
            windows.forEach { w ->
                TextButton(onClick = { pending = windows - w }) { Text("${label(w.first)} – ${label(w.second)}  Remove") }
            }
            if (windows.isNotEmpty()) Button(onClick = { apply(windows) }) { Text("Replace saved holds") }
        }
    }
}
