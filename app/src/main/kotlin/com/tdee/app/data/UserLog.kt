package com.tdee.app.data

import com.tdee.domain.DailyIntake
import com.tdee.domain.KalmanTdeeEngine
import com.tdee.domain.TargetCalculator
import com.tdee.domain.Targets
import com.tdee.domain.UserProfile
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The start instant of the log-day [date]: midnight in [zone] shifted forward by [dayStartHour] hours. */
internal fun logDayStart(date: LocalDate, zone: ZoneId, dayStartHour: Int): Instant =
    date.atStartOfDay(zone).toInstant().plusSeconds(dayStartHour * 3600L)

/** One user's profile, weigh-ins and active food entries, with the engine built from them on first use. */
internal class UserLog(
    val profile: UserProfile,
    val weights: List<WeightEntryEntity>,
    private val foods: List<FoodEntryEntity>,
    val zone: ZoneId,
) {
    val intake: List<DailyIntake> = foods.toDailyIntake(zone, profile.dayStartHour)

    val engine by lazy { KalmanTdeeEngine(weights.toWeightSamples(), intake, profile, zone) }

    /** The first weigh-in of each log-day, the same rule the engine uses. */
    val rawKgByDay: Map<LocalDate, Double> by lazy {
        weights.groupBy { dayOf(it.timestamp) }
            .mapValues { (_, entries) -> entries.minBy { it.timestamp }.weightKg }
    }

    val macrosByDay: Map<LocalDate, ConsumedMacros> by lazy {
        foods.groupBy { dayOf(it.timestamp) }.mapValues { (_, entries) -> entries.totalMacros() }
    }

    fun dayOf(t: Instant): LocalDate = logDay(t, zone, profile.dayStartHour)

    fun startOf(date: LocalDate): Instant = logDayStart(date, zone, profile.dayStartHour)

    /** The targets the engine and the profile goal imply at [now]. */
    fun targetsAt(now: Instant): Targets =
        TargetCalculator.targets(engine.estimateAt(now), engine.weightTrendAt(now), profile)
}
