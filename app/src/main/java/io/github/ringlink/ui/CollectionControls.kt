package io.github.ringlink.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.ringlink.BuildConfig
import io.github.ringlink.backup.RecoveryKey
import io.github.ringlink.ble.RingService
import io.github.ringlink.ble.Handover
import io.github.ringlink.ble.LinkPhase
import io.github.ringlink.data.CollectionPolicy
import io.github.ringlink.data.Settings
import kotlinx.coroutines.*
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.text.DateFormat
import java.util.Date

@Composable
internal fun CollectorCard(vm: MainViewModel, state: RingService.State, ui: UiState, grant: () -> Unit) {
    val c = LocalContext.current
    val policy = remember { CollectionPolicy(c) }
    val settings = remember { Settings(c) }
    var dialog by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(15_000); tick++ } }
    fun changed() { tick++; RingService.applyPolicy(c); vm.refresh() }
    val window = remember(tick, ui.rings) { policy.protectedTime() }
    val bt = Build.VERSION.SDK_INT < 31 || c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    val scan = Build.VERSION.SDK_INT < 31 || c.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    val powered = bt && runCatching { c.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled == true }.getOrDefault(false)
    val now = ZonedDateTime.now()
    val active = policy.canConnect()
    val temporary = policy.setupRemaining() > 0
    val hold = !window.permits(now, temporary)
    val selected = ui.rings.isNotEmpty()
    val live = state.rings.filter { r -> ui.rings.any { it.address == r.address } }
    val ready = active && live.any { it.connected }
    val failed = live.filter { it.connected && it.sync.failure != null }
    val phase = live.firstOrNull { !it.connected }?.phase ?: LinkPhase.DISCONNECTED
    val busy = phase in listOf(LinkPhase.CONNECTING, LinkPhase.DISCOVERING, LinkPhase.SUBSCRIBING)
    val official = "com.gdjztech.ringconn"
    val conflict = remember(ui.refreshId, tick) {
        Build.VERSION.SDK_INT >= 31 && c.packageManager.checkPermission(Manifest.permission.BLUETOOTH_CONNECT, official) == PackageManager.PERMISSION_GRANTED
    }
    var more by remember(ui.rings) { mutableStateOf(false) }
    var other by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    LaunchedEffect(conflict, ready, busy) { notice = "" }
    var review by remember { mutableStateOf(emptyList<String>()) }
    val devices = ui.rings.map { it.address }
    fun open(intent: Intent) {
        runCatching { c.startActivity(intent) }.onFailure { notice = "Open Settings → Apps on your phone." }
    }
    fun details(pkg: String) = open(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
    val title = when {
        !bt -> "Allow Nearby devices"
        !powered -> "Bluetooth is off"
        !selected -> "Choose your ring"
        conflict && !ready -> "Release the ring from RingConn"
        hold -> "Sleep protection is on"
        !active -> "Ready to connect"
        state.syncing -> "Syncing with the ring…"
        ready && failed.isNotEmpty() -> "Bluetooth connected · sync failed"
        ready && live.none { it.connected && it.sync.successAt > 0 } -> "Bluetooth connected · awaiting first sync"
        ready -> "Connected to RingLink"
        else -> Handover.label(phase)
    }
    SectionCard(title) {
        if (!bt) {
            Text("Allow Nearby devices so RingLink can see paired rings. Notifications are optional.")
            Button(onClick = grant) { Text("Allow Nearby devices") }
            TextButton(onClick = { details(c.packageName) }) { Text("Open RingLink permissions") }
        } else if (!powered) {
            Button(onClick = { open(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }) { Text("Open Bluetooth settings") }
        } else {
            if (selected) Text(ui.rings.joinToString { it.name })
            if (ready && !state.syncing && failed.isNotEmpty()) {
                failed.forEach { Text("${it.name} · ${it.sync.failure}") }
                if (failed.any { it.sync.initialTimeout }) {
                    Text(if (failed.any { it.sync.initialTimeout && it.sync.compatibility })
                        "Compatibility mode also timed out. Pause RingLink and use RingConn to protect your history."
                    else "Retry will reconnect with Android’s default Bluetooth settings. Keep the ring paired and near the phone. A successful sync can transfer history away from RingConn.")
                } else if (failed.any { it.sync.sessionFailed }) {
                    Text("The last attempt stopped before reading history. Keep the ring paired and close to the phone. If this repeats, pause RingLink and use RingConn to protect your history.")
                }
                Button(onClick = { vm.syncNow() }, enabled = state.measuring == null) {
                    Text(when {
                        devices.size > 1 -> "Retry sync for all rings"
                        failed.any { it.sync.initialTimeout } -> "Reconnect and sync"
                        else -> "Retry sync"
                    })
                }
            }
            if (!selected || more) {
                Text("Select your existing ring first. This saves it here without reading history or changing the pairing.")
                val available = ui.candidates + ui.discovered.filter { it.address !in devices }.map { BondedRing(it.name, it.address, bonded = false) }
                available.filter { it.recognised || other }.distinctBy { it.address }.forEach { ring ->
                    val origin = when {
                        ring.connected -> "Connected to phone"
                        ring.bonded -> "Paired"
                        else -> "Nearby"
                    }
                    OutlinedButton(onClick = { vm.addRing(ring) }, modifier = Modifier.fillMaxWidth()) {
                        Text("${ring.name} · $origin · ${ring.address.takeLast(5)}")
                    }
                }
                if (ui.candidates.any { !it.recognised }) {
                    TextButton(onClick = { other = !other }) { Text(if (other) "Hide other devices" else "My ring was renamed") }
                    if (other) Text("Only choose a device you recognise as your RingConn.")
                }
                if (!scan) Button(onClick = grant) { Text("Allow scanning") }
                else if (ui.scanning) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(onClick = vm::stopScan) { Text("Stop searching") }
                } else OutlinedButton(onClick = vm::startScan) { Text("Scan for my ring") }
                ui.scanNote?.let { Text(it) }
            }
            if (conflict || (!ready && (!active || phase == LinkPhase.BACKOFF || phase == LinkPhase.RECONNECTING))) {
                Text(if (conflict) "RingConn still has Nearby devices access. Finish syncing there, then open its settings, deny Nearby devices under Permissions and tap Force stop. Keep it paired." else "If RingConn was using your ring, finish syncing there, deny it Nearby devices and force stop it. Keep the pairing.")
                OutlinedButton(onClick = { details(official) }) { Text("Open RingConn settings") }
            }
            if (conflict && active) Text("Pause RingLink before returning to the official app.")
            if (selected && !conflict) {
                if (hold && !window.permits(now, true)) {
                    Text(if (window.manual) "Turn off the manual hold below to connect." else "An imported shift protects this time. Remove the hold in Settings or wait until it ends.")
                } else if (!active || hold) {
                    if (hold) Text("The normal schedule is blocking Bluetooth. You can connect for 10 minutes without changing your schedule.")
                    Button(onClick = { review = devices; dialog = true }) {
                        Text(if (hold) "Connect for 10 minutes" else "Connect my ring")
                    }
                } else if (live.count { it.connected } < devices.size) {
                    live.filterNot { it.connected }.forEach { r -> r.recovery?.let { Text(it) } }
                    if (busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Keep the ring close and off charge. Allow up to 50 seconds.")
                    } else {
                        Text("Lift the ring out of its case and hold it near the phone. A retry starts a fresh Bluetooth connection.")
                        Button(onClick = { vm.stopScan(); vm.connect(); notice = "Connection requested. If nothing changes, check Bluetooth and RingConn access." }) { Text("Retry connection now") }
                    }
                }
                if (temporary) {
                    Text("Temporary connection · ${(policy.setupRemaining()+59999)/60000} min remaining")
                    TextButton(onClick = { policy.setup(false); changed() }) { Text("Resume sleep protection now") }
                }
            }
            if (selected) TextButton(onClick = { more = !more }) { Text(if (more) "Hide device list" else "Choose another ring") }
            if (!ready && !busy && notice.isNotEmpty()) Text(notice)
            if (!ready) TextButton(onClick = { vm.refresh(); tick++; notice = "Bluetooth status refreshed" }) { Text("Check again") }
        }
        if (active) OutlinedButton(onClick = { policy.allow(false); changed() }) { Text("Pause and disconnect") }
        val next = window.nextChange(ZonedDateTime.now())
        Text(if (window.manual) "Manual hold until released" else
            next?.let { (if (window.active(now)) "Protection ends " else "Protection starts ") +
                it.format(DateTimeFormatter.ofPattern("EEE HH:mm z")) } ?: "No automatic hold")
        ToggleRow("Manual sleep hold", window.manual) { policy.manual(it); changed() }
        TextButton(onClick = { edit = !edit }) { Text("Sleep schedule and battery") }
        if (edit) {
            Text("Local time. Equal hours turn off the recurring hold.")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { settings.quietFromHour = 23; settings.quietToHour = 9; changed() }) { Text("Normal") }
                OutlinedButton(onClick = { settings.quietFromHour = 9; settings.quietToHour = 17; changed() }) { Text("Night shift") }
            }
            StepChoice("From", "%02d:00".format(window.from)) { settings.quietFromHour = (window.from + it + 24) % 24; changed() }
            StepChoice("Until", "%02d:00".format(window.to)) { settings.quietToHour = (window.to + it + 24) % 24; changed() }
            StepChoice("Sync every", "${policy.intervalMs()/3600000} h") { policy.hours((policy.intervalMs()/3600000).toInt() + it); changed() }
            ToggleRow("Cache for 2 min instead of 1", policy.statusGapMs() == 120000L) { policy.economy(it); changed() }
            Text("For missed background updates, select Battery → Unrestricted and add RingLink to Never sleeping apps if available. This may use more battery. Leave global power controls on.")
            TextButton(onClick = { c.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${c.packageName}"))) }) { Text("Open app settings") }
            Text("Returning to RingConn? Back up here, pause, deny RingLink Nearby devices and force stop it. Restore RingConn access. Transferred records may never reappear there.")
            Text("Notifications alone are disabled until this firmware is proven to preserve the official history.")
        }
    }
    LaunchedEffect(devices, bt, powered, conflict, hold) { dialog = false }
    if (dialog && review == devices && bt && powered && !conflict && window.permits(now,true)) AlertDialog(onDismissRequest = { dialog = false },
        title = { Text("Use RingLink as your only collector?") },
        text = { Text("Connecting to ${ui.rings.joinToString { it.name }} can immediately remove history from the ring. The official app may miss it permanently. Confirm that you have finished the official sync, stopped RingConn and selected the intended rings. Only use expendable data. ${if (hold) "The scheduled hold resumes after 10 minutes. Standalone collection resumes when the hold ends unless you pause." else ""}") },
        confirmButton = { TextButton(onClick = { dialog = false
            vm.stopScan()
            if (settings.rings.map { it.address } == review) {
                policy.allow(true)
                if (hold) policy.setup(true)
                changed()
            } }) { Text(if (hold) "Start 10 minutes" else "Start standalone") } },
        dismissButton = { TextButton(onClick = { dialog = false }) { Text("Cancel") } })
}

