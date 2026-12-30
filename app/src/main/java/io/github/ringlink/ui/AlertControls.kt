package io.github.ringlink.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.ringlink.data.CollectionPolicy

@Composable
internal fun AlertControls(vm: MainViewModel, ui: UiState) {
    val c = LocalContext.current
    val prefs = remember { c.getSharedPreferences("haptics", 0) }
    val phone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.setBuzzOnCalls(it) }
    var packages by remember { mutableStateOf(prefs.getStringSet("packages", emptySet()).orEmpty().sorted().joinToString(", ")) }
    var notice by remember { mutableStateOf("") }
    ToggleRow("Incoming calls", ui.buzzOnCalls) { on ->
        if (on && c.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED)
            phone.launch(Manifest.permission.READ_PHONE_STATE)
        else vm.setBuzzOnCalls(on)
    }
    ToggleRow("Selected app alerts", ui.buzzOnNotifications, vm::setBuzzOnNotifications)
    if (ui.buzzOnNotifications) {
        Text("Only these packages can trigger an alert. A blank list allows none.")
        OutlinedTextField(packages, { packages = it; notice = "" }, modifier = Modifier.fillMaxWidth(),
            label = { Text("Packages, separated by commas") }, placeholder = { Text("com.whatsapp") })
        TextButton(onClick = {
            val apps = packages.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            if (apps.all { it.matches(Regex("[A-Za-z0-9_]+([.][A-Za-z0-9_]+)+")) }) {
                prefs.edit().putStringSet("packages", apps).apply()
                notice = "Allowed ${apps.size} apps"
            } else notice = "Check the package names"
        }) { Text("Save selected apps") }
        Text(notice)
    }
    for ((name, label) in listOf("calls" to "Call pulses", "alerts" to "Alert pulses", "reminders" to "Task pulses")) {
        var count by remember(name) { mutableIntStateOf(prefs.getInt(name, when (name) { "calls" -> 3; "reminders" -> 2; else -> 1 })) }
        StepChoice(label, count.toString()) {
            count = (count + it).coerceIn(1, 3)
            prefs.edit().putInt(name, count).apply()
        }
    }
    TextButton(enabled = CollectionPolicy(c).canCollect(), onClick = vm::testBuzz) { Text("Preview alert on worn ring") }
}
