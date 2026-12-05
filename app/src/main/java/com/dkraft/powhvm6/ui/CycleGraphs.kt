package com.dkraft.powhvm6.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dkraft.powhvm6.CycleLast
import com.dkraft.powhvm6.CyclePoint
import com.dkraft.powhvm6.CycleSummary
import com.dkraft.powhvm6.fmtDuration

private val COLOR_OUT = Color(0xFFE53935)
private val COLOR_IN = Color(0xFF4CAF50)
private val COLOR_VOLT = Color(0xFFFFB74D)

/** One line on a [SeriesChart]; null values break the line. */
class ChartSeries(val values: List<Double?>, val color: Color)

private fun axisLabel(v: Double, step: Double, unit: String): String {
    val decimals = when {
        step >= 1.0 && Math.abs(step - Math.rint(step)) < 1e-9 -> 0
        Math.abs(step * 10 - Math.rint(step * 10)) < 1e-9 -> 1
        else -> 2
    }
    return String.format(java.util.Locale.US, "%.${decimals}f", v) + unit
}

/**
 * A line chart over evenly spaced samples that shares [cursor] with its siblings. The chart whose
 * [flagRows] is non-null also draws the value flag; others draw just the hairline.
 */
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
@Composable
fun SeriesChart(
    count: Int,
    timeAt: (Int) -> Long,
    series: List<ChartSeries>,
    unit: String,
    cursor: ChartCursor,
    height: Dp,
    floor: Double? = null,
    flagRows: ((Int) -> List<CursorRow>)? = null
) {
    val scale = remember(series, floor) { autoScale(series.flatMap { it.values.filterNotNull() }, floor = floor) }
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val cs = MaterialTheme.colorScheme
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = cs.onSurface.copy(alpha = 0.7f))
    val flagStyle = MaterialTheme.typography.labelSmall.copy(color = cs.onSurface)
    val labels = remember(scale, labelStyle, unit) {
        scale.ticks.map { it to measurer.measure(axisLabel(it, scale.step, unit), labelStyle) }
    }
    val gutter = (labels.maxOfOrNull { it.second.size.width } ?: 0) + 6f
    val lineColor = cs.onSurface.copy(alpha = 0.55f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .background(cs.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(8.dp)
                .chartCursorInput(cursor, gutter, count, timeAt)
        ) {
            val left = gutter
            val w = size.width - left
            val h = size.height
            val span = (scale.max - scale.min).takeIf { it > 0 } ?: 1.0
            fun yOf(v: Double): Float = h - ((v - scale.min) / span).toFloat().coerceIn(0f, 1f) * h
            for ((v, layout) in labels) {
                val y = yOf(v)
                drawLine(Color.Gray.copy(alpha = 0.25f), Offset(left, y), Offset(size.width, y), strokeWidth = 1.5f)
                val ty = (y - layout.size.height / 2f).coerceIn(0f, h - layout.size.height)
                drawText(layout, topLeft = Offset(0f, ty))
            }
            if (count == 0) return@Canvas
            for (s in series) {
                val path = Path()
                var pen = false
                for (i in 0 until count) {
                    val v = s.values.getOrNull(i)
                    if (v == null) { pen = false; continue }
                    val x = plotX(i, count, left, w)
                    if (!pen) { path.moveTo(x, yOf(v)); pen = true } else path.lineTo(x, yOf(v))
                }
                drawPath(path, color = s.color, style = Stroke(width = 4f, cap = StrokeCap.Round))
            }
            val ct = cursor.timeMs
            val ci = if (ct == null) null else nearestIndex(ct, count, timeAt)
            if (ci == null) {
                if (flagRows != null) cursor.lastX = Float.NaN
                return@Canvas
            }
            val cx = plotX(ci, count, left, w)
            if (flagRows == null) {
                drawCursorLine(cx, lineColor)
            } else {
                cursor.lastX = cx
                drawChartCursor(
                    measurer = measurer,
                    x = cx,
                    plotLeft = left,
                    text = cursorFlagText(
                        cursorTimeLabel(timeAt(ci), System.currentTimeMillis()),
                        flagRows(ci),
                        cs.onSurface.copy(alpha = 0.75f)
                    ),
                    style = flagStyle,
                    lineColor = lineColor,
                    flagBg = cs.surface.copy(alpha = 0.94f),
                    flagBorder = cs.outline,
                    dots = series.mapNotNull { s -> s.values.getOrNull(ci)?.let { yOf(it) to s.color } }
                )
            }
        }
    }
}