@Composable
internal fun StepChoice(title: String, value: String, adjust: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        TextButton(onClick = { adjust(-1) }) { Text("−") }
        Text(value)
        TextButton(onClick = { adjust(1) }) { Text("+") }
    }
}

@Composable
internal fun Diagnostics(state: RingService.State, vm: MainViewModel) {
    val c = LocalContext.current
    val verified by produceState(false, state.lastSyncAt, state.syncing) {
        value = withContext(Dispatchers.IO) { vm.verified() }
    }
    val oneUi = runCatching { Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null) }
        .getOrNull()?.let { "${(it - 90000) / 10000}.${it / 100 % 100}" } ?: "check About phone"
    val report = buildString {
        appendLine("RingLink ${BuildConfig.VERSION_NAME} · ${Build.MODEL}")
        appendLine("Android ${Build.VERSION.RELEASE} · One UI $oneUi")
        appendLine(if (verified) "Clock verified" else "Record times provisional")
        state.rings.forEachIndexed { index, r ->
            appendLine("Ring ${index + 1} · ${r.phase.name} · firmware ${r.info?.firmware?.takeIf { it.matches(Regex("[A-Za-z0-9.-]{1,20}")) } ?: "unknown"}")
            appendLine(r.sync.summary())
            r.recovery?.let { appendLine(it) }
            appendLine(r.metrics.summary())
        }
    }
    SectionCard("Connection diagnostics") {
        Text(report, style = MaterialTheme.typography.bodySmall)
        state.rings.forEach { r ->
            fun time(ms: Long) = if (ms <= 0) "–" else DateFormat.getDateTimeInstance().format(Date(ms))
            Text("Connected ${time(r.sync.connectedAt)}\nAttempt ${time(r.sync.attemptedAt)}\nSuccess ${time(r.sync.successAt)}\nLatest sample ${time(r.sync.newestAt)}", style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = {
            c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report), "Share preview above"))
        }) { Text("Share diagnostics without dates") }
    }
}

