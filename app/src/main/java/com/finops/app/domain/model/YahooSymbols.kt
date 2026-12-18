package com.finops.app.domain.model

/**
 * Correspondance entre les symboles de l'application (`TICKER:PLACE`, codes de place Google Finance,
 * stockés en base) et les symboles Yahoo Finance (`TICKER.SUFFIXE`, aucun suffixe pour les places US).
 */
object YahooSymbols {
    private class Place(val suffix: String, val country: String)

    /** Places hors US : code Google → suffixe Yahoo et pays de cotation (ISO). */
    private val PLACES = mapOf(
        "EPA" to Place(".PA", "FR"), "AMS" to Place(".AS", "NL"), "ETR" to Place(".DE", "DE"),
        "FRA" to Place(".F", "DE"), "EBR" to Place(".BR", "BE"), "ELI" to Place(".LS", "PT"),
        "BIT" to Place(".MI", "IT"), "BME" to Place(".MC", "ES"), "SWX" to Place(".SW", "CH"),
        "LON" to Place(".L", "GB"), "TSE" to Place(".TO", "CA"), "STO" to Place(".ST", "SE"),
        "CPH" to Place(".CO", "DK"), "HEL" to Place(".HE", "FI"), "VIE" to Place(".VI", "AT"),
    )
    private val BY_SUFFIX = PLACES.entries.associate { (code, place) -> place.suffix to code }

    /** Places US (codes Google) : symbole Yahoo sans suffixe. */
    private val US = setOf("NASDAQ", "NYSE", "NYSEARCA", "NYSEAMERICAN", "NYSEMKT", "BATS", "OTCMKTS")

    /** Code de place Yahoo (champ `exchange` de la recherche) → place US Google ; les autres places US (OTC…) sont ignorées. */
    private val US_FROM_YAHOO = mapOf(
        "NMS" to "NASDAQ", "NGM" to "NASDAQ", "NCM" to "NASDAQ",
        "NYQ" to "NYSE", "NYSE" to "NYSE",
        "PCX" to "NYSEARCA", "ASE" to "NYSEAMERICAN", "BTS" to "BATS",
    )

    /** Symbole Yahoo de [symbol] (`CW8:EPA` → `CW8.PA`, `BRK.B:NYSE` → `BRK-B`) ; null si la place n'est pas gérée. */
    fun toYahoo(symbol: Symbol): String? = when (symbol.exchange) {
        in US -> symbol.ticker.replace('.', '-')
        else -> PLACES[symbol.exchange]?.let { symbol.ticker + it.suffix }
    }

    /**
     * Symbole de l'application pour le symbole Yahoo [yahoo] : le suffixe donne la place hors US,
     * le code [exchange] de Yahoo la place US. null si la place n'est pas gérée.
     */
    fun fromYahoo(yahoo: String, exchange: String?): Symbol? {
        val dot = yahoo.lastIndexOf('.')
        if (dot > 0) return BY_SUFFIX[yahoo.substring(dot)]?.let { Symbol(yahoo.substring(0, dot), it) }
        return US_FROM_YAHOO[exchange]?.let { Symbol(yahoo.replace('-', '.'), it) }
    }

    /** Pays de cotation (ISO) de [symbol] ; null si la place n'est pas gérée. */
    fun listingCountry(symbol: Symbol): String? = if (symbol.exchange in US) "US" else PLACES[symbol.exchange]?.country
}
