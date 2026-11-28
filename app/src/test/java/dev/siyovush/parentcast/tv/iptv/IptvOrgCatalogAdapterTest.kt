package dev.siyovush.parentcast.tv.iptv

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IptvOrgCatalogAdapterTest {
    private val adapter = IptvOrgCatalogAdapter(IptvImportTransport(OkHttpClient()))

    @Test
    fun channelAndFeedAreJoinedWithoutCrossMixing() {
        val batch = adapter.parse(
            """
            [
              {"id":"channelA","name":"Channel A","network":"Net","country":"US","categories":["kids"],"is_nsfw":false,"closed":null,"website":"https://a.example"},
              {"id":"channelB","name":"Channel B","country":"GB","categories":["news"],"is_nsfw":false,"closed":null,"website":"https://b.example"}
            ]
            """.trimIndent(),
            """
            [
              {"channel":"channelA","id":"SD","name":"SD","languages":["eng"],"is_main":true,"format":"720p"},
              {"channel":"channelB","id":"SD","name":"SD","languages":["rus"],"is_main":true,"format":"576i"}
            ]
            """.trimIndent(),
            """
            [
              {"channel":"channelA","feed":"SD","title":"A","url":"https://cdn.example/a.m3u8","quality":"720p"},
              {"channel":"channelB","feed":"SD","title":"B","url":"https://cdn.example/b.m3u8","quality":"360p"}
            ]
            """.trimIndent(),
            """
            [
              {"channel":"channelA","feed":"SD","in_use":true,"format":"PNG","url":"https://img.example/a.png"},
              {"channel":"channelB","feed":"SD","in_use":true,"format":"PNG","url":"https://img.example/b.png"}
            ]
            """.trimIndent(),
            IptvCatalogQuery(),
        )

        assertEquals(2, batch.catalog.channels.size)
        val a = batch.catalog.channel("channelA@SD")!!
        val b = batch.catalog.channel("channelB@SD")!!
        assertEquals("https://cdn.example/a.m3u8", a.streams.single().url)
        assertEquals("https://cdn.example/b.m3u8", b.streams.single().url)
        assertEquals("eng", a.language)
        assertEquals("rus", b.language)
        assertEquals("https://img.example/a.png", a.logoUrl)
        assertEquals(Advertising.UNKNOWN, a.advertising)
        assertFalse(a.streams.single().approved)
        assertTrue(batch.issues.isEmpty())
    }

    @Test
    fun previewRetainsApprovedOldUrlAndParentMetadataWithoutApprovingReplacement() {
        val oldSpec = LiveStreamSpec("channelA@SD", "old", "https://cdn.example/old.m3u8")
        val current = IptvCatalog(listOf(IptvChannel(
            id = "channelA", feedId = "SD", name = "Custom", language = "ara",
            origin = ChannelOrigin.OFFICIAL, description = "Custom description",
            notes = "parent notes", favorite = true,
            streams = listOf(IptvStream("old", oldSpec.url, approved = true)),
        )))
        val incoming = IptvImportBatch(IptvCatalog(listOf(IptvChannel(
            id = "channelA", feedId = "SD", name = "External", language = "eng",
            origin = ChannelOrigin.IPTV_ORG,
            streams = listOf(IptvStream("new", "https://cdn.example/new.m3u8"),
        )))))
        val preview = IptvImportPreviewStore().put(IptvImportKind.IPTV_ORG, current, incoming)
        val merged = current.mergeUpdated(preview.catalog.channels).channel(oldSpec.channelKey)!!

        assertEquals("ara", merged.language)
        assertEquals("parent notes", merged.notes)
        assertTrue(merged.favorite)
        assertTrue(merged.streams.single { it.url == oldSpec.url }.approved)
        assertFalse(merged.streams.single { it.url == "https://cdn.example/new.m3u8" }.approved)
        assertTrue(preview.changes.any { it.details.contains("одобренные потоки сохранены") })
    }

    @Test
    fun kidsDiscoveryUsesExactCategoryAndExplicitAdultFlag() {
        val batch = adapter.parse(
            """
            [
              {"id":"kids","name":"Kids","categories":["kids"],"is_nsfw":false},
              {"id":"news","name":"Kids News","categories":["news"],"is_nsfw":false},
              {"id":"adult","name":"Wrong category","categories":["kids"],"is_nsfw":true},
              {"id":"unknown","name":"Unclassified","categories":["kids"]}
            ]
            """.trimIndent(),
            """[{"channel":"kids","id":"SD"},{"channel":"news","id":"SD"},{"channel":"adult","id":"SD"},{"channel":"unknown","id":"SD"}]""",
            """[
              {"channel":"kids","feed":"SD","url":"https://cdn.example/kids.m3u8"},
              {"channel":"news","feed":"SD","url":"https://cdn.example/news.m3u8"},
              {"channel":"adult","feed":"SD","url":"https://cdn.example/adult.m3u8"},
              {"channel":"unknown","feed":"SD","url":"https://cdn.example/unknown.m3u8"}
            ]""",
            "[]",
            IptvCatalogQuery(limit = 500, kidsOnly = true),
        )
        val found = batch.catalog.channels.single()
        assertEquals("kids@SD", found.key)
        assertFalse(found.childVisible)
    }

    @Test
    fun emptyAndInvalidFeedsNeverBecomeSuccessfulCatalog() {
        val batch = adapter.parse("[]", "[]", "[]", "[]", IptvCatalogQuery())
        assertTrue(batch.catalog.channels.isEmpty())
        assertTrue(batch.issues.any { it.code == "EMPTY_IMPORT" })
    }
}
