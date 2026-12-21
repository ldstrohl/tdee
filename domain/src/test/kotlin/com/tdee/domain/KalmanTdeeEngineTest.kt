package com.tdee.domain

import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KalmanTdeeEngineTest {

    private val zone = ZoneOffset.UTC
    private val kgPerLb = 1.0 / 2.2046226
    private val rho = 7700.0
    private val gamma = KalmanParams().tdeePerKgKcal
    private val d0: LocalDate = LocalDate.of(2026, 1, 1)

    private fun profile(dayStartHour: Int = 0) = UserProfile(
        sex = Sex.MALE,
        birthYear = 1983,
        heightCm = 178.0,
        activityLevel = ActivityLevel.SEDENTARY,
        goalRateKgPerWeek = -0.45,
        dayStartHour = dayStartHour,
    )

    private fun at(day: LocalDate, hour: Int = 20): Instant = day.atTime(hour, 0).toInstant(ZoneOffset.UTC)
    private fun weighIn(day: LocalDate, kg: Double, hour: Int = 7) = WeightSample(at(day, hour), kg, SampleQuality.DEVICE)

    /**
     * Noise-free log that obeys the filter's own energy balance: true TDEE [t0] (+[step] from day
     * [stepDay]), intake alternating 2300/2500 kcal, a daily morning weigh-in.
     * Returns (samples, intake, true TDEE by day index).
     */
    private fun cleanLog(
        days: Int,
        t0: Double = 2800.0,
        step: Double = 0.0,
        stepDay: Int = Int.MAX_VALUE,
    ): Triple<MutableList<WeightSample>, MutableList<DailyIntake>, List<Double>> {
        val samples = ArrayList<WeightSample>()
        val intake = ArrayList<DailyIntake>()
        val truth = ArrayList<Double>()
        var w = 95.0
        var t = t0
        for (k in 0 until days) {
            val day = d0.plusDays(k.toLong())
            if (k == stepDay) t += step
            samples += weighIn(day, w)
            truth += t
            val kcal = if (k % 2 == 0) 2300.0 else 2500.0
            intake += DailyIntake(day, kcal, complete = true)
            w += (kcal - t) / rho
            t += gamma * (kcal - t) / rho
        }
        return Triple(samples, intake, truth)
    }

    // ---- parity with the Python prototype ---------------------------------------------------

    /** The committed synthetic fixture as (weigh-ins, intake), one row per day. */
    private fun fixture(): Pair<List<WeightSample>, List<DailyIntake>> {
        val fmt = DateTimeFormatter.ofPattern("M/d/yyyy")
        val rows = checkNotNull(javaClass.getResourceAsStream("/TDEESampleData.csv")).bufferedReader()
            .readLines().drop(1).filter { it.isNotBlank() }.map { it.split(",") }
        val samples = rows.mapNotNull { c ->
            c.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                weighIn(LocalDate.parse(c[0].trim(), fmt), it.toDouble() * kgPerLb)
            }
        }
        val intake = rows.map { c -> DailyIntake(LocalDate.parse(c[0].trim(), fmt), c[1].trim().toDouble(), true) }
        return samples to intake
    }

    private fun assertMatches(engine: KalmanTdeeEngine, expected: List<Expect>) {
        for (e in expected) {
            val day = LocalDate.parse(e.date)
            val est = engine.estimateAt(at(day))
            assertEquals(e.tdee, est.valueKcal, 1e-6, "TDEE on ${e.date}")
            assertEquals(e.sd, est.uncertaintyKcal, 1e-6, "TDEE SD on ${e.date}")
            assertEquals(e.kg, engine.weightTrendAt(at(day)), 1e-9, "mass on ${e.date}")
        }
    }

    @Test
    fun `matches the Python prototype on the synthetic fixture`() {
        val (samples, intake) = fixture()
        val engine = KalmanTdeeEngine(samples, intake, profile(), zone)

        // reports/kalman_backtest.py, section 8: kf_core.kalman() with DEFAULTS on the same file.
        val expected = listOf(
            Expect("2013-02-24", 2255.6091181320558, 500.0, 91.21742651100465),
            Expect("2013-02-25", 2257.955949223107, 498.97241345364483, 91.32410065150698),
            Expect("2013-03-03", 2401.901763640248, 477.6537750669165, 91.44036385062579),
            Expect("2013-03-26", 2820.7445359911835, 203.09930157464734, 89.83338692849999),
            Expect("2013-06-24", 2586.2210116264896, 130.2727155624382, 88.22927772842733),
            Expect("2013-12-21", 2636.4991304422238, 120.82196945111792, 83.41638048322176),
            Expect("2014-09-05", 2514.4287213800553, 120.41701266787206, 80.79842417212758),
        )
        assertMatches(engine, expected)
    }

    @Test
    fun `matches the Python prototype across a break and sporadic unlogged days`() {
        val (samples, intake) = fixture()
        val start = intake.first().date
        fun idx(d: LocalDate) = ChronoUnit.DAYS.between(start, d)
        // Days 200-239: a break (no intake rows; weigh-ins only from day 220). Every 7th day (k % 7 == 3)
        // partly logged (complete = false). Same cut as reports/kalman_backtest.py, parity_gaps.
        val cutIntake = intake.filterNot { idx(it.date) in 200..239 }
            .map { if (idx(it.date) % 7 == 3L) it.copy(kcal = 0.0, complete = false) else it }
        val cutSamples = samples.filterNot { idx(logDay(it.t, profile(), zone)) in 200..219 }
        val engine = KalmanTdeeEngine(cutSamples, cutIntake, profile(), zone)
        val expected = listOf(
            Expect("2013-09-11", 2591.9223832070397, 138.1583102551561, 86.91444967191684),
            Expect("2013-09-22", 2579.7174416395796, 153.77177734840194, 86.35967960066866),
            Expect("2013-10-07", 2569.4536389489376, 174.10914042558235, 84.48121391775382),
            Expect("2013-10-21", 2583.175427379326, 190.57144248838938, 84.93773356591322),
            Expect("2013-10-22", 2628.870280533615, 191.21167760560158, 85.74840899785295),
            Expect("2013-12-21", 2632.730550077492, 142.89182233529286, 83.48835235301988),
            Expect("2014-09-05", 2539.258467959186, 129.59586974232207, 80.8357130808399),
        )
        assertMatches(engine, expected)
    }

    private data class Expect(val date: String, val tdee: Double, val sd: Double, val kg: Double)

    // ---- tracking ----------------------------------------------------------------------------

    @Test
    fun `converges on a known TDEE from clean data`() {
        val (samples, intake, truth) = cleanLog(120)
        val engine = KalmanTdeeEngine(samples, intake, profile(), zone)
        val prior = engine.estimateAt(at(d0))
        val last = engine.estimateAt(at(d0.plusDays(119)))
        // The Mifflin prior starts ~600 kcal low; after 4 months the error is a small fraction of that.
        assertTrue(abs(prior.valueKcal - truth[0]) > 400, "prior error ${prior.valueKcal - truth[0]}")
        assertTrue(abs(last.valueKcal - truth[119]) < 15, "error ${last.valueKcal - truth[119]}")
        assertFalse(last.calibrating)
        assertEquals(TdeeMethod.EMPIRICAL, last.method)
    }

    @Test
    fun `follows a step in TDEE within about two months`() {
        val (samples, intake, truth) = cleanLog(260, step = 300.0, stepDay = 150)
        val engine = KalmanTdeeEngine(samples, intake, profile(), zone)
        val before = engine.estimateAt(at(d0.plusDays(149))).valueKcal - truth[149]
        val after60 = engine.estimateAt(at(d0.plusDays(210))).valueKcal - truth[210]
        assertTrue(abs(before) < 40, "pre-step error $before")
        assertTrue(abs(after60) < 0.37 * 300, "error 60 days after the step: $after60")
    }

    @Test
    fun `an unlogged day is missing data, not zero kcal`() {
        val (samples, intake, _) = cleanLog(150)
        val full = KalmanTdeeEngine(samples, intake, profile(), zone).estimateAt(at(d0.plusDays(149)))
        // Every 5th day only partly logged (500 kcal, complete = false).
        val gappy = intake.mapIndexed { i, d -> if (i % 5 == 2) d.copy(kcal = 500.0, complete = false) else d }
        val est = KalmanTdeeEngine(samples, gappy, profile(), zone).estimateAt(at(d0.plusDays(149)))
        // Counting the partial days would pull TDEE down by about (2400 - 500) / 5 = 380 kcal.
        assertTrue(abs(est.valueKcal - full.valueKcal) < 10, "shift ${est.valueKcal - full.valueKcal}")
        assertTrue(est.uncertaintyKcal > full.uncertaintyKcal)
    }

    @Test
    fun `a regain during a tracking break moves weight, not TDEE`() {
        val (samples, intake, _) = cleanLog(240)
        val breakDays = 120..159
        fun run(regainKg: Double, weighDuringBreak: Boolean): KalmanTdeeEngine {
            val s = samples.mapIndexedNotNull { i, w ->
                when {
                    i in breakDays && !weighDuringBreak -> null
                    i in breakDays -> w.copy(kg = w.kg + regainKg * (i - 119) / 40.0)
                    i > breakDays.last -> w.copy(kg = w.kg + regainKg)
                    else -> w
                }
            }
            val f = intake.filterIndexed { i, _ -> i !in breakDays }
            return KalmanTdeeEngine(s, f, profile(), zone)
        }
        val plain = run(0.0, false)
        val regain = run(2.5, false)
        val weighed = run(2.5, true)
        for (k in listOf(165, 180, 200)) {
            val day = at(d0.plusDays(k.toLong()))
            val base = plain.estimateAt(day).valueKcal
            assertTrue(abs(regain.estimateAt(day).valueKcal - base) < 40, "day $k regain shift")
            assertTrue(abs(weighed.estimateAt(day).valueKcal - base) < 40, "day $k weighed-break shift")
        }
        // The break itself shows as uncertainty.
        assertTrue(plain.estimateAt(at(d0.plusDays(159))).uncertaintyKcal > plain.estimateAt(at(d0.plusDays(119))).uncertaintyKcal)
        // Break markers match the windowed engine: the trend restarts at the first weigh-in after it.
        assertEquals(listOf(d0.plusDays(160)), plain.trendRestartDays)
        assertEquals(d0.plusDays(160), plain.trendSegmentStart(at(d0.plusDays(170))))
        assertEquals(d0, plain.trendSegmentStart(at(d0.plusDays(150))))
        assertTrue(weighed.trendRestartDays.isEmpty(), "weigh-ins during the break keep one trend")
        // Mass is forgotten at the restart: the first weigh-in back sets the trend.
        val back = at(d0.plusDays(160))
        assertEquals(samples[160].kg + 2.5, regain.weightTrendAt(back), 0.1)
    }

    // ---- edges -------------------------------------------------------------------------------

    @Test
    fun `before the first weigh-in it is the formula prior`() {
        val samples = listOf(weighIn(d0.plusDays(10), 90.0))
        val engine = KalmanTdeeEngine(samples, emptyList(), profile(), zone)
        val est = engine.estimateAt(at(d0))
        assertEquals(TdeeMethod.FORMULA, est.method)
        assertTrue(est.calibrating)
        assertEquals(500.0, est.uncertaintyKcal)
        assertEquals(mifflinTdee(profile(), 90.0, 2026), est.valueKcal, 1e-9)
        // Weigh-ins alone carry no TDEE information: still the formula until a logged day is used.
        assertEquals(TdeeMethod.FORMULA, engine.estimateAt(at(d0.plusDays(10))).method)
        val (s2, i2, _) = cleanLog(3)
        val logged = KalmanTdeeEngine(s2, i2, profile(), zone)
        assertEquals(TdeeMethod.FORMULA, logged.estimateAt(at(d0)).method)
        assertEquals(TdeeMethod.BLEND, logged.estimateAt(at(d0.plusDays(1))).method)
    }

    @Test
    fun `calibrating clears once the TDEE SD falls below the threshold`() {
        val (samples, intake, _) = cleanLog(90)
        val engine = KalmanTdeeEngine(samples, intake, profile(), zone)
        val sds = (0 until 90).map { engine.estimateAt(at(d0.plusDays(it.toLong()))).uncertaintyKcal }
        assertTrue(engine.estimateAt(at(d0.plusDays(7))).calibrating)
        assertFalse(engine.estimateAt(at(d0.plusDays(60))).calibrating)
        assertTrue(sds.zipWithNext().all { (a, b) -> b <= a + 1e-9 }, "SD must not grow while logging daily")
    }

    @Test
    fun `uses the first weigh-in of each log-day and honours dayStartHour`() {
        val (samples, intake, _) = cleanLog(60)
        val base = KalmanTdeeEngine(samples, intake, profile(), zone).estimateAt(at(d0.plusDays(59)))
        // A second, wild weigh-in later the same day changes nothing.
        val extra = samples + weighIn(d0.plusDays(30), 120.0, hour = 21)
        val same = KalmanTdeeEngine(extra, intake, profile(), zone).estimateAt(at(d0.plusDays(59)))
        assertEquals(base.valueKcal, same.valueKcal, 1e-9)
        // With a 04:00 day start, a 02:00 weigh-in belongs to the previous log-day, after its first.
        val early = samples + weighIn(d0.plusDays(31), 120.0, hour = 2)
        val shifted = KalmanTdeeEngine(early, intake, profile(dayStartHour = 4), zone)
        val ref = KalmanTdeeEngine(samples, intake, profile(dayStartHour = 4), zone)
        assertEquals(ref.estimateAt(at(d0.plusDays(59))).valueKcal, shifted.estimateAt(at(d0.plusDays(59))).valueKcal, 1e-9)
    }

    @Test
    fun `a query past the data carries the state forward with growing uncertainty`() {
        val (samples, intake, _) = cleanLog(60)
        val engine = KalmanTdeeEngine(samples, intake, profile(), zone)
        val atEnd = engine.estimateAt(at(d0.plusDays(60)))
        val later = engine.estimateAt(at(d0.plusDays(90)))
        assertTrue(later.uncertaintyKcal > atEnd.uncertaintyKcal)
        assertTrue(later.valueKcal.isFinite() && engine.weightTrendAt(at(d0.plusDays(90))).isFinite())
    }
}
