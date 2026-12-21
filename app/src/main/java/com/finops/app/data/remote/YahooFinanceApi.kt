package com.finops.app.data.remote

import com.finops.app.domain.model.MarketDataException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.net.URLEncoder
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Accès bas niveau à Yahoo Finance (API publique non documentée : peut changer).
 * - `v8/chart` (sans crumb) : cours, historiques, taux de change ;
 * - `v10/quoteSummary` et `v7/quote` (avec crumb) : caractéristiques, cotations groupées ;
 * - `v1/search` (sans crumb) : recherche par nom, ticker ou ISIN ;
 * - `v1/visualization` (POST, avec crumb) : calendrier des résultats (celui de finance.yahoo.com/calendar/earnings).
 *
 * Le crumb est obtenu une fois par session : `fc.yahoo.com` pose le cookie `A3` (gardé par [HttpClient]),
 * puis `getcrumb` renvoie le jeton associé. Un 401 le renouvelle.
 *
 * Yahoo limite le débit par IP (429) et prolonge le blocage si l'on insiste : au premier 429,
 * tous les appels sont suspendus [COOLDOWN_MS] sans toucher au réseau (pas de nouvel essai).
 */
@Singleton
class YahooFinanceApi @Inject constructor(
    private val http: HttpClient,
    private val clock: Clock,
) {
    private val crumbLock = Mutex()

    @Volatile
    private var crumb: String? = null

    /** Fin de la suspension après un 429 (horloge [clock]) ; 0 = aucune. */
    @Volatile
    private var blockedUntil = 0L

    /** Limite les appels simultanés (fiche instrument, exposition…) pour éviter les 429. */
    private val gate = Semaphore(MAX_CONCURRENT)

    /** Graphique de [symbol] (symbole Yahoo) ; null si inconnu. */
    suspend fun chart(symbol: String, range: String, interval: String): JsonElement? =
        getJson("$Q1/v8/finance/chart/${encode(symbol)}?range=$range&interval=$interval&includePrePost=false", withCrumb = false)

    /** Modules [modules] de `quoteSummary` pour [symbol] ; null si inconnu. */
    suspend fun quoteSummary(symbol: String, modules: List<String>): JsonElement? =
        getJson("$Q2/v10/finance/quoteSummary/${encode(symbol)}?modules=${modules.joinToString(",")}", withCrumb = true)

    /** Cotations groupées de [symbols]. */
    suspend fun quotes(symbols: List<String>): JsonElement? =
        getJson("$Q1/v7/finance/quote?symbols=${encode(symbols.joinToString(","))}", withCrumb = true)

    /** Recherche d'instruments. */
    suspend fun search(query: String): JsonElement? =
        getJson("$Q1/v1/finance/search?q=${encode(query)}&quotesCount=$SEARCH_COUNT&newsCount=0&listsCount=0", withCrumb = false)

    /** Requête [body] (JSON) au moteur de recherche d'événements, ici les publications de résultats. */
    suspend fun visualization(body: String): JsonElement? =
        gate.withPermit { request("$Q1/v1/finance/visualization?lang=en-US&region=US", withCrumb = true, body = body) }

    private suspend fun getJson(url: String, withCrumb: Boolean): JsonElement? = gate.withPermit { request(url, withCrumb) }

    /** GET, ou POST JSON si [body] est fourni. */
    private suspend fun request(url: String, withCrumb: Boolean, body: String? = null): JsonElement? {
        var renewed = false
        while (true) {
            val full = if (withCrumb) "$url&crumb=${encode(crumb())}" else url
            val response = send(full, body)
            when {
                response.code == 200 -> return parse(response.body)
                response.code == 404 -> return null
                // Crumb expiré ou session perdue : un seul renouvellement.
                response.code == 401 && withCrumb && !renewed -> {
                    renewed = true
                    crumbLock.withLock { crumb = null }
                }
                else -> throw MarketDataException("Yahoo Finance : HTTP ${response.code}")
            }
        }
    }

    /** Envoie la requête, sauf pendant une suspension ; un 429 déclenche la suspension. */
    private suspend fun send(url: String, body: String? = null): HttpResponse {
        checkNotBlocked()
        val response = call { if (body == null) http.get(url, HEADERS) else http.postJson(url, body, HEADERS) }
        if (response.code == 429) {
            blockedUntil = clock.millis() + COOLDOWN_MS
            checkNotBlocked()
        }
        return response
    }

    private fun checkNotBlocked() {
        val remaining = blockedUntil - clock.millis()
        if (remaining > 0) {
            val minutes = (remaining + 59_999) / 60_000
            throw MarketDataException("Yahoo Finance limite les requêtes : réessayez dans $minutes min")
        }
    }

    private suspend fun crumb(): String = crumbLock.withLock {
        crumb ?: fetchCrumb().also { crumb = it }
    }

    private suspend fun fetchCrumb(): String {
        // Réponse 404 normale : seul le cookie compte.
        val consent = send("https://fc.yahoo.com")
        val response = send("$Q1/v1/test/getcrumb")
        val body = response.body.trim()
        if (response.code == 200 && body.isNotEmpty() && '<' !in body && ' ' !in body) return body
        if (isConsentPage(consent.body) || isConsentPage(response.body)) {
            throw MarketDataException("Yahoo Finance : consentement aux cookies exigé, réessayez plus tard")
        }
        throw MarketDataException("Yahoo Finance : session refusée (HTTP ${response.code})")
    }

    private fun isConsentPage(body: String) = "consent.yahoo.com" in body || "guce.yahoo.com" in body

    private fun parse(body: String): JsonElement =
        try {
            Json.parseToJsonElement(body)
        } catch (e: Exception) {
            if (isConsentPage(body)) throw MarketDataException("Yahoo Finance : consentement aux cookies exigé, réessayez plus tard")
            throw MarketDataException("Yahoo Finance : réponse illisible", e)
        }

    private inline fun call(block: () -> HttpResponse): HttpResponse =
        try {
            block()
        } catch (e: java.io.IOException) {
            throw MarketDataException("Connexion impossible à Yahoo Finance", e)
        }

    private fun encode(s: String) = URLEncoder.encode(s, Charsets.UTF_8.name()).replace("+", "%20")

    private companion object {
        const val Q1 = "https://query1.finance.yahoo.com"
        const val Q2 = "https://query2.finance.yahoo.com"
        const val MAX_CONCURRENT = 6
        const val COOLDOWN_MS = 5 * 60_000L
        const val SEARCH_COUNT = 10

        // User-Agent de navigateur obligatoire : sans lui (ou avec celui de Java), Yahoo répond 429.
        val HEADERS = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36",
            "Accept" to "application/json,text/plain,*/*",
            "Accept-Language" to "en-US,en;q=0.9",
        )
    }
}
