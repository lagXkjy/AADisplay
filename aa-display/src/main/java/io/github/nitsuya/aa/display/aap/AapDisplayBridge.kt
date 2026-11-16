package io.github.nitsuya.aa.display.aap

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.egress.ProjectionSessionGate
import io.github.nitsuya.aa.display.media.AvcSink
import io.github.nitsuya.aa.display.media.EgressMediaSource
import io.github.nitsuya.aa.display.media.VideoFeedPolicy
import io.github.nitsuya.aa.display.media.host.HostBootParams
import io.github.nitsuya.aa.display.media.host.HostDisplaySessions
import io.github.nitsuya.aa.display.media.host.HostEncodeConsts
import io.github.nitsuya.aa.display.media.host.HostSessionHooks
import io.github.nitsuya.aa.display.ui.aa.split.SplitPane
import io.github.nitsuya.aa.display.util.LastSplitStore
import net.prototux.aare.aap.channels.VideoChannel

/**
 * AAP protocol adapter: 门面给的原始 AVC → [VideoChannel].
 * GL / split VDs live in [HostDisplaySessions.shared]; the encoder + GL attach live in
 * [EgressMediaSource.video] — this class never touches them.
 */
class AapDisplayBridge(
    private val context: Context,
    private val onStatus: (String) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private val session = HostDisplaySessions.shared
    private val feed = EgressMediaSource.video

    @Volatile
    private var video: VideoChannel? = null
    private var width = AapConsts.DEFAULT_VIDEO_WIDTH
    private var height = AapConsts.DEFAULT_VIDEO_HEIGHT
    private var fps = AapConsts.DEFAULT_VIDEO_FPS
    private var dpi = HostEncodeConsts.ENCODE_UI_DENSITY_DPI
    /** Total L+R / T+B margins from VideoConfiguration (HUIG crop). */
    private var widthMargin = 0
    private var heightMargin = 0

    /**
     * 最新视频 pts（MediaClock 域 µs）。音画同步探针：音频泵的周期日志打自己的 ts，
     * 两行相减 = 手机端真实的 A/V 内容偏移（正 = 音频内容更旧 = 音频慢）。
     */
    @Volatile
    var lastVideoPtsUs: Long = 0L

    /**
     * 门面的画面出口：AVC access unit（未加 AAP 线路头）。aare 需要帧前 10 字节头room，
     * 所以在这里复制进池化包装缓冲；wrapper 由 aare 回收后归还。
     */
    private val avcSink = AvcSink { bytes, ptsUs, key, config ->
        val ch = video ?: return@AvcSink
        if (config) {
            ch.sendCodecConfig(bytes, 0, bytes.size)
            return@AvcSink
        }
        lastVideoPtsUs = ptsUs
        val buf = acquireFrameBuf(bytes.size)
        System.arraycopy(bytes, 0, buf, 10, bytes.size)
        ch.sendFrame(buf, 10, bytes.size, ptsUs, key) { releaseFrameBuf(it) }
    }

    /**
     * Reusable 10-byte-headroom frame wrappers. The old per-frame ByteArray(10+size)
     * churn (~35 KB at 8 Mbps / 30 fps) added GC pressure on top of the drain copy.
     */
    private val frameBufPoolLock = Any()
    private val frameBufPool = ArrayDeque<ByteArray>()

    private fun acquireFrameBuf(payloadSize: Int): ByteArray {
        val need = 10 + payloadSize
        synchronized(frameBufPoolLock) {
            var i = 0
            while (i < frameBufPool.size) {
                val b = frameBufPool[i]
                if (b.size >= need) {
                    frameBufPool.removeAt(i)
                    return b
                }
                i++
            }
        }
        return ByteArray(need)
    }

    private fun releaseFrameBuf(buf: ByteArray) {
        if (buf.size > 1_000_000) return
        synchronized(frameBufPoolLock) {
            if (frameBufPool.size < 16) frameBufPool.addLast(buf)
        }
    }

    fun startFor(
        channel: VideoChannel,
        cfgWidth: Int,
        cfgHeight: Int,
        cfgFps: Int,
        /** Encode-canvas dpi: session resolves override / HU / default 160. */
        densityDpi: Int = 0,
        /** HUIG width_margin / height_margin — content is centered inside the codec frame. */
        cfgWidthMargin: Int = 0,
        cfgHeightMargin: Int = 0,
    ) {
        main.post {
            video = channel
            width = cfgWidth.coerceAtLeast(16)
            height = cfgHeight.coerceAtLeast(16)
            fps = cfgFps.coerceIn(1, 60)
            widthMargin = cfgWidthMargin.coerceIn(0, width - 16).let { if (it and 1 != 0) it - 1 else it }
            heightMargin = cfgHeightMargin.coerceIn(0, height - 16).let { if (it and 1 != 0) it - 1 else it }
            val configured = runCatching { CoreApi.vdDensityDpi }.getOrDefault(0)
            dpi = when {
                densityDpi > 0 -> densityDpi
                configured > 0 -> configured
                else -> HostEncodeConsts.ENCODE_UI_DENSITY_DPI
            }
            onStatus("正在打开车机画面…")
            val contentW = (width - widthMargin).coerceAtLeast(16)
            val contentH = (height - heightMargin).coerceAtLeast(16)
            val insetX = widthMargin / 2
            val insetY = heightMargin / 2
            val ok = session.ensureStartedSync(
                context,
                HostBootParams(
                    ownerKey = ProjectionSessionGate.OWNER_AAP,
                    width = width,
                    height = height,
                    densityDpi = dpi,
                    staticHold = false,
                    contentInsetX = insetX,
                    contentInsetY = insetY,
                    contentWidth = contentW,
                    contentHeight = contentH,
                    invalidateExistingBeforeCreate = true,
                    prefetchPicker = true,
                    hooks = HostSessionHooks(
                        onDisplayAvailable = { _, create ->
                            onStatus("画面已打开")
                            if (create) maybeLaunchDefaults()
                        },
                        logTag = AapConsts.TAG,
                    ),
                ),
                timeoutMs = 0L,
            )
            if (!ok && !session.isRunning()) {
                onStatus("打开画面失败，请重试")
                return@post
            }
            // ensureStartedSync is a no-op on an already-running Host: when the HU
            // renegotiated a different resolution / margin on (re)connect, resize the
            // canvas + split VDs and re-apply the HUIG content rect. Same size/dpi/rect
            // is a cheap no-op (resizeShell early return) — mirrors CarPlay's re-SETUP path.
            session.resizeShell(width, height, dpi, insetX, insetY, contentW, contentH)
            session.updateDensityDpi(dpi)
            ensureFeedArmed()
            Log.i(
                AapConsts.TAG,
                "AapDisplayBridge content=${contentW}x$contentH inset=${insetX}x$insetY " +
                    "encode=${width}x$height dpi=$dpi",
            )
        }
    }

    fun requestKeyFrame() {
        feed.requestKeyFrame()
    }

    /** CSM-derived bitrate for the current encode size/rate — adaptive ceiling. */
    fun baseVideoBitrate(): Int = feed.baseBitrate()

    /** Live bitrate override for the AAP adaptive controller. */
    fun setVideoBitrate(bps: Int) {
        main.post { feed.setBitrate(bps) }
    }

    /**
     * Congestion / thermal pressure cap on the GL pump only (no MediaCodec recycle).
     * Pass 0 to clear. Used by [AapSourceSession] for 60→30 under link pressure.
     */
    fun setPressureFps(fps: Int) {
        session.setPressureFps(fps)
    }

    /** Negotiated encode fps from the last [startFor] (HU preference). */
    fun negotiatedFps(): Int = fps

    fun stop() {
        // Same looper as startFor/cleanup callers: run the teardown synchronously so a
        // queued stop cannot overtake a newer session's start posted behind it.
        if (Looper.myLooper() == main.looper) {
            tearDown()
        } else {
            main.post { tearDown() }
        }
    }

    private fun ensureFeedArmed() {
        if (feed.arm(
                avcSink,
                width,
                height,
                fps,
                policy = VideoFeedPolicy(
                    testPatternFallback = false,
                    logTag = AapConsts.TAG,
                    ownerKey = ProjectionSessionGate.OWNER_AAP,
                ),
            )
        ) {
            feed.requestKeyFrame()
        }
    }

    private fun loadSnapshot(): LastSplitStore.Snapshot? =
        runCatching {
            LastSplitStore.invalidateCache()
            LastSplitStore.load(context.contentResolver)
        }.getOrNull()

    private fun maybeLaunchDefaults() {
        main.postDelayed({
            if (!session.isRunning()) return@postDelayed
            runCatching {
                val snap = loadSnapshot() ?: return@runCatching
                for (pane in intArrayOf(SplitPane.PRIMARY, SplitPane.SECONDARY)) {
                    val stored =
                        if (pane == SplitPane.PRIMARY) snap.primaryPackage else snap.secondaryPackage
                    val pkg = stored?.takeIf { it.isNotBlank() } ?: continue
                    // The system-side SplitLaunchRestore is already (re)launching the
                    // snapshot stack; only fill a pane that is still empty. A blind
                    // startActivityOnPane re-pushes the task mid-restore and can flicker
                    // (CarPlayHostBoot uses the same guard).
                    val current = runCatching { CoreApi.getPanePackage(pane) }.getOrNull()
                    if (current.isNullOrEmpty()) {
                        CoreApi.startActivityOnPane(pkg, 0, pane)
                    }
                }
            }
        }, 800)
    }

    private fun tearDown() {
        Log.i(AapConsts.TAG, "AapDisplayBridge tearDown")
        video = null
        // 画面出口是共享资源：带 owner 拆，迟到的 tearDown 不得拆掉另一路正在出画的画面。
        feed.disarm("aap-bridge", ProjectionSessionGate.OWNER_AAP)
        session.stop(ProjectionSessionGate.OWNER_AAP, "aap-bridge")
    }
}
