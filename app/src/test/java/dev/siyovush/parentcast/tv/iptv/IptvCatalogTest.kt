package dev.siyovush.parentcast.tv.iptv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IptvCatalogTest {
    private val stream = IptvStream(id = "s1", url = "https://cdn.example.com/live/main.m3u8")
    private val channel = IptvChannel(
        id = "Example.ru",
        feedId = "SD",
        name = "Example",
        language = "ru",
        origin = ChannelOrigin.IPTV_ORG,
        streams = listOf(stream),
    )

    @Test
    fun newCatalogHasNoChildVisibleChannels() {
        val catalog = IptvCatalog(listOf(channel))

        assertTrue(catalog.childVisibleChannels.isEmpty())
        assertFalse(stream.approved)
        assertEquals(StreamAvailability.UNCHECKED, stream.availability)
    }

    @Test
    fun approvingOneStreamMakesOnlyThatChannelChildVisible() {
        val other = channel.copy(id = "Other.ru", streams = listOf(stream))
        val catalog = IptvCatalog(listOf(channel, other))
            .approveStream(channel.key, stream.id, stream.url)

        assertEquals(listOf(channel.key), catalog.childVisibleChannels.map { it.key })
        assertEquals(listOf(stream.id), catalog.channel(channel.key)!!.approvedStreams.map { it.id })
        assertTrue(catalog.channel(other.key)!!.streams.none { it.approved })
    }

    @Test
    fun revokeStreamHidesChannelAgain() {
        val catalog = IptvCatalog(listOf(channel))
            .approveStream(channel.key, stream.id, stream.url)
            .revokeStream(channel.key, stream.id, stream.url)

        assertTrue(catalog.childVisibleChannels.isEmpty())
    }

    @Test
    fun approvalWithStaleUrlIsRejected() {
        val catalog = IptvCatalog(listOf(channel))

        val result = catalog.approveStream(channel.key, stream.id, "https://cdn.example.com/live/old.m3u8")

        assertEquals(catalog, result)
        assertTrue(result.childVisibleChannels.isEmpty())
    }

    @Test
    fun approvalAfterUrlUpdateDoesNotApproveTheReplacement() {
        val previewed = IptvCatalog(listOf(channel))
        val relocated = stream.copy(url = "https://other.example.net/live/main.m3u8")
        val updated = previewed.mergeUpdated(listOf(channel.copy(streams = listOf(relocated))))

        val result = updated.approveStream(channel.key, stream.id, stream.url)

        assertEquals(updated, result)
        assertTrue(result.channels.flatMap { it.streams }.none { it.approved })
        assertTrue(result.childVisibleChannels.isEmpty())

        val approvedReplacement = result.approveStream(channel.key, relocated.id, relocated.url)
        assertEquals(listOf(relocated.url), approvedReplacement.channel(channel.key)!!.approvedStreams.map { it.url })
    }

    @Test
    fun parentEditsArePreserved() {
        val catalog = IptvCatalog(listOf(channel))
            .updateNotes(channel.key, "Православный семейный канал")
            .updateLanguage(channel.key, "ru")
            .setFavorite(channel.key, true)

        val edited = catalog.channel(channel.key)!!
        assertEquals("Православный семейный канал", edited.notes)
        assertTrue(edited.favorite)
    }

    @Test
    fun moveChannelReordersOnlyWithinBounds() {
        val second = channel.copy(id = "Second.ru")
        val third = channel.copy(id = "Third.ru")
        val catalog = IptvCatalog(listOf(channel, second, third))

        val moved = catalog.moveChannel(third.key, moveUp = true)
        assertEquals(listOf(channel.key, third.key, second.key), moved.channels.map { it.key })

        val top = moved.moveChannel(channel.key, moveUp = true)
        assertEquals(moved.channels, top.channels)
    }

    @Test
    fun updateKeepsApprovalWhileStreamIdAndUrlMatch() {
        val checked = stream.copy(
            approved = true,
            check = StreamCheck(StreamAvailability.AVAILABLE, 1_000L, "HTTP 200, #EXTM3U"),
        )
        val catalog = IptvCatalog(listOf(channel.copy(streams = listOf(checked))))
        val update = listOf(channel.copy(name = "Renamed", streams = listOf(stream.copy(label = "primary"))))

        val merged = catalog.mergeUpdated(update).channel(channel.key)!!

        assertEquals("Renamed", merged.name)
        assertTrue(merged.streams.single().approved)
        assertEquals(StreamAvailability.AVAILABLE, merged.streams.single().availability)
        assertEquals("primary", merged.streams.single().label)
    }

    @Test
    fun changedStreamUrlDoesNotInheritApprovalOrCheck() {
        val checked = stream.copy(
            approved = true,
            check = StreamCheck(StreamAvailability.AVAILABLE, 1_000L, "HTTP 200"),
        )
        val catalog = IptvCatalog(listOf(channel.copy(streams = listOf(checked))))
        val relocated = stream.copy(url = "https://other.example.net/live/main.m3u8")

        val merged = catalog.mergeUpdated(listOf(channel.copy(streams = listOf(relocated))))
        val streams = merged.channel(channel.key)!!.streams

        val replacement = streams.single { it.url == relocated.url }
        assertFalse(replacement.approved)
        assertNull(replacement.check)
        assertEquals(StreamAvailability.UNCHECKED, replacement.availability)

        val retained = streams.single { it.url == checked.url }
        assertTrue(retained.approved)
        assertEquals(StreamAvailability.AVAILABLE, retained.availability)
    }

    @Test
    fun approvedStreamSurvivesTemporaryDisappearanceAndReturn() {
        val approved = stream.copy(approved = true)
        val catalog = IptvCatalog(listOf(channel.copy(streams = listOf(approved))))

        val withoutStream = catalog.mergeUpdated(listOf(channel.copy(streams = emptyList())))
        val retained = withoutStream.channel(channel.key)!!.streams.single()
        assertTrue(retained.approved)
        assertEquals(listOf(channel.key), withoutStream.childVisibleChannels.map { it.key })

        val returned = withoutStream.mergeUpdated(listOf(channel.copy(streams = listOf(stream))))
        val restored = returned.channel(channel.key)!!.streams.single()
        assertTrue(restored.approved)
        assertEquals(stream.url, restored.url)
    }

    @Test
    fun unapprovedStreamIsDroppedWhenMissingFromUpdate() {
        val catalog = IptvCatalog(listOf(channel))

        val merged = catalog.mergeUpdated(listOf(channel.copy(streams = emptyList())))

        assertTrue(merged.channel(channel.key)!!.streams.isEmpty())
    }

    @Test
    fun sameIdWithDifferentUrlsCoexistsWithoutSharingApproval() {
        val approved = stream.copy(approved = true)
        val catalog = IptvCatalog(listOf(channel.copy(streams = listOf(approved))))
        val relocated = stream.copy(url = "https://other.example.net/live/main.m3u8")

        val merged = catalog.mergeUpdated(listOf(channel.copy(streams = listOf(relocated))))
        val mergedChannel = merged.channel(channel.key)!!

        assertEquals(2, mergedChannel.streams.size)
        assertEquals(setOf(stream.url, relocated.url), mergedChannel.streams.map { it.url }.toSet())
        assertEquals(listOf(stream.url), mergedChannel.approvedStreams.map { it.url })

        val afterRevoke = merged.revokeStream(channel.key, stream.id, stream.url)
        assertTrue(afterRevoke.childVisibleChannels.isEmpty())
    }

    @Test
    fun revokeStreamAffectsOnlyTheExactUrl() {
        val approvedA = stream.copy(approved = true)
        val relocated = stream.copy(url = "https://other.example.net/live/main.m3u8")
        val catalog = IptvCatalog(listOf(channel.copy(streams = listOf(approvedA))))
            .mergeUpdated(listOf(channel.copy(streams = listOf(relocated))))
            .approveStream(channel.key, relocated.id, relocated.url)

        assertEquals(2, catalog.channel(channel.key)!!.approvedStreams.size)

        val afterRevoke = catalog.revokeStream(channel.key, stream.id, stream.url)
        val remaining = afterRevoke.channel(channel.key)!!
        assertEquals(listOf(relocated.url), remaining.approvedStreams.map { it.url })
        assertFalse(remaining.streams.single { it.url == stream.url }.approved)
        assertEquals(listOf(channel.key), afterRevoke.childVisibleChannels.map { it.key })

        val unchanged = afterRevoke.revokeStream(
            channel.key, stream.id, "https://cdn.example.com/live/unknown.m3u8",
        )
        assertEquals(afterRevoke, unchanged)
    }

    @Test
    fun changedFeedIsANewChannelWithoutApproval() {
        val approved = stream.copy(approved = true)
        val catalog = IptvCatalog(listOf(channel.copy(streams = listOf(approved))))
        val hdFeed = channel.copy(feedId = "HD", streams = listOf(approved))

        val merged = catalog.mergeUpdated(listOf(hdFeed))

        val oldChannel = merged.channel(channel.key)!!
        val newChannel = merged.channel(hdFeed.key)!!
        assertTrue(oldChannel.streams.single().approved)
        assertFalse(newChannel.streams.single().approved)
        assertEquals(listOf(channel.key), merged.childVisibleChannels.map { it.key })
    }

    @Test
    fun incomingApprovedFlagsAreNeverTrusted() {
        val catalog = IptvCatalog.Empty
        val hostile = channel.copy(streams = listOf(stream.copy(approved = true)))

        val merged = catalog.mergeUpdated(listOf(hostile))

        assertTrue(merged.childVisibleChannels.isEmpty())
        assertFalse(merged.channels.single().streams.single().approved)
    }

    @Test
    fun updateKeepsParentChoicesAndMissingChannels() {
        val catalog = IptvCatalog(listOf(channel))
            .updateNotes(channel.key, "Заметка")
            .setFavorite(channel.key, true)
            .updateLanguage(channel.key, "ar")
        val removed = channel.copy(id = "Removed.ru")

        val withRemoved = IptvCatalog(catalog.channels + removed)
        val merged = withRemoved.mergeUpdated(listOf(channel.copy(name = "New name")))

        val kept = merged.channel(channel.key)!!
        assertEquals("Заметка", kept.notes)
        assertTrue(kept.favorite)
        assertEquals("ar", kept.language)
        assertEquals("New name", kept.name)
        assertEquals(removed, merged.channel(removed.key))
    }

    @Test
    fun newChannelsAreAppendedUncheckedAndUnapproved() {
        val catalog = IptvCatalog(listOf(channel))
        val incoming = channel.copy(
            id = "New.uk",
            streams = listOf(
                stream.copy(
                    approved = true,
                    check = StreamCheck(StreamAvailability.AVAILABLE, 5L, "external claim"),
                ),
            ),
        )

        val merged = catalog.mergeUpdated(listOf(channel, incoming))
        val added = merged.channel(incoming.key)!!

        assertEquals(listOf(channel.key, incoming.key), merged.channels.map { it.key })
        assertFalse(added.streams.single().approved)
        assertNull(added.streams.single().check)
    }

    @Test
    fun repeatedMergeOfSameUpdateIsIdempotent() {
        val approved = stream.copy(approved = true)
        val catalog = IptvCatalog(listOf(channel.copy(streams = listOf(approved))))
        val update = listOf(
            channel.copy(streams = listOf(stream.copy(url = "https://other.example.net/live/main.m3u8"))),
        )

        val once = catalog.mergeUpdated(update)
        val twice = once.mergeUpdated(update)

        assertEquals(once, twice)
        assertEquals(listOf(stream.url), twice.channel(channel.key)!!.approvedStreams.map { it.url })
    }

    @Test(expected = IllegalArgumentException::class)
    fun channelStreamLimitIsEnforced() {
        val many = (1..21).map { stream.copy(id = "s$it", url = "https://cdn.example.com/live/$it.m3u8") }
        channel.copy(streams = many)
    }

    @Test
    fun mergeBeyondStreamLimitIsRejectedInsteadOfTruncating() {
        val retained = (1..10).map {
            stream.copy(id = "old$it", url = "https://cdn.example.com/old/$it.m3u8", approved = true)
        }
        val incoming = (1..11).map {
            stream.copy(id = "new$it", url = "https://cdn.example.com/new/$it.m3u8")
        }
        val catalog = IptvCatalog(listOf(channel.copy(streams = retained)))

        assertThrows(IllegalArgumentException::class.java) {
            catalog.mergeUpdated(listOf(channel.copy(streams = incoming)))
        }
        assertEquals(10, catalog.channel(channel.key)!!.streams.size)
        assertEquals(10, catalog.channel(channel.key)!!.approvedStreams.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicateChannelKeysAreRejected() {
        IptvCatalog(listOf(channel, channel.copy(name = "Duplicate")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicateStreamIdAndUrlPairsAreRejected() {
        channel.copy(streams = listOf(stream, stream.copy(label = "other")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun availabilityClaimRequiresEvidence() {
        StreamCheck(StreamAvailability.AVAILABLE, 1_000L, " ")
    }

    @Test(expected = IllegalArgumentException::class)
    fun uncheckedCannotBeARecordedCheck() {
        StreamCheck(StreamAvailability.UNCHECKED, 1_000L, "not checked")
    }
}
