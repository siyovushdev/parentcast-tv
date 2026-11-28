package dev.siyovush.parentcast.tv.ui

import android.widget.GridLayout
import dev.siyovush.parentcast.tv.iptv.ChannelOrigin
import dev.siyovush.parentcast.tv.iptv.IptvCatalog
import dev.siyovush.parentcast.tv.iptv.IptvChannel
import dev.siyovush.parentcast.tv.iptv.IptvSeedCatalog
import dev.siyovush.parentcast.tv.iptv.IptvStream
import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ChildLibraryViewTest {
    private val approved = LiveStreamSpec("channel@SD", "approved", "https://cdn.example/approved.m3u8")

    @Test
    fun defaultSeedAndUnapprovedStreamsProduceNoChildCards() {
        assertTrue(approvedChannelCards(IptvSeedCatalog.catalog()).isEmpty())
        val catalog = IptvCatalog(listOf(channel("other", "other", false)))
        assertTrue(approvedChannelCards(catalog).isEmpty())
    }

    @Test
    fun televisionListsRussianChannelsFirstAndPreservesOrderWithinGroups() {
        val english = channel("english", "English", true)
        val russian = channel("russian", "Русский", true).copy(language = "rus")
        val other = channel("other", "Other", true).copy(language = "ara")
        val russianShort = channel("russian-short", "Русский 2", true).copy(language = "ru")
        val hidden = channel("hidden", "Скрыт", false).copy(language = "ru")
        val catalog = IptvCatalog(listOf(english, russian, other, russianShort, hidden))
        fun displayed(value: IptvCatalog) = approvedChannelCards(value).map { it.spec.channelKey }
        assertEquals(listOf(russian.key, russianShort.key, english.key, other.key), displayed(catalog))
        val moved = catalog.moveChannel(russianShort.key, moveUp = true)
        assertEquals(listOf(russianShort.key, russian.key, english.key, other.key), displayed(moved))
        assertEquals(catalog, catalog.moveChannel(english.key, moveUp = true))
    }

    @Test
    fun onlyExactApprovedStreamBecomesFocusableCardAndOpensSameSpec() {
        val catalog = IptvCatalog(listOf(channel("channel", "Family", true)))
        val cards = approvedChannelCards(catalog)
        assertEquals(listOf(approved), cards.map { it.spec })
        var opened: LiveStreamSpec? = null
        val view = ChildLibraryView(
            org.robolectric.RuntimeEnvironment.getApplication(),
            open = {},
            openChannel = { opened = it },
            loadCover = { _, complete -> complete(null) },
        )
        view.render(emptyList())
        view.renderChannels(cards)
        val grid = view.findViewWithTag<GridLayout>("iptvChannels")

        assertEquals(1, grid.childCount)
        val tile = grid.getChildAt(0)
        assertTrue(tile.isFocusable)
        tile.performClick()
        assertEquals(approved, opened)

        view.renderChannels(emptyList())
        assertEquals(0, grid.childCount)
        assertTrue(view.findViewWithTag<android.widget.TextView>("iptvEmptyMessage").text.contains("нет разрешённых"))
    }

    private fun channel(id: String, name: String, includeApproval: Boolean) = IptvChannel(
        id = id, feedId = "SD", name = name, language = "eng", origin = ChannelOrigin.OFFICIAL,
        streams = listOf(
            IptvStream(approved.streamId, approved.url, approved = includeApproval),
            IptvStream("other", "https://cdn.example/other.m3u8", approved = false),
        ),
    )
}
