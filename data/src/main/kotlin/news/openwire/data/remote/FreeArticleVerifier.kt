// SPDX-License-Identifier: AGPL-3.0-only
package news.openwire.data.remote

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import news.openwire.domain.engine.FreeNewsPolicy
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup

/** Anonymous direct publisher HTTP only. No cookies, archive, rendering or bypass fallback. */
class FreeArticleVerifier {
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(7, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS).build()

    private data class Verdict(val url: String?, val expires: Long)
    private val cache = object : LinkedHashMap<String, Verdict>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Verdict>?): Boolean = size > 512
    }

    suspend fun verify(url: String): String? = withContext(Dispatchers.IO) {
        if (!FreeNewsPolicy.publisherUrl(url)) return@withContext null
        synchronized(cache) { cache[url]?.takeIf { it.expires > System.currentTimeMillis() } }?.let {
            return@withContext it.url
        }
        val result = try { fetch(url) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        synchronized(cache) { cache[url] = Verdict(result, System.currentTimeMillis() + if (result != null) 300_000L else 60_000L) }
        result
    }

    internal data class VerifiedPage(val url: String, val html: String)

    internal suspend fun verifiedPage(url: String): VerifiedPage? = withContext(Dispatchers.IO) {
        try { fetchPage(url) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
    }

    private fun fetch(original: String): String? = fetchPage(original)?.url

    private fun fetchPage(original: String): VerifiedPage? {
        var current = original
        repeat(4) {
            if (!FreeNewsPolicy.publisherUrl(current)) return null
            var next: String? = null
            client.newCall(Request.Builder().url(current).header("User-Agent", "DrLodeNews/1.0")
                .header("Accept", "text/html,application/xhtml+xml").build()).execute().use { response ->
                if (response.code in listOf(301, 302, 303, 307, 308)) {
                    next = response.header("Location")?.let { response.request.url.resolve(it)?.toString() }
                } else {
                    if (response.code != 200) return null
                    val type = response.header("Content-Type").orEmpty().lowercase()
                    if (!type.contains("text/html") && !type.contains("application/xhtml+xml")) return null
                    val bytes = response.peekBody(2_000_001L).bytes()
                    if (bytes.size > 2_000_000) return null
                    val html = bytes.toString(Charsets.UTF_8)
                    return if (acceptsHtml(original, current, html)) VerifiedPage(current, html) else null
                }
            }
            current = next ?: return null
        }
        return null
    }

    companion object {
        private fun nodes(element: JsonElement): Sequence<JsonObject> = sequence {
            when (element) {
                is JsonObject -> {
                    yield(element)
                    element["@graph"]?.let { yieldAll(nodes(it)) }
                    element["mainEntity"]?.let { yieldAll(nodes(it)) }
                }
                is JsonArray -> element.forEach { yieldAll(nodes(it)) }
                else -> Unit
            }
        }
        private fun text(element: JsonElement?): String? = (element as? JsonPrimitive)?.contentOrNull
        private fun articleNode(o: JsonObject): Boolean {
            val types = when (val t = o["@type"]) {
                is JsonArray -> t.mapNotNull { text(it) }
                else -> listOfNotNull(text(t))
            }
            return types.any { it.substringAfterLast('/').let { name -> name == "Article" || name.endsWith("NewsArticle") || name == "ReportageNewsArticle" } }
        }
        internal fun acceptsHtml(original: String, final: String, html: String): Boolean {
            val doc = Jsoup.parse(html, final)
            val articles = doc.select("script[type=application/ld+json]").flatMap { script ->
                runCatching { nodes(Json.parseToJsonElement(script.data())).filter(::articleNode).toList() }.getOrDefault(emptyList())
            }
            // Ambiguous pages and missing positive publisher evidence fail closed.
            val article = articles.singleOrNull() ?: return false
            val declared = text(article["isAccessibleForFree"])
            val paywallPart = article["hasPart"]?.let { part -> nodes(part).any { text(it["isAccessibleForFree"])?.equals("false", true) == true } } ?: false
            if (paywallPart || declared?.equals("false", true) == true) return false
            val body = doc.select("article p, main p, [itemprop=articleBody] p")
                .filterNot { it.parents().any { p -> p.hasAttr("hidden") || p.attr("aria-hidden") == "true" || p.attr("style").replace(" ", "").contains("display:none", true) } }
                .map { it.text() }.filter { it.length >= 40 }.distinct().joinToString(" ")
            if (body.length < 350) return false
            // RaiNews publicly identifies its service as free. For its own article pages only,
            // a substantial visible publisher body can be positive evidence when schema omits
            // the optional flag. Explicit denial always wins; other publishers remain strict.
            val uri = runCatching { java.net.URI(final) }.getOrNull()
            val publicRai = declared == null && uri?.host?.lowercase() in setOf("www.rainews.it", "rainews.it") &&
                uri?.path?.contains("/articoli/") == true && body.length >= 500
            val evidence = declared?.equals("true", true) == true || publicRai
            return FreeNewsPolicy.verified(original, final, 200, evidence, body, html)
        }
    }
}
