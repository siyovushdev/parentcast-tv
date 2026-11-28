package dev.siyovush.parentcast.tv.iptv

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class IptvBackupTest {
    @get:Rule val temporary = TemporaryFolder()
    private val a = LiveStreamSpec("a@SD", "one", "https://cdn.example/a.m3u8")
    private val b = LiveStreamSpec("a@SD", "two", "https://cdn.example/b.m3u8")
    private val c = LiveStreamSpec("a@SD", "three", "https://cdn.example/c.m3u8")

    @Test fun approvedStreamsHaveNoFallbackRoleUntilExplicitAssignmentAndOrderPersists() {
        val file = temporary.newFile("catalog.json")
        AtomicIptvCatalogStore(file).write(catalog())
        val runtime = IptvRuntime(file)
        assertTrue(runtime.approvedBackups(a.channelKey).isEmpty())
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(b, 1))
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(a, 1))
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(c, 2))
        assertEquals(listOf(a, c, b), runtime.approvedBackups(a.channelKey))
        runtime.reload()
        assertEquals(listOf(a, c, b), runtime.approvedBackups(a.channelKey))
        assertEquals(2, JSONObject(IptvCatalogCodec.encode(runtime.catalog)).getInt("version"))

        val legacy = JSONObject(IptvCatalogCodec.encode(runtime.catalog)).apply {
            put("version", 1)
            getJSONArray("channels").getJSONObject(0).getJSONArray("streams").getJSONObject(0).remove("backupOrder")
        }.toString()
        assertNull(IptvCatalogCodec.decode(legacy).channels.single().streams.single { it.id == "one" }.backupOrder)
        val noRole = JSONObject(IptvCatalogCodec.encode(catalog())).apply {
            put("version", 1)
            getJSONArray("channels").getJSONObject(0).getJSONArray("streams").forEach { stream ->
                (stream as JSONObject).remove("backupOrder")
            }
        }.toString()
        assertTrue(IptvCatalogCodec.decode(noRole).channels.single().streams.all { it.backupOrder == null })
    }

    @Test fun revokeClearsRoleAndReapproveDoesNotRestoreIt() {
        val runtime = runtime()
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(b, 1))
        assertEquals(IptvWriteResult.APPLIED, runtime.revoke(b))
        assertFalse(runtime.isApproved(b))
        assertTrue(runtime.approvedBackups(a.channelKey).isEmpty())
        assertNull(runtime.catalog.channel(a.channelKey)!!.streams.single { it.id == "two" }.backupOrder)
        assertEquals(IptvWriteResult.APPLIED, runtime.approve(b))
        assertTrue(runtime.isApproved(b))
        assertTrue(runtime.approvedBackups(a.channelKey).isEmpty())
        assertEquals(IptvWriteResult.NOT_FOUND, runtime.setBackup(b.copy(url = "https://cdn.example/changed.m3u8"), 1))
    }

    @Test fun importPreservesRoleOnlyForExactIdAndUrlAndFailedRoleWriteIsNonDestructive() {
        val file = temporary.newFile("catalog.json")
        val atomic = AtomicIptvCatalogStore(file)
        atomic.write(catalog())
        val store = object : IptvCatalogStore {
            var failWrites = false
            override fun read() = atomic.read()
            override fun write(catalog: IptvCatalog) {
                if (failWrites) throw IOException("synthetic backup write failure")
                atomic.write(catalog)
            }
        }
        val runtime = IptvRuntime(file, store)
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(b, 1))
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(a, 2))
        val changed = catalog().channels.single().copy(streams = catalog().channels.single().streams.map { stream ->
            if (stream.id == "two") stream.copy(url = "https://cdn.example/new-b.m3u8", backupOrder = null) else stream
        })
        assertEquals(IptvWriteResult.APPLIED, runtime.mergeImported(IptvCatalog(listOf(changed))))
        assertEquals(listOf(b, a), runtime.approvedBackups(a.channelKey))
        val relocated = runtime.catalog.channel(a.channelKey)!!.streams.single {
            it.id == "two" && it.url == "https://cdn.example/new-b.m3u8"
        }
        assertFalse(relocated.approved)
        assertNull(relocated.backupOrder)

        store.failWrites = true
        val before = runtime.catalog
        assertEquals(IptvWriteResult.STORAGE_ERROR, runtime.setBackup(a, 1))
        assertEquals(before, runtime.catalog)
        assertTrue(runtime.isApproved(a))
        assertNull(runtime.loadError)
    }

    private fun runtime(): IptvRuntime {
        val file = temporary.newFile()
        AtomicIptvCatalogStore(file).write(catalog())
        return IptvRuntime(file)
    }

    private fun catalog() = IptvCatalog(listOf(IptvChannel(
        id = "a", feedId = "SD", name = "A", language = "eng", origin = ChannelOrigin.IPTV_ORG,
        streams = listOf(
            IptvStream("one", a.url, approved = true),
            IptvStream("two", b.url, approved = true),
            IptvStream("three", c.url, approved = true),
        ),
    )))
}
