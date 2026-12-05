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
import androidx.compose.material3.AlertDialog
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
import com.dkraft.powhvm6.CalPlan
import com.dkraft.powhvm6.CalStatus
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
    val running = st?.active == true
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = if (running) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
        else CardDefaults.cardColors()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("Battery calibration", style = MaterialTheme.typography.titleMedium)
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
    Text(r.phaseLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
    Text("Run ${hms(r.elapsedS)} · this phase ${hms(r.phaseElapsedS)}", style = MaterialTheme.typography.bodyMedium)
    Text(
        "Pack ${f(st.v, " V", 1)} · charge ${f(st.chargeA, " A", 0)} · discharge ${f(st.dischargeA, " A", 0)}",
        style = MaterialTheme.typography.bodyMedium
    )
    if (r.phase.startsWith("rest") && r.dv10Mv != null)
        Text("Change over 10 min: ${f(r.dv10Mv, " mV", 1)} (rest ends under 10 mV)", style = MaterialTheme.typography.bodySmall)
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
        "Charges the pack to 57.0 V, rests, runs the house on the battery down to 48.0 V, rests, recharges, then puts every setting back. Takes about 2–4 days depending on load. You confirm every write before it starts.",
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
            lr.restBottomV?.let { "bottom ${f(it, " V", 2)}" }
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
                Text("These inverter writes will be made, in this order:", style = MaterialTheme.typography.bodyMedium)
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
