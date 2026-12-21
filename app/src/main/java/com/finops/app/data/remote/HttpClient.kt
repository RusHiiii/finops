package com.finops.app.data.remote

import com.finops.app.common.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

class HttpResponse(val code: Int, val body: String)

/** Client HTTP minimal, abstrait pour pouvoir tester les sources de données sans réseau. */
interface HttpClient {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResponse

    suspend fun postForm(url: String, form: Map<String, String>, headers: Map<String, String> = emptyMap()): HttpResponse

    suspend fun postJson(url: String, json: String, headers: Map<String, String> = emptyMap()): HttpResponse
}

/**
 * Les cookies reçus sont conservés (en mémoire) et renvoyés : Yahoo Finance lie son jeton « crumb »
 * au cookie de session `A3`.
 */
@Singleton
class UrlConnectionHttpClient @Inject constructor(
    @param:IoDispatcher private val io: CoroutineDispatcher,
) : HttpClient {
    private val cookies = CookieManager(null, CookiePolicy.ACCEPT_ALL)

    override suspend fun get(url: String, headers: Map<String, String>) = request("GET", url, headers, null)

    override suspend fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse {
        val body = form.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
        return request("POST", url, headers + ("Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8"), body)
    }

    override suspend fun postJson(url: String, json: String, headers: Map<String, String>) =
        request("POST", url, headers + ("Content-Type" to "application/json;charset=UTF-8"), json)

    private fun encode(s: String) = URLEncoder.encode(s, Charsets.UTF_8.name())

    private suspend fun request(method: String, url: String, headers: Map<String, String>, body: String?) =
        withContext(io) {
            val uri = URI(url)
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = 15_000
                headers.filterKeys { !it.equals(COOKIE, ignoreCase = true) }.forEach { (k, v) -> setRequestProperty(k, v) }
                cookieHeader(uri, headers.entries.firstOrNull { it.key.equals(COOKIE, ignoreCase = true) }?.value)
                    ?.let { setRequestProperty(COOKIE, it) }
            }
            try {
                if (body != null) {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(body.toByteArray()) }
                }
                val code = conn.responseCode
                runCatching { cookies.put(uri, conn.headerFields) }
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                HttpResponse(code, stream?.bufferedReader()?.use { it.readText() }.orEmpty())
            } finally {
                conn.disconnect()
            }
        }

    /** Cookies explicites de la requête complétés par ceux mémorisés (les explicites priment). */
    private fun cookieHeader(uri: URI, explicit: String?): String? {
        val pairs = explicit?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val names = pairs.map { it.substringBefore('=') }.toSet()
        val stored = cookies.get(uri, emptyMap())[COOKIE].orEmpty()
            .flatMap { it.split(';') }.map { it.trim() }
            .filter { it.isNotEmpty() && it.substringBefore('=') !in names }
        return (pairs + stored).takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    private companion object {
        const val COOKIE = "Cookie"
    }
}
