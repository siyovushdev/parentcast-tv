package dev.siyovush.parentcast.tv.ui

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import dev.siyovush.parentcast.tv.R
import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec
import dev.siyovush.parentcast.tv.playback.CoordinatorSnapshot
import dev.siyovush.parentcast.tv.playback.LivePlaybackPlayer
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.playback.PlaybackPlayer
import dev.siyovush.parentcast.tv.queue.ChildScreen
import dev.siyovush.parentcast.tv.queue.PlaybackIntent
import dev.siyovush.parentcast.tv.queue.QueueItem
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.queue.QueueStore
import dev.siyovush.parentcast.tv.youtube.DisabledYouTubeSession
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo
import dev.siyovush.parentcast.tv.youtube.StreamSpec
import dev.siyovush.parentcast.tv.youtube.YouTubeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LiveDpadDispatchTest {
    private val spec = LiveStreamSpec("channel@SD", "approved", "https://cdn.example/live.m3u8")

    @Test
    fun pauseResumeGetsShortDpadCenterExactlyOnceAndKeepsFocusOnUpdates() {
        val f = Fixture()
        assertEquals(R.id.livePauseResume, f.focusId())
        f.activity.findViewById<View>(R.id.liveStop).requestFocus()
        f.renderActivity()
        assertEquals(R.id.liveStop, f.focusId())

        f.activity.findViewById<View>(R.id.livePauseResume).requestFocus()
        f.clickCenter()

        assertEquals(PlaybackIntent.PAUSE, f.coordinator.currentSnapshot().live?.intent)
        assertEquals(1, f.player.pauseCalls)
        f.close()
    }

    @Test
    fun stopGetsShortDpadCenterAndReturnsToChannelChooserWithoutAutoplay() {
        val f = Fixture()
        f.activity.findViewById<View>(R.id.liveStop).requestFocus()
        val stops = f.player.stopCalls

        f.clickCenter()
        f.renderActivity()

        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(PlaybackIntent.STOP, f.coordinator.currentSnapshot().queueState.intent)
        assertEquals(stops + 1, f.player.stopCalls)
        assertEquals(1, f.player.videoCalls.size)
        assertEquals(View.VISIBLE, f.activity.findViewById<View>(R.id.liveControls).let {
            f.activity.findViewById<View>(R.id.playerView).visibility
        }.let { f.childLibraryVisibility() })
        f.close()
    }

    @Test
    fun explicitReturnGetsShortDpadCenterAndRestoresPreviousVideoOnce() {
        val f = Fixture()
        f.activity.findViewById<View>(R.id.liveReturnVideo).requestFocus()

        f.clickCenter()

        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(PlaybackIntent.PLAY, f.coordinator.currentSnapshot().queueState.intent)
        assertEquals(2, f.player.videoCalls.size)
        assertEquals(42_000, f.player.videoCalls.last().positionMs)
        assertTrue(f.player.videoCalls.last().playWhenReady)
        assertEquals(1, f.player.liveCalls.size)
        f.close()
    }

    @Test
    fun longPressOpensParentGateWithoutInvokingFocusedButton() {
        val f = Fixture()
        f.activity.findViewById<View>(R.id.livePauseResume).requestFocus()

        f.longPressCenter()

        assertEquals(0, f.player.pauseCalls)
        assertEquals(PlaybackIntent.PLAY, f.coordinator.currentSnapshot().live?.intent)
        assertNotNull(f.parentDialog())
        f.close()
    }

    private inner class Fixture {
        val player = DpadPlayer()
        val coordinator = PlaybackCoordinator(
            DpadSource(), DpadStore(
                QueueState.Empty.add(QueueItem("q1", "video000001"))
                    .copy(childScreen = ChildScreen(true)).play(),
            ), player, CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
            liveApproval = { it == spec },
        )
        private val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()

        init {
            coordinator.start()
            player.position = 42_000
            check(coordinator.playLive(spec))
            val root = activity.layoutInflater.inflate(R.layout.activity_player, null) as android.widget.FrameLayout
            setField("playerRoot", root)
            activity.setContentView(root)
            val library = ChildLibraryView(activity, {}, {}, { _, complete -> complete(null) }).apply {
                visibility = View.GONE
            }
            root.addView(library, android.widget.FrameLayout.LayoutParams(-1, -1))
            setField("childLibrary", library)
            setField("liveControls", root.findViewById(R.id.liveControls))
            setField("liveTitle", root.findViewById(R.id.liveTitle))
            setField("livePauseResume", root.findViewById(R.id.livePauseResume))
            setField("playerStatus", root.findViewById(R.id.playerStatus))
            setField("debugStatus", android.widget.TextView(activity))
            setField("storageWarning", android.widget.TextView(activity))
            setField("currentItem", android.widget.TextView(activity))
            setField("diagnostics", android.widget.TextView(activity))
            setField("queueContainer", android.widget.LinearLayout(activity))
            setField("sessionStatus", android.widget.TextView(activity))
            setField("handler", android.os.Handler(Looper.getMainLooper()))
            setField("foreground", true)
            setField("ownerReady", true)
            setField("coordinator", coordinator)
            setField("youTubeSession", DisabledYouTubeSession)
            setField("serviceBound", false)
            setField("parentGate", dev.siyovush.parentcast.tv.parent.ParentAccessGate(
                dev.siyovush.parentcast.tv.web.SharedPinSettings(activity),
                dev.siyovush.parentcast.tv.parent.SharedParentAttemptStore(activity),
            ))
            setField("pairingManager", dev.siyovush.parentcast.tv.web.PairingManager(
                object : dev.siyovush.parentcast.tv.web.PinSettings {
                    private val record = dev.siyovush.parentcast.tv.web.PinSecurity.hashPin("739251")
                    override fun hasPin(): Boolean = true
                    override fun pinRecord(): String = record
                    override fun savePinRecord(record: String) = Unit
                },
                dev.siyovush.parentcast.tv.web.AtomicTokenStore(java.io.File.createTempFile("dpad", "tokens")),
            ))
            root.findViewById<android.widget.Button>(R.id.livePauseResume).setOnClickListener { coordinator.pauseResume() }
            root.findViewById<android.widget.Button>(R.id.liveStop).setOnClickListener { coordinator.stop() }
            root.findViewById<android.widget.Button>(R.id.liveReturnVideo).setOnClickListener { coordinator.stopLive() }
            renderActivity()
        }

        fun renderActivity() {
            val render = MainActivity::class.java.getDeclaredMethod("render", CoordinatorSnapshot::class.java)
            render.isAccessible = true
            render.invoke(activity, coordinator.currentSnapshot())
            idle()
        }

        fun clickCenter() {
            idle()
            activity.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0))
            activity.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
            idle()
        }

        fun longPressCenter() {
            idle()
            activity.dispatchKeyEvent(
                KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0, 0, 0, 0, KeyEvent.FLAG_LONG_PRESS),
            )
            activity.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
            idle()
        }

        private fun idle() = org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

        fun parentDialog(): Any? = MainActivity::class.java.getDeclaredField("parentDialog").let {
            it.isAccessible = true
            it.get(activity)
        }

        fun focusId(): Int? = MainActivity::class.java.getDeclaredField("playerRoot").let {
            it.isAccessible = true
            (it.get(activity) as View).findFocus()?.id
        }

        fun childLibraryVisibility(): Int = MainActivity::class.java.getDeclaredField("childLibrary").let {
            it.isAccessible = true
            (it.get(activity) as View).visibility
        }

        fun close() {
            controller.pause().stop().destroy()
            coordinator.close()
        }

        private fun setField(name: String, value: Any?) {
            MainActivity::class.java.getDeclaredField(name).let {
                it.isAccessible = true
                it.set(activity, value)
            }
        }
    }
}

private class DpadStore(var state: QueueState) : QueueStore {
    override fun read(): QueueState = state
    override fun write(state: QueueState) { this.state = state }
}

private class DpadSource : YouTubeSource {
    override suspend fun resolve(videoId: String) = ResolvedVideo(
        videoId, videoId, 300,
        StreamSpec("https://media.invalid/$videoId.mp4", "video/mp4", emptyMap()), null, "fixture",
    )
}

private data class DpadVideoCall(val positionMs: Long, val playWhenReady: Boolean)

private class DpadPlayer : PlaybackPlayer, LivePlaybackPlayer {
    val videoCalls = mutableListOf<DpadVideoCall>()
    val liveCalls = mutableListOf<LiveStreamSpec>()
    var position = 0L
    var pauseCalls = 0
    var stopCalls = 0
    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) {
        position = positionMs
        videoCalls += DpadVideoCall(positionMs, playWhenReady)
    }
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) {
        position = 0
        liveCalls += spec
    }
    override fun play() = Unit
    override fun pause() { pauseCalls++ }
    override fun stop() { stopCalls++; position = 0 }
    override fun currentPositionMs(): Long = position
    override fun release() = Unit
}
