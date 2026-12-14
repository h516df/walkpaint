package cn.walkpaint

import android.graphics.Bitmap
import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** The drawing surface [VeilCoordinator] needs; [TrailPainter] is the production implementation. */
internal interface VeilImagePainter {
    val revision: Int
    val lastUpdateRebuilt: Boolean
    fun frame(): PaintFrame?
    fun update(
        paths: List<List<TrackPoint>>, color: Int, anchor: TrackPoint? = null,
        viewport: ViewBounds? = null, fogColor: Int = TrailPaint.FOG_COLOR,
    ): Bitmap?
    fun clear()
}

/** A repository snapshot and the veil geometry derived from it, prepared off the UI thread. */
internal data class VeilData(
    val revision: Long,
    val snapshot: TrackState,
    val roads: RoadState,
    val todayKey: String,
    val mapTrack: TrackState,
    val paths: List<List<TrackPoint>>,
    val anchor: TrackPoint?,
)

/**
 * Owns the veil image, its single worker, viewport throttling and the handover to the map.
 *
 * The two reasons to repaint used to be implemented separately in MainActivity: one after new
 * repository data, one after the map camera moved. They shared a painter, a worker and an
 * in-flight flag, so changing the retry or stale-result rule meant editing both paths. Here both
 * go through one paint-and-commit pipeline while MainActivity keeps application state and
 * TrailPainter keeps the drawing algorithm unchanged.
 */
