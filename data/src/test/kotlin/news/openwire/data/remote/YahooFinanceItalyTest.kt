// SPDX-License-Identifier: AGPL-3.0-only
package news.openwire.data.remote

import org.junit.Assert.*
import org.junit.Test

class YahooFinanceItalyTest {
    @Test fun onlyItalianYahooArticleLinksAreDiscoveredAndDeduplicated() {
        val html = """
            <a href="/notizie/mercati-italiani-2026.html"><h3>Mercati italiani e prospettive per gli investitori</h3></a>
            <a href="/notizie/mercati-italiani-2026.html?utm_source=x">Mercati italiani e prospettive per gli investitori</a>
            <a href="https://finance.yahoo.com/news/english.html">English language stock market latest news</a>
            <a href="https://evil.example/notizie/falsa.html">Notizia finanziaria proveniente da altro sito</a>
            <a href="/quote/ABC/">Quotazione azionaria e analisi di mercato</a>
        """.trimIndent()
        val items = GoogleNewsRssSource().parseYahooFinanceItaly(html).items
        assertEquals(1, items.size)
        assertEquals("https://it.finance.yahoo.com/notizie/mercati-italiani-2026.html", items.first().link)
    }
}
