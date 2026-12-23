package com.tdee.app.data

import com.tdee.domain.Projection
import com.tdee.domain.Targets
import java.time.LocalDate

// ---------------------------------------------------------------------------
// Weight series
// ---------------------------------------------------------------------------

/**
 * One data point in the weight-over-time chart.
 *
 * @param rawKg that day's first-of-day measurement in kg, or null if no measurement was recorded.
 * @param emaKg trend weight in kg as produced by the engine for that day. Always present for
 *   every day from the first measurement through today.
 * @param inBreak true for the days of a tracking gap, between the last weigh-in before it and the
 *   trend restart after it. The trend there is unknown, so the chart does not draw it.
 */
data class DayWeightPoint(
    val date: LocalDate,
    val rawKg: Double?,
    val emaKg: Double,
    val inBreak: Boolean = false,
)

// ---------------------------------------------------------------------------
// Expenditure series
// ---------------------------------------------------------------------------

/**
 * One data point in the intake-vs-expenditure chart.
 *
 * @param intakeKcal that day's logged intake in kcal, or null if the day was not fully logged
 *   (missing/incomplete). Never zero-filled.
 * @param tdeeKcal TDEE estimate in kcal as produced by the engine for that day.
 * @param calibrating true while the engine's TDEE uncertainty on that day was above its
 *   calibration threshold (about the first 3 weeks of data).
 */
data class DayExpenditurePoint(
    val date: LocalDate,
    val intakeKcal: Double?,
    val tdeeKcal: Double,
    val calibrating: Boolean,
)

// ---------------------------------------------------------------------------
// Macro summary
// ---------------------------------------------------------------------------

/**
 * Time window for [TdeeRepository.macroSummary].
 *
 * TODAY = today's logged totals (not an average).
 * All other windows = per-day averages over complete logging days only within the window.
 */
enum class ChartWindow(val label: String) {
    TODAY("Today"), M1("1 mo"), M3("3 mo"), M6("6 mo"), Y1("1 yr"), ALL("All")
}

/**
 * Macro and calorie summary for a given [ChartWindow].
 *
 * For TODAY: fields represent the day's running totals; [completeDays] and [totalDays] are
 * both 1 (semantically N/A — treat them as informational only).
 *
 * For all other windows: fields are per-day averages over complete logging days in the window.
 * [completeDays] is the count of days that had at least one food entry (complete=true);
 * [totalDays] is the count of calendar days in the window.
 *
 * All macro values are in grams; [kcal] is in kcal. Units are canonical (no lb/oz).
 */
data class MacroSummary(
    val proteinG: Double,
    val fatG: Double,
    val carbG: Double,
    val kcal: Double,
    val completeDays: Int,
    val totalDays: Int,
    val targets: Targets,
)

// ---------------------------------------------------------------------------
// Weight projection
// ---------------------------------------------------------------------------

/**
 * Dual projection for the goal-weight chart.
 *
 * [goalPace] projects arrival at [goalKg] using the profile's [UserProfile.goalRateKgPerWeek].
 * [currentPace] projects arrival using the slope observed in the recent trend window.
 * [expectedPace] projects arrival using the λ-blended expected rate (recent + long-run) from
 * `PaceEstimator`; [expectedRateKgPerDay] is that blended rate (needed for the P90 cone endpoints).
 *
 * Any projection may be [Projection.Unreachable] (e.g. a pace is flat or moving away from goal).
 *
 * All weights are in kg; UI converts to the display unit.
 */
data class WeightProjection(
    val currentTrendKg: Double,
    val goalKg: Double,
    val goalPace: Projection,
    val currentPace: Projection,
    val expectedPace: Projection,
    val expectedRateKgPerDay: Double,
)
