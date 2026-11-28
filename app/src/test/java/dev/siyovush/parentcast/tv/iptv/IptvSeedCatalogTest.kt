package dev.siyovush.parentcast.tv.iptv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IptvSeedCatalogTest {
    @Test
    fun seedContainsRussianEnglishAndArabicCandidates() {
        val languages = IptvSeedCatalog.catalog().channels.map { it.language }.toSet()

        assertTrue(languages.containsAll(setOf("ru", "en", "ar")))
    }

    @Test
    fun seedApprovesNothingForTheChild() {
        val catalog = IptvSeedCatalog.catalog()

        assertTrue(catalog.childVisibleChannels.isEmpty())
        assertTrue(catalog.channels.flatMap { it.streams }.none { it.approved })
    }

    @Test
    fun seedUsesOnlyHttpsHlsStreams() {
        val streams = IptvSeedCatalog.catalog().channels.flatMap { it.streams }

        assertTrue(streams.isNotEmpty())
        streams.forEach { stream ->
            assertTrue(stream.url.startsWith("https://"))
            assertEquals(StreamFormat.HLS, stream.format)
        }
    }

    @Test
    fun seedStreamsAreUncheckedWithoutBakedHealthClaims() {
        val streams = IptvSeedCatalog.catalog().channels.flatMap { it.streams }

        assertTrue(streams.isNotEmpty())
        streams.forEach { stream ->
            assertEquals(StreamAvailability.UNCHECKED, stream.availability)
            assertNull(stream.check)
        }
    }

    @Test
    fun advertisingFlagsAreExplicitAndDiverse() {
        val channels = IptvSeedCatalog.catalog().channels

        assertTrue(channels.any { it.advertising == Advertising.ADS_PRESENT })
        assertTrue(channels.any { it.advertising == Advertising.AD_FREE_CLAIMED })
        assertTrue(channels.all { it.advertising != Advertising.UNKNOWN || it.description.isNotEmpty() })
    }

    @Test
    fun seedSurvivesStoreRoundTripWithoutApprovingAnything() {
        val catalog = IptvSeedCatalog.catalog()
        val restored = IptvCatalogCodec.decode(IptvCatalogCodec.encode(catalog))

        assertEquals(catalog, restored)
        assertTrue(restored.childVisibleChannels.isEmpty())
        assertFalse(restored.channels.any { it.favorite || it.notes.isNotEmpty() })
    }
}
