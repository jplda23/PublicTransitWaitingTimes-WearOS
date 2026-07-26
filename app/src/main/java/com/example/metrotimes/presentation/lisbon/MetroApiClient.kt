package com.example.metrotimes.presentation.lisbon

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val TAG = "MetroApiClient"

data class MetroArrival(
    val arrivalEpochSeconds: Long,
    val destinationName: String,
    val line: String
)

/**
 * Metro de Lisboa runs its own separate live system, entirely apart from TML's
 * hub - the hub's live trip-updates feed has zero Metro entries (confirmed by
 * direct testing across multiple fetches). This calls the same endpoint
 * metrolisboa.pt's own "Próximos Comboios" page uses, with the same Bearer
 * token that page ships to every visitor's browser (found in its public JS -
 * not something private).
 *
 * That token ROTATES - confirmed directly: a token that worked earlier in one
 * session started returning 401 a few hours later, and the page's current JS
 * had a different one. So this fetches the token from that page at runtime
 * (not hardcoded), caches it in memory, and re-fetches once if a request ever
 * comes back 401 - rather than hardcoding a value that's guaranteed to go
 * stale eventually.
 */
class MetroApiClient {

    companion object {
        private const val ARRIVALS_URL = "https://api.metrolisboa.pt:8243/estadoServicoML/1.0.0/tempoEspera/Estacao/"
        private const val TOKEN_PAGE_URL = "https://www.metrolisboa.pt/viajar/proximoscomboios/"
        private val TOKEN_REGEX = Regex("""Bearer ([a-zA-Z0-9-]+)""")
        private val HORA_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

        // Destination code -> (readable name, line short name), from
        // metrolisboa.pt's own infoDestino() JS function - one entry per
        // line terminus/branch, so this list is small and essentially static
        // (unlike the Bearer token, this isn't a credential, so no rotation risk).
        private val DESTINATIONS: Map<String, Pair<String, String>> = mapOf(
            "54" to ("Cais do Sodré" to "Vd"), "50" to ("Telheiras" to "Vd"),
            "48" to ("Rato" to "Am"), "43" to ("Odivelas" to "Am"),
            "45" to ("Campo Grande" to "Am"), "60" to ("Aeroporto" to "Vm"),
            "38" to ("São Sebastião" to "Vm"), "33" to ("Reboleira" to "Az"),
            "42" to ("Santa Apolónia" to "Az"), "56" to ("Bela Vista" to "Vm"),
            "57" to ("Chelas" to "Vm"), "59" to ("Moscavide" to "Vm"),
            "34" to ("Amadora Este" to "Az"), "35" to ("Pontinha" to "Az"),
            "36" to ("Colégio Militar" to "Az"), "37" to ("Laranjeiras" to "Az"),
            "39" to ("Avenida" to "Az"), "40" to ("Baixa-Chiado" to "Az"),
            "41" to ("Terreiro do Paço" to "Az"), "44" to ("Lumiar" to "Am"),
            "46" to ("Campo Pequeno" to "Am"), "47" to ("Marquês de Pombal" to "Am"),
            "53" to ("Martim Moniz" to "Vd"), "52" to ("Alameda" to "Vd"),
            "51" to ("Alvalade" to "Vd")
        )
    }

    @Volatile private var cachedToken: String? = null

    /** Fetches live arrivals for [stationCode] (Metro's own 2-letter code, e.g. "EN"). */
    suspend fun fetchUpcomingArrivals(stationCode: String): List<MetroArrival> =
        withContext(Dispatchers.IO) {
            var token = currentToken(forceRefresh = false)
            var (code, body) = requestArrivals(stationCode, token)

            if (code == 401) {
                Log.w(TAG, "token rejected (401), refreshing and retrying once")
                token = currentToken(forceRefresh = true)
                val retry = requestArrivals(stationCode, token)
                code = retry.first
                body = retry.second
            }

            if (code !in 200..299) {
                throw IOException("HTTP $code fetching Metro arrivals for $stationCode: ${body.take(200)}")
            }

            parseArrivals(body)
        }

    /** Fetches (once per process, cached after) the Bearer token metrolisboa.pt's own page currently uses. */
    private fun currentToken(forceRefresh: Boolean): String {
        if (!forceRefresh) cachedToken?.let { return it }

        Log.d(TAG, "fetching current Bearer token from $TOKEN_PAGE_URL")
        val connection = URL(TOKEN_PAGE_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        )
        val html = try {
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }

        val token = TOKEN_REGEX.find(html)?.groupValues?.get(1)
            ?: throw IOException("Couldn't find a Bearer token on metrolisboa.pt's page")
        cachedToken = token
        return token
    }

    /** Returns (HTTP status code, response body - success or error body, whichever applies). */
    private fun requestArrivals(stationCode: String, token: String): Pair<Int, String> {
        Log.d(TAG, "fetching arrivals for $stationCode")
        val connection = URL(ARRIVALS_URL + stationCode).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("Authorization", "Bearer $token")

        return try {
            val code = connection.responseCode
            // HttpURLConnection throws if you call .inputStream on a non-2xx
            // response - the actual crash this whole client was hit by, before
            // this checked the status first. Error bodies come from .errorStream.
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            code to body
        } finally {
            connection.disconnect()
        }
    }

    private fun parseArrivals(body: String): List<MetroArrival> {
        val root = JSONObject(body)
        if (root.optString("codigo") != "200") return emptyList()

        val entries = root.optJSONArray("resposta") ?: return emptyList()
        val results = mutableListOf<MetroArrival>()
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            val horaRaw = entry.optString("hora", null) ?: continue
            val hora = LocalDateTime.parse(horaRaw, HORA_FORMAT)
                .atZone(ZoneId.of("Europe/Lisbon")).toEpochSecond()

            val destinoCode = entry.optString("destino", null) ?: continue
            val (name, line) = DESTINATIONS[destinoCode] ?: (destinoCode to "?")

            for (suffix in listOf("1", "2", "3")) {
                if (!entry.has("tempoChegada$suffix")) continue
                val secondsUntil = entry.optLong("tempoChegada$suffix")
                results.add(MetroArrival(hora + secondsUntil, name, line))
            }
        }
        Log.d(TAG, "parsed ${results.size} arrivals")
        return results
    }
}
