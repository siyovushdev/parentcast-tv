package dev.siyovush.parentcast.tv.iptv

import dev.siyovush.parentcast.tv.web.M3U_PREVIEW_BODY_LIMIT
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Stage4ReviewV2RegressionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val oldUrl = "https://cdn.example/old.m3u8"
    private val newUrl = "https://cdn.example/new.m3u8"

    @Test fun initiallyAbsentChannelMustParticipateInPreviewConflictDetection() {
        val file = temporary.newFile()
        val store = AtomicIptvCatalogStore(file)
        store.write(IptvCatalog.Empty)
        val runtime = IptvRuntime(file, store)
        val previews = IptvImportPreviewStore()
        val old = previews.put(IptvImportKind.IPTV_ORG, runtime.catalog,
            IptvImportBatch(IptvCatalog(listOf(channel("a", "Old", oldUrl)))))
        val newer = previews.put(IptvImportKind.IPTV_ORG, runtime.catalog,
            IptvImportBatch(IptvCatalog(listOf(channel("a", "New", newUrl)))))
        assertEquals(IptvWriteResult.APPLIED, runtime.mergeImported(newer.catalog, newer.base))
        assertEquals(IptvWriteResult.CONFLICT, runtime.mergeImported(old.catalog, old.base))
        assertEquals(newUrl, runtime.catalog.channels.single().streams.single().url)
    }

    @Test fun reloadAfterFailedExplicitRevokeMustNotRestoreTheOldApproval() {
        val file = temporary.newFile()
        val atomic = AtomicIptvCatalogStore(file)
        atomic.write(IptvCatalog(listOf(channel("a", "A", oldUrl, approved = true))))
        val store = object : IptvCatalogStore {
            var failWrites = false
            override fun read() = atomic.read()
            override fun write(catalog: IptvCatalog) {
                if (failWrites) throw IOException("synthetic write failure")
                atomic.write(catalog)
            }
        }
        val runtime = IptvRuntime(file, store)
        val spec = LiveStreamSpec("a@SD", "one", oldUrl)
        store.failWrites = true
        assertEquals(IptvWriteResult.STORAGE_ERROR, runtime.revoke(spec))
        assertFalse(runtime.isApproved(spec))
        store.failWrites = false
        runtime.reload()
        assertFalse("Recovery must not undo a pending explicit revoke", runtime.isApproved(spec))
    }

    @Test fun approvalReadMustNotWaitForAnImportStorageWrite() {
        val enteredWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val approvalStarted = CountDownLatch(1)
        val approvalFinished = CountDownLatch(1)
        val store = object : IptvCatalogStore {
            private var value = IptvCatalog(listOf(channel("a", "A", oldUrl, approved = true)))
            override fun read() = value
            override fun write(catalog: IptvCatalog) {
                enteredWrite.countDown()
                check(releaseWrite.await(5, TimeUnit.SECONDS))
                value = catalog
            }
        }
        val runtime = IptvRuntime(temporary.newFile(), store)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val writing = workers.submit<IptvWriteResult> {
                runtime.mergeImported(IptvCatalog(listOf(channel("b", "B", newUrl))))
            }
            assertTrue(enteredWrite.await(2, TimeUnit.SECONDS))
            val reading = workers.submit<Boolean> {
                approvalStarted.countDown()
                runtime.isApproved(LiveStreamSpec("a@SD", "one", oldUrl)).also {
                    approvalFinished.countDown()
                }
            }
            assertTrue(approvalStarted.await(2, TimeUnit.SECONDS))
            val finishedBeforeRelease = approvalFinished.await(1, TimeUnit.SECONDS)
            releaseWrite.countDown()
            assertEquals(IptvWriteResult.APPLIED, writing.get(2, TimeUnit.SECONDS))
            assertTrue(reading.get(2, TimeUnit.SECONDS))
            assertTrue("Approval gate blocked behind storage", finishedBeforeRelease)
        } finally {
            releaseWrite.countDown()
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun oversizedStringMustBeRejectedBeforeTheWholeTokenIsConsumed() {
        val bytes = ("[{\"id\":\"" + "a".repeat(1024 * 1024) + "\"}]").toByteArray()
        val input = object : FilterInputStream(ByteArrayInputStream(bytes)) {
            var count = 0
            override fun read(): Int = super.read().also { if (it >= 0) count++ }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, length).also { if (it > 0) count += it }
        }
        val error = assertThrows(IptvImportException::class.java) {
            IptvOrgJson.readArray(input) { fail("Oversized record must not be emitted") }
        }
        assertEquals("FIELD_TOO_LONG", error.code)
        assertTrue("Limit must stop consumption early; consumed=${input.count}", input.count <= 65536)
    }

    @Test fun acceptedM3uWithEscapedNamesMustFitTheHttpEnvelope() {
        val text = buildString {
            append("#EXTM3U\n")
            repeat(900) { index ->
                append("#EXTINF:-1 tvg-id=\"c$index\",").append("\"".repeat(200)).append('\n')
                append("https://cdn.example/$index.m3u8\n")
            }
        }
        assertTrue(text.toByteArray().size <= M3uCatalogAdapter.MAX_M3U_BYTES)
        val parsed = M3uCatalogAdapter(IptvImportTransport()).parse(text)
        assertEquals(200, parsed.catalog.channels.size)
        val bytes = JSONObject().put("text", text).put("idempotencyKey", "review-escaped-body")
            .toString().toByteArray()
        assertTrue("Valid raw M3U exceeds wrapper budget: ${bytes.size}", bytes.size <= M3U_PREVIEW_BODY_LIMIT)
    }

    @Test fun oversizedNameAndNumberAreRejectedBeforeWholeTokens() {
        val documents = listOf(
            "[{\"" + "n".repeat(1024 * 1024) + "\":1}]",
            "[{\"n\":" + "1".repeat(1024 * 1024) + "}]",
        )
        documents.forEach { document ->
            val input = object : FilterInputStream(ByteArrayInputStream(document.toByteArray())) {
                var count = 0
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    super.read(buffer, offset, length).also { if (it > 0) count += it }
            }
            val error = assertThrows(IptvImportException::class.java) {
                IptvOrgJson.readArray(input) { fail("Oversized record must not be emitted") }
            }
            assertEquals("FIELD_TOO_LONG", error.code)
            assertTrue("Token was consumed too far: ${input.count}", input.count <= 65536)
        }
    }

    private fun channel(id: String, name: String, url: String, approved: Boolean = false) =
        IptvChannel(id = id, feedId = "SD", name = name, language = "eng", origin = ChannelOrigin.IPTV_ORG,
            streams = listOf(IptvStream("one", url, approved = approved)))
}
