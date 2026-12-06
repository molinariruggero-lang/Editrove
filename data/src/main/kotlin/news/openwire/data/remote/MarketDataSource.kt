// SPDX-License-Identifier: AGPL-3.0-only
package news.openwire.data.remote

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import news.openwire.domain.market.MarketQuote
import news.openwire.domain.market.Markets
import okhttp3.OkHttpClient
import okhttp3.Request

/** Delayed market quotes from Yahoo Finance's public chart endpoint (no account, no key). */
class MarketDataSource(
    private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).build(),
) {
    @Volatile private var last: Pair<Long, List<MarketQuote>>? = null
    @Volatile private var caps: Pair<Long, Map<String, Double>>? = null

    // Yahoo chart data often omits crypto capitalization. CoinGecko is a supplementary
    // EUR capitalization source only; Yahoo remains the source of prices and charts.
    private fun cryptoCaps(): Map<String, Double> {
        val now = System.currentTimeMillis()
        caps?.let { (at, values) -> if (now - at < 300_000) return values }
        val url = "https://api.coingecko.com/api/v3/coins/markets?vs_currency=eur&ids=" +
            Markets.CRYPTO_IDS.values.joinToString(",")
        val fresh = runCatching {
            client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
                .newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { r ->
                    if (r.isSuccessful) Markets.parseCryptoCaps(r.body?.string().orEmpty()) else emptyMap()
                }
        }.getOrDefault(emptyMap())
        // Do not display stale or fabricated capitalization when the provider fails.
        caps = now to fresh
        return fresh
    }

    /** The watch list, in order; instruments that fail are skipped. Cached for [maxAgeMs]. */
    suspend fun quotes(maxAgeMs: Long = 30_000): List<MarketQuote> {
        last?.let { (at, q) -> if (System.currentTimeMillis() - at < maxAgeMs && q.isNotEmpty()) return q }
        val fresh = withContext(Dispatchers.IO) {
            coroutineScope {
                val capRequest = async { cryptoCaps() }
                val quotes = Markets.WATCH.map { inst ->
                    async {
                        runCatching {
                            client.newCall(Request.Builder().url(Markets.chartUrl(inst.symbol)).header("User-Agent", "Mozilla/5.0 (Linux; Android 15) Editrove").build())
                                .execute().use { r -> if (r.isSuccessful) r.body?.string()?.let { Markets.parse(it, inst) } else null }
                        }.getOrNull()
                    }
                }.awaitAll().filterNotNull()
                val values = capRequest.await()
                quotes.map { q ->
                    if (q.symbol in Markets.CRYPTO_IDS) q.copy(marketCap = q.marketCap?.takeIf { q.currency == "EUR" } ?: values[q.symbol])
                    else q.copy(marketCap = null)
                }
            }
        }
        if (fresh.isNotEmpty()) last = System.currentTimeMillis() to fresh
        return fresh.ifEmpty { last?.second.orEmpty() }
    }
}
