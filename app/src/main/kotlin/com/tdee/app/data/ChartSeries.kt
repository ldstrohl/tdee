package com.tdee.app.data

import com.tdee.domain.GoalProjector
import com.tdee.domain.PaceEstimator
import com.tdee.domain.Projection
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Every log-day from the first weigh-in through [now]; empty without weigh-ins. */
private fun UserLog.chartDays(now: Instant): List<LocalDate> {
    val first = rawKgByDay.keys.minOrNull() ?: return emptyList()
    return daysUntil(first, dayOf(now).plusDays(1))
}

/** The days in [from, until). */
private fun daysUntil(from: LocalDate, until: LocalDate): List<LocalDate> =
    generateSequence(from) { it.plusDays(1) }.takeWhile { it.isBefore(until) }.toList()

internal fun UserLog.weightSeries(now: Instant): List<DayWeightPoint> {
    // Days between the last weigh-in before a break and the trend restart after it: the trend
    // is unknown there, so the chart leaves them out instead of drawing a flat line.
    val breakDays = engine.trendRestartDays.flatMap { restart ->
        daysUntil(rawKgByDay.keys.filter { it.isBefore(restart) }.max().plusDays(1), restart)
    }.toSet()

    return chartDays(now).map { day ->
        DayWeightPoint(
            date = day,
            rawKg = rawKgByDay[day],
            emaKg = engine.weightTrendAt(startOf(day)),
            inBreak = day in breakDays,
        )
    }
}

internal fun UserLog.expenditureSeries(now: Instant): List<DayExpenditurePoint> {
    val intakeByDay = intake.associateBy { it.date }
    return chartDays(now).map { day ->
        val estimate = engine.estimateAt(startOf(day))
        DayExpenditurePoint(
            date = day,
            intakeKcal = intakeByDay[day]?.takeIf { it.complete }?.kcal,
            tdeeKcal = estimate.valueKcal,
            calibrating = estimate.calibrating,
        )
    }
}

internal fun UserLog.weightProjection(now: Instant): WeightProjection? {
    val goalKg = profile.goalWeightKg ?: return null
    val trendKg = engine.weightTrendAt(now)
    val today = dayOf(now)

    // Slopes are measured only within the unbroken trend: a lookback that crossed a tracking
    // gap would read the whole gap's weight change as a few days of pace.
    val segmentDays = engine.trendSegmentStart(now)?.let { ChronoUnit.DAYS.between(it, today) } ?: 0L
    fun slopeOver(days: Long) = (trendKg - engine.weightTrendAt(startOf(today.minusDays(days)))) / days

    fun paceAt(rateKgPerDay: Double) =
        GoalProjector.projectAtRate(trendKg, goalKg, rateKgPerDay, asOf = now, zone = zone)
    fun measuredPaceAt(rateKgPerDay: Double) =
        if (segmentDays < MIN_PACE_DAYS) Projection.Unreachable(PACE_NEEDS_DATA) else paceAt(rateKgPerDay)

    // Current pace: slope of the trend over a short recent lookback, so it reflects the latest
    // trend and not the whole history.
    val recentSpan = minOf(PaceEstimator.RECENT_LOOKBACK_DAYS, segmentDays)
    val recentRate = if (recentSpan > 0) slopeOver(recentSpan) else 0.0

    // Expected pace: λ-blend of the recent rate and a stable long-run rate. The actual long-run
    // span goes to expectedPace() so a young log degenerates to the recent rate.
    val longRunSpan = minOf(PaceEstimator.LONGRUN_LOOKBACK_DAYS, segmentDays)
    val expectedRate = PaceEstimator.expectedPace(
        recent = recentRate,
        longRun = if (longRunSpan > 0) slopeOver(longRunSpan) else recentRate,
        longRunSpanDays = longRunSpan,
    )

    return WeightProjection(
        currentTrendKg = trendKg,
        goalKg = goalKg,
        goalPace = paceAt(profile.goalRateKgPerWeek / 7.0),
        currentPace = measuredPaceAt(recentRate),
        expectedPace = measuredPaceAt(expectedRate),
        expectedRateKgPerDay = expectedRate,
    )
}

/** Days of unbroken trend needed before the chart shows a measured pace. */
internal const val MIN_PACE_DAYS = 7L

/** [Projection.Unreachable] reason while the trend since a break is too short to measure a pace. */
const val PACE_NEEDS_DATA = "needs a week of data since the break"
