package com.tdee.domain

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Breaks in tracking. The empirical TDEE is an energy balance, intake − ρ·ΔW/Δt, so it is valid
 * only over days where intake is known. A run of [MIN_GAP_DAYS] or more log-days with no complete
 * intake is a *gap*: the weight change across it has no matching intake, so it must not enter the
 * estimate. Shorter runs (a missed day or two) stay in, as before: their intake is missing data,
 * not zero.
 */
object DataGaps {
    /** Shortest run of unlogged days that counts as a break in tracking. */
    const val MIN_GAP_DAYS = 7

    /** Runs of at least [MIN_GAP_DAYS] days in [from]..[to] that are not in [intakeDays], in order. */
    fun intakeGaps(intakeDays: Set<LocalDate>, from: LocalDate, to: LocalDate): List<ClosedRange<LocalDate>> {
        val gaps = ArrayList<ClosedRange<LocalDate>>()
        var runStart: LocalDate? = null
        var day = from
        while (!day.isAfter(to)) {
            if (day in intakeDays) {
                runStart?.let { if (ChronoUnit.DAYS.between(it, day) >= MIN_GAP_DAYS) gaps.add(it..day.minusDays(1)) }
                runStart = null
            } else if (runStart == null) {
                runStart = day
            }
            day = day.plusDays(1)
        }
        runStart?.let { if (ChronoUnit.DAYS.between(it, to) + 1 >= MIN_GAP_DAYS) gaps.add(it..to) }
        return gaps
    }

    /**
     * True when the weigh-in on [day] starts a new trend: the previous weigh-in was on [prevDay],
     * at least [MIN_GAP_DAYS] earlier, and a gap in [gaps] ended in between. A weekly weigher who
     * keeps logging food does not restart; a return from a break in both streams does.
     */
    fun restartsTrend(prevDay: LocalDate, day: LocalDate, gaps: List<ClosedRange<LocalDate>>): Boolean =
        ChronoUnit.DAYS.between(prevDay, day) >= MIN_GAP_DAYS &&
            gaps.any { !it.endInclusive.isBefore(prevDay) && it.endInclusive.isBefore(day) }

    /**
     * The weigh-in days in [weighDays] that start a new trend ([restartsTrend]), in order. Gaps are
     * found from the first weigh-in or logged day through the last weigh-in.
     */
    fun trendRestartDays(weighDays: Collection<LocalDate>, intakeDays: Set<LocalDate>): List<LocalDate> {
        val days = weighDays.sorted()
        if (days.isEmpty()) return emptyList()
        val from = listOfNotNull(days.first(), intakeDays.minOrNull()).min()
        val gaps = intakeGaps(intakeDays, from, days.last())
        return days.zipWithNext().filter { (prev, day) -> restartsTrend(prev, day, gaps) }.map { it.second }
    }
}
