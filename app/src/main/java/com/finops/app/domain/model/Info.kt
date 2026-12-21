package com.finops.app.domain.model

import java.time.LocalDate

/** Article d'actualité ; [url] ouvre l'article d'origine. */
data class NewsArticle(
    val title: String,
    val source: String?,
    val url: String,
    val publishedAt: Long?,
)

enum class EarningsTiming { BEFORE_OPEN, AFTER_CLOSE, UNKNOWN }

/** Publication de résultats trimestriels ; BPA dans la devise de publication de la société. */
data class EarningsEvent(
    val date: LocalDate,
    val timing: EarningsTiming,
    val epsForecast: Double?,
    /** Publié : BPA réel et écart au consensus (%). */
    val eps: Double?,
    val surprisePercent: Double?,
)

/** Résultat d'une société suivie ; [currency] = devise de cotation (à défaut de celle du BPA). */
data class WatchedEarnings(val symbol: Symbol, val name: String, val currency: String?, val event: EarningsEvent)
