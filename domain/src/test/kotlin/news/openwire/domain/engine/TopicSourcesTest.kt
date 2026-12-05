// SPDX-License-Identifier: AGPL-3.0-only
package news.openwire.domain.engine

import news.openwire.domain.model.FeedSource
import news.openwire.domain.model.LocalEdition
import news.openwire.domain.model.Topic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One link between sources and topics; Arabic topics (the owner's "الشرق الأوسط" case, Dec 2026). */
class TopicSourcesTest {
    private val catalog = listOf(
        FeedSource("bbc", "BBC", "https://feeds.bbci.co.uk/news/world/rss.xml", "bbc.com", topics = listOf("INTERNATIONAL")),
        FeedSource("verge", "The Verge", "https://www.theverge.com/rss/index.xml", "theverge.com", topics = listOf("TECHNOLOGY")),
    )
    private val jazeera = FeedSource("dir_jazeera", "الجزيرة", "https://news.google.com/rss/search?q=site:aljazeera.net", "aljazeera.net", topics = listOf("CUSTOM_ME_1"), isCustom = true)
    private val me = Topic("CUSTOM_ME_1", "الشرق الأوسط", isCustom = true, liveOnly = true)

    @Test fun arabicCommasSeparateKeywords() {
        assertEquals(listOf("مصر", "السعودية", "فلسطين", "ترامب", "الشرق الأوسط"), TopicRegistry.parseCommaKeywords("مصر، السعودية، فلسطين، ترامب، الشرق الأوسط"))
        assertEquals(listOf("مصر", "السعودية"), TopicRegistry.parseCommaKeywords("مصر, السعودية؛ مصر"))
    }

    @Test fun arabicTopicsSearchInArabic() {
        val t = TopicRegistry.newCustomTopic("الشرق الأوسط", listOf("مصر", "السعودية"), emptyList(), LocalEdition.DEFAULT, 1_234_567L)
        assertTrue(t.liveUrl!!.contains("hl=ar"))
        assertTrue(t.id.startsWith("CUSTOM_T") && t.id.count { it == '_' } == 2)
        assertNotEquals(TopicRegistry.slug("الشرق الأوسط"), TopicRegistry.slug("الخليج"))
        assertEquals("ar", TopicRegistry.searchCountryFor(listOf("الشرق الأوسط"), LocalEdition.DEFAULT).hl)
        assertEquals("IT", TopicRegistry.searchCountryFor(listOf("Middle East"), LocalEdition.DEFAULT).code)
        assertEquals("US", TopicRegistry.searchCountryFor(listOf("Middle East"), LocalEdition("Washington", "DC", "US")).code)
    }

    @Test fun sourcesOnlyTopicsDontSearch() {
        val t = TopicRegistry.newCustomTopic("Gulf", emptyList(), emptyList(), LocalEdition.DEFAULT, 1L, TopicRegistry.TopicMode.SOURCES)
        assertNull(t.liveUrl)
    }

    @Test fun aTopicReadsTheSourcesLinkedToIt() {
        val feeds = SourceLibrary.feedsForTopic(me, catalog, listOf(jazeera), emptySet(), mapOf(SourceLibrary.sourceKey(catalog[0]) to listOf("INTERNATIONAL", me.id)))
        assertEquals(setOf("dir_jazeera", "bbc"), feeds.map { it.id }.toSet())
    }

    @Test fun overridesMoveBuiltInSourcesOutToo() {
        val moved = mapOf(SourceLibrary.sourceKey(catalog[1]) to emptyList<String>())
        val tech = Topic("TECHNOLOGY", "Tech")
        assertTrue(SourceLibrary.feedsForTopic(tech, catalog, emptyList(), emptySet(), moved).isEmpty())
        assertTrue(SourceLibrary.isCustomized(tech, catalog, emptyList(), emptySet(), moved))
        assertFalse(SourceLibrary.isCustomized(tech, catalog, emptyList(), emptySet(), emptyMap()))
    }

    @Test fun legacyTopicSourceListsMigrateOntoTheSources() {
        val old = me.copy(sources = listOf("bbc", "dir_jazeera"))
        val m = SourceLibrary.migrateTopicSources(listOf(old), listOf(jazeera.copy(topics = emptyList())), catalog, emptyMap())
        assertTrue(m.topics.single().sources.isEmpty())
        assertEquals(listOf(me.id), m.custom.single().topics)
        assertEquals(listOf("INTERNATIONAL", me.id), m.overrides[SourceLibrary.sourceKey(catalog[0])])
        // Run again: nothing changes.
        assertEquals(m, SourceLibrary.migrateTopicSources(m.topics, m.custom, catalog, m.overrides))
    }

    @Test fun sourcesGroupByTheTopicsTheyFeed() {
        val all = SourceLibrary.allSources(catalog, listOf(jazeera, jazeera.copy(id = "lonely", url = "https://x.example/rss", topics = emptyList())))
        val groups = SourceLibrary.byTopic(all, listOf(me, Topic("INTERNATIONAL", "World")))
        assertEquals(listOf("dir_jazeera"), groups[0].second.map { it.id })
        assertEquals(listOf("bbc"), groups[1].second.map { it.id })
        assertNull(groups.last().first)
        assertTrue(groups.last().second.any { it.id == "lonely" })
    }
}
