// SPDX-License-Identifier: AGPL-3.0-only
package news.openwire.data.remote

import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

data class ArticleContent(
    val title: String,
    val text: String,
    val imageUrl: String?,
    /** The publisher's standfirst / deck (og:description), when present. */
    val description: String? = null,
    /** Byline from the page metadata, when present. */
    val author: String? = null,
    /** Where the readable text came from (publisher page or an archive snapshot). */
    val via: TextSource = TextSource.PUBLISHER,
    /** The page the text was read from, for the "read at the source" link. */
    val viaUrl: String? = null,
    /** True when only a teaser could be read (paywall and no snapshot). */
    val partial: Boolean = false,
    /** Posts from X the story embeds (x.com status links), shown as cards under the text. */
    val embeds: List<String> = emptyList(),
    /** Photos and videos from the story, each placed after the paragraph it follows. */
    val media: List<ArticleMedia> = emptyList(),
    /** For [TextSource.OTHER_OUTLETS]: the outlet whose report this is (credited in the reader). */
    val viaName: String? = null,
    /** For [TextSource.OTHER_OUTLETS]: every outlet read for the combined summary. */
    val otherOutlets: List<OtherOutlet> = emptyList(),
    /** For [TextSource.OTHER_OUTLETS]: key points drawn from all of [otherOutlets]. */
    val combinedPoints: List<String> = emptyList(),
) {
    val paragraphs: List<String> get() = text.split("\n\n").filter { it.isNotBlank() }
    val wordCount: Int get() = text.split(RX_1).count { it.isNotBlank() }

    /** Reading time at ~230 wpm, never less than one minute. */
    val readMinutes: Int get() = maxOf(1, (wordCount + 229) / 230)

    /** Narration length at ~160 wpm (typical TTS pace), in seconds. */
    val narrationSeconds: Int get() = maxOf(30, wordCount * 60 / 160)

    /**
     * A sentence suitable for an editorial pull quote: the first direct quotation
     * of reasonable length found in the body (never invented).
     */
    val pullQuote: String?
        get() = QUOTE.findAll(text)
            .map { it.groupValues[1].trim().trimEnd(',', ';', ':', ' ') }
            .firstOrNull { it.length in 50..220 }
            ?.let { "“$it”" }

    private companion object {
        val QUOTE = Regex("[“\"]([^”\"]{50,220})[”\"]")
    }
}

/** A photo or video inside a story. [after] is the index of the paragraph it follows. */
data class ArticleMedia(
    val kind: Kind,
    val url: String,
    val poster: String? = null,
    val caption: String? = null,
    val after: Int = 0,
) {
    enum class Kind {
        IMAGE,
        /** A video file or stream (mp4, HLS), played in the reader. */
        VIDEO,
        /** A YouTube / Vimeo player: shown as a card that opens the video. */
        EXTERNAL,
    }
}

/** Another newsroom's report of the same story. */
data class OtherOutlet(val name: String, val url: String)

enum class TextSource(val label: String) {
    PUBLISHER("Publisher"),
    WAYBACK("Wayback Machine"),
    ARCHIVE_TODAY("archive.today"),
    /** The original wouldn't load: the same story as other newsrooms reported it. */
    OTHER_OUTLETS("Other outlets"),
}

/**
 * Pulls an article's readable text for the in-app reader, falling back through
 * sources that serve real HTML (bypass sites such as smry.ai render client-side,
 * so they cannot be read from here):
 *
 * 1. the publisher page (soft/JS paywalls usually ship the full text);
 * 2. the newest Wayback Machine snapshot (raw `id_` capture);
 * 3. the newest archive.today snapshot.
 *
 * The best complete result wins; otherwise the longest teaser is returned, marked partial.
 */
