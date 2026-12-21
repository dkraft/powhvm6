package com.dkraft.powhvm6.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.dkraft.powhvm6.HostAddr
import com.dkraft.powhvm6.MainViewModel
import com.dkraft.powhvm6.AlertMonitorService
import com.dkraft.powhvm6.Settings
import com.dkraft.powhvm6.ThemeMode
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow

@Composable
fun SettingsScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    var hostText by remember { mutableStateOf(vm.settings.host) }
    var confirmReset by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Server", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = hostText,
                        onValueChange = { hostText = it.trim() },
                        label = { Text("IP address or hostname") },
                        placeholder = { Text("10.0.0.69 (port defaults to 8088)") },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            hostText = HostAddr.normalize(hostText)
                            if (hostText.isNotEmpty()) {
                                vm.startPolling(hostText)
                            }
                        }) { Text("Connect") }
                        TextButton(onClick = { vm.search() }) { Text("Search LAN") }
                    }
                }
            }
        }

        item { FallbackCard(vm) }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Inverter settings", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Values the Pi can change on the inverter. Each change is confirmed and read back.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(8.dp))
                    val msg = vm.settingsMessage
                    if (msg != null) Text(msg, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    for (d in vm.settingDefs) {
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .then(if (d.enabled) Modifier.clickable { vm.beginEdit(key = d.key) } else Modifier)
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(d.label, style = MaterialTheme.typography.bodyLarge)
                                if (!d.enabled) Text("read-only", style = MaterialTheme.typography.labelSmall)
                            }
                            Text(d.labelFor(d.current), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    TextButton(onClick = { vm.loadSettings() }) { Text("Refresh") }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Logs", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Read-only tails of the Pi charge-controller log and the inverter write log.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                    if (vm.settings.host.isEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text("Connect to the Pi first.", style = MaterialTheme.typography.bodyMedium)
                    } else {
                        TextButton(onClick = { vm.openLog("chargectl") }) { Text("Charge controller log") }
                        TextButton(onClick = { vm.openLog("writes") }) { Text("Write log") }
                    }
                }
            }
        }

        if (vm.settings.host.isNotEmpty()) {
            item { CalibrationCard(vm) }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Charge / discharge tallies", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "The Charging and Discharging times on the Live tab count minutes in each state since the last reset. This does not change inverter settings or event history.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                    if (vm.settings.host.isEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text("Connect to the Pi first.", style = MaterialTheme.typography.bodyMedium)
                    } else {
                        TextButton(
                            onClick = { confirmReset = true },
                            enabled = !vm.tallyBusy
                        ) { Text("Reset charge/discharge tallies") }
                        vm.tallyMessage?.let {
                            Text(it, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Night mode", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "System follows your phone's dark theme setting.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                    Spacer(Modifier.height(12.dp))
                    ThemeModeSelector(vm)
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Keep screen on while open", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Only while powhvm6 is in the foreground.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                        )
                    }
                    Switch(checked = vm.keepScreenOn, onCheckedChange = { vm.updateKeepScreenOn(it) })
                }
            }
        }

        item {
            AlertMonitorCard(vm)
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Temperature unit", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(12.dp))
                    TempUnitSelector(vm)
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Displayed fields", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Toggle which fields appear on the dashboard.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                    Spacer(Modifier.height(12.dp))
                    FieldToggles(vm)
                }
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { if (!vm.tallyBusy) confirmReset = false },
            title = { Text("Reset charge/discharge tallies?") },
            text = {
                Text("Charging and Discharging times on the Live tab go back to zero and start counting from now. Event history and inverter settings are not changed.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.resetTallies()
                        confirmReset = false
                    },
                    enabled = !vm.tallyBusy
                ) { Text("Reset", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }, enabled = !vm.tallyBusy) { Text("Cancel") }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemeModeSelector(vm: MainViewModel) {
    val modes = ThemeMode.values()
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        modes.forEachIndexed { i, mode ->
            SegmentedButton(
                selected = vm.themeMode == mode,
                onClick = { vm.updateThemeMode(mode) },
                shape = SegmentedButtonDefaults.itemShape(index = i, count = modes.size)
            ) { Text(mode.label) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TempUnitSelector(vm: MainViewModel) {
    val units = com.dkraft.powhvm6.TempUnit.values()
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        units.forEachIndexed { i, u ->
            SegmentedButton(
                selected = vm.tempUnit == u,
                onClick = { vm.updateTempUnit(u) },
                shape = SegmentedButtonDefaults.itemShape(index = i, count = units.size)
            ) { Text(u.label) }
        }
    }
}

@Composable
fun FieldToggles(vm: MainViewModel) {
    // Use the last known snapshot's field list. If none yet, use a fallback.
    val snap = vm.snapshot
    val fields = snap?.fields ?: emptyList()

    if (fields.isEmpty()) {
        Text(
            "Connect to a server to see the field list.",
            style = MaterialTheme.typography.bodyMedium
        )
        return
    }

    val groups = linkedMapOf<String, MutableList<com.dkraft.powhvm6.Field>>()
    for (f in fields) groups.getOrPut(f.group) { mutableListOf() }.add(f)
    com.dkraft.powhvm6.feedField(snap?.feed)?.let { groups.getOrPut(it.group) { mutableListOf() }.add(0, it) }
    com.dkraft.powhvm6.socField(snap?.socCounted)?.let { groups.getOrPut(it.group) { mutableListOf() }.add(it) }
    for (f in com.dkraft.powhvm6.energyFields(snap?.energy)) groups.getOrPut(f.group) { mutableListOf() }.add(f)
    for (f in com.dkraft.powhvm6.linkFields(vm.appLink, snap?.piLink)) groups.getOrPut(f.group) { mutableListOf() }.add(f)

    for ((g, list) in groups) {
        Text(
            text = g.replaceFirstChar { it.uppercase() },
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)
        )
        for (f in list) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    f.label,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = vm.isFieldVisible(f.id),
                    onCheckedChange = { vm.setFieldVisible(f.id, it) }
                )
            }
        }
    }
}

