package com.finops.app.domain.calculator

import com.finops.app.domain.model.PricePoint
import com.finops.app.domain.model.ValuePoint
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneOffset

data class Performance(val absolute: Double, val percent: Double) {
    val isPositive: Boolean get() = absolute >= 0
}

object PerformanceCalculator {

    /** Variation entre [reference] (par défaut le premier point) et le dernier point ; null si moins de 2 points. */
    fun ofPrices(points: List<PricePoint>, reference: Double? = null): Performance? {
        if (points.isEmpty() || (reference == null && points.size < 2)) return null
        return between(reference ?: points.first().price, points.last().price)
    }

    /**
     * Variation entre le dernier point de [points] (historique quotidien) et la clôture de référence
     * de la période [period] avant ce dernier point : dernier point à cette date ou avant, à défaut le premier.
     * null si moins de 2 points.
     */
    fun since(points: List<PricePoint>, period: Period): Performance? {
        val last = points.lastOrNull() ?: return null
        val cutoff = dateOf(last).minus(period)
        return fromReference(points, points.lastOrNull { dateOf(it) <= cutoff })
    }

    /** Variation depuis la clôture d'il y a [sessions] séances (historique quotidien) ; null si trop peu de points. */
    fun sessions(points: List<PricePoint>, sessions: Int): Performance? =
        points.getOrNull(points.size - 1 - sessions)?.let { between(it.price, points.last().price) }

    /** Variation depuis la dernière clôture de l'année précédente (historique quotidien). */
    fun yearToDate(points: List<PricePoint>): Performance? {
        val last = points.lastOrNull() ?: return null
        val year = dateOf(last).year
        return fromReference(points, points.lastOrNull { dateOf(it).year < year })
    }

    private fun fromReference(points: List<PricePoint>, reference: PricePoint?): Performance? {
        if (points.size < 2) return null
        return between((reference ?: points.first()).price, points.last().price)
    }

    /** Date (UTC) d'un point quotidien : Yahoo date les séances à l'ouverture, toujours le même jour en UTC. */
    private fun dateOf(p: PricePoint): LocalDate = Instant.ofEpochMilli(p.epochMillis).atZone(ZoneOffset.UTC).toLocalDate()

    /**
     * Performance d'un portefeuille sur la courbe : gain de valeur hors apports
     * (variation de valeur − variation du capital investi), rapportée à la valeur de départ
     * augmentée des apports nets de la période.
     */
    fun ofPortfolio(points: List<ValuePoint>): Performance? {
        if (points.size < 2) return null
        val first = points.first()
        val last = points.last()
        val netDeposits = last.investedEur - first.investedEur
        val gain = (last.valueEur - first.valueEur) - netDeposits
        val base = first.valueEur + maxOf(netDeposits, 0.0)
        return Performance(gain, if (base == 0.0) 0.0 else gain / base * 100)
    }

    fun between(from: Double, to: Double): Performance =
        Performance(to - from, if (from == 0.0) 0.0 else (to - from) / from * 100)
}
