package cn.walkpaint

import android.app.Application
import android.os.Handler
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * 回放时钟的行为，按原来只能靠肉眼在手机上看的那几条：第一帧就有线、每帧长一点、到头停下、
 * 暂停后不再推进、任何离开当天的路径都会把线清掉。时钟被抽成 [ReplayController] 之后这些
 * 都能在主机上跑，不再需要一台手机。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReplayControllerTest {

    private val base = 1_767_225_600_000L // 固定的一天正午，避免跨零点造成日界抖动
    private var selectedDay: String? = null
    private var snapshot = TrackState()
    private val toasts = mutableListOf<String>()
    private var paused = 0
    private var mapLayers = 0
    private lateinit var handler: Handler
    private lateinit var controller: ReplayController

    @Before fun attachControllerToAHostThatOnlyCounts() {
        handler = Handler(Looper.getMainLooper())
        controller = ReplayController(object : ReplayController.Host {
            override val selectedDay get() = this@ReplayControllerTest.selectedDay
            override val snapshot get() = this@ReplayControllerTest.snapshot
            override val handler get() = this@ReplayControllerTest.handler
            override fun toast(text: String) { toasts += text }
            override fun pauseFollowing() { paused++ }
            override fun updateMapLayers() { mapLayers++ }
        })
    }

    private fun frame(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun day(vararg times: Long) {
        val tracks = listOf(Track("trip", times.first(), demo = false,
            points = times.map { TrackPoint(31.0, 121.0, it, 5f) }))
        snapshot = TrackState(tracks)
        selectedDay = DailyFootprints.key(times.first())
    }

    private fun drawnPoints() = controller.paths.sumOf { it.size }

    @Test fun aDayWithoutTracksSaysSoAndDoesNotStartTheClock() {
        snapshot = TrackState()
        selectedDay = DailyFootprints.key(base)
        controller.start()
        assertFalse(controller.active)
        assertEquals(listOf("这一天还没有可以回放的轨迹"), toasts)
        assertEquals(0, paused)
    }

    @Test fun noSelectedDayMeansNoPlayback() {
        selectedDay = null
        controller.start()
        assertFalse(controller.active)
        assertTrue(toasts.isEmpty())
    }

    @Test fun theLineIsThereFromTheFirstFrameAndFollowingStops() {
        day(base, base + 60_000, base + 120_000, base + 180_000)
        controller.start()
        assertTrue(controller.active)
        assertTrue(controller.playing)
        assertEquals(0f, controller.progress, 0f)
        // A single point cannot be drawn, so playback opens with two of them.
        assertEquals(2, drawnPoints())
        assertEquals(1, paused)
    }

    @Test fun everyFrameLengthensTheLineAndTheLastOneStopsTheClock() {
        day(base, base + 60_000, base + 120_000, base + 180_000)
        controller.start()
        val first = controller.progress
        frame(40)
        assertTrue(controller.progress > first)
        frame(10_000)
        assertEquals(1f, controller.progress, 0f)
        assertFalse(controller.playing)
        assertEquals(4, drawnPoints())
        assertTrue(controller.active) // 播完停在结尾，不自动退出当天
    }

    @Test fun pausingStopsTheClockAndResumingRestartsIt() {
        day(base, base + 60_000, base + 120_000, base + 180_000)
        controller.start()
        frame(200)
        controller.toggle()
        assertFalse(controller.playing)
        val frozen = controller.progress
        frame(2_000)
        assertEquals(frozen, controller.progress, 0f)
        controller.toggle()
        assertTrue(controller.playing)
        frame(200)
        assertTrue(controller.progress > frozen)
    }

    @Test fun replayingFromTheEndStartsOverInsteadOfShowingNothing() {
        day(base, base + 60_000, base + 120_000)
        controller.start()
        frame(10_000)
        assertEquals(1f, controller.progress, 0f)
        controller.toggle()
        assertTrue(controller.progress < 0.1f)
        assertEquals(2, drawnPoints())
        assertTrue(controller.playing)
    }

    @Test fun stoppingClearsTheLineAndAsksForOneRedraw() {
        day(base, base + 60_000, base + 120_000)
        controller.start()
        val before = mapLayers
        controller.stop()
        assertFalse(controller.active)
        assertFalse(controller.playing)
        assertEquals(0f, controller.progress, 0f)
        assertTrue(controller.paths.isEmpty())
        assertEquals(before + 1, mapLayers)
    }

    @Test fun stoppingWhenNothingWasPlayingDoesNotRepaint() {
        val before = mapLayers
        controller.stop()
        assertEquals(before, mapLayers)
    }

    @Test fun theClockStopsAdvancingAfterAStop() {
        day(base, base + 60_000, base + 120_000, base + 180_000)
        controller.start()
        frame(40)
        controller.stop()
        val cleared = controller.progress
        frame(5_000)
        assertEquals(cleared, controller.progress, 0f)
        assertTrue(controller.paths.isEmpty())
    }
}