@Composable
internal fun KeyControls(restore: (Boolean, String) -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var pass by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var configuring by remember { mutableStateOf(!RecoveryKey.configured(c)) }
    Text("Encrypted backups need a passphrase of 14 or more characters. Save it separately. Changing it will not unlock older backups.")
    ToggleRow("Set or change passphrase", configuring) { configuring = it }
    OutlinedTextField(pass, { pass = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        label = { Text(if (configuring) "Passphrase" else "Restore password, blank uses saved") })
    if (configuring) {
        OutlinedTextField(confirm, { confirm = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(), label = { Text("Repeat passphrase") })
        Button(enabled = pass.length >= 14 && pass == confirm, onClick = {
            val value = pass
            scope.launch {
                msg = runCatching { withContext(Dispatchers.IO) { RecoveryKey.save(c, value) }
                    pass = ""; confirm = ""; configuring = false; "Protected on this device" }.getOrDefault("Could not save securely")
            }
        }) { Text("Save with Android Keystore") }
    }
    if (msg.isNotBlank()) Text(msg)
    TextButton(onClick = { restore(false, pass); pass = ""; confirm = "" }) { Text("Open encrypted backup") }
    TextButton(onClick = { restore(true, "") }) { Text("Import a trusted legacy ZIP") }
}
