package cn.walkpaint

import android.os.Handler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 历史回放：把选中那天的原始轨迹按时间切成一段段，播放时只画到进度位置。
 *
 * 纯函数，不碰数据库、不改当天选择；调用方负责把行程按开始时间排序。进度按“一共多少个点”折算，
 * 长走和短走都走完同样的时间，但线永远画到该到的位置。一个点画不出线，所以最少先给两个点。
 */
internal fun replaySlices(trips: List<List<TrackPoint>>, progress: Float): List<List<TrackPoint>> {
    val total = trips.sumOf { it.size }
    if (total < 2) return emptyList()
    var budget = kotlin.math.ceil(total * progress.coerceIn(0f, 1f)).toInt().coerceIn(2, total)
    val drawn = ArrayList<List<TrackPoint>>()
    for (trip in trips) {
        if (budget <= 0) break
        if (trip.size <= budget) { drawn.add(trip); budget -= trip.size }
        else { drawn.add(trip.subList(0, budget)); budget = 0 }
    }
    return drawn
}

/**
 * 回放的播放时钟，从 [MainActivity] 里搬出来单独一个所有者。
 *
 * 它是主界面里唯一靠自己的定时器一直跑的东西，所以「任何离开当天的路径都必须停掉它」
 * 是它自己的职责，而不是主界面里到处记得去调一次。状态仍然是 Compose 快照状态，
 * 读它的界面照旧只重组需要的部分。
 */
internal class ReplayController(private val host: Host) {
    /** Exactly what playback needs from the screen it plays on; nothing else is visible to it. */
    interface Host {
        val selectedDay: String?
        val snapshot: TrackState
        val handler: Handler
        fun toast(text: String)
        fun pauseFollowing()
        fun updateMapLayers()
    }

    // 回放节奏：40 毫秒一帧（约 25fps），每帧推进 0.8%，一整天大约 5 秒走完。
    private val frameMs = 40L
    private val step = 0.008f
    private var trips: List<List<TrackPoint>> = emptyList()

    var active by mutableStateOf(false)
        private set
    var playing by mutableStateOf(false)
        private set
    var progress by mutableStateOf(0f)
        private set
    /** 当前进度该画出来的折线；退出回放即清空。 */
    var paths: List<List<TrackPoint>> = emptyList()
        private set

    private val tick = object : Runnable {
        override fun run() {
            if (!active || !playing) return
            val next = progress + step
            apply(next)
            if (next < 1f) host.handler.postDelayed(this, frameMs) else playing = false
        }
    }

    /**
     * 开始回放选中那天的足迹。轨迹按行程、再按时间排序，所以画面上的线一定沿着当时的走法长出来，
     * 不会因为数据库里的 id 顺序把两段路连成一条直线。回放期间不写任何表。
     */
    fun start() {
        val day = host.selectedDay ?: return
        val tracks = DailyFootprints.select(host.snapshot, day).realTracks
            .sortedBy { it.started }
            .map { track -> track.points.sortedBy { it.time } }
            .filter { it.size >= 2 }
        if (tracks.isEmpty()) { host.toast("这一天还没有可以回放的轨迹"); return }
        host.pauseFollowing()
        trips = tracks
        active = true
        playing = true
        progress = 0f
        apply(0f)
        host.handler.removeCallbacks(tick)
        host.handler.postDelayed(tick, frameMs)
    }

    fun toggle() {
        if (!active) return
        if (playing) { playing = false; host.handler.removeCallbacks(tick); return }
        if (progress >= 1f) apply(0f)
        playing = true
        host.handler.removeCallbacks(tick)
        host.handler.postDelayed(tick, frameMs)
    }

    fun stop() {
        host.handler.removeCallbacks(tick)
        if (active || paths.isNotEmpty()) {
            active = false; playing = false
            trips = emptyList(); paths = emptyList(); progress = 0f
            host.updateMapLayers()
        }
    }

    /** 进度按“一共多少个点”折算，长走和短走都走完同样的时间，但线永远画到该到的位置。 */
    private fun apply(raw: Float) {
        val clamped = raw.coerceIn(0f, 1f)
        progress = clamped
        paths = replaySlices(trips, clamped)
        host.updateMapLayers()
    }
}
