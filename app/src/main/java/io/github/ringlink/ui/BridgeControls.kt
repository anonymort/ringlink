package io.github.ringlink.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.github.ringlink.bridge.Scopes

@Composable
fun BridgeControls() {
    val c = LocalContext.current
    val prefs = remember { Scopes.prefs(c) }
    var enabled by remember { mutableStateOf(prefs.getLong("until",0L) > System.currentTimeMillis()) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { p, _ ->
            enabled = p.getLong("until",0L) > System.currentTimeMillis()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(enabled) {
        while (enabled) {
            val remaining = prefs.getLong("until",0L) - System.currentTimeMillis()
            if (remaining <= 0) enabled = false else kotlinx.coroutines.delay(remaining.coerceAtMost(60_000L))
        }
    }
    var edit by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf(prefs.getString("app","").orEmpty()) }
    var fields by remember { mutableStateOf(prefs.getStringSet("fields",emptySet()).orEmpty().toSet()) }
    SectionCard("Local companion access") {
        Text(if (enabled) "Allowed: ${prefs.getString("app","")} until ${java.util.Date(prefs.getLong("until",0L))}" else "Off. RingLink works without a network or companion.")
        if (enabled) TextButton(onClick = {
            Scopes.revoke(c)
            enabled = false; fields = emptySet(); name = ""; edit = false
        }) { Text("Revoke access") }
        TextButton(onClick = { edit = !edit }) { Text("Dunnits and private apps") }
        if (edit) {
            Text("Only an Android app signed with the same key can connect. Grant the minimum. A recipient can retain or display anything it reads. Keep health fields off on shared displays.")
            OutlinedTextField(name, { name = it.trim() }, label = { Text("Companion package name") }, singleLine = true)
            for (k in Scopes.units.keys + "buzz") {
                ToggleRow(if (k=="buzz") "Trigger task reminders" else "Read $k", k in fields) {
                    fields = if (it) fields + k else fields - k
                }
            }
            if (io.github.ringlink.data.Settings(c).primaryAddress == null) Text("Choose a ring before granting access.")
            Button(enabled = name.contains('.') && fields.isNotEmpty() &&
                io.github.ringlink.data.Settings(c).primaryAddress != null, onClick = {
                val ring = io.github.ringlink.data.Settings(c).primaryAddress ?: return@Button
                prefs.edit().putString("ring",ring).putString("app",name).putStringSet("fields",fields)
                    .putLong("until",System.currentTimeMillis()+86_400_000L).apply()
                enabled = true; edit = false
            }) { Text("Grant for 24 hours") }
        }
    }
}