private fun fmtClock(ms: Long): String =
    java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("MMM d, h:mm a", java.util.Locale.US))

private fun f1(v: Double?, unit: String): String =
    if (v == null) "—" else String.format(java.util.Locale.US, "%.1f", v) + unit

private fun f2(v: Double?, unit: String): String =
    if (v == null) "—" else String.format(java.util.Locale.US, "%.2f", v) + unit

private fun wh(v: Double): String =
    if (v >= 1000.0) String.format(java.util.Locale.US, "%.2f kWh", v / 1000.0) else "${Math.round(v)} Wh"

private fun hm(seconds: Double): String {
    val m = Math.round(seconds / 60.0)
    return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
}

/** "Ah out 12.3 · Wh out 628 · 3 h 12 min · 52.3 V → 50.1 V" */
fun cycleSummaryLine(c: CycleSummary): String =
    listOf(
        "Out " + String.format(java.util.Locale.US, "%.1f", c.ahOut) + " Ah",
        wh(c.whOut) + " out",
        hm(c.durationS),
        f1(c.vStart, " V") + " → " + f1(c.vEnd, " V") + " (min " + f1(c.vMin, " V") + ")"
    ).joinToString(" · ")

private fun triggerText(t: String?): String = when (t) {
    "grid_loss" -> "grid loss"
    "sbu" -> "output on SBU"
    "discharge" -> "battery discharge"
    else -> t ?: ""
}

private fun endText(t: String?): String = when (t) {
    "charging" -> "ended when charging began"
    "idle" -> "ended back on grid"
    "data_gap" -> "ended at a data gap"
    "restart" -> "cut by a Pi restart"
    else -> ""
}

/**
 * Graph 2 (last calibration) or graph 3 (last consumption cycle): summary line, a power chart
 * (battery W out / in) and a pack-voltage chart sharing one touch cursor.
 */
@Composable
fun CycleGraphCard(
    title: String,
    emptyText: String,
    last: CycleLast?,
    error: String?,
    isCalibration: Boolean
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
            val c = last?.cycle
            when {
                last == null -> Text(
                    error?.let { "Can't load ($it)" } ?: "Loading…",
                    style = MaterialTheme.typography.bodyMedium
                )
                c == null -> Text(emptyText, style = MaterialTheme.typography.bodyMedium)
                else -> CycleBody(c, last.series, isCalibration)
            }
        }
    }
}

