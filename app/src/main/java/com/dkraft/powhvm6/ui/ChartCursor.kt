package com.dkraft.powhvm6.ui

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import com.dkraft.powhvm6.fmtDuration

/**
 * Touch cursor shared by every chart: a vertical hairline plus a value flag.
 *
 * The cursor is kept as an absolute time (epoch ms), not a screen position, so it stays on the
 * same moment while new samples slide the window. Charts map time to their own sample index.
 * Reuse: `val cursor = rememberChartCursor()`, put [chartCursorInput] on the plot, and call
 * [DrawScope.drawChartCursor] from the plot's draw block.
 */
class ChartCursor {
    var timeMs by mutableStateOf<Long?>(null)
    /** x (px, plot coordinates) where the hairline was last drawn; used to tell "tap the line to clear". */
    var lastX: Float = Float.NaN

    fun clear() { timeMs = null }
}

@Composable
fun rememberChartCursor(): ChartCursor = remember { ChartCursor() }

/** One line in the value flag: a coloured label and its value. */
data class CursorRow(val label: String, val value: String, val color: Color = Color.Unspecified)

/** x position of sample [index] of [count] inside a plot that starts at [left] and is [width] wide. */
fun plotX(index: Int, count: Int, left: Float, width: Float): Float =
    left + if (count <= 1) 0f else index.toFloat() / (count - 1).toFloat() * width

/** Sample index (0 until count) nearest to a touch at [x]. */
fun indexAtX(x: Float, left: Float, width: Float, count: Int): Int {
    if (count <= 1 || width <= 0f) return 0
    val f = ((x - left) / width).coerceIn(0f, 1f)
    return Math.round(f * (count - 1)).coerceIn(0, count - 1)
}

/**
 * Index of the sample whose time is nearest [timeMs], or null when the cursor has slid off the
 * start of the window (more than one sample gap before the oldest sample) or past the newest.
 * [timeAt] must be non-decreasing in index.
 */
fun nearestIndex(timeMs: Long, count: Int, timeAt: (Int) -> Long): Int? {
    if (count <= 0) return null
    val first = timeAt(0)
    val last = timeAt(count - 1)
    val gap = if (count > 1) (last - first) / (count - 1) else 0L
    if (timeMs < first - gap || timeMs > last + gap) return null
    var best = 0
    var bestD = Long.MAX_VALUE
    for (i in 0 until count) {
        val d = Math.abs(timeAt(i) - timeMs)
        if (d < bestD) { bestD = d; best = i }
    }
    return best
}

/**
 * Touch and horizontal drag move the cursor; a tap on the hairline clears it. Vertical drags still
 * scroll the list the chart sits in. Put this after any padding so coordinates match the draw scope.
 */
@Composable
fun Modifier.chartCursorInput(
    cursor: ChartCursor,
    left: Float,
    count: Int,
    timeAt: (Int) -> Long
): Modifier {
    val leftNow by rememberUpdatedState(left)
    val countNow by rememberUpdatedState(count)
    val timeAtNow by rememberUpdatedState(timeAt)
    return this
        .pointerInput(cursor) {
            detectTapGestures { pos ->
                val n = countNow
                if (n <= 0) return@detectTapGestures
                val onLine = cursor.timeMs != null && !cursor.lastX.isNaN() &&
                    Math.abs(pos.x - cursor.lastX) < 28f
                if (onLine) cursor.clear()
                else cursor.timeMs = timeAtNow(indexAtX(pos.x, leftNow, size.width - leftNow, n))
            }
        }
        .pointerInput(cursor) {
            detectHorizontalDragGestures(
                onDragStart = { pos ->
                    val n = countNow
                    if (n > 0) cursor.timeMs = timeAtNow(indexAtX(pos.x, leftNow, size.width - leftNow, n))
                },
                onHorizontalDrag = { change, _ ->
                    change.consume()
                    val n = countNow
                    if (n > 0) cursor.timeMs = timeAtNow(indexAtX(change.position.x, leftNow, size.width - leftNow, n))
                }
            )
        }
}

/** Header line (time) plus coloured rows as one string for [drawChartCursor]. */
fun cursorFlagText(header: String, rows: List<CursorRow>, fallback: Color): AnnotatedString = buildAnnotatedString {
    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(header) }
    for (r in rows) {
        append("\n")
        withStyle(SpanStyle(color = if (r.color == Color.Unspecified) fallback else r.color)) { append(r.label) }
        append("  ")
        append(r.value)
    }
}

/** "3:42:10 PM · 12 min ago" for the flag header. */
fun cursorTimeLabel(timeMs: Long, nowMs: Long): String {
    val zone = java.time.ZoneId.systemDefault()
    val t = java.time.Instant.ofEpochMilli(timeMs).atZone(zone)
    val today = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val pattern = if (t.toLocalDate() == today) "h:mm:ss a" else "MMM d, h:mm a"
    val clock = t.format(java.time.format.DateTimeFormatter.ofPattern(pattern, java.util.Locale.US))
    val ago = ((nowMs - timeMs) / 1000).coerceAtLeast(0)
    return if (ago < 5) "$clock · now" else "$clock · ${fmtDuration(ago)} ago"
}

/** Hairline only (for a chart that shares the cursor but shows no flag). */
fun DrawScope.drawCursorLine(x: Float, color: Color) {
    drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2f)
}

/**
 * Hairline, a dot on each series at the cursor, and the value flag (kept inside the plot,
 * on the side with room). [dots] are (y px, colour).
 */
@OptIn(ExperimentalTextApi::class)
fun DrawScope.drawChartCursor(
    measurer: TextMeasurer,
    x: Float,
    plotLeft: Float,
    text: AnnotatedString,
    style: TextStyle,
    lineColor: Color,
    flagBg: Color,
    flagBorder: Color,
    dots: List<Pair<Float, Color>> = emptyList()
) {
    drawCursorLine(x, lineColor)
    for ((y, c) in dots) {
        drawCircle(flagBg, radius = 7f, center = Offset(x, y))
        drawCircle(c, radius = 5f, center = Offset(x, y))
    }
    val pad = 8f
    val layout = measurer.measure(
        text, style,
        constraints = Constraints(maxWidth = (size.width - plotLeft - 2 * pad).coerceAtLeast(40f).toInt())
    )
    val boxW = layout.size.width + 2 * pad
    val boxH = layout.size.height + 2 * pad
    val gap = 12f
    var bx = x + gap
    if (bx + boxW > size.width) bx = x - gap - boxW
    bx = bx.coerceIn(plotLeft, (size.width - boxW).coerceAtLeast(plotLeft))
    val by = 4f.coerceAtMost((size.height - boxH).coerceAtLeast(0f))
    drawRoundRect(flagBg, Offset(bx, by), Size(boxW, boxH), CornerRadius(10f))
    drawRoundRect(flagBorder, Offset(bx, by), Size(boxW, boxH), CornerRadius(10f), style = Stroke(width = 1.5f))
    drawText(layout, topLeft = Offset(bx + pad, by + pad))
}
