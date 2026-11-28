package dev.siyovush.parentcast.tv.iptv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

class Stage5NetworkIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun realEpgSourceIsCheckedWithoutRiskingCatalogCacheOrPlayback() {
        Assume.assumeTrue(
            "Opt-in real EPG source check; unavailable source must remain non-blocking",
            System.getenv("PARENTCAST_IPTV_NETWORK_TEST") == "1",
        )
        val started = System.currentTimeMillis()
        val selected = IptvSeedCatalog.catalog().channels.map { it.key }.toSet()
        val selectedKey = selected.first()
        val store = AtomicIptvEpgStore(File(temporary.root, "epg.json"))
        store.write(EpgCache(started, listOf(EpgProgramme(selectedKey, "Preserved", started - 1000, started + 100_000))))
        val fetcher = IptvEpgFetcher()
        val manager = IptvEpgManager(store, fetcher::fetch)
        val refresh = manager.refresh(selected)
        val status = manager.statusJson()
        val stats = manager.lastFetchStats
        val cached = store.read()
        val cachePreserved = refresh == EpgRefreshStatus.ERROR &&
            cached?.programmes?.singleOrNull()?.title == "Preserved" &&
            manager.channelJson(selectedKey).getJSONObject("current").getString("title") == "Preserved"
        if (refresh == EpgRefreshStatus.SUCCESS) {
            assertNotNull(stats)
            requireNotNull(stats)
            assertTrue(stats.compressedBytes > 0)
            assertEquals(64, stats.compressedSha256.length)
            assertTrue(stats.decompressedBytes > 0)
            assertEquals(64, stats.decompressedSha256.length)
            assertTrue(stats.channels > 0)
            assertTrue(stats.programmes > 0)
            assertNotNull(stats.minStartMs)
            assertNotNull(stats.maxStopMs)
            assertTrue(stats.minStartMs!! < stats.maxStopMs!!)
            assertTrue(cached!!.programmes.size <= 2_000)
            assertTrue(cached.programmes.all { it.channelKey in selected })
        } else {
            assertEquals(EpgRefreshStatus.ERROR, refresh)
            assertTrue(cachePreserved)
        }

        val report = JSONObject()
            .put("status", "PASS")
            .put("sourceStatus", if (refresh == EpgRefreshStatus.SUCCESS) "AVAILABLE" else "UNAVAILABLE")
            .put("refreshStatus", refresh.name)
            .put("error", status.opt("error"))
            .put("url", status.getString("source"))
            .put("startedAtMs", started)
            .put("startedUtc", Instant.ofEpochMilli(started).toString())
            .put("elapsedMs", System.currentTimeMillis() - started)
            .put("cachePreservedOnFailure", cachePreserved)
            .put("selectedCatalogKeys", JSONArray(selected.sorted()))
            .put("cachedProgrammes", cached?.programmes?.size ?: 0)
            .put("channelsWithCurrent", selected.count { !manager.channelJson(it).isNull("current") })
            .put("playback", "NOT_RUN")
            .put("device", "NOT_RUN")
        if (stats != null) {
            report.put("documents", JSONObject()
                .put("compressedBytes", stats.compressedBytes)
                .put("compressedSha256", stats.compressedSha256)
                .put("decompressedBytes", stats.decompressedBytes)
                .put("decompressedSha256", stats.decompressedSha256)
                .put("channels", stats.channels)
                .put("programmes", stats.programmes)
                .put("matchedChannels", stats.matchedChannels)
                .put("matchedProgrammes", stats.matchedProgrammes)
                .put("invalidProgrammes", stats.invalidProgrammes)
                .put("minStartMs", stats.minStartMs ?: JSONObject.NULL)
                .put("maxStopMs", stats.maxStopMs ?: JSONObject.NULL)
                .put("minStartUtc", stats.minStartMs?.let { Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)
                .put("maxStopUtc", stats.maxStopMs?.let { Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)
                .put("coversFetchTime", stats.minStartMs != null && stats.maxStopMs != null &&
                    stats.minStartMs <= started && started < stats.maxStopMs))
        } else {
            report.put("documents", JSONObject.NULL)
        }
        val output = requireNotNull(System.getenv("PARENTCAST_IPTV_EPG_REPORT")) {
            "Unique stage5 EPG report path is required"
        }
        File(output).also { it.parentFile?.mkdirs() }.writeText(report.toString(2) + "\n")
    }
}