@Composable
fun FallbackCard(vm: MainViewModel) {
    var hostText by remember { mutableStateOf(vm.fallbackHost) }
    var portText by remember { mutableStateOf(vm.fallbackPort.toString()) }
    val portOk = portText.toIntOrNull()?.let { it in 1..65535 } == true
    fun save(enabled: Boolean = vm.fallbackEnabled) {
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: vm.fallbackPort
        vm.updateFallback(enabled, hostText.ifBlank { com.dkraft.powhvm6.Settings.DEFAULT_FALLBACK_HOST }, port)
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("ZeroTier fallback", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Used when the server above doesn't answer within 3 s. The LAN is retried every 60 s. Needs the ZeroTier app joined on this phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                }
                Switch(checked = vm.fallbackEnabled, onCheckedChange = { save(it) })
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = hostText,
                onValueChange = { hostText = it.trim() },
                label = { Text("Fallback host") },
                placeholder = { Text(com.dkraft.powhvm6.Settings.DEFAULT_FALLBACK_HOST) },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Uri),
                singleLine = true,
                enabled = vm.fallbackEnabled,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                label = { Text("Fallback port") },
                placeholder = { Text(com.dkraft.powhvm6.Settings.DEFAULT_FALLBACK_PORT.toString()) },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                isError = !portOk,
                enabled = vm.fallbackEnabled,
                modifier = Modifier.fillMaxWidth()
            )
            TextButton(onClick = { save() }, enabled = portOk) { Text("Save fallback") }
        }
    }
}

@Composable
private fun AlertMonitorCard(vm: MainViewModel) {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        vm.updateAlertMonitor(granted)
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Background alert monitor", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Checks the Pi every 30 s, even when the app is closed, and notifies when a tracker runs past its alert time. Shows an ongoing status notification.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                )
            }
            Switch(checked = vm.alertMonitor, onCheckedChange = { on ->
                if (on && Build.VERSION.SDK_INT >= 33) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                else vm.updateAlertMonitor(on)
            })
        }
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val testLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) AlertMonitorService.postTestNotification(ctx)
        }
        TextButton(
            modifier = Modifier.padding(start = 8.dp, bottom = 4.dp),
            onClick = {
                if (Build.VERSION.SDK_INT >= 33 &&
                    ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) testLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                else AlertMonitorService.postTestNotification(ctx)
            }
        ) { Text("Send test alert") }
    }
}
