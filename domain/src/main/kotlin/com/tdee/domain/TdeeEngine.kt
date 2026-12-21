package com.tdee.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Time-queryable TDEE/weight-trend engine. This interface is the EKF seam:
 * a future Extended-Kalman-Filter engine is simply another implementation,
 * with all windowing/blend/aggregation logic hidden behind these two queries.
 */
interface TdeeEngine {
    /** EMA trend weight in kg evaluated at the log-day containing [asOf]. */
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

/**
 * Default windowed engine.
 *
 * Construction takes the raw data, the profile, and an explicit [zone] so that
 * log-day bucketing is a pure function of inputs (testable with fixed instants).
 */
class DefaultTdeeEngine(
    private val samples: List<WeightSample>,
    private val intake: List<DailyIntake>,
    private val profile: UserProfile,
    private val zone: ZoneId,
) : TdeeEngine {

    /**
     * Map an instant to its log-day: shift back by [UserProfile.dayStartHour]
     * hours before taking the local date, so a custom day boundary works.
     */
    private fun logDay(t: Instant): LocalDate = logDay(t, profile, zone)

    /** Aggregated daily weights (first weigh-in per log-day), computed ONCE per engine instance. */
    private val dailyWeights: Map<LocalDate, Double> by lazy { firstWeighInPerDay(samples, profile, zone) }

    private val firstAggregatedDay: LocalDate? by lazy { dailyWeights.keys.minOrNull() }
    private val lastAggregatedDay: LocalDate? by lazy { dailyWeights.keys.maxOrNull() }

    /**
     * The dense daily EMA series over ALL aggregated weight days, computed ONCE.
     * Keyed [firstAggregatedDay]..[lastAggregatedDay] inclusive; empty when there are no samples.
     * Because the EMA is prefix-stable (each day depends only on prior days), this single cached
     * series answers [emaAt] for any date by lookup instead of re-running the recursion per query.
     *
     * Gap-aware update: the smoothing constant α = 2/(N+1) is a *per-day* rate, but weigh-ins are
     * irregular. On a weigh-in that lands [dtDays] days after the previous weigh-in we apply the
     * compounded coefficient
     *   αEff = 1 − (1 − α)^dtDays
     * once, so the EMA's group delay is (N−1)/2 *days* rather than *samples*.
     * (A gap of dtDays is equivalent to dtDays daily carry-forwards followed by a single α update
     * on a hypothetical unchanged reading, collapsed into one step.)
     * For a daily logger dtDays = 1 and αEff = α — identical to the old behavior.
     * Non-weigh-in days still carry the value forward, so the series is dense.
     *
     * Restart after a break: when the weigh-in is the first one after a tracking gap
     * ([DataGaps.restartsTrend]), the EMA restarts at that reading instead of blending it with
     * the pre-gap trend. Otherwise up to (1 − α)^dt of the old trend would leak into the new
     * segment and slowly drift the trend by part of the gap's weight change.
     */
    private val trend: Pair<Map<LocalDate, Double>, List<LocalDate>> by lazy {
        val daily = dailyWeights
        if (daily.isEmpty()) return@lazy emptyMap<LocalDate, Double>() to emptyList()
        val firstDay = daily.keys.min()
        val endDay = daily.keys.max()
        val gaps = DataGaps.intakeGaps(completeIntakeDays, firstDataDay!!, endDay)

        val alpha = 2.0 / (profile.smoothingWindowDays + 1)
        val series = LinkedHashMap<LocalDate, Double>()
        val restarts = ArrayList<LocalDate>()
        var ema = daily.getValue(firstDay)
        series[firstDay] = ema
        var lastWeighDay = firstDay
        var day = firstDay.plusDays(1)
        while (!day.isAfter(endDay)) {
            val w = daily[day]
            if (w != null) {
                if (DataGaps.restartsTrend(lastWeighDay, day, gaps)) {
                    ema = w
                    restarts.add(day)
                } else {
                    val dtDays = ChronoUnit.DAYS.between(lastWeighDay, day).toDouble()
                    val alphaEff = 1 - (1 - alpha).pow(dtDays)
                    ema = alphaEff * w + (1 - alphaEff) * ema
                }
                lastWeighDay = day
            }
            series[day] = ema
            day = day.plusDays(1)
        }
        series to restarts
    }

    private val emaByDay: Map<LocalDate, Double> get() = trend.first

    /** Log-days on which the trend restarted after a tracking gap, in order. */
    val trendRestartDays: List<LocalDate> get() = trend.second

    /**
     * First log-day of the unbroken trend that contains [asOf]: the latest restart on or before
     * it, else the first weigh-in day. Null when there are no weigh-ins. Measure trend slopes
     * from no earlier than this day, so a slope never spans a break.
     */
    fun trendSegmentStart(asOf: Instant): LocalDate? {
        val day = logDay(asOf)
        return trendRestartDays.lastOrNull { !it.isAfter(day) } ?: firstAggregatedDay
    }

    private val completeIntakeDays: Set<LocalDate> by lazy {
        intake.filter { it.complete }.mapTo(HashSet()) { it.date }
    }

    /** Earliest day with a weigh-in or complete intake; gap detection starts here. */
    private val firstDataDay: LocalDate? by lazy {
        listOfNotNull(firstAggregatedDay, completeIntakeDays.minOrNull()).minOrNull()
    }

    /**
     * EMA trend weight at the log-day [endDay], sliced from the cached [emaByDay].
     * Days on/before the last aggregated day are exact map hits; days after it carry the final
     * EMA value forward (matching the old per-query dense build). Returns null when there are no
     * samples or [endDay] precedes the first measured day.
     */
    private fun emaAt(endDay: LocalDate): Double? {
        val fd = firstAggregatedDay ?: return null
        if (endDay.isBefore(fd)) return null
        return emaByDay[endDay] ?: emaByDay.getValue(lastAggregatedDay!!)
    }

    override fun weightTrendAt(asOf: Instant): Double {
        val endDay = logDay(asOf)
        // If no EMA is defined yet (no samples on/before endDay), fall back to
        // the latest raw sample at/before asOf, else the latest raw sample, else NaN.
        return emaAt(endDay)
            ?: samples.filter { !it.t.isAfter(asOf) }.maxByOrNull { it.t }?.kg
            ?: samples.maxByOrNull { it.t }?.kg
            ?: Double.NaN
    }

    /** Mifflin–St Jeor formula seed (RMR * activity multiplier). */
    private fun formulaTdee(asOf: Instant): Double =
        mifflinTdee(profile, weightTrendAt(asOf), asOf.atZone(zone).year)

    /**
     * Holder for the empirical computation. [tdee] is null when there is no usable
     * empirical signal (fall back to pure formula). [span] is the ACTUAL number of
     * days between the two EMA endpoints, [dataDays] the count of paired data days
     * (defined EMA AND complete intake) in the window — it drives the method label
     * and [TdeeEstimate.calibrating] — and [intakeDays] the count of complete intake
     * days averaged, which feeds the empirical standard error.
     */
    private data class Empirical(
        val tdee: Double?,
        val span: Int,
        val dataDays: Int,
        val intakeDays: Int,
    )

    /**
     * Empirical TDEE over the trailing window ending the day BEFORE [asOf]'s log-day
     * (the in-progress current day is excluded).
     *
     * Anchored-window / actual-span form (the fix that makes a long W usable from
     * day ~2): windowEnd = the day before logDay(asOf); the naive start is
     * windowEnd-(W-1), but the window START is anchored forward to the first
     * aggregated weigh-in day so an empirical signal exists as soon as there are two
     * EMA endpoints. [span] is the true day-count between those endpoints, and the
     * trend delta is divided by [span] (not a fixed W). avg_intake is the mean over
     * COMPLETE intake days in [windowStart .. windowEnd].
     *
     * dataDays = count of days in the window with BOTH a defined EMA value and a
     * complete intake entry — the paired-data measure that classifies the estimate.
     */
    private fun empirical(asOf: Instant): Empirical {
        val w = profile.tdeeWindowDays
        val today = logDay(asOf)
        val windowEnd = today.minusDays(1)

        val daily = dailyWeights
        if (daily.isEmpty()) return Empirical(null, 0, 0, 0)
        val firstWeightDay = daily.keys.min()

        // Anchor the start to the first weigh-in so the empirical term exists early.
        val naiveStart = windowEnd.minusDays((w - 1).toLong())
        val windowStart = if (naiveStart.isBefore(firstWeightDay)) firstWeightDay else naiveStart
        if (windowEnd.isBefore(windowStart)) return Empirical(null, 0, 0, 0)
        val span = ChronoUnit.DAYS.between(windowStart, windowEnd).toInt()
        if (span < 1) return Empirical(null, 0, 0, 0)

        // Split the window at tracking gaps and pool the energy balance over the segments:
        //   TDEE = (Σ span_s·Ī_s − ρ·Σ ΔE_s) / Σ span_s
        // With no gap this is the single-window form Ī − ρ·ΔE/span. A segment that follows a gap
        // starts at its first weigh-in, because the trend before that is the stale pre-gap value.
        val gaps = DataGaps.intakeGaps(completeIntakeDays, firstDataDay!!, windowEnd)
        val intakeByDay = intake.associateBy { it.date }
        var spanSum = 0
        var balanceSum = 0.0
        var dataDays = 0
        var intakeDays = 0
        fun addSegment(a: LocalDate, b: LocalDate) {
            val afterGap = gaps.any { it.endInclusive == a.minusDays(1) }
            val start = if (afterGap) daily.keys.filter { !it.isBefore(a) && !it.isAfter(b) }.minOrNull() ?: return
                else a
            val segSpan = ChronoUnit.DAYS.between(start, b).toInt()
            if (segSpan < 1) return
            val emaStart = emaAt(start) ?: return
            val emaEnd = emaAt(b) ?: return
            val kcals = generateSequence(start) { it.plusDays(1) }.takeWhile { !it.isAfter(b) }
                .mapNotNull { d -> intakeByDay[d]?.takeIf { it.complete }?.kcal }.toList()
            if (kcals.isEmpty()) return
            spanSum += segSpan
            balanceSum += segSpan * kcals.average() - (emaEnd - emaStart) * profile.energyDensityKcalPerKg
            dataDays += kcals.size // every day here is on/after a weigh-in, so its EMA is defined
            intakeDays += kcals.size
        }
        var cursor = windowStart
        for (gap in gaps) {
            if (gap.endInclusive.isBefore(cursor)) continue
            if (gap.start.isAfter(cursor)) addSegment(cursor, gap.start.minusDays(1))
            cursor = gap.endInclusive.plusDays(1)
        }
        if (!cursor.isAfter(windowEnd)) addSegment(cursor, windowEnd)

        if (spanSum == 0) return Empirical(null, span, dataDays, 0)
        return Empirical(balanceSum / spanSum, spanSum, dataDays, intakeDays)
    }

    override fun estimateAt(asOf: Instant): TdeeEstimate {
        val w = profile.tdeeWindowDays
        val formula = formulaTdee(asOf)
        val emp = empirical(asOf)
        val empiricalTdee = emp.tdee

        // Precision-weighted (inverse-variance) shrinkage of the Mifflin prior toward
        // the empirical estimate: est = (w_f·formula + w_e·emp)/(w_f+w_e), w = 1/SE².
        // The posterior SE is sqrt(1/(w_f+w_e)). With no empirical signal this reduces
        // to the pure formula prior (posterior SE = SE_FORMULA).
        val wF = 1.0 / (SE_FORMULA * SE_FORMULA)
        if (empiricalTdee == null) {
            return TdeeEstimate(
                valueKcal = formula,
                method = TdeeMethod.FORMULA,
                uncertaintyKcal = sqrt(1.0 / wF),
                calibrating = true,
            )
        }

        val seEmp = seEmpirical(emp.span, emp.intakeDays)
        val wE = 1.0 / (seEmp * seEmp)
        val value = (wF * formula + wE * empiricalTdee) / (wF + wE)

        return TdeeEstimate(
            valueKcal = value,
            method = if (emp.dataDays >= w) TdeeMethod.EMPIRICAL else TdeeMethod.BLEND,
            uncertaintyKcal = sqrt(1.0 / (wF + wE)),
            calibrating = emp.dataDays < CALIBRATION_DAYS,
        )
    }

    /**
     * Analytic standard error of the empirical estimator (kcal):
     *   Var = σ_I²/n  +  (ρ/span)² · 2 · Var(EMA),
     *   Var(EMA) = σ_W² · α/(2−α),  α = 2/(N+1)   (steady-state EMA variance)
     * The two EMA endpoints ~span days apart are treated as independent (factor 2),
     * so doubling the span quarters the trend-delta noise — the term that lets the
     * empirical estimate earn trust quickly as the window fills.
     *
     * Note: Var(EMA) here uses the dense-sampling α. Under gap-aware updates
     * (sparse logging) the effective per-update coefficient is larger, so the
     * true steady-state EMA variance is higher and this term is a lower bound.
     */
    private fun seEmpirical(span: Int, intakeDays: Int): Double {
        val alpha = 2.0 / (profile.smoothingWindowDays + 1)
        val varEma = sigmaW * sigmaW * alpha / (2 - alpha)
        val rho = profile.energyDensityKcalPerKg
        val variance = sigmaI * sigmaI / maxOf(intakeDays, 1) +
            (rho / span) * (rho / span) * 2 * varEma
        return sqrt(variance)
    }

    // ---- Measured-noise inputs for the empirical SE (data-driven, no magic numbers) ----
    // σ_W = scatter of raw daily weigh-ins about their EMA (kg); σ_I = scatter of complete
    // daily intake (kcal). Both are measured from this user's own data; below MIN_SIGMA_SAMPLES
    // observations — or when the data is degenerate (flat → zero scatter) — safe defaults apply.
    private val sigmaW: Double by lazy {
        val daily = dailyWeights
        if (daily.size < MIN_SIGMA_SAMPLES) return@lazy SIGMA_W_DEFAULT
        val resid = daily.mapNotNull { (d, kg) -> emaByDay[d]?.let { kg - it } }
        if (resid.isEmpty()) return@lazy SIGMA_W_DEFAULT
        val rms = sqrt(resid.sumOf { it * it } / resid.size)
        if (rms > 0.0) rms else SIGMA_W_DEFAULT
    }

    private val sigmaI: Double by lazy {
        val kcals = intake.filter { it.complete }.map { it.kcal }
        if (kcals.size < MIN_SIGMA_SAMPLES) return@lazy SIGMA_I_DEFAULT
        val mean = kcals.average()
        val sd = sqrt(kcals.sumOf { (it - mean) * (it - mean) } / kcals.size)
        if (sd > 0.0) sd else SIGMA_I_DEFAULT
    }

    private companion object {
        const val SE_FORMULA = 500.0      // prior standard error on the Mifflin formula (kcal)
        const val SIGMA_W_DEFAULT = 1.0   // fallback weigh-in scatter about the EMA (kg)
        const val SIGMA_I_DEFAULT = 500.0 // fallback daily-intake scatter (kcal)
        const val MIN_SIGMA_SAMPLES = 8   // below this many observations, use the defaults
        // "Calibrating" UX horizon: paired-data days before the estimate is presented as settled.
        // Kept independent of the 180-day averaging window — shrinkage makes the estimate
        // trustworthy within ~2 weeks, so a full-window rule would flag "calibrating" for 6 months.
        const val CALIBRATION_DAYS = 14
    }
}