class ArticleTextExtractor(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
        .build(),
    /** Turns a news.google.com wrapper into the publisher's own URL (null if it can't). */
    private val resolveLink: suspend (String) -> String? = { null },
    /** Loads a page the way a browser does (for sites that refuse plain HTTP clients). */
    private val renderPage: suspend (String) -> String? = { null },
    /** True for hard/metered-paywall publishers (from the paywall registry). */
    private val isPaywalled: (String) -> Boolean = { false },
    /** Logs each extraction's source, size and time (diagnostics). */
    private val diagnostics: Boolean = false,
    /** Google News search (for the same story from other outlets). */
    private val rss: GoogleNewsRssSource = GoogleNewsRssSource(),
) {
    private companion object {
        const val MOBILE_UA = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
        const val DESKTOP_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        /** Longest the reader waits for a complete article before showing the best partial. */
        const val BUDGET_MS = 20_000L
        /** A paywalled publisher page at least this long is the full article, not a teaser. */
        const val PAYWALL_FULL_CHARS = 2_500
        /** How long archives get once a paywall teaser is in hand. */
        const val TEASER_GRACE_MS = 6_000L
        /** Site chrome that leaks into `<p>` tags (comment prompts, newsletter and cookie banners…). */
        val BOILERPLATE = listOf(
            "commenting policy", "sign up for", "newsletter", "subscribe to", "all rights reserved",
            "cookie", "click here", "advertisement", "follow us on", "download our app",
            "javascript", "your browser", "copyright ©", "terms of use", "privacy policy",
            // "About us" blurbs from site footers and sidebars.
            "is provided by", "launched in 20", "launched in 19", "media company", "sign-in, which works",
            "download the app", "watch live", "all rights", "is a leading", "our journalists", "send us a tip",
            "support trusted journalism", "support our journalism", "become a member", "donate now", "make a gift",
            // Privacy and consent notices (CCPA/GDPR dialogs) that pages ship as plain paragraphs.
            "right to opt-out", "right to opt out", "opt-out of the sale", "opt out of the sale", "sale or sharing of your personal",
            "sharing of your personal information", "processing of your personal data", "targeted advertising", "do not sell or share",
            "your privacy choices", "accept all cookies", "manage your preferences", "manage preferences", "by continuing to use",
            "consumer, you have the right", "using this toggle", "we and our partners", "store and/or access information",
            "personalised ads", "personalized ads", "legitimate interest",
            // Reprint and licensing notices.
            "non-commercial use only", "follow this section", "follow this tag", "follow this author", "personalize your feed",
            "update your preferences in account settings", "open follow modal", "subscriber agreement", "djreprints", "order multiple copies", "order presentation-ready copies",
        )
        val PAYWALL_HINTS = listOf(
            "subscribe to continue", "to continue reading", "already a subscriber", "subscribers only",
            "create a free account", "this article is for subscribers", "log in to continue", "keep this page open until",
        )
    }

    private fun complete(c: ArticleContent?, paywalled: Boolean = true): Boolean {
        if (c == null || PAYWALL_HINTS.any { c.text.lowercase().contains(it) }) return false
        // Paywalled sites tease a few paragraphs, so they need a full-length text; anywhere
        // else a short article is simply short — don't make the reader wait on archives.
        return if (paywalled) c.text.length >= 900 && c.paragraphs.size >= 4 else c.text.length >= 350 && c.paragraphs.size >= 2
    }

    /** Paywalled/blocked domains: archives start right away instead of after the publisher fails. */
    private val archiveFirst: (String) -> Boolean = isPaywalled

    /**
     * Every source races at once — the publisher, a browser render (blocked or script-built
     * pages), the Wayback Machine and archive.today — and the first complete article wins.
     * If none is complete within [BUDGET_MS], the longest partial text is returned.
     */
    private val freeVerifier = FreeArticleVerifier()

    suspend fun extract(link: String, title: String? = null): ArticleContent? {
        val url = if (news.openwire.domain.engine.GoogleNewsUrls.isGoogleNewsUrl(link)) resolveLink(link) ?: return null else link
        return extractFrom(url)?.takeIf { complete(it, false) && relevant(it, title) }
    }

    /**
     * The same story from other newsrooms, for when the original won't load: Google News finds
     * reports with the same headline from other outlets (open ones first), the best full text
     * is shown with its outlet credited, and key points are drawn from every report read.
     */
    suspend fun fromOtherOutlets(title: String, originalUrl: String?, country: String = "IT"): ArticleContent? {
        val reports = otherReports(title, originalUrl, country)
        val best = reports.firstOrNull() ?: return null
        val clean = cleanTitle(title)
        // Key points: the chosen report's first, then the other full reports' (short clips and promos left out).
        val full = reports.drop(1).filter { it.text.length >= 1_200 && match(it, clean) >= 2 }
        val points = (news.openwire.domain.engine.Summarizer.keyPoints(best.text, 3) +
            news.openwire.domain.engine.Summarizer.keyPoints(full.joinToString("\n\n") { it.text }, 3))
            .distinct().take(5)
        return best.copy(
            title = clean,
            // The deck and byline were the other outlet's: the reader credits it in a banner instead.
            description = null, author = null,
            otherOutlets = reports.map { OtherOutlet(it.viaName ?: "", it.viaUrl ?: "") },
            combinedPoints = points,
        )
    }

    private fun cleanTitle(title: String) = title.substringBeforeLast(" - ").substringBeforeLast(" | ").trim()

    private fun match(c: ArticleContent, clean: String) = titleOverlap(c.title + " " + c.paragraphs.take(3).joinToString(" "), clean)

    /**
     * Every other newsroom's full report of the story behind [title] (Google News search on the
     * headline's distinctive words; open sites first; each read and checked to be about it),
     * the most detailed close match first. Each carries its outlet ([ArticleContent.viaName],
     * [ArticleContent.viaUrl]) so it can be credited.
     */
    suspend fun otherReports(title: String, originalUrl: String?, country: String = "US", max: Int = 6): List<ArticleContent> = kotlinx.coroutines.coroutineScope {
        val clean = cleanTitle(title)
        if (clean.length < 12) return@coroutineScope emptyList()
        val home = originalUrl?.let { news.openwire.domain.engine.FeedDiscovery.domainOf(it) }
        val c = news.openwire.domain.engine.TopicRegistry.country(country)
        // The headline's distinctive words, not the whole sentence: other outlets word it differently.
        val keywords = RX_WORDS.findAll(clean).map { it.value }.filter { it.length >= 4 && it.lowercase() !in STOP_WORDS }.distinct().take(7).joinToString(" ")
        val items = runCatching { rss.fetchFeed(news.openwire.domain.engine.TopicRegistry.googleNewsSearchUrl("${keywords.ifBlank { clean }} when:7d", c)).items }.getOrDefault(emptyList())
        if (diagnostics) android.util.Log.i("EditroveReader", "other outlets: ${items.size} results for '$keywords'")
        val candidates = items.filter { item ->
            val d = item.source?.let { news.openwire.domain.engine.FeedDiscovery.domainOf(it) }
            d != null && d != home && aboutTitle(item.title, clean)
        }.distinctBy { it.source }
            // Open sites first: a paywalled outlet would stall here just like the original.
            .sortedBy { item -> runCatching { isPaywalled(item.source.orEmpty()) }.getOrDefault(false) }
            .take(max + 2)
        val reads = candidates.map { item ->
            async {
                withTimeoutOrNull(12_000) {
                    val url = if (news.openwire.domain.engine.GoogleNewsUrls.isGoogleNewsUrl(item.link)) resolveLink(item.link) else item.link
                    url ?: return@withTimeoutOrNull null
                    extractFrom(url)?.takeIf { complete(it, false) && relevant(it, clean) }?.copy(
                        via = TextSource.OTHER_OUTLETS, viaUrl = url, partial = false,
                        viaName = item.sourceName ?: news.openwire.domain.engine.FeedDiscovery.domainOf(url) ?: url,
                    )
                }
            }
        }.awaitAll().filterNotNull()
        if (reads.isEmpty()) return@coroutineScope emptyList()
        // Close matches to the headline (a related feature isn't the story), the most detailed first.
        val top = reads.maxOf { match(it, clean) }
        reads.sortedWith(
            compareByDescending<ArticleContent> { match(it, clean) >= top - 1 }.thenByDescending { it.text.length + it.media.size * 400 },
        ).take(max)
    }

    /** Keeps the publisher's own deck/byline/photo when the text came from an archive. */
    private fun ArticleContent?.mergeMeta(publisher: ArticleContent?): ArticleContent? = this?.copy(
        description = publisher?.description ?: description,
        author = publisher?.author ?: author,
        imageUrl = publisher?.imageUrl ?: imageUrl,
    )

    private fun isBoilerplate(p: String): Boolean {
        if (BARE_URL.matches(p.trim())) return true
        val l = p.lowercase()
        return BOILERPLATE.any { it in l }
    }

    private val previews = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val excerpts = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val excerptPermits = kotlinx.coroutines.sync.Semaphore(4)

    /**
     * Several paragraphs from the story, for filling out a column on a page of cards: the
     * plain page first; when that is only a teaser (paywalls), the reader's full route
     * (archives, other copies). [skip] (the card's own standfirst) and the headline are left
     * out, as is anything not about the headline. Null when nothing readable was found.
     */
    suspend fun excerpt(link: String, title: String, skip: String? = null, chars: Int = 1_400): String? {
        val text = excerptPermits.withPermit {
            val url = if (news.openwire.domain.engine.GoogleNewsUrls.isGoogleNewsUrl(link)) resolveLink(link) ?: return@withPermit null else link
            fun body(c: ArticleContent?): String? {
                val paras = c?.paragraphs.orEmpty().map { it.trim() }
                    .filter { p -> p.length > 40 && !isBoilerplate(p) && news.openwire.domain.engine.FeedWeaver.calculateTitleSimilarity(p, title) < 0.7 && (skip == null || news.openwire.domain.engine.FeedWeaver.calculateTitleSimilarity(p, skip) < 0.7) }
                if (paras.isEmpty() || !aboutTitle(paras.take(3).joinToString(" "), title)) return null
                val out = StringBuilder()
                for (p in paras) { if (out.length >= chars) break; if (out.isNotEmpty()) out.append("\n"); out.append(p) }
                return out.toString().takeIf { it.length >= 120 }
            }
            body(withTimeoutOrNull(6_000) { extractFrom(url) })
                ?: body(withTimeoutOrNull(12_000) { extract(url, title) })
        }
        return text
    }

    /**
     * A short opening for a feed card: the publisher's standfirst, else the story's first
     * paragraph. One plain page fetch (no browser render or archive race), cached.
     */
    suspend fun preview(link: String, title: String): String? {
        val url = if (news.openwire.domain.engine.GoogleNewsUrls.isGoogleNewsUrl(link)) resolveLink(link) ?: return null else link
        fun pick(c: ArticleContent?) = (listOfNotNull(c?.description) + c?.paragraphs?.take(3).orEmpty())
            .map { it.trim() }
            .firstOrNull { it.length > 40 && news.openwire.domain.engine.FeedWeaver.calculateTitleSimilarity(it, title) < 0.7 && aboutTitle(it, title) }
        // A plain fetch first; pages built by scripts get the reader's full extraction.
        val text = pick(withTimeoutOrNull(8_000) { extractFrom(url) }) ?: pick(withTimeoutOrNull(20_000) { extract(url) })
        return text
    }

    /**
     * True when [text] is about the headline: it shares at least two of the headline's
     * significant words (one for very short headlines). Pages read without scripts sometimes
     * offer another story's opening (a "most read" box), and a card must never show that.
     */
    /** How many of the headline's significant words [text] shares. */
    internal fun titleOverlap(text: String, title: String): Int {
        fun words(t: String) = RX_WORDS.findAll(t.lowercase()).map { it.value }.filter { it.length >= 4 && it !in STOP_WORDS }.toSet()
        val body = words(text)
        return words(title).count { w -> w in body || (w.length >= 5 && body.any { it.startsWith(w.take(5)) }) }
    }

    internal fun aboutTitle(text: String, title: String): Boolean {
        fun words(t: String) = RX_WORDS.findAll(t.lowercase()).map { it.value }.filter { it.length >= 4 && it !in STOP_WORDS }.toSet()
        val head = words(title)
        if (head.isEmpty()) return false
        val shared = head.count { w -> w in words(text) || words(text).any { it.startsWith(w.take(5)) && w.length >= 5 } }
        return shared >= if (head.size < 4) 1 else 2
    }

    /**
     * True when an extracted text is the story behind [title]: its opening shares the
     * headline's words. Rejects consent notices, paywall prompts and the next story on
     * endless-scroll pages, which would otherwise be read (and narrated) as the article.
     */
    internal fun relevant(c: ArticleContent, title: String?): Boolean {
        val t = title?.takeIf { it.isNotBlank() } ?: c.title.takeIf { it.isNotBlank() } ?: return true
        // The body itself must be about the headline: a deck alone can't vouch for a reprint notice.
        val opening = c.paragraphs.take(6).joinToString(" ").ifBlank { return false }
        val head = t.substringBeforeLast(" - ").substringBeforeLast(" | ")
        // A feature's opening needn't repeat its headline ("A funny thing happens when you write
        // about sports…"): a page whose own headline is this one vouches for the text under it.
        return aboutTitle(opening, head) || (c.paragraphs.size >= 3 && sameHeadline(c.title, head))
    }

    /** True when [pageTitle] is [title] (most of its significant words, two at least). */
    internal fun sameHeadline(pageTitle: String, title: String): Boolean {
        fun words(t: String) = RX_WORDS.findAll(t.lowercase()).map { it.value }.filter { it.length >= 4 && it !in STOP_WORDS }.toSet()
        val head = words(title)
        if (head.size < 2) return false
        val page = words(pageTitle)
        val shared = head.count { it in page }
        return shared >= 2 && shared >= head.size * 0.6
    }

    private suspend fun extractFrom(url: String): ArticleContent? {
        val page = freeVerifier.verifiedPage(url) ?: return null
        return parse(page.html, page.url)?.copy(via = TextSource.PUBLISHER, viaUrl = page.url)
    }

    private fun parse(html: String, baseUrl: String = ""): ArticleContent? {
        try {
            val doc = Jsoup.parse(html, baseUrl)
            // Captions are page chrome to the text finder: keep each on its figure first.
            doc.select("figure").forEach { f ->
                f.selectFirst("figcaption")?.text()?.trim()?.takeIf { it.length in 3..300 }?.let { f.attr("data-ew-caption", it) }
            }
            val title = doc.selectFirst("h1")?.text().orEmpty().ifEmpty { doc.title() }
            // Embedded X posts become cards; their text isn't part of the story's paragraphs.
            val embeds = embeddedPosts(doc)
            val paragraphs = articleParagraphs(doc)
            val text = paragraphs.joinToString("\n\n")
            if (text.isBlank()) return null
            val imageUrl = doc.meta("og:image") ?: doc.selectFirst("article img")?.attr("src")
            val media = runCatching { articleMedia(doc, paragraphs, imageUrl) }.getOrDefault(emptyList())
            return ArticleContent(
                title = title,
                text = text,
                imageUrl = imageUrl,
                description = (doc.meta("og:description") ?: doc.meta("description"))
                    ?.replace(MD_LINK, "$1")?.replace(MD_LINK_CUT, "$1")?.trim()
                    ?.takeIf { it.length > 30 },
                author = (doc.meta("author") ?: doc.meta("article:author"))
                    ?.takeIf { it.isNotBlank() && !it.startsWith("http") && it.length < 80 },
                embeds = embeds,
                media = media,
            )
        } catch (e: Exception) {
            return null
        }
    }

    /** X posts embedded in the page (removed from it), as canonical x.com links. */
    internal fun embeddedPosts(doc: Document): List<String> {
        val found = LinkedHashSet<String>()
        doc.select("blockquote.twitter-tweet, blockquote.twitter-video").forEach { q ->
            q.select("a[href]").map { it.attr("href") }.lastOrNull { news.openwire.domain.opinion.XPosts.canonical(it) != null }
                ?.let { news.openwire.domain.opinion.XPosts.canonical(it) }?.let(found::add)
            q.remove()
        }
        // Pages rendered with X's script carry the post id on the widget instead.
        doc.select("[data-tweet-id]").forEach { e ->
            val id = e.attr("data-tweet-id").takeIf { it.all(Char::isDigit) && it.length > 5 } ?: return@forEach
            found += "https://x.com/i/status/$id"
            e.remove()
        }
        return found.take(8)
    }

    /**
     * Photos and videos that sit between the story's paragraphs (in page order). Anything
     * before the first paragraph (the lead photo, shown already) or after the last (related
     * stories, ads) is left out, as are logos, icons and tracking pixels.
     */
    internal fun articleMedia(doc: Document, paragraphs: List<String>, hero: String?): List<ArticleMedia> {
        if (paragraphs.size < 2) return emptyList()
        val index = HashMap<String, Int>()
        paragraphs.forEachIndexed { i, p -> index.putIfAbsent(p, i) }
        val body = doc.body() ?: return emptyList()
        val consumed = HashSet<org.jsoup.nodes.Element>()
        val out = ArrayList<ArticleMedia>()
        val seen = HashSet<String>()
        hero?.let { seen += mediaKey(it) }
        var last = -1
        for (e in body.select("p, figure, picture, img, video, iframe")) {
            if (e in consumed) continue
            if (e.tagName() == "p") {
                // Stripped of a site banner, the first paragraph may not match: it's paragraph 0.
                val i = index[e.text().trim()] ?: if (last < 0 && paragraphs[0].length > 40 && e.text().trim().endsWith(paragraphs[0])) 0 else null
                if (i != null) last = maxOf(last, i)
                continue
            }
            consumed += e.allElements
            if (last < 0) continue
            val m = mediaOf(e) ?: continue
            if (!seen.add(mediaKey(m.url))) continue
            out += m.copy(after = last)
        }
        // After the story's last paragraph is where related links and ads live.
        return out.filter { it.after < paragraphs.lastIndex }.take(12)
    }

    private fun mediaKey(url: String) = url.substringBefore('?').substringBefore('#').removePrefix("https:").removePrefix("http:").lowercase()

    private fun captionOf(e: org.jsoup.nodes.Element): String? =
        (if (e.tagName() == "figure") e else e.closest("figure"))?.attr("data-ew-caption")?.takeIf { it.isNotBlank() }

    private fun mediaOf(e: org.jsoup.nodes.Element): ArticleMedia? {
        when (e.tagName()) {
            "figure" -> {
                (e.selectFirst("video") ?: e.selectFirst("iframe"))?.let { return mediaOf(it)?.copy(caption = captionOf(e)) }
                return e.selectFirst("picture, img")?.let { imageOf(it) }?.let { ArticleMedia(ArticleMedia.Kind.IMAGE, it, caption = captionOf(e)) }
            }
            "picture", "img" -> return imageOf(e)?.let {
                val alt = e.selectFirst("img")?.attr("alt")?.trim()?.takeIf { a -> a.length in 25..200 } ?: e.attr("alt").trim().takeIf { a -> a.length in 25..200 }
                ArticleMedia(ArticleMedia.Kind.IMAGE, it, caption = captionOf(e) ?: alt)
            }
            "video" -> {
                val src = (listOf(e.absUrl("src")) + e.select("source[src]").map { it.absUrl("src") })
                    .filter { it.startsWith("http") }
                    .sortedByDescending { it.contains(".mp4") || it.contains(".m3u8") }
                    .firstOrNull() ?: return null
                val poster = e.absUrl("poster").takeIf { it.startsWith("http") }
                return ArticleMedia(ArticleMedia.Kind.VIDEO, src, poster = poster, caption = captionOf(e))
            }
            "iframe" -> {
                val src = e.absUrl("src").ifBlank { e.absUrl("data-src") }
                YOUTUBE.find(src)?.groupValues?.get(1)?.let { id ->
                    return ArticleMedia(ArticleMedia.Kind.EXTERNAL, "https://www.youtube.com/watch?v=$id", poster = "https://i.ytimg.com/vi/$id/hqdefault.jpg", caption = captionOf(e) ?: e.attr("title").takeIf { it.length > 3 })
                }
                VIMEO.find(src)?.groupValues?.get(1)?.let { id ->
                    return ArticleMedia(ArticleMedia.Kind.EXTERNAL, "https://vimeo.com/$id", caption = captionOf(e) ?: e.attr("title").takeIf { it.length > 3 })
                }
                return null
            }
        }
        return null
    }

    /** The best address of a story photo (lazy-loading and responsive sources included), or null for icons and pixels. */
    private fun imageOf(e: org.jsoup.nodes.Element): String? {
        val img = if (e.tagName() == "img") e else e.selectFirst("img")
        // Bylines, author bios and logos carry small portraits: never story photos.
        if (generateSequence(e) { it.parent() }.take(6).any { a -> SMALL_CONTAINER.containsMatchIn(a.className() + " " + a.id()) }) return null
        val sources = listOfNotNull(img) + e.select("source")
        var widest = 0.0
        fun largest(srcset: String): String? = srcset.split(SRCSET_SPLIT).mapNotNull { part ->
            val bits = part.trim().split(RX_1)
            val d = bits.getOrNull(1)
            val w = d?.trimEnd('w', 'x')?.toDoubleOrNull() ?: 1.0
            if (d?.endsWith("w") == true) widest = maxOf(widest, w)
            bits.firstOrNull()?.takeIf { it.isNotBlank() }?.let { it to w }
        }.maxByOrNull { it.second }?.first
        val raw = sources.firstNotNullOfOrNull { s ->
            listOf("data-srcset", "srcset").firstNotNullOfOrNull { a -> s.attr(a).takeIf { it.isNotBlank() }?.let(::largest) }
        } ?: img?.let { i -> listOf("data-src", "data-lazy-src", "data-original", "data-url", "src").firstNotNullOfOrNull { a -> i.attr(a).takeIf { it.isNotBlank() && !it.startsWith("data:") } } }
            ?: return null
        val url = runCatching { java.net.URL(java.net.URL(e.baseUri().ifBlank { "https://example.invalid/" }), raw.trim()).toString() }.getOrNull() ?: return null
        if (!url.startsWith("http") || url.startsWith("https://example.invalid")) return null
        val lower = url.lowercase().substringBefore('?')
        if (lower.endsWith(".svg") || SMALL_IMAGE.containsMatchIn(lower)) return null
        val w = img?.attr("width")?.toIntOrNull()
        val h = img?.attr("height")?.toIntOrNull()
        // Small renditions look blurry in the reader: a story photo is at least ~480 px wide.
        if ((w != null && w < 480) || (h != null && h < 240) || (widest > 0 && widest < 480)) return null
        LOW_RES_HINT.find(lower)?.let { m -> m.groupValues.drop(1).firstNotNullOfOrNull { it.toIntOrNull() }?.let { if (it < 480) return null } }
        return url
    }

    /**
     * The story's own paragraphs, the way a reading mode finds them: page chrome
     * (navigation, headers, footers, sidebars, related links, share bars) is dropped,
     * then the container holding the most paragraph text is taken as the article.
     */
    internal fun articleParagraphs(doc: Document): List<String> {
        // Drop page chrome, but never a block holding much of the page's paragraph text:
        // layout wrappers are often named "has-sidebar", "share-layout"… and contain the story.
        fun pText(e: org.jsoup.nodes.Element) = e.select("p").sumOf { p -> p.text().length.takeIf { it > 40 } ?: 0 }
        val total = pText(doc.body() ?: doc).coerceAtLeast(1)
        // On a several-story page, the page's own story is found first and its blocks kept.
        ownStory(doc)?.forEach { it.attr(OWN_MARK, "1") }
        doc.select(CHROME).filter { pText(it) < total * 0.25 && it.selectFirst("p[$OWN_MARK]") == null }.forEach { it.remove() }
        val siteName = doc.meta("og:site_name")
        // Reader-mode scoring: each paragraph credits its parent fully and its grandparent by
        // half, so stories split across many small blocks still find their common container.
        val scores = HashMap<org.jsoup.nodes.Element, Double>()
        for (p in doc.select("p")) {
            val len = p.text().length
            if (len <= 40) continue
            val score = 1.0 + minOf(len / 100.0, 3.0) + p.text().count { it == ',' } * 0.2
            p.parent()?.let { scores[it] = (scores[it] ?: 0.0) + score }
            p.parent()?.parent()?.let { scores[it] = (scores[it] ?: 0.0) + score / 2 }
        }
        val best = scores.maxByOrNull { it.value }?.key
        // Endless-scroll pages put the next stories right under this one: read the first only.
        fun firstStory(scope: org.jsoup.nodes.Element): List<org.jsoup.nodes.Element> {
            val stories = scope.select("article").filter { pText(it) > 300 }
            val root = if (stories.size >= 2) stories.first() else scope
            val out = ArrayList<org.jsoup.nodes.Element>()
            for (e in root.select("p, h1")) {
                // A second headline ends the story — but only once the story itself has begun
                // (menus and follow prompts above the headline don't count as the story).
                if (e.tagName() == "h1") {
                    if (out.count { it.text().length > 80 && !isBoilerplate(it.text()) } >= 2) break else continue
                }
                out += e
            }
            return out
        }
        val inBest = best?.let(::firstStory).orEmpty()
        // Endless-scroll pages that carry several whole stories, each under its own headline
        // (Asharq Al-Awsat): the story is the text under the page's own headline, however much
        // longer the next one is.
        val own = doc.select("p[$OWN_MARK]").toList().takeIf { it.isNotEmpty() }
        val source = when {
            own != null -> own
            inBest.size >= 3 && pText(best!!) >= total * 0.4 -> inBest
            else -> firstStory(doc.body() ?: doc)
        }
        val fromParagraphs = source.map { it.text().trim() }
            .map { stripBanner(it, siteName) }
            .filter { it.length > 40 && !isBoilerplate(it) }
            .distinct()
            .take(40)
        // Many publishers also put the full text in their structured data (JSON-LD articleBody).
        val fromJsonLd = jsonLdBody(doc)
        // On a several-story page the structured data may be another story's: it has to share this one's opening.
        val jsonLdOk = own == null || fromParagraphs.firstOrNull()?.take(30)?.let { lead -> fromJsonLd.joinToString(" ").contains(lead) } == true
        return if (jsonLdOk && fromJsonLd.sumOf { it.length } > fromParagraphs.sumOf { it.length } * 1.3) fromJsonLd else fromParagraphs
    }

    /**
     * On a page holding more than one story (two or more different `h1` headlines), the
     * paragraphs under the page's own headline (the one matching og:title) up to the next
     * story's headline; null on an ordinary one-story page, or when the headline has fewer
     * than two paragraphs under it.
     */
    internal fun ownStory(doc: Document): List<org.jsoup.nodes.Element>? {
        fun norm(t: String) = t.lowercase().replace(RX_1, " ").trim()
        val heads = doc.select("h1").filter { it.text().isNotBlank() }
        if (heads.map { norm(it.text()) }.distinct().size < 2) return null
        val ogTitle = doc.meta("og:title")?.let(::norm).orEmpty()
        fun isOwn(t: String) = ogTitle.isNotEmpty() && (t == ogTitle || (t.length >= 20 && ogTitle.contains(t)) || (ogTitle.length >= 20 && t.contains(ogTitle)))
        val ownText = heads.map { norm(it.text()) }.firstOrNull(::isOwn) ?: return null
        val out = ArrayList<org.jsoup.nodes.Element>()
        var inOwn = false
        for (e in doc.select("h1, p")) {
            if (e.tagName() == "h1") {
                val t = norm(e.text())
                if (t.isEmpty()) continue
                if (t == ownText) inOwn = true
                else if (inOwn && out.isNotEmpty()) break
                else inOwn = false
                continue
            }
            if (inOwn) out += e
        }
        // Only the block holding most of that text: teasers for other stories and the headline
        // repeated in a share bar sit in blocks of their own.
        val main = out.filter { it.text().length > 40 }.groupBy { it.parent() }
            .maxByOrNull { (_, ps) -> ps.sumOf { it.text().length } }?.key ?: return null
        val story = out.filter { p -> p.parents().contains(main) }
        return story.takeIf { list -> list.count { it.text().length > 40 && !isBoilerplate(it.text()) } >= 2 }
    }

    /** The article text from JSON-LD `articleBody`, split into paragraphs. */
    private fun jsonLdBody(doc: Document): List<String> {
        val body = doc.select("script[type=application/ld+json]").asSequence()
            .mapNotNull { s -> ARTICLE_BODY.find(s.data())?.groupValues?.get(1) }
            .maxByOrNull { it.length } ?: return emptyList()
        val text = runCatching { kotlinx.serialization.json.Json.decodeFromString<String>("\"$body\"") }.getOrDefault(body)
        val clean = Jsoup.parse(text).text().takeIf { '<' in text } ?: text
        val parts = clean.split(PARA_BREAK).map { it.trim() }.filter { it.length > 40 }
        val paras = if (parts.size >= 3) parts else {
            // One long block: regroup sentences into paragraphs of ~3.
            val sentences = clean.split(SENTENCE).map { it.trim() }.filter { it.isNotEmpty() }
            sentences.chunked(3).map { it.joinToString(" ") }.filter { it.length > 40 }
        }
        return paras.filter { !isBoilerplate(it) }.take(40)
    }

    /** "DC News Now | DC, Virginia… Live WASHINGTON (DC News Now) — Service…" → from the dateline on. */
    private fun stripBanner(p: String, siteName: String?): String {
        val head = p.take(220)
        if (!head.contains(" | ") && (siteName == null || !head.startsWith(siteName))) return p
        val m = DATELINE.find(p) ?: return p
        return if (m.range.first in 1..220) p.substring(m.range.first) else p
    }

    private fun Document.meta(key: String): String? =
        (selectFirst("meta[property=$key]") ?: selectFirst("meta[name=$key]"))
            ?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }


}

