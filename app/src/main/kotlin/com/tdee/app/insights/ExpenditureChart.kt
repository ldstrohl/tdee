package com.tdee.app.insights

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.tdee.app.data.DayExpenditurePoint
import com.tdee.app.ui.theme.ChartColors
import com.tdee.app.ui.theme.LocalChartColors
import java.time.LocalDate

// ---------------------------------------------------------------------------
// Expenditure chart section
// ---------------------------------------------------------------------------

@Composable
internal fun ExpenditureChartSection(
    points: List<DayExpenditurePoint>,
    selectedRange: ChartRange,
    onRangeSelected: (ChartRange) -> Unit,
    onMaximize: () -> Unit = {},
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ChartHeader("Expenditure", canExpand = points.size >= 2, onExpand = onMaximize)
        RangePills(selectedRange, onRangeSelected)

        when {
            points.isEmpty() -> ChartPlaceholder("Log food to see expenditure")
            else -> {
                val chartColors = LocalChartColors.current
                val textMeasurer = rememberTextMeasurer()
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(880f / 340f)
                        .clickable(onClick = onMaximize),
                ) {
                    drawExpenditureChart(
                        points = points,
                        colors = chartColors,
                        textMeasurer = textMeasurer,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Canvas drawing — matches expend_chart() geometry from design/charts_gen.py
// ---------------------------------------------------------------------------

/**
 * Draws the expenditure chart on the current Canvas.
 *
 * Geometry mirrors expend_chart() in design/charts_gen.py:
 *   - Same 880×340 viewBox margins as the trend chart (ml=58, mr=18, mt=22, mb=40)
 *   - Intake bars (intakeBar color; skip days with null intakeKcal)
 *   - Deficit-only green shading between bar-top and TDEE line when intake < TDEE
 *   - TDEE polyline (tdeeLine color, stroke-width 3 scaled)
 *   - ~6 y-gridlines + ~6 date ticks
 */
internal fun DrawScope.drawExpenditureChart(
    points: List<DayExpenditurePoint>,
    colors: ChartColors,
    textMeasurer: TextMeasurer,
    xDomain: Pair<LocalDate, LocalDate>? = null,
) {
    // X domain. An explicit [xDomain] (pinch/pan in the full-screen view) narrows the window;
    // only the points inside it are drawn, and bar width / y-scale key off that visible subset.
    val tMin = xDomain?.first ?: points.first().date
    val tMax = xDomain?.second ?: points.last().date
    val drawPoints = if (xDomain == null) points
        else points.filter { !it.date.isBefore(tMin) && !it.date.isAfter(tMax) }
    val n = drawPoints.size.coerceAtLeast(1)
    // Y domain — include all intakeKcal (non-null) and all tdeeKcal values, ±150 padding
    val intakeValues = drawPoints.mapNotNull { it.intakeKcal }
    val tdeeValues = drawPoints.map { it.tdeeKcal }
    val allVals = intakeValues + tdeeValues
    val vMin = ((allVals.minOrNull() ?: 1500.0) - 150.0)
    val vMax = ((allVals.maxOrNull() ?: 3000.0) + 150.0)
    val frame = ChartFrame(size, tMin, tMax, vMin, vMax)
    frame.drawAxes(this, colors, textMeasurer)

    // Bar half-width: scaled to match design (0.7 × plot-width / n, min 1.5)
    val bw = (frame.width / n.toFloat() * 0.7f).coerceAtLeast(1.5f * frame.scale)

    // Clip bars + line to the plot rect so a panned window never bleeds into the gutter.
    clipRect(left = frame.left, top = frame.top, right = frame.right, bottom = frame.bottom) {
        // ---- Intake bars + deficit shading ----
        for (point in drawPoints) {
            val x = frame.xOf(point.date)
            val intakeKcal = point.intakeKcal ?: continue  // skip unlogged days

            val yIntake = frame.yOf(intakeKcal)
            val yTdee = frame.yOf(point.tdeeKcal)

            // Intake bar (from bottom up to intake level)
            drawRect(
                color = colors.intakeBar,
                topLeft = Offset(x - bw / 2f, yIntake),
                size = Size(bw, frame.bottom - yIntake),
                alpha = 0.85f,
            )

            // Deficit-only shading: shade the gap between bar-top and TDEE line ONLY when intake < TDEE
            if (intakeKcal < point.tdeeKcal) {
                drawRect(
                    color = colors.deficitFill,
                    topLeft = Offset(x - bw / 2f, yTdee),
                    size = Size(bw, yIntake - yTdee),
                    alpha = 0.7f,
                )
            }
        }

        // ---- TDEE polyline (stroke-width 3 at reference width) ----
        if (drawPoints.size >= 2) {
            val path = Path()
            drawPoints.forEachIndexed { i, p ->
                val x = frame.xOf(p.date)
                val y = frame.yOf(p.tdeeKcal)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, color = colors.tdeeLine, style = Stroke(width = 3f * frame.scale))
        }
    }
}
