package com.tdee.app.insights

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tdee.app.ui.theme.ChartColors
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

// Parts shared by the weight-trend and expenditure charts.

private val DATE_FMT = DateTimeFormatter.ofPattern("MMM dd")

@Composable
internal fun ChartHeader(title: String, canExpand: Boolean, onExpand: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (canExpand) TextButton(onClick = onExpand) { Text("Expand ⤢") }
    }
}

/** A row of pills with one selected option. */
@Composable
internal fun <T> PillRow(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        options.forEach { Pill(label(it), active = it == selected, onClick = { onSelect(it) }) }
    }
}

@Composable
internal fun RangePills(selected: ChartRange, onSelect: (ChartRange) -> Unit) =
    PillRow(ChartRange.entries, selected, { it.label }, onSelect)

/** Bordered box with a message, shown in place of a chart that has no data. */
@Composable
internal fun ChartPlaceholder(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(220.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(16.dp),
        )
    }
}

/**
 * Plot rectangle and axis mapping. Margins are fractions of the 880×340 reference viewBox in
 * design/charts_gen.py.
 */
internal class ChartFrame(
    size: Size,
    private val tMin: LocalDate,
    tMax: LocalDate,
    private val vMin: Double,
    private val vMax: Double,
) {
    val left = size.width * (58f / 880f)
    val right = size.width * (1f - 18f / 880f)
    val top = size.height * (22f / 340f)
    val bottom = size.height * (1f - 40f / 340f)
    val width = right - left

    /** Scale for strokes and radii relative to the reference width. */
    val scale = size.width / 880f

    private val totalDays = ChronoUnit.DAYS.between(tMin, tMax).toFloat().coerceAtLeast(1f)
    private val vRange = (vMax - vMin).toFloat().coerceAtLeast(1f)

    fun xOf(date: LocalDate): Float = left + width * (ChronoUnit.DAYS.between(tMin, date) / totalDays)

    fun yOf(v: Double): Float = top + (bottom - top) * (1f - ((v - vMin) / vRange).toFloat())

    /** Six horizontal gridlines with value labels, and six date ticks. */
    fun drawAxes(scope: DrawScope, colors: ChartColors, textMeasurer: TextMeasurer) = with(scope) {
        val style = TextStyle(fontSize = 11.sp, color = colors.axisLabel)
        for (k in 0..5) {
            val v = vMin + (vMax - vMin) * k / 5.0
            val y = yOf(v)
            drawLine(color = colors.gridLine, start = Offset(left, y), end = Offset(right, y), strokeWidth = 1f)
            val value = textMeasurer.measure("%.0f".format(v), style)
            drawText(value, topLeft = Offset(left - value.size.width - 6f, y - value.size.height / 2f))

            val x = left + width * (k / 5f)
            val date = textMeasurer.measure(tMin.plusDays((totalDays * k / 5f).toLong()).format(DATE_FMT), style)
            drawText(date, topLeft = Offset(x - date.size.width / 2f, bottom + 6f))
        }
    }
}
