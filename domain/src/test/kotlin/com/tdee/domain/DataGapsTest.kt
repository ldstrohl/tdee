package com.tdee.domain

import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DataGapsTest {

    private val d0 = LocalDate.of(2026, 1, 1)
    private fun day(n: Int) = d0.plusDays(n.toLong())

    // ---- Gap detection ---------------------------------------------------------------------

    @Test
    fun `runs shorter than the minimum are not gaps`() {
        val logged = (0..30).map(::day).filterNot { it in day(5)..day(10) }.toSet() // 6 missing days
        assertEquals(emptyList(), DataGaps.intakeGaps(logged, day(0), day(30)))
    }

    @Test
    fun `an internal and a trailing run of the minimum length are gaps`() {
        val logged = ((0..9) + (17..20)).map(::day).toSet() // 10..16 missing (7), 21..27 missing (7)
        assertEquals(listOf(day(10)..day(16), day(21)..day(27)), DataGaps.intakeGaps(logged, day(0), day(27)))
    }

    @Test
    fun `restart needs a gap that ends between two distant weigh-ins`() {
        val gaps = listOf(day(10)..day(39))
        assertTrue(DataGaps.restartsTrend(day(9), day(40), gaps))
        assertTrue(!DataGaps.restartsTrend(day(9), day(15), gaps)) // weigh-in inside the gap
        assertTrue(!DataGaps.restartsTrend(day(38), day(41), gaps)) // weighed near the end of the gap
        assertTrue(!DataGaps.restartsTrend(day(0), day(7), emptyList())) // weekly weigher, food logged
    }

    // ---- Engine through a 40-day break in both streams ---------------------------------------

    private val zone = ZoneOffset.UTC
    private fun at(date: LocalDate): Instant = date.atTime(12, 0).toInstant(zone)
    private val profile = UserProfile(
        sex = Sex.MALE, birthYear = 1990, heightCm = 180.0,
        activityLevel = ActivityLevel.SEDENTARY, goalRateKgPerWeek = 0.0, tdeeWindowDays = 180,
    )
    private val rho = profile.energyDensityKcalPerKg
    private val trueTdee = 2500.0

    /**
     * Days 0..119 logged at 2000 kcal with daily weigh-ins, days 120..159 nothing (eating
     * [gapIntake]), then daily weigh-ins and 2000 kcal logs again from day 160.
     */
    private fun engine(gapIntake: Double): DefaultTdeeEngine {
        val samples = ArrayList<WeightSample>()
        val intake = ArrayList<DailyIntake>()
        var kg = 90.0
        for (n in 0 until 200) {
            val inGap = n in 120..159
            val eat = if (inGap) gapIntake else 2000.0
            if (!inGap) {
                samples.add(WeightSample(at(day(n)), kg, SampleQuality.DEVICE))
                intake.add(DailyIntake(day(n), eat, complete = true))
            }
            kg += (eat - trueTdee) / rho
        }
        return DefaultTdeeEngine(samples, intake, profile, zone)
    }

    @Test
    fun `an ongoing gap does not dilute the estimate`() {
        val e = engine(gapIntake = 2500.0)
        val atGapStart = e.estimateAt(at(day(120))).valueKcal
        val lateInGap = e.estimateAt(at(day(159))).valueKcal
        // Before: the stored-energy term was spread over the gap too, pulling this ~120 kcal low.
        assertTrue(abs(lateInGap - atGapStart) < 5.0, "gap start $atGapStart vs late in gap $lateInGap")
    }

    @Test
    fun `what happened during the gap does not move the estimate`() {
        val asOf = at(day(175))
        val maintain = engine(2500.0).estimateAt(asOf).valueKcal
        val regain = engine(3000.0).estimateAt(asOf).valueKcal // +2.6 kg in the gap
        val deficit = engine(2000.0).estimateAt(asOf).valueKcal // -2.6 kg in the gap
        // Before: regain read ~250 kcal lower than deficit, because the gap's weight change was
        // charged to the logged intake.
        assertTrue(abs(regain - deficit) < 5.0, "regain $regain vs deficit $deficit")
        assertTrue(abs(maintain - deficit) < 5.0, "maintain $maintain vs deficit $deficit")
        assertTrue(abs(regain - trueTdee) < 60.0, "estimate $regain vs true $trueTdee")
    }

    @Test
    fun `the trend restarts at the first weigh-in after the gap`() {
        val e = engine(3000.0)
        assertEquals(listOf(day(160)), e.trendRestartDays)
        assertEquals(day(160), e.trendSegmentStart(at(day(170))))
        assertEquals(day(0), e.trendSegmentStart(at(day(150))))
    }
}