// Compiled once: Android compiles regexes natively (ICU), so building them per call is costly.
private val RX_1 = Regex("\\s+")

/** Marks the paragraphs of a several-story page's own story while it is read. */
private const val OWN_MARK = "data-ew-own"
private val RX_2 = Regex("\"closest\"\\s*:\\s*\\{[^}]*\"url\"\\s*:\\s*\"([^\"]+)\"")
private val RX_3 = Regex("/web/(\\d+)/")
private const val CHROME = "nav, header, footer, aside, form, script, style, noscript, figcaption, [role=navigation], [role=banner], " +
    "[role=contentinfo], [class*=related], [class*=newsletter], [class*=promo], [class*=share], [class*=social], " +
    "[class*=footer], [id*=footer], [class*=sidebar], [class*=breadcrumb], [class*=cookie], [class*=subscribe], [aria-hidden=true], " +
    "[class*=consent], [id*=consent], [class*=privacy], [id*=privacy], [class*=gdpr], [class*=ccpa], [class*=onetrust], [id*=onetrust], " +
    "[id^=sp_message], [class*=paywall], [class*=modal], [role=dialog], [aria-modal=true], [class*=recirc], [class*=read-next], [class*=up-next]"
/** A wire-style dateline: "WASHINGTON (DC News Now) —" or "LONDON (Reuters) -". */
private val DATELINE = Regex("\\b[A-Z][A-Z .,'’-]{2,40}\\s*\\([^)]{2,40}\\)\\s*[—–-]")
private val ARTICLE_BODY = Regex("\"articleBody\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
private val SENTENCE = Regex("(?<=[.!?])\\s+(?=[A-Z\"“])")
private val PARA_BREAK = Regex("\\n\\s*\\n|\\n")

private val RX_WORDS = Regex("\\p{L}+")
/** Words too common to tell two stories apart. */
private val STOP_WORDS = setOf(
    "that", "this", "with", "from", "have", "has", "they", "their", "them", "there", "about", "after", "before", "over", "under",
    "what", "when", "where", "which", "while", "will", "would", "could", "should", "were", "been", "being", "more", "most",
    "than", "then", "into", "onto", "says", "said", "your", "yours", "other", "others", "some", "just", "also", "only", "very",
    "here", "these", "those", "does", "done", "make", "made", "like", "much", "many", "such", "each", "every", "first", "last",
    "dans", "pour", "avec", "sont", "cette", "plus", "para", "como", "pero", "sobre", "esta", "este", "eine", "einer", "nicht", "sich", "auch", "wird",
)
private val YOUTUBE = Regex("(?:youtube(?:-nocookie)?\\.com/embed/|youtu\\.be/)([A-Za-z0-9_-]{11})")
private val VIMEO = Regex("player\\.vimeo\\.com/video/(\\d+)")
/** Logos, icons, avatars, tracking pixels and placeholders: not story photos. */
private val SMALL_IMAGE = Regex("(^|[/_.-])(logos?|icons?|avatars?|sprites?|pixel|spacer|placeholder|blank|1x1|badges?|emoji|ads|authors?|headshots?)([/_.-]|$)|doubleclick")
private val SRCSET_SPLIT = Regex(",\\s+")
/** A paragraph that is only a web address. */
private val BARE_URL = Regex("https?://\\S+")
/** "[soaring costs](https://…)" in a deck → "soaring costs"; a cut-off link at the end is dropped. */
private val MD_LINK = Regex("\\[([^\\]]{1,200})\\]\\(https?://[^)\\s]*\\)")
private val MD_LINK_CUT = Regex("\\[([^\\]]{0,200})(\\]\\(https?://\\S*)?$")
/** Byline, author, bio and logo blocks (their pictures are portraits and marks, not photos). */
private val SMALL_CONTAINER = Regex("(author|byline|avatar|contributor|headshot|\\bbio\\b|logo)", RegexOption.IGNORE_CASE)
/** A width spelled in the address: "?w=150", "&width=200", "/150x150/", "-150x100.jpg". */
private val LOW_RES_HINT = Regex("[?&](?:w|width|resize|size)=(\\d{2,4})|[/_-](\\d{2,4})x\\d{2,4}[./_-]")
