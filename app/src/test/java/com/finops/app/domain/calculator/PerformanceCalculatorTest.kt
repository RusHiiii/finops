package com.finops.app.domain.calculator

import com.finops.app.domain.model.PricePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.Period
import java.time.ZoneOffset

class PerformanceCalculatorTest {
    /** Séance à 8 h UTC (ouverture Paris), comme les historiques quotidiens Yahoo. */
    private fun p(date: String, price: Double) =
        PricePoint(LocalDate.parse(date).atTime(8, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), price)

    private val daily = listOf(
        p("2025-12-17", 80.0),
        p("2025-12-18", 82.0),
        p("2025-12-31", 90.0),
        p("2026-01-02", 91.0),
        p("2026-06-17", 95.0),
        p("2026-06-18", 96.0),
        p("2026-11-17", 98.0),
        p("2026-11-18", 99.0),
        p("2026-12-11", 100.0),
        p("2026-12-14", 101.0),
        p("2026-12-15", 102.0),
        p("2026-12-16", 103.0),
        p("2026-12-17", 104.0),
        p("2026-12-18", 110.0),
    )

    @Test
    fun `1M - cloture a la meme date un mois avant`() {
        assertEquals(110.0 / 99.0 * 100 - 100, PerformanceCalculator.since(daily, Period.ofMonths(1))!!.percent, 1e-9)
    }

    @Test
    fun `6M et 1A`() {
        assertEquals(110.0 / 96.0 * 100 - 100, PerformanceCalculator.since(daily, Period.ofMonths(6))!!.percent, 1e-9)
        assertEquals(28.0, PerformanceCalculator.since(daily, Period.ofYears(1))!!.absolute, 1e-9)
    }

    @Test
    fun `jour sans seance - derniere cloture precedente`() {
        // 18/11 - 1 mois = 18/10 (dimanche, sans séance) : on prend la clôture du vendredi 16/10.
        val points = listOf(p("2026-10-16", 50.0), p("2026-10-19", 60.0), p("2026-11-18", 75.0))
        assertEquals(25.0, PerformanceCalculator.since(points, Period.ofMonths(1))!!.absolute, 1e-9)
    }

    @Test
    fun `historique plus court que la periode - premier point`() {
        val points = listOf(p("2026-12-01", 50.0), p("2026-12-18", 55.0))
        assertEquals(5.0, PerformanceCalculator.since(points, Period.ofYears(1))!!.absolute, 1e-9)
    }

    @Test
    fun `5J - cloture d'il y a 5 seances`() {
        assertEquals(10.0, PerformanceCalculator.sessions(daily, 5)!!.absolute, 1e-9)
        assertNull(PerformanceCalculator.sessions(daily.takeLast(5), 5))
    }

    @Test
    fun `YTD - derniere cloture de l'annee precedente`() {
        assertEquals(20.0, PerformanceCalculator.yearToDate(daily)!!.absolute, 1e-9)
    }

    @Test
    fun `moins de 2 points - aucune performance`() {
        assertNull(PerformanceCalculator.since(daily.take(1), Period.ofMonths(1)))
        assertNull(PerformanceCalculator.yearToDate(emptyList()))
    }
}
