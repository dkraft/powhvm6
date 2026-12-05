package com.dkraft.powhvm6.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dkraft.powhvm6.CalConfig
import com.dkraft.powhvm6.CalPlan
import com.dkraft.powhvm6.CalStatus
import com.dkraft.powhvm6.calEndText
import com.dkraft.powhvm6.MainViewModel

private fun hms(s: Double?): String {
    if (s == null) return "—"
    val t = Math.max(0L, Math.round(s))
    val h = t / 3600
    val m = (t % 3600) / 60
    return if (h > 0) "${h} h ${m} min" else "${m} min"
}

private fun f(v: Double?, unit: String, dec: Int = 1): String =
    if (v == null) "—" else String.format(java.util.Locale.US, "%.${dec}f", v) + unit

/**
 * Calibration status card. In Settings it also holds the Start button and confirm dialog;
 * on the Live tab ([compact]) it only appears while a run is active and offers Cancel.
 */
@Composable
fun CalibrationCard(vm: MainViewModel, compact: Boolean = false) {
    LaunchedEffect(Unit) {
        while (true) {
            if (vm.appForeground) vm.refreshCalibration()
            kotlinx.coroutines.delay(5_000)
        }
    }
    val st: CalStatus? = vm.calStatus
    if (compact && st?.active != true) return
    var confirmStart by remember { mutableStateOf<String?>(null) }   // holds the token the dialog shows
    var confirmCancel by remember { mutableStateOf(false) }
    var confirmContinue by remember { mutableStateOf<Pair<String, String>?>(null) }   // token, action
    var showConfig by remember { mutableStateOf(false) }
    val running = st?.active == true
    val waiting = st?.awaitingConfirm == true
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = when {
            waiting -> CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            running -> CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
            else -> CardDefaults.cardColors()
        }
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Battery calibration", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (!compact) IconButton(onClick = { vm.loadCalConfig(); showConfig = true }) {
                    Icon(Icons.Default.Settings, contentDescription = "Calibration settings")
                }
            }
            when {
                st == null -> Text(vm.calError?.let { "Can't load ($it)" } ?: "Loading…", style = MaterialTheme.typography.bodyMedium)
                running -> RunningBody(st)
                else -> IdleBody(st)
            }
            vm.calMessage?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(8.dp))
            if (waiting && st?.continueToken != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { confirmContinue = st.continueToken to "discharge" }, enabled = !vm.calBusy) {
                        Text("Continue")
                    }
                    OutlinedButton(onClick = { confirmContinue = st.continueToken to "rest_again" }, enabled = !vm.calBusy) {
                        Text("Rest again")
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            if (running) {
                Button(
                    onClick = { confirmCancel = true },
                    enabled = !vm.calBusy && st?.state == "running",
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text(if (st?.state == "restoring") "Restoring settings…" else "Cancel calibration") }
            } else if (!compact && st != null) {
                OutlinedButton(
                    onClick = { confirmStart = st.token },
                    enabled = !vm.calBusy && st.canStart && st.plan != null && st.token != null && !st.starting
                ) { Text(if (st.starting) "Starting…" else "Start calibration") }
            }
        }
    }

    val token = confirmStart
    val plan = st?.plan
    if (token != null && plan != null) {
        StartDialog(
            plan = plan,
            onConfirm = {
                vm.startCalibration(token)
                confirmStart = null
            },
            onDismiss = { confirmStart = null }
        )
    }
    confirmContinue?.let { (tok, action) ->
        val rest = action == "rest_again"
        AlertDialog(
            onDismissRequest = { confirmContinue = null },
            title = { Text(if (rest) "Rest again?" else "Batteries look balanced?") },
            text = {
                Text(
                    if (rest) "The run settles at the top again (Only solar, Utility first, no setting changes), then comes back to this question."
                    else "Continue to discharge: the Pi records the rested top voltage (a 2 min average once the pack is steady), then sets To grid " +
                        "${st?.derivedToGrid ?: "48"} V and output SBU, and runs the house on the battery down to the bottom cutoff."
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.continueCalibration(tok, action); confirmContinue = null }) {
                    Text(if (rest) "Rest again" else "Continue to discharge")
                }
            },
            dismissButton = { TextButton(onClick = { confirmContinue = null }) { Text("Not yet") } }
        )
    }
    if (showConfig) {
        ConfigDialog(vm, locked = running || st?.starting == true, onDismiss = { showConfig = false })
    }
    if (confirmCancel) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            title = { Text("Cancel calibration?") },
            text = { Text("The Pi stops the run, puts every inverter setting back to what it was before the start, and restarts chargectl.") },
            confirmButton = {
                TextButton(onClick = { vm.cancelCalibration(); confirmCancel = false }) {
                    Text("Cancel run", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("Keep running") } }
        )
    }
}

