package com.tdee.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Tuning of [KalmanTdeeEngine]. Defaults come from maximum-likelihood fits on a 559-day real log
 * (see `reports/kalman_backtest.py`, kept out of the repository with the data):
 *
 * @param weighInSdKg white noise on a weigh-in (scale, posture, gut content).
 * @param waterSdKg stationary SD of the water/glycogen offset.
 * @param waterTauDays correlation time of that offset (first-order Gauss–Markov).
 * @param tdeeWalkKcalPerSqrtDay TDEE random-walk density: how fast true TDEE may drift. This sets the
 *   filter's bandwidth; 20 is the most responsive round value the likelihood does not reject (5 %).
 * @param loggedIntakeSdKcal random error of a logged day's intake.
 * @param unloggedDailySdKcal day-to-day scatter of an unlogged day's intake about TDEE.
 * @param unloggedOffsetSdKcal persistent offset of intake across one run of unlogged days (a break).
 *   It makes the uncertainty of the weight change across a break grow with its length squared, so a
 *   regain during a break moves weight, not TDEE.
 * @param unloggedMeanWindowDays an unlogged run is expected to eat like the logged days in this many
 *   days before it (no recent logs: maintenance).
 * @param tdeePerKgKcal TDEE change per kg of body-mass change (Hall et al. 2011: 10 kcal/day per lb).
 * @param priorTdeeSdKcal SD of the Mifflin–St Jeor prior.
 * @param calibratingSdKcal the estimate is "calibrating" while its posterior SD is above this.
 */
data class KalmanParams(
    val weighInSdKg: Double = 0.5,
    val waterSdKg: Double = 0.5,
    val waterTauDays: Double = 15.0,
    val tdeeWalkKcalPerSqrtDay: Double = 20.0,
    val loggedIntakeSdKcal: Double = 300.0,
    val unloggedDailySdKcal: Double = 500.0,
    val unloggedOffsetSdKcal: Double = 400.0,
    val unloggedMeanWindowDays: Int = 14,
    val tdeePerKgKcal: Double = 22.0,
    val priorTdeeSdKcal: Double = 500.0,
    val calibratingSdKcal: Double = 250.0,
)

/**
 * Linear Kalman filter over one log-day steps. State x = [W, T, b, β]:
 * W body mass at the morning weigh-in (kg), T TDEE (kcal/day), b water/glycogen offset (kg),
 * β the intake offset of the current break (kcal/day, used only on unlogged days). ρ = energy density.
 *
 * Logged day with intake I:
 * ```
 *   W' = W + (I − T)/ρ + e_W      var e_W = (σ_I/ρ)²
 *   T' = T + γ(I − T)/ρ + e_T     var e_T = σ_T²
 *   b' = φ·b + e_b                φ = exp(−1/τ),  var e_b = σ_b²(1 − φ²)
 * ```
 * Unlogged day: I − T := δ + β + ε, so W' = W + (δ + β)/ρ + e_W and T' = T + γ(δ + β)/ρ + e_T, with
 * var e_W = (σ_I² + σ_Ud²)/ρ². δ = (mean logged intake over the prior window) − T̂, frozen when the
 * run starts; β is re-drawn as N(0, σ_Ub²) on its first day. T does not enter W during the run, so
 * weigh-ins during a break inform β, not T. (Using T̂ in δ ignores its ~120 kcal error, which is
 * small beside σ_Ub.)
 *
 * Weigh-in: z = W + b + v, var v = σ_v². The filter starts at the first weigh-in with
 * W diffuse, T ~ N(Mifflin, σ_T0²). At a trend restart (a break in both streams, [DataGaps]) W is
 * made diffuse again. [estimateAt] reads the posterior after that day's weigh-in, so it
 * uses intake only through the day before (the in-progress day is excluded).
 * [weightTrendAt] is W, the mass without the water offset.
 */
