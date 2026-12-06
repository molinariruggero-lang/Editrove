// SPDX-License-Identifier: AGPL-3.0-only
package news.openwire.data.remote

import org.junit.Assert.*
import org.junit.Test

class FreeArticleVerifierTest {
    private val url = "https://www.ansa.it/notizie/articolo.html"
    private val paragraphs = (1..5).joinToString("") { "<p>Notizia pubblica numero $it. Questo paragrafo contiene informazioni dettagliate sul fatto di cronaca e sui suoi sviluppi.</p>" }
    private fun page(access: String, extra: String = "") = """
        <html><head><script type="application/ld+json">{"@type":"NewsArticle","isAccessibleForFree":$access}</script></head>
        <body><article>$paragraphs</article>$extra</body></html>
    """.trimIndent()

    @Test fun publicRaiBodyCanSupplyMissingOptionalFlagButNotOverrideDenial() {
        val rai = "https://www.rainews.it/articoli/2026/12/notizia.html"
        val missing = page("true").replace(",\"isAccessibleForFree\":true", "")
        assertTrue(FreeArticleVerifier.acceptsHtml(rai, rai, missing))
        assertFalse(FreeArticleVerifier.acceptsHtml(url, url, missing))
        assertFalse(FreeArticleVerifier.acceptsHtml(rai, rai, page("false")))
        assertFalse(FreeArticleVerifier.acceptsHtml(rai, rai, missing.replace("<article>", "<article hidden>")))
        assertFalse(FreeArticleVerifier.acceptsHtml(rai, rai, missing + "<div>Solo per abbonati</div>"))
    }

    @Test fun positiveEvidenceAndBodyRequired() {
        assertTrue(FreeArticleVerifier.acceptsHtml(url, url, page("true")))
        assertFalse(FreeArticleVerifier.acceptsHtml(url, url, page("false")))
        assertFalse(FreeArticleVerifier.acceptsHtml(url, url, page("null")))
        assertFalse(FreeArticleVerifier.acceptsHtml(url, url, page("true", "<div>Articolo riservato</div>")))
        assertFalse(FreeArticleVerifier.acceptsHtml(url, "https://example.org/news", page("true")))
        assertFalse(FreeArticleVerifier.acceptsHtml(url, url, page("true").replace(paragraphs, "<p>Teaser</p>")))
    }
}
