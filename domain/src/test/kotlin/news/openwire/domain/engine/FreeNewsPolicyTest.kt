// SPDX-License-Identifier: AGPL-3.0-only
package news.openwire.domain.engine

import org.junit.Assert.*
import org.junit.Test

class FreeNewsPolicyTest {
    private val url = "https://www.ansa.it/notizie/articolo.html"
    @Test fun onlyTrustedHttpsPublisherPaths() {
        assertTrue(FreeNewsPolicy.publisherUrl(url))
        listOf(null, "https://news.google.com/rss/articles/opaque", "https://ansa.it.evil.example/news",
            "https://ansa.it@evil.example/news", "http://ansa.it/news", "https://ansa.it:8443/news",
            "https://ansa.it/premium/news", "https://ansa.it/", "https://archive.is/news").forEach {
            assertFalse(FreeNewsPolicy.publisherUrl(it))
        }
    }
    @Test fun unknownAndPaidAccessFailClosed() {
        assertTrue(FreeNewsPolicy.verified(url, url, 200, true, "Testo della notizia", ""))
        assertFalse(FreeNewsPolicy.verified(url, url, 200, null, "Testo", ""))
        assertFalse(FreeNewsPolicy.verified(url, url, 200, false, "Testo", ""))
        assertFalse(FreeNewsPolicy.verified(url, url, 403, true, "Testo", ""))
        assertFalse(FreeNewsPolicy.verified(url, url, 200, true, "", ""))
        assertFalse(FreeNewsPolicy.verified(url, url, 200, true, "Articolo riservato", ""))
        assertFalse(FreeNewsPolicy.verified(url, url, 200, true, "Testo", "{\"isAccessibleForFree\": false}"))
        assertFalse(FreeNewsPolicy.verified(url, "https://evil.example/news", 200, true, "Testo", ""))
    }
}
