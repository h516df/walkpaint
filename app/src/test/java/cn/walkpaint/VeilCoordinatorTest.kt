package cn.walkpaint

import android.app.Application
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.ArrayDeque
import java.util.concurrent.Executor

/**
 * 雾层刷新的时序原来只存在于 MainActivity，由模拟器和肉眼验证。协调器抽出后，这里用假绘制器、
 * 可推进的时钟和主线程队列固定住：节流、合并刷新、防重入重试、过期结果丢弃与数据提交规则。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VeilCoordinatorTest {
    private class QueueExecutor : Executor {
        private val queued = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { queued.addLast(command) }
        val size: Int get() = queued.size
        fun runNext() { check(queued.isNotEmpty()); queued.removeFirst().run() }
    }

    private class FakePainter : VeilImagePainter {
        override var revision = 0
        override var lastUpdateRebuilt = false
        var bumpRevision = true
        var updates = 0
        var clears = 0
        var frameValue: PaintFrame? = null
        override fun frame(): PaintFrame? = frameValue
        override fun update(
            paths: List<List<TrackPoint>>, color: Int, anchor: TrackPoint?,
            viewport: ViewBounds?, fogColor: Int,
        ): Bitmap? {
            updates++
            lastUpdateRebuilt = bumpRevision
            if (bumpRevision) revision++
            return null
        }
        override fun clear() { clears++; revision++ }
    }

    private class Host : VeilCoordinator.Host {
        override var active = true
        override var selectedDay: String? = null
        var view: ViewBounds? = null
        var road = 1
        var fog = 2
        var anchorValue: TrackPoint? = null
        var fixValue: TrackPoint? = null
        var sceneRequests = 0
        var veilChanges = 0
        override fun viewport(): ViewBounds? = view
        override fun roadColour(): Int = road
        override fun veilColour(): Int = fog
        override fun anchor(): TrackPoint? = anchorValue
        override fun fixAnchor(): TrackPoint? = fixValue
        override fun routeFor(paths: List<List<TrackPoint>>, frame: PaintFrame?) = paths
        override fun onSceneDataNeeded() { sceneRequests++ }
        override fun onVeilChanged() { veilChanges++ }
    }

    private lateinit var painter: FakePainter
    private lateinit var worker: QueueExecutor
    private lateinit var handler: Handler
    private lateinit var host: Host
    private lateinit var coordinator: VeilCoordinator
    private var clock = 1000L

    private val street = listOf(
        TrackPoint(31.0, 121.0, 1000L, 5f),
        TrackPoint(31.001, 121.001, 2000L, 5f),
    )
    private val paths = listOf(street)

    @Before fun attachTheCoordinatorToAFakeHost() {
        painter = FakePainter()
        worker = QueueExecutor()
        handler = Handler(Looper.getMainLooper())
        host = Host()
        coordinator = VeilCoordinator(painter, worker, handler, host) { clock }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** 时间注入与主线程调度器一起前进，和真实设备上的 uptime 语义一致。 */
    private fun advance(millis: Long) {
        clock += millis
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
    }

    private fun data(revision: Long = 1L, todayKey: String = "2026-12-15", geometry: List<List<TrackPoint>> = paths) =
        VeilData(revision, TrackState(), RoadState(), todayKey, TrackState(), geometry, street.first())

    /** 先走一次正常数据刷新，让协调器手里有一份可以按新视口重画的路径。 */
    private fun prime() {
        coordinator.updateIfNeeded(1L, "2026-12-15", { _, _ -> data() }, { _, _ -> })
        worker.runNext()
        idle()
        assertEquals(1, painter.updates)
        painter.updates = 0
        host.veilChanges = 0
        host.sceneRequests = 0
    }

    @Test fun cameraPaintsAreThrottledToTheMovingGap() {
        prime()
        coordinator.onViewportChanged(force = false)
        coordinator.onViewportChanged(force = false)
        assertEquals(1, worker.size)

        advance(50)
        coordinator.onViewportChanged(force = false)
        assertEquals(1, worker.size) // 50ms 内仍在节流窗里，不排第二份工作

        worker.runNext(); idle()
        assertEquals(1, painter.updates)
        assertEquals(paths, coordinator.trailPaths)
        assertEquals(1, host.veilChanges)

        coordinator.onViewportChanged(force = false)
        assertEquals(0, worker.size) // 上一次刚画完，立刻来的移动被合并掉
        advance(120)
        coordinator.onViewportChanged(force = false)
        assertEquals(1, worker.size)
    }

    @Test fun aSettleBurstIsCoalescedButTheLastOneIsNotDropped() {
        prime()
        coordinator.onViewportChanged(force = true)
        worker.runNext(); idle()
        assertEquals(1, painter.updates)
        painter.updates = 0
        host.veilChanges = 0

        advance(30)
        coordinator.onViewportChanged(force = true)
        coordinator.onViewportChanged(force = true)
        assertEquals(0, worker.size)
        assertEquals(0, painter.updates)

        advance(70)
        assertEquals(1, worker.size)
        worker.runNext(); idle()
        assertEquals(1, painter.updates)
        assertEquals(1, host.veilChanges)
    }

    @Test fun aCameraPaintArrivingWhileBusyRetriesInsteadOfDroppingTheView() {
        prime()
        coordinator.onViewportChanged(force = true)
        assertEquals(1, worker.size)

        advance(120)
        coordinator.onViewportChanged(force = true) // 上一次还占着 worker：应排一次 250ms 后的重试
        assertEquals(1, worker.size)
        worker.runNext(); idle()
        assertEquals(1, painter.updates)

        advance(250)
        assertEquals(1, worker.size)
        worker.runNext(); idle()
        assertEquals(2, painter.updates)
        assertEquals(2, host.veilChanges)
    }

    @Test fun aCameraResultFromAnOldSceneIsDiscardedAndAsksForFreshData() {
        prime()
        val before = coordinator.trailPaths
        coordinator.onViewportChanged(force = true)
        coordinator.resetPathsForScene()
        worker.runNext(); idle()

        assertEquals(0, host.veilChanges)
        assertEquals(before, coordinator.trailPaths)
        assertEquals(1, host.sceneRequests)
        assertEquals(0, worker.size)
    }

    @Test fun anInactiveScreenNeverStartsCameraWork() {
        prime()
        host.active = false
        coordinator.onViewportChanged(force = true)
        assertEquals(0, worker.size)
        assertEquals(0, painter.updates)
    }

    @Test fun emptyPathsAskForRepositoryDataInsteadOfPaintingTheOldFrame() {
        prime()
        coordinator.resetPathsForScene()
        advance(200)
        coordinator.onViewportChanged(force = true)
        assertEquals(0, worker.size)
        assertEquals(1, host.sceneRequests)

        // 场景失效也要求下一次 updateIfNeeded 重新加载同一份数据库版本。
        coordinator.updateIfNeeded(1L, "2026-12-15", { _, _ -> data() }, { _, _ -> })
        assertEquals(1, worker.size)
    }

    @Test fun aDataRefreshLoadsOffTheMainThreadAndCommitsOnlyOncePerRevision() {
        var loads = 0
        var applies = 0
        var fogChanged: Boolean? = null
        val load: (String?, TrackPoint?) -> VeilData = { _, _ -> loads++; data() }
        val apply: (VeilData, Boolean) -> Unit = { _, changed -> applies++; fogChanged = changed }

        coordinator.updateIfNeeded(1L, "2026-12-15", load, apply)
        assertEquals(0, loads)
        assertEquals(1, worker.size)
        worker.runNext()
        assertEquals(1, loads)
        assertEquals(0, applies) // 工作线程只准备好结果，界面状态在主线程提交
        idle()
        assertEquals(1, applies)
        assertEquals(true, fogChanged)
        assertEquals(1, painter.updates)
        assertEquals(paths, coordinator.trailPaths)

        coordinator.updateIfNeeded(1L, "2026-12-15", load, apply)
        assertEquals(0, worker.size) // 同一版本、同一天：不重复取库，也不重复画

        coordinator.updateIfNeeded(2L, "2026-12-15", { _, _ -> loads++; data(2L) }, apply)
        assertEquals(1, worker.size)
        worker.runNext(); idle()
        assertEquals(2, applies)
        assertEquals(2, loads)
    }

    @Test fun anUnchangedFogRevisionStillAppliesDataButReportsNoFogChange() {
        prime()
        painter.bumpRevision = false
        var changed: Boolean? = null
        coordinator.updateIfNeeded(2L, "2026-12-15", { _, _ -> data(2L) }, { _, fog -> changed = fog })
        worker.runNext(); idle()
        assertEquals(false, changed)
    }

    @Test fun aDataResultForADayThePersonAlreadyLeftIsDiscarded() {
        host.selectedDay = "2026-12-15"
        var applies = 0
        coordinator.updateIfNeeded(1L, "2026-12-15", { _, _ -> data() }, { _, _ -> applies++ })
        host.selectedDay = "2026-12-16"
        worker.runNext(); idle()
        assertEquals(0, applies)
        assertEquals(0, host.sceneRequests)

        coordinator.updateIfNeeded(1L, "2026-12-15", { _, _ -> data() }, { _, _ -> applies++ })
        assertEquals(1, worker.size) // 没提交，所以同一版本还要再来一次
    }

    @Test fun anOldGenerationDataResultIsDiscardedAndSchedulesAnotherPass() {
        var applies = 0
        coordinator.updateIfNeeded(1L, "2026-12-15", { _, _ -> data() }, { _, _ -> applies++ })
        coordinator.invalidateScene()
        worker.runNext(); idle()
        assertEquals(0, applies)
        assertEquals(1, host.sceneRequests)
        assertEquals(0, worker.size)

        coordinator.updateIfNeeded(1L, "2026-12-15", { _, _ -> data() }, { _, _ -> applies++ })
        assertEquals(1, worker.size)
    }

    @Test fun clearingThePainterIsQueuedOnTheSameWorkerAsPainting() {
        coordinator.clearPainter()
        assertEquals(0, painter.clears)
        worker.runNext()
        assertEquals(1, painter.clears)
        assertEquals(1, painter.revision)
    }
}