@Composable
private fun CycleBody(c: CycleSummary, pts: List<CyclePoint>, isCalibration: Boolean) {
    val cursor = rememberChartCursor()
    val whenText = fmtClock(c.startMs) + (c.endMs?.let { " – " + fmtClock(it) } ?: " – now")
    Text(
        (if (c.active) "In progress · " else "") + whenText,
        style = MaterialTheme.typography.bodyMedium
    )
    Text(cycleSummaryLine(c), style = MaterialTheme.typography.bodySmall)
    val note = listOf(
        if (c.trigger != null) "started by " + triggerText(c.trigger) else "",
        endText(c.endReason)
    ).filter { it.isNotEmpty() }.joinToString(", ")
    if (note.isNotEmpty() && !isCalibration)
        Text(
            note.replaceFirstChar { it.uppercase() },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
        )
    if (isCalibration && (c.restTopV != null || c.restBottomV != null))
        Text(
            "Rested: top " + f2(c.restTopV, " V") + " · bottom " + f2(c.restBottomV, " V"),
            style = MaterialTheme.typography.bodySmall
        )
    if (isCalibration && (c.topEnd != null || c.bottomEnd != null)) {
        val top = com.dkraft.powhvm6.calEndText(c.topEnd, c.topCutV)
        val bot = com.dkraft.powhvm6.calEndText(c.bottomEnd, c.bottomCutV)
        Text(
            listOfNotNull(
                top?.let { "Top end: $it" + (c.topSettledV?.let { v -> " · settled " + f2(v, " V") } ?: "") +
                    (c.nudgeTopWh?.let { w -> " · drew " + Math.round(w) + " Wh" } ?: "") },
                bot?.let { "Bottom end: $it" + (c.nudgeBottomWh?.let { w -> " · charged " + Math.round(w) + " Wh" } ?: "") }
            ).joinToString("\n"),
            style = MaterialTheme.typography.bodySmall
        )
    }
    if (isCalibration && c.capacityAh != null)
        Text(
            "Measured capacity " + f1(c.capacityAh, " Ah") + (c.capacityWh?.let { " · " + wh(it) } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
        )
    if (isCalibration && c.status != null && c.status != "done" && !c.active)
        Text(
            "Run stopped early" + (c.endReason?.let { ": $it" } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    if (isCalibration && c.phases.isNotEmpty())
        Text(
            c.phases.joinToString(" → ") { com.dkraft.powhvm6.calPhaseLabel(it.name) },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
        )
    Spacer(Modifier.height(8.dp))
    if (pts.isEmpty()) {
        Text("No samples stored for this cycle yet.", style = MaterialTheme.typography.bodySmall)
        return
    }
    val n = pts.size
    val timeAt: (Int) -> Long = { i -> pts[i].tMs }
    val power = remember(pts) {
        listOf(
            ChartSeries(pts.map { it.outW }, COLOR_OUT),
            ChartSeries(pts.map { it.inW }, COLOR_IN)
        )
    }
    val volts = remember(pts) { listOf(ChartSeries(pts.map { it.v }, COLOR_VOLT)) }
    SeriesChart(
        count = n, timeAt = timeAt, series = power, unit = " W", cursor = cursor,
        height = 170.dp, floor = 0.0,
        flagRows = { i ->
            val p = pts[i]
            val rows = mutableListOf(
                CursorRow("Batt out", f1(p.outW, " W"), COLOR_OUT),
                CursorRow("Batt in", f1(p.inW, " W"), COLOR_IN),
                CursorRow("Pack", f2(p.v, " V"), COLOR_VOLT)
            )
            p.loadW?.let { rows += CursorRow("Load", "${Math.round(it)} W") }
            p.pvW?.let { rows += CursorRow("Solar", "${Math.round(it)} W") }
            p.soc?.let { rows += CursorRow("SoC est.", "${Math.round(it)} %") }
            p.phase?.let { rows += CursorRow("Phase", com.dkraft.powhvm6.calPhaseLabel(it)) }
            rows
        }
    )
    Spacer(Modifier.height(6.dp))
    SeriesChart(
        count = n, timeAt = timeAt, series = volts, unit = " V", cursor = cursor, height = 110.dp
    )
    Spacer(Modifier.height(4.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(fmtClock(pts.first().tMs), style = MaterialTheme.typography.labelSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Out W", color = COLOR_OUT, style = MaterialTheme.typography.labelSmall)
            Text("In W", color = COLOR_IN, style = MaterialTheme.typography.labelSmall)
            Text("Pack V", color = COLOR_VOLT, style = MaterialTheme.typography.labelSmall)
        }
        Text(fmtClock(pts.last().tMs), style = MaterialTheme.typography.labelSmall)
    }
}
