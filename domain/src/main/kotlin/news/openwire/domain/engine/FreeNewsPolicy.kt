// SPDX-License-Identifier: AGPL-3.0-only
package news.openwire.domain.engine

import java.net.URI

/** Conservative admission policy. A publisher name or RSS excerpt is never proof of free access. */
object FreeNewsPolicy {
    private val publishers = setOf("ansa.it", "rainews.it", "agi.it", "tg24.sky.it", "tgcom24.mediaset.it", "it.finance.yahoo.com")
    private val paidPath = Regex("(?i)(^|/)(premium|abbonati|abbonamenti|paywall|login|subscribe)(/|$)")
    private val paidText = Regex("(?i)contenuto riservato|articolo riservato|solo per abbonati|continua a leggere abbonandoti|subscribe to continue|subscribers only|isAccessibleForFree[\\s\"]*:[\\s\"]*false")

    fun publisherUrl(url: String?): Boolean {
        val uri = runCatching { URI(url ?: return false) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme.equals("https", true) && uri.rawUserInfo == null &&
            (uri.port == -1 || uri.port == 443) &&
            publishers.any { host == it || host.endsWith(".$it") } &&
            !uri.path.isNullOrBlank() && uri.path != "/" && !paidPath.containsMatchIn(uri.path)
    }

    /** Caller must supply the actual publisher response, not an archive or RSS preview.
     * Unknown access, missing article body and redirects outside the allowlist fail closed.
     */
    fun verified(originalUrl: String?, finalUrl: String?, httpStatus: Int,
                 explicitlyFree: Boolean?, articleBody: String?, pageEvidence: String): Boolean =
        publisherUrl(originalUrl) && publisherUrl(finalUrl) && httpStatus == 200 &&
            explicitlyFree == true && !articleBody.isNullOrBlank() &&
            !paidText.containsMatchIn(articleBody) && !paidText.containsMatchIn(pageEvidence)
}
