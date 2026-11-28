package dev.siyovush.parentcast.tv.iptv

import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AtomicIptvCatalogStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val catalog = IptvCatalog(
        listOf(
            IptvChannel(
                id = "PBSKids.us",
                feedId = "SD",
                name = "PBS Kids",
                language = "en",
                origin = ChannelOrigin.IPTV_ORG,
                streams = listOf(
                    IptvStream("s1", "https://livestream.pbskids.org/out/v1/x/est.m3u8", approved = true),
                ),
            ),
        ),
    )

    @Test
    fun writeAndReadRestoreCatalog() {
        val file = temporaryFolder.newFile("iptv-catalog.json")
        val store = AtomicIptvCatalogStore(file)

        store.write(catalog)

        assertEquals(catalog, store.read())
        assertEquals(
            listOf("iptv-catalog.json"),
            temporaryFolder.root.listFiles().orEmpty().map { it.name },
        )
    }

    @Test
    fun missingFileRestoresEmptyCatalogWithNoApprovals() {
        val file = File(temporaryFolder.root, "missing.json")

        assertEquals(IptvCatalog.Empty, AtomicIptvCatalogStore(file).read())
    }

    @Test
    fun corruptSnapshotIsNotAcceptedOrOverwritten() {
        val file = temporaryFolder.newFile("iptv-catalog.json")
        file.writeText("not-json")
        val store = AtomicIptvCatalogStore(file)

        assertThrows(JSONException::class.java) { store.read() }
        assertEquals("not-json", file.readText())
    }

    @Test
    fun wrongTypedStreamsAreRejectedWithoutTouchingFile() {
        val file = temporaryFolder.newFile("iptv-catalog.json")
        val serialized = """{"version":1,"channels":[{"id":"Example.ru","name":"Example","streams":{}}]}"""
        file.writeText(serialized)
        val store = AtomicIptvCatalogStore(file)

        assertThrows(JSONException::class.java) { store.read() }
        assertEquals(serialized, file.readText())
    }

    @Test
    fun failedWriteKeepsPreviousFile() {
        val directory = temporaryFolder.newFolder("catalog-dir")
        val file = File(directory, "iptv-catalog.json")
        val store = AtomicIptvCatalogStore(file)
        store.write(catalog)
        val before = file.readText()

        assertTrue(directory.setWritable(false))
        try {
            assertThrows(java.io.IOException::class.java) {
                store.write(catalog.revokeStream("PBSKids.us@SD", "s1", "https://livestream.pbskids.org/out/v1/x/est.m3u8"))
            }
            assertEquals(before, file.readText())
            assertEquals(listOf("iptv-catalog.json"), directory.listFiles().orEmpty().map { it.name })
        } finally {
            directory.setWritable(true)
        }
    }

    @Test
    fun rewriteReplacesPreviousCatalogAtomically() {
        val file = temporaryFolder.newFile("iptv-catalog.json")
        val store = AtomicIptvCatalogStore(file)
        store.write(catalog)

        val updated = catalog.revokeStream("PBSKids.us@SD", "s1", "https://livestream.pbskids.org/out/v1/x/est.m3u8")
        store.write(updated)

        assertEquals(updated, store.read())
        assertEquals(
            listOf("iptv-catalog.json"),
            temporaryFolder.root.listFiles().orEmpty().map { it.name },
        )
    }
}
