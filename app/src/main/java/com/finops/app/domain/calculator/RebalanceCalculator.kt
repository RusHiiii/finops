package com.finops.app.domain.calculator

import com.finops.app.domain.model.Asset
import com.finops.app.domain.model.Holding
import kotlin.math.floor
import kotlin.math.max

enum class RebalanceMode { BUY_ONLY, BUY_AND_SELL }

/**
 * Ligne du plan. Poids en fraction (0..1), montants en EUR.
 * [shares] > 0 : achat, < 0 : vente, 0 : rien à faire.
 */
data class RebalanceLine(
    val asset: Asset,
    val valueEur: Double,
    val currentWeight: Double,
    val targetWeight: Double,
    val shares: Int,
    val amountEur: Double,
    val weightAfter: Double,
    /** Cours ou taux de change inconnu : ligne non négociable. */
    val tradable: Boolean,
)

data class RebalancePlan(
    val lines: List<RebalanceLine>,
    /** Somme non investie (parts entières uniquement). */
    val leftoverEur: Double,
    val totalAfterEur: Double,
) {
    val orders: List<RebalanceLine> get() = lines.filter { it.shares != 0 }
}

/** Ordres en parts entières pour rapprocher un portefeuille de sa répartition cible. */
object RebalanceCalculator {

    /**
     * @param targets id d'actif → poids cible en fraction (somme = 1) ; une ligne sans cible vise 0.
     * @param cashEur somme à investir (≥ 0).
     */
    fun plan(
        holdings: List<Holding>,
        targets: Map<Long, Double>,
        cashEur: Double,
        mode: RebalanceMode,
        usdToEur: Double?,
    ): RebalancePlan {
        class Line(val holding: Holding, val priceEur: Double?, val valueEur: Double, val target: Double) {
            var shares = 0
            val after get() = valueEur + shares * (priceEur ?: 0.0)
        }

        val lines = holdings.filter { it.isOpen }.map { h ->
            val rate = PortfolioCalculator.rateToEur(h.asset.currency, usdToEur)
            val price = h.asset.lastPrice?.takeIf { it > 0 }?.let { p -> rate?.let { p * it } }
            Line(h, price, h.marketValue * (rate ?: 0.0), targets[h.asset.id] ?: 0.0)
        }
        val cash = max(cashEur, 0.0)
        val total = lines.sumOf { it.valueEur } + cash
        if (total <= 0.0) return RebalancePlan(emptyList(), cash, total)
        fun gap(l: Line) = l.target * total - l.after
        val tradable = lines.filter { it.priceEur != null }

        var available = cash
        if (mode == RebalanceMode.BUY_AND_SELL) {
            // Ventes : parts entières sans descendre sous la cible.
            tradable.filter { gap(it) < 0 }.forEach { l ->
                val n = floor(-gap(l) / l.priceEur!!).toInt()
                l.shares = -n
                available += n * l.priceEur
            }
        }
        // Achats : d'abord une répartition proportionnelle des déficits…
        val deficits = tradable.associateWith { max(gap(it), 0.0) }
        val needed = deficits.values.sum()
        if (needed > 0) {
            val scale = minOf(1.0, available / needed)
            deficits.forEach { (l, d) ->
                val n = floor(d * scale / l.priceEur!!).toInt()
                if (n > 0) {
                    l.shares += n
                    available -= n * l.priceEur
                }
            }
        }
        // … puis part par part vers la ligne la plus en retard tant que le reliquat le permet.
        while (true) {
            val next = tradable
                .filter { gap(it) > 0 && it.priceEur!! <= available + EPSILON }
                .maxByOrNull { gap(it) / total }
                ?: break
            next.shares += 1
            available -= next.priceEur!!
        }

        val totalAfter = lines.sumOf { it.after } + available
        val currentTotal = lines.sumOf { it.valueEur }
        return RebalancePlan(
            lines = lines.map { l ->
                RebalanceLine(
                    asset = l.holding.asset,
                    valueEur = l.valueEur,
                    currentWeight = if (currentTotal > 0) l.valueEur / currentTotal else 0.0,
                    targetWeight = l.target,
                    shares = l.shares,
                    amountEur = l.shares * (l.priceEur ?: 0.0),
                    weightAfter = if (totalAfter > 0) l.after / totalAfter else 0.0,
                    tradable = l.priceEur != null,
                )
            }.sortedByDescending { it.targetWeight },
            leftoverEur = available,
            totalAfterEur = totalAfter,
        )
    }

    private const val EPSILON = 1e-6
}