@Composable
private fun RunningBody(st: CalStatus) {
    val r = st.run ?: return
    Text(r.phaseLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
        color = if (st.awaitingConfirm) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    if (st.awaitingConfirm) {
        Text(st.prompt ?: "Read the four battery meters. Batteries look balanced? Continue to discharge (or Rest again).",
            style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
        r.reconnect?.let { rc ->
            val ok = rc.checked && rc.steady == true && rc.drawSmooth != false
            Text(rc.text + (rc.vRange5min?.let { " · ${f(it, " V", 2)} span over 5 min" } ?: ""),
                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        }
    }
    Text("Run ${hms(r.elapsedS)} · this phase ${hms(r.phaseElapsedS)}", style = MaterialTheme.typography.bodyMedium)
    Text(
        "Pack ${f(st.v, " V", 1)} · charge ${f(st.chargeA, " A", 0)} · discharge ${f(st.dischargeA, " A", 0)}",
        style = MaterialTheme.typography.bodyMedium
    )
    if ((r.phase == "nudge_top" || r.phase == "nudge_bottom") && r.nudgeWhSoFar != null)
        Text("Nudge ${f(r.nudgeWhSoFar, " Wh", 0)} of ${f(st.nudgeWh, " Wh", 0)} (45 min cap)", style = MaterialTheme.typography.bodySmall)
    if ((r.phase.startsWith("rest") || r.phase == "measure_top") && r.dv10Mv != null)
        Text("Change over 10 min: ${f(r.dv10Mv, " mV", 1)} (rest ends under 10 mV)", style = MaterialTheme.typography.bodySmall)
    r.top?.let { t ->
        Text("Top: " + listOfNotNull(calEndText(t.endBy, t.cutV), t.settledV?.let { "settled ${f(it, " V", 2)}" },
            t.nudgeWh?.let { "drew ${f(it, " Wh", 0)}" }).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
    }
    r.bottom?.let { b ->
        Text("Bottom: " + listOfNotNull(calEndText(b.endBy, b.cutV), b.nudgeWh?.let { "charged ${f(it, " Wh", 0)}" })
            .joinToString(" · "), style = MaterialTheme.typography.bodySmall)
    }
    val got = listOfNotNull(
        r.restTopV?.let { "rested top ${f(it, " V", 2)}" },
        r.capacityAh?.let { "capacity ${f(it, " Ah", 1)}" },
        r.restBottomV?.let { "rested bottom ${f(it, " V", 2)}" }
    )
    if (got.isNotEmpty()) Text(got.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
    Text("${r.writes} inverter writes so far · settings locked, chargectl paused", style = MaterialTheme.typography.bodySmall)
    if (st.state == "restoring") {
        Text(
            (r.reason?.let { "Stopping: $it. " } ?: "") + "Putting settings back" +
                (if (r.restoreFailed.isNotEmpty()) " (retrying: ${r.restoreFailed.joinToString()})" else "") + "…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
}

@Composable
private fun IdleBody(st: CalStatus) {
    Text(
        "Charges until the first battery's BMS cuts out (or the current tails) at up to ${f(st.peakV, " V", 1)}, settles, draws a small nudge, then waits for you to check the batteries are balanced. Then it records the rested top, runs the house on the battery down to ${f(st.cutoffV, " V", 1)} (or the first BMS cutoff), charges a small nudge, rests, recharges, and puts every setting back. Takes about 2–4 days depending on load. You confirm every write before it starts. The gear sets the voltages.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
    )
    st.lastRun?.let { lr ->
        Spacer(Modifier.height(6.dp))
        val head = when (lr.status) {
            "done" -> "Last run finished"
            "restore_failed" -> "Last run: settings NOT fully restored — check the inverter"
            else -> "Last run stopped"
        }
        Text(head, style = MaterialTheme.typography.bodyMedium,
            color = if (lr.status == "restore_failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        lr.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        val vals = listOfNotNull(
            lr.capacityAh?.let { "capacity ${f(it, " Ah", 1)}" },
            lr.restTopV?.let { "top ${f(it, " V", 2)}" },
            lr.restBottomV?.let { "bottom ${f(it, " V", 2)}" },
            calEndText(lr.top?.endBy, lr.top?.cutV)?.let { "top end: $it" },
            calEndText(lr.bottom?.endBy, lr.bottom?.cutV)?.let { "bottom end: $it" }
        )
        if (vals.isNotEmpty()) Text(vals.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
    }
    if (!st.canStart && st.problems.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text("Can't start now: " + st.problems.joinToString("; "), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun StartDialog(plan: CalPlan, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Start battery calibration?") },
        text = {
            Column(modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                if (plan.configLines.isNotEmpty()) {
                    Text("Settings in use (gear on the card to change):", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    for (c in plan.configLines) Text("   • $c", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                }
                Text("These inverter writes will be made, in this order" +
                    (plan.writeCount?.let { " ($it writes" + (plan.maxWrites?.let { m -> ", cap $m with retries" } ?: "") + ", plus the restore)" } ?: "") + ":",
                    style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                Text("• chargectl: ${plan.chargectl}", style = MaterialTheme.typography.bodySmall)
                for ((i, ph) in plan.phases.withIndex()) {
                    Spacer(Modifier.height(6.dp))
                    Text("${i + 1}. ${ph.label}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    if (ph.writes.isEmpty()) Text("   no setting changes", style = MaterialTheme.typography.bodySmall)
                    for (w in ph.writes) Text("   • $w", style = MaterialTheme.typography.bodySmall)
                    Text("   until ${ph.until}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                }
                Spacer(Modifier.height(6.dp))
                Text("Finally, restore:", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                if (plan.restore.isEmpty()) Text("   nothing left to change", style = MaterialTheme.typography.bodySmall)
                for (w in plan.restore) Text("   • $w", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                Text("Stops early, restoring everything, on:", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                for (a in plan.aborts) Text("   • $a", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                Text(plan.never, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Start calibration", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Not now") } }
    )
}


/** Calibration settings on the Pi. Saving is not an inverter write; locked while a run is active. */
@Composable
private fun ConfigDialog(vm: MainViewModel, locked: Boolean, onDismiss: () -> Unit) {
    val cfg: CalConfig? = vm.calConfig
    val text = remember(cfg) { mutableStateOf(cfg?.values?.mapValues { (_, v) -> fmtNum(v) } ?: emptyMap()) }
    var saving by remember { mutableStateOf(false) }
    val isLocked = locked || cfg?.locked == true
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Calibration settings") },
        text = {
            Column(modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                if (cfg == null) {
                    Text(vm.calConfigError?.let { "Can't load ($it)" } ?: "Loading…", style = MaterialTheme.typography.bodyMedium)
                    return@Column
                }
                Text(cfg.note ?: "Saving this is not an inverter write.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                if (isLocked) Text("Locked while a run is active.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
                for (sp in cfg.spec) {
                    Spacer(Modifier.height(6.dp))
                    if (sp.options != null) {
                        Text("${sp.label} (${sp.unit})", style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (o in sp.options) {
                                val sel = text.value[sp.key] == fmtNum(o)
                                val onClick = { text.value = text.value + (sp.key to fmtNum(o)) }
                                if (sel) Button(onClick = onClick, enabled = !isLocked) { Text(fmtNum(o)) }
                                else OutlinedButton(onClick = onClick, enabled = !isLocked) { Text(fmtNum(o)) }
                            }
                        }
                    } else {
                        OutlinedTextField(
                            value = text.value[sp.key] ?: "",
                            onValueChange = { v -> text.value = text.value + (sp.key to v) },
                            label = { Text("${sp.label} (${sp.unit})") },
                            supportingText = { Text("${fmtNum(sp.min)}–${fmtNum(sp.max)}, default ${fmtNum(sp.default)}") },
                            singleLine = true,
                            enabled = !isLocked,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                val d = cfg.derived
                Text("Derived: over-voltage abort ${fmtNum(d["over_v"])} V · low abort ${fmtNum(d["abort_v"])} V · " +
                    "tail at ${fmtNum(d["tail_v"])} V · To grid during discharge ${fmtNum(d["to_grid_v"])} V",
                    style = MaterialTheme.typography.bodySmall)
                vm.calConfigError?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = cfg != null && !isLocked && !saving,
                onClick = {
                    val vals = text.value.mapNotNull { (k, v) -> v.trim().replace(',', '.').toDoubleOrNull()?.let { k to it } }.toMap()
                    saving = true
                    vm.saveCalConfig(vals) { ok -> saving = false; if (ok) onDismiss() }
                }
            ) { Text(if (saving) "Saving…" else "Save") }
        },
        dismissButton = {
            Row {
                TextButton(enabled = cfg != null && !isLocked, onClick = {
                    text.value = cfg?.spec?.associate { it.key to fmtNum(it.default) } ?: text.value
                }) { Text("Defaults") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        }
    )
}

private fun fmtNum(v: Double?): String {
    if (v == null || v.isNaN()) return "—"
    return if (v == Math.floor(v)) v.toLong().toString() else String.format(java.util.Locale.US, "%.1f", v)
}
