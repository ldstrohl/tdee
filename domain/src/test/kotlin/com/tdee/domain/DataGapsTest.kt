package com.tdee.domain

import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneOffset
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

    @Test
    fun `the trend restarts at the first weigh-in after a break in both streams`() {
        val tracked = ((0..119) + (160..199)).map(::day)
        assertEquals(listOf(day(160)), DataGaps.trendRestartDays(tracked, tracked.toSet()))

        val zone = ZoneOffset.UTC
        fun at(date: LocalDate) = date.atTime(12, 0).toInstant(zone)
        val profile = UserProfile(
            sex = Sex.MALE, birthYear = 1990, heightCm = 180.0,
            activityLevel = ActivityLevel.SEDENTARY, goalRateKgPerWeek = 0.0,
        )
        val engine = KalmanTdeeEngine(
            tracked.map { WeightSample(at(it), 90.0, SampleQuality.DEVICE) },
            tracked.map { DailyIntake(it, 2500.0, complete = true) },
            profile,
            zone,
        )
        assertEquals(day(160), engine.trendSegmentStart(at(day(170))))
        assertEquals(day(0), engine.trendSegmentStart(at(day(150))))
    }
}
