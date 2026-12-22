package com.tdee.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Time-queryable TDEE/weight-trend engine, implemented by [KalmanTdeeEngine], with all filtering and
 * aggregation logic hidden behind these two queries.
 */
interface TdeeEngine {
    /** Trend weight in kg evaluated at the log-day containing [asOf]. */
    fun weightTrendAt(asOf: Instant): Double

    /** TDEE estimate evaluated as of [asOf]. */
    fun estimateAt(asOf: Instant): TdeeEstimate
}

/**
 * Log-day of [t]: shift back by [UserProfile.dayStartHour] hours before taking the local date, so a
 * custom day boundary works.
 */
internal fun logDay(t: Instant, profile: UserProfile, zone: ZoneId): LocalDate =
    t.minusSeconds(profile.dayStartHour.toLong() * 3600).atZone(zone).toLocalDate()

/** Each log-day's FIRST (earliest timestamp) weigh-in, in kg, keyed by log-day. */
internal fun firstWeighInPerDay(samples: List<WeightSample>, profile: UserProfile, zone: ZoneId): Map<LocalDate, Double> {
    val byDay = HashMap<LocalDate, WeightSample>()
    for (s in samples) {
        val day = logDay(s.t, profile, zone)
        val cur = byDay[day]
        if (cur == null || s.t.isBefore(cur.t)) byDay[day] = s
    }
    return byDay.mapValues { it.value.kg }
}

/** Mifflin–St Jeor formula seed: RMR at [kg] and the age reached in [year], times the activity multiplier. */
internal fun mifflinTdee(profile: UserProfile, kg: Double, year: Int): Double {
    val age = year - profile.birthYear
    val rmr = when (profile.sex) {
        Sex.MALE -> 10 * kg + 6.25 * profile.heightCm - 5 * age + 5
        Sex.FEMALE -> 10 * kg + 6.25 * profile.heightCm - 5 * age - 161
    }
    return rmr * profile.activityLevel.multiplier
}