internal class VeilCoordinator(
    private val painter: VeilImagePainter,
    private val worker: Executor,
    private val handler: Handler,
    private val host: Host,
    private val now: () -> Long = { SystemClock.uptimeMillis() },
) {
    internal interface Host {
        val active: Boolean
        val selectedDay: String?
        fun viewport(): ViewBounds?
        fun roadColour(): Int
        fun veilColour(): Int

        /** Anchor for a camera-only repaint, from the map state already on screen. */
        fun anchor(): TrackPoint?

        /** Current GPS point, captured on the UI thread before a data refresh starts. */
        fun fixAnchor(): TrackPoint?
        fun routeFor(paths: List<List<TrackPoint>>, frame: PaintFrame?): List<List<TrackPoint>>
        fun onSceneDataNeeded()
        fun onVeilChanged()
        fun recordPanPaint(nanos: Long) {}
        fun recordDataPaint(loadNanos: Long, paintNanos: Long, rebuilt: Boolean) {}
    }

    /** The latest image handed to the map. Read only on the UI thread. */
    var bitmap: Bitmap? = null
        private set
    var frame: PaintFrame? = null
        private set
    var revision: Int = -1
        private set
    var trailPaths: List<List<TrackPoint>> = emptyList()
        private set
    var viewport: ViewBounds? = null
        private set

    /** Bumped whenever the map scene changes; results from an older generation are discarded. */
    var generation: Long = 0L
        private set

    private val busy = AtomicBoolean(false)
    private var paths: List<List<TrackPoint>> = emptyList()
    private var lastDataRevision = -1L
    private var renderedDayKey = ""
    private var lastRefresh = 0L
    private var refreshPending = false

    /** A day, selection or appearance change makes in-flight work obsolete. */
    fun invalidateScene() {
        generation++
        lastDataRevision = -1L
    }

    /** Selection changed: the painted geometry is no longer what the map should show. */
    fun resetPathsForScene() {
        paths = emptyList()
        invalidateScene()
    }

    /** Queue a wipe of the painter on its own worker; no paint may overlap it. */
    fun clearPainter() {
        worker.execute { painter.clear() }
    }

    fun onViewportChanged(force: Boolean) = refreshForViewport(force)

    /**
     * Called from the periodic UI update. Repository loading and painting run on the shared
     * worker; [apply] receives the committed snapshot on the UI thread.
     */
    fun updateIfNeeded(
        dataRevision: Long,
        todayKey: String,
        load: (day: String?, fixAnchor: TrackPoint?) -> VeilData,
        apply: (VeilData, fogChanged: Boolean) -> Unit,
    ) {
        viewport = usableViewport()
        if (lastDataRevision == dataRevision && renderedDayKey == todayKey) return
        if (!busy.compareAndSet(false, true)) return

        val day = host.selectedDay
        val colour = host.roadColour()
        val veilColour = host.veilColour()
        val fogViewport = viewport
        val generationAtStart = generation
        val fixAnchor = host.fixAnchor()
        worker.execute {
            try {
                val loadStarted = System.nanoTime()
                val data = load(day, fixAnchor)
                val paintStarted = System.nanoTime()
                val image = painter.update(data.paths, colour, data.anchor, fogViewport, veilColour)
                    ?.copy(Bitmap.Config.ARGB_8888, false)
                val paintFinished = System.nanoTime()
                host.recordDataPaint(paintStarted - loadStarted, paintFinished - paintStarted, painter.lastUpdateRebuilt)
                val bounds = painter.frame()
                val stamp = painter.revision
                val route = trailFor(data.paths, bounds, day)
                handler.post {
                    try {
                        if (day != host.selectedDay || generationAtStart != generation) return@post
                        paths = data.paths
                        trailPaths = route
                        val fogChanged = stamp != revision
                        if (fogChanged) {
                            bitmap = image
                            frame = bounds
                            revision = stamp
                        }
                        lastDataRevision = data.revision
                        renderedDayKey = data.todayKey
                        apply(data, fogChanged)
                    } finally {
                        busy.set(false)
                        if (generationAtStart != generation) handler.post { host.onSceneDataNeeded() }
                    }
                }
            } catch (error: Throwable) {
                busy.set(false)
                throw error
            }
        }
    }

    private fun refreshForViewport(force: Boolean) {
        if (!host.active) return
        val at = now()
        val elapsed = at - lastRefresh
        if (!force && elapsed < VEIL_REFRESH_MS) return
        if (force && elapsed < VEIL_REFRESH_SETTLE_MS) {
            // Coalesce a burst of settle callbacks into one redraw after the gap, never drop it.
            if (!refreshPending) {
                refreshPending = true
                handler.postDelayed({
                    refreshPending = false
                    refreshForViewport(true)
                }, VEIL_REFRESH_SETTLE_MS - elapsed)
            }
            return
        }
        lastRefresh = at
        viewport = usableViewport()
        val currentPaths = paths
        if (currentPaths.isEmpty()) {
            lastDataRevision = -1L
            host.onSceneDataNeeded()
            return
        }
        if (!busy.compareAndSet(false, true)) {
            handler.postDelayed({ refreshForViewport(true) }, 250)
            return
        }

        val fogViewport = viewport
        val colour = host.roadColour()
        val veilColour = host.veilColour()
        val day = host.selectedDay
        val generationAtStart = generation
        val anchor = host.anchor()
        val previousStamp = revision
        worker.execute {
            try {
                val started = System.nanoTime()
                val painted = painter.update(currentPaths, colour, anchor, fogViewport, veilColour)
                host.recordPanPaint(System.nanoTime() - started)
                val bounds = painter.frame()
                val stamp = painter.revision
                if (stamp == previousStamp) {
                    handler.post { busy.set(false) }
                    return@execute
                }
                val image = painted?.copy(Bitmap.Config.ARGB_8888, false)
                val route = trailFor(currentPaths, bounds, day)
                handler.post {
                    try {
                        if (day == host.selectedDay && generationAtStart == generation) {
                            trailPaths = route
                            if (stamp != revision) {
                                bitmap = image
                                frame = bounds
                                revision = stamp
                                host.onVeilChanged()
                            }
                        }
                    } finally {
                        busy.set(false)
                        if (generationAtStart != generation) handler.post { host.onSceneDataNeeded() }
                    }
                }
            } catch (error: Throwable) {
                busy.set(false)
                throw error
            }
        }
    }

    private fun trailFor(paths: List<List<TrackPoint>>, bounds: PaintFrame?, day: String?): List<List<TrackPoint>> =
        when {
            day != null -> host.routeFor(paths, bounds)
            bounds?.let { TrailPaint.corridorVisible(it) } == true -> emptyList()
            else -> host.routeFor(paths, bounds)
        }

    /** Ignore the whole-world view the SDK reports before it has a real projection. */
    private fun usableViewport(): ViewBounds? {
        val view = host.viewport() ?: return null
        if (view.latSpan > MAX_SANE_VIEW_DEGREES || view.lonSpan > MAX_SANE_VIEW_DEGREES) return null
        return view
    }

    private companion object {
        /** How often the veil may be redrawn while the map is moving. */
        const val VEIL_REFRESH_MS = 120L

        /** Shortest gap between two redraws once the map has settled; inside it is coalesced. */
        const val VEIL_REFRESH_SETTLE_MS = 100L

        /** Larger than any real view; rejects only the SDK's degenerate whole-world region. */
        const val MAX_SANE_VIEW_DEGREES = 170.0
    }
}