class KalmanTdeeEngine(
    private val samples: List<WeightSample>,
    intake: List<DailyIntake>,
    private val profile: UserProfile,
    private val zone: ZoneId,
    private val params: KalmanParams = KalmanParams(),
) : TdeeEngine {

    private val weighIns: Map<LocalDate, Double> = firstWeighInPerDay(samples, profile, zone)
    private val loggedKcal: Map<LocalDate, Double> =
        intake.filter { it.complete }.associate { it.date to it.kcal }
    private val firstDay: LocalDate? = weighIns.keys.minOrNull()
    private val lastDay: LocalDate? = firstDay?.let {
        listOfNotNull(weighIns.keys.max(), loggedKcal.keys.maxOrNull()?.plusDays(1)).max()
    }

    /** First logged day the filter uses. Through that day the estimate is still the formula prior. */
    private val firstLoggedDay: LocalDate? = firstDay?.let { f -> loggedKcal.keys.filter { !it.isBefore(f) }.minOrNull() }

    /**
     * Filter state on a day. [prevLogged]: the day before had logged intake. [delta]: expected
     * intake − TDEE of the current unlogged run. Arrays are never mutated after construction.
     */
    private class State(val x: DoubleArray, val p: Array<DoubleArray>, val prevLogged: Boolean, val delta: Double)

    /** Posteriors for firstDay..lastDay, computed once (the filter is causal, so prefix-stable). */
    private val posteriors: Map<LocalDate, State> by lazy { run() }

    private fun run(): Map<LocalDate, State> {
        val start = firstDay ?: return emptyMap()
        val z0 = weighIns.getValue(start)
        var s = State(
            x = doubleArrayOf(z0, mifflinTdee(profile, z0, start.year), 0.0, 0.0),
            p = diag(DIFFUSE_MASS_VAR, sq(params.priorTdeeSdKcal), sq(params.waterSdKg), sq(params.unloggedOffsetSdKcal)),
            prevLogged = true,
            delta = 0.0,
        )
        val out = LinkedHashMap<LocalDate, State>()
        val restarts = trendRestartDays.toHashSet()
        var day = start
        val end = lastDay!!
        while (!day.isAfter(end)) {
            weighIns[day]?.let {
                if (day in restarts) s = forgetMass(s)
                s = update(s, it)
            }
            out[day] = s
            s = advance(s, day)
            day = day.plusDays(1)
        }
        return out
    }

    /** State at [day], or null before the first weigh-in. Past the data, carry forward unlogged days. */
    private fun stateAt(day: LocalDate): State? {
        val first = firstDay ?: return null
        if (day.isBefore(first)) return null
        posteriors[day]?.let { return it }
        var s = posteriors.getValue(lastDay!!)
        var d: LocalDate = lastDay
        while (d.isBefore(day)) {
            s = advance(s, d)
            d = d.plusDays(1)
        }
        return s
    }

    /** From the posterior on [day] to the prior for the next day, through [day]'s intake. */
    private fun advance(s: State, day: LocalDate): State {
        val kcal = loggedKcal[day]
        val newRun = kcal == null && s.prevLogged
        val delta = if (newRun) recentDeficit(day, s.x[1]) else s.delta
        val (x, p) = propagate(s.x, s.p, kcal, newRun, delta)
        return State(x, p, kcal != null, delta)
    }

    /** Mean logged intake over the window before [day], minus [tdee]; 0 with no logs in the window. */
    private fun recentDeficit(day: LocalDate, tdee: Double): Double {
        val kcals = (1..params.unloggedMeanWindowDays).mapNotNull { loggedKcal[day.minusDays(it.toLong())] }
        return if (kcals.isEmpty()) 0.0 else kcals.average() - tdee
    }

    /**
     * Log-days on which the weight trend restarts after a break in tracking ([DataGaps]): mass is
     * forgotten there, charts leave the break out, and slopes must not span it.
     */
    val trendRestartDays: List<LocalDate> by lazy { DataGaps.trendRestartDays(weighIns.keys, loggedKcal.keys) }

    /** First log-day of the unbroken trend that contains [asOf], or null with no weigh-ins. */
    fun trendSegmentStart(asOf: Instant): LocalDate? {
        val day = logDay(asOf, profile, zone)
        return trendRestartDays.lastOrNull { !it.isAfter(day) } ?: firstDay
    }

    override fun weightTrendAt(asOf: Instant): Double =
        stateAt(logDay(asOf, profile, zone))?.x?.get(0)
            ?: samples.maxByOrNull { it.t }?.kg
            ?: Double.NaN

    override fun estimateAt(asOf: Instant): TdeeEstimate {
        val day = logDay(asOf, profile, zone)
        val s = stateAt(day)
            ?: return TdeeEstimate(
                valueKcal = mifflinTdee(profile, weightTrendAt(asOf), asOf.atZone(zone).year),
                method = TdeeMethod.FORMULA,
                uncertaintyKcal = params.priorTdeeSdKcal,
                calibrating = true,
            )
        val sd = sqrt(s.p[1][1])
        val calibrating = sd > params.calibratingSdKcal
        return TdeeEstimate(
            valueKcal = s.x[1],
            method = when {
                firstLoggedDay?.isBefore(day) != true -> TdeeMethod.FORMULA
                calibrating -> TdeeMethod.BLEND
                else -> TdeeMethod.EMPIRICAL
            },
            uncertaintyKcal = sd,
            calibrating = calibrating,
        )
    }

    /**
     * After a break in both streams, mass is unknown again, as at the start: W diffuse and
     * uncorrelated, so the first weigh-in back sets the trend and does not move TDEE.
     */
    private fun forgetMass(st: State): State {
        val p = Array(N) { i -> DoubleArray(N) { j -> if (i == 0 || j == 0) 0.0 else st.p[i][j] } }
        p[0][0] = DIFFUSE_MASS_VAR
        return State(st.x, p, st.prevLogged, st.delta)
    }

    /** Scalar weigh-in update, H = [1, 0, 1, 0], Joseph form (keeps P symmetric positive definite). */
    private fun update(st: State, z: Double): State {
        val x = st.x
        val p = st.p
        val r = sq(params.weighInSdKg)
        val ph = DoubleArray(N) { p[it][0] + p[it][2] }
        val s = ph[0] + ph[2] + r
        val k = DoubleArray(N) { ph[it] / s }
        val nu = z - (x[0] + x[2])
        val h = doubleArrayOf(1.0, 0.0, 1.0, 0.0)
        val ikh = Array(N) { i -> DoubleArray(N) { j -> (if (i == j) 1.0 else 0.0) - k[i] * h[j] } }
        val pNew = add(mul(mul(ikh, p), transpose(ikh)), Array(N) { i -> DoubleArray(N) { j -> k[i] * k[j] * r } })
        return State(DoubleArray(N) { x[it] + k[it] * nu }, pNew, st.prevLogged, st.delta)
    }

    /** One day forward with logged intake [kcal], or an unlogged day (expected intake − T = [delta]). */
    private fun propagate(
        x0: DoubleArray,
        p0: Array<DoubleArray>,
        kcal: Double?,
        newRun: Boolean,
        delta: Double,
    ): Pair<DoubleArray, Array<DoubleArray>> {
        val rho = profile.energyDensityKcalPerKg
        val g = params.tdeePerKgKcal
        val phi = exp(-1.0 / params.waterTauDays)
        var x = x0
        var p = p0
        if (kcal == null && newRun) {
            // A new break: fresh, uncorrelated intake offset.
            x = x0.copyOf().also { it[3] = 0.0 }
            p = Array(N) { i -> DoubleArray(N) { j -> if (i < 3 && j < 3) p0[i][j] else 0.0 } }
            p[3][3] = sq(params.unloggedOffsetSdKcal)
        }
        val f: Array<DoubleArray>
        val u: DoubleArray
        val varW: Double
        if (kcal != null) {
            f = arrayOf(
                doubleArrayOf(1.0, -1.0 / rho, 0.0, 0.0),
                doubleArrayOf(0.0, 1.0 - g / rho, 0.0, 0.0),
                doubleArrayOf(0.0, 0.0, phi, 0.0),
                doubleArrayOf(0.0, 0.0, 0.0, 1.0),
            )
            u = doubleArrayOf(kcal / rho, g * kcal / rho, 0.0, 0.0)
            varW = sq(params.loggedIntakeSdKcal / rho)
        } else {
            f = arrayOf(
                doubleArrayOf(1.0, 0.0, 0.0, 1.0 / rho),
                doubleArrayOf(0.0, 1.0, 0.0, g / rho),
                doubleArrayOf(0.0, 0.0, phi, 0.0),
                doubleArrayOf(0.0, 0.0, 0.0, 1.0),
            )
            u = doubleArrayOf(delta / rho, g * delta / rho, 0.0, 0.0)
            varW = (sq(params.loggedIntakeSdKcal) + sq(params.unloggedDailySdKcal)) / sq(rho)
        }
        val xNew = DoubleArray(N) { i -> (0 until N).sumOf { j -> f[i][j] * x[j] } + u[i] }
        val q = diag(varW, sq(params.tdeeWalkKcalPerSqrtDay), sq(params.waterSdKg) * (1 - phi * phi), 0.0)
        return xNew to add(mul(mul(f, p), transpose(f)), q)
    }

    private companion object {
        const val N = 4

        /** Variance of an unknown mass (kg²): (10 kg)². */
        const val DIFFUSE_MASS_VAR = 100.0

        fun sq(v: Double) = v * v

        fun diag(vararg d: Double) = Array(N) { i -> DoubleArray(N) { j -> if (i == j) d[i] else 0.0 } }

        fun mul(a: Array<DoubleArray>, b: Array<DoubleArray>) =
            Array(N) { i -> DoubleArray(N) { j -> (0 until N).sumOf { k -> a[i][k] * b[k][j] } } }

        fun transpose(a: Array<DoubleArray>) = Array(N) { i -> DoubleArray(N) { j -> a[j][i] } }

        fun add(a: Array<DoubleArray>, b: Array<DoubleArray>) =
            Array(N) { i -> DoubleArray(N) { j -> a[i][j] + b[i][j] } }
    }
}
