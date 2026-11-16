package io.github.nitsuya.aa.display.media

import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.nitsuya.aa.display.media.host.FrameEgressTee
import io.github.nitsuya.aa.display.media.host.GlFeedListener
import io.github.nitsuya.aa.display.media.host.HostDisplaySessions
import io.github.nitsuya.aa.display.media.host.HostEncodeConsts
import io.github.nitsuya.aa.display.media.host.HostVideoEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 画面出口给的**原始编码数据**：一个 AVC access unit（未加线路头、未加密、未二次编码）。
 *
 * [onAccessUnit] 的 `bytes` 来自编码器池化缓冲，**回调返回即被回收**：上层要么在回调里
 * 同步写线，要么自己复制走（含线路头时也是复制走）。`config` = CSD（avcC / SPS·PPS），
 * `key` = IDR。上层若要转码 / 重打包 / 二次编码，就在回调外做，不得再回来摸编码器。
 */
fun interface AvcSink {
    fun onAccessUnit(bytes: ByteArray, ptsUs: Long, key: Boolean, config: Boolean)
}

/**
 * 协议侧交给我方的**线路事实**，门面据此决定能不能动 MediaCodec。
 */
class VideoFeedPolicy(
    /**
     * false = 该出口此刻正在线路上出画：门面**不得**回收 MediaCodec
     * （中途重发 CONFIG 会被严格车机（Audi）当作非法流拆链）。
     */
    val canRecaptureCodec: () -> Boolean = { true },
    /**
     * Host GL 挂不上时是否允许 Canvas 测试图案临时喂编码器（`feed=tee-canvas`）。
     * CarPlay 允许（SETUP 竞态 Host boot 时不能黑屏）；AAP 不允许——它的历史行为是
     * 只在 GL 直连时出画，给车机送测试图案会被当成合法画面。
     */
    val testPatternFallback: Boolean = true,
    /**
     * 供给帧率上报（10 s 窗口：target / actual）。谁持有画面出口谁负责降/升帧率与
     * 重挂决定；下一次 [EgressVideoFeed.arm] 会随新策略重新安装。
     */
    val onRateReport: ((Int, Float) -> Unit)? = null,
    /**
     * Host GL 不在时请协议重新武装自己的显示（boot / resize 尺寸是协议知识，门面不代劳）。
     * 返回是否已就绪。CarPlay 会在这里重跑 Host boot（GL 起不来 / 中途死掉时的自愈）；
     * AAP 不需要（它的 Host boot 总是与 arm 同走一次）。
     */
    val rearmDisplay: () -> Boolean = { false },
    /** 日志归属（沿用各协议自己的 TAG）。 */
    val logTag: String = HostEncodeConsts.TAG,
)

/**
 * 门面里的一半：**画面**取数。
 *
 * 内部独占「Host GLES 合成 → MediaCodec(AVC) → [AvcSink]」这一段：编码器 Surface 生命周期、
 * GL attach（含 Samsung `EGL_BAD_ALLOC` 必须换 fresh Surface 的规则）、Host 未就绪时
 * [FrameEgressTee] 测试图案回退、GL 晚到 / attach 失败的重挂重试、Canvas tee 与 GLES
 * 互斥、供给帧率上报——协议层只调 [arm] / [setSupplyFps] / [requestKeyFrame] / [disarm]
 * 并读中性计数。
 *
 * 进程内单例（`EgressMediaSource.video`）：出画互斥，协议会话重建时换 sink 即可，
 * 不需要重新 attach GL / 重建编码器。
 */
class EgressVideoFeed {
    private val session = HostDisplaySessions.shared
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var sink: AvcSink? = null

    @Volatile
    private var policy = VideoFeedPolicy()

    /** 门面是否已为当前会话武装（[arm] 之后、[disarm] 之前）。 */
    @Volatile
    private var armed = false

    @Volatile
    private var encodeW = 0

    @Volatile
    private var encodeH = 0

    @Volatile
    private var supplyFps = 0

    /** gl-compositor / tee-canvas / idle — 与既有日志口径一致。 */
    @Volatile
    private var feedMode = FEED_IDLE

    @Volatile
    private var rateReport: ((Int, Float) -> Unit)? = null

    private val encoder = HostVideoEncoder { bytes, ptsUs, key, config ->
        sink?.onAccessUnit(bytes, ptsUs, key, config)
    }

    private val tee = FrameEgressTee().apply {
        onRateReport = { target, actual -> this@EgressVideoFeed.onRate(target, actual) }
    }

    init {
        session.setGlRateReport { target, actual -> onRate(target, actual) }
        session.setGlFeedListener(object : GlFeedListener {
            override fun onGlAvailable() = onGlChanged(available = true)

            override fun onGlGone() = onGlChanged(available = false)
        })
    }

    /**
     * 武装画面源：把 [sink] 接到「双 VD → GLES → AVC」上，尺寸/帧率按协商结果。
     *
     * 全部编解码器动作都串行到 main looper（并发的 codec start/stop 会崩进程）。从工作线程
     * 调用时**同步等待**：否则音频 SETUP 会抢在首个 AVC 之前起流，车机先出 PCM 几秒才出画。
     *
     * Host 显示会话须由协议侧先武装（尺寸 / inset / ownerKey 是协议知识）；这里只等 GL 就绪。
     *
     * @return 是否已走 GL 直连（false = 仍在 tee 回退或线路出画中不能重挂）。
     */
    fun arm(
        sink: AvcSink,
        width: Int,
        height: Int,
        fps: Int,
        forceFreshSurface: Boolean = false,
        policy: VideoFeedPolicy = VideoFeedPolicy(),
    ): Boolean {
        this.sink = sink
        this.policy = policy
        this.rateReport = policy.onRateReport
        this.armed = true
        if (Looper.myLooper() == main.looper) {
            armMain(sink, width, height, fps, forceFreshSurface)
            return isGlFeeding()
        }
        val done = CountDownLatch(1)
        main.post {
            try {
                armMain(sink, width, height, fps, forceFreshSurface)
            } finally {
                done.countDown()
            }
        }
        if (!done.await(ARM_SYNC_WAIT_MS, TimeUnit.MILLISECONDS)) {
            Log.w(
                policy.logTag,
                "video feed arm sync wait timed out ${ARM_SYNC_WAIT_MS}ms — audio may lead video",
            )
        }
        return isGlFeeding()
    }

    /** 只要 IDR（车机 forceKeyFrame / dataPort 刚开 / attach 成功之后）。 */
    fun requestKeyFrame() = encoder.requestKeyFrame()

    /** 自适应码率热改（不重建编码器）。 */
    fun setBitrate(bps: Int) = encoder.setBitrate(bps)

    /** 当前尺寸/帧率下的基准码率上限（CSM 推导）。 */
    fun baseBitrate(): Int = encoder.baseBitrate()

    /**
     * 自上次调用以来因背压丢掉的帧数（10 s 窗口取证 + 供给降帧判据）。
     * 重挂 / 回收期间掉的帧也计入本轮，不再另设基线。
     */
    fun frameDrops(): Long {
        val total = encoder.dropCount()
        val delta = total - dropBaseline
        dropBaseline = total
        return delta
    }

    @Volatile
    private var dropBaseline = 0L

    /** 当前编码器实际供给帧率（0 = 未武装）。 */
    fun currentFps(): Int = encoder.currentFps()

    /** 画面是否由 GL 直连（true = `feed=gl-compositor`，false = tee 回退 / 未武装）。 */
    fun isGlFeeding(): Boolean = feedMode == FEED_GL && session.isEncoderBound()

    /** GL 是否因内容慢（如抖音 25 Hz）自削 tick——不是链路故障，别当降帧判据。 */
    fun contentLimited(): Boolean = session.isContentLimited()

    fun feedMode(): String = feedMode

    /**
     * 协议决定降 / 升供给帧率后调这里：GL pump 立即软削（不回收 codec），
     * 需要换帧率时再重挂；线路正在出画则本轮跳过重挂（等 [arm] / GL 事件）。
     */
    fun setSupplyFps(fps: Int) {
        val next = fps.coerceIn(1, 120)
        supplyFps = next
        // Soft cap the GL pump immediately; encoder rebind may be deferred while the wire is live.
        session.setPressureFps(if (next < HostEncodeConsts.DEFAULT_VIDEO_FPS) next else 0)
        main.post {
            if (!armed) return@post
            if (!policy.canRecaptureCodec()) {
                Log.w(policy.logTag, "setSupplyFps=$next deferred — wire is feeding")
                return@post
            }
            if (encoder.isRunningAt(encodeW, encodeH, next) &&
                (feedMode != FEED_GL || session.isEncoderBound())
            ) {
                return@post
            }
            bindGlOrTee(next)
        }
    }

    /**
     * 拆掉画面源（会话结束 / 通道切换）：停重挂重试、解绑 GL、停 tee 与编码器。
     * 幂等；Host 显示会话的停止由协议侧另行调 `HostDisplaySession.stop`。
     */
    fun disarm(reason: String) {
        if (!armed) return
        armed = false
        sink = null
        rateReport = null
        val run = Runnable {
            cancelRebindRetry()
            runCatching { session.detachEncoder() }
                .onFailure { Log.w(policy.logTag, "video feed detachEncoder failed", it) }
            tee.setGlExclusive(false)
            tee.stop()
            runCatching { encoder.stop() }
                .onFailure { Log.w(policy.logTag, "video feed encoder.stop failed", it) }
            feedMode = FEED_IDLE
            encodeW = 0
            encodeH = 0
            supplyFps = 0
            dropBaseline = encoder.dropCount()
            Log.i(policy.logTag, "video feed disarm reason=$reason")
        }
        if (Looper.myLooper() == main.looper) run.run() else main.post(run)
    }

    // ---- internals ----

    private fun onRate(target: Int, actual: Float) {
        rateReport?.invoke(target, actual)
    }

    private fun armMain(
        sink: AvcSink,
        width: Int,
        height: Int,
        fps: Int,
        forceFreshSurface: Boolean,
    ) {
        if (!armed) return
        encodeW = width.coerceAtLeast(16)
        encodeH = height.coerceAtLeast(16)
        supplyFps = fps.coerceIn(1, 120)
        val gl = session.awaitCompositor(GL_WAIT_MS)
        // 线路上正在出画：绝不回收 MediaCodec（中途 CONFIG → 严格车机拆链）。
        if (!policy.canRecaptureCodec()) {
            Log.w(
                policy.logTag,
                "video feed skip codec recycle — wire is feeding " +
                    "feed=$feedMode glBound=${session.isEncoderBound()}",
            )
            return
        }
        // 已在目标尺寸/帧率运行就不再二次回收，除非 SETUP 要求换 fresh Surface。
        if (!forceFreshSurface && encoder.isRunningAt(encodeW, encodeH, supplyFps)) {
            if (gl && session.isEncoderBound()) return
            if (gl) bindGlOrTee(supplyFps, forceFreshSurface = true)
            return
        }
        Log.i(
            policy.logTag,
            "video feed arm encode=${encodeW}x$encodeH@${supplyFps}fps gl=$gl" +
                if (forceFreshSurface) " forceFreshSurface" else "",
        )
        bindGlOrTee(supplyFps, forceFreshSurface)
    }

    /**
     * Host GL 拥有编码器 Surface；Canvas [FrameEgressTee]（测试图案）只是 Host 未挂上时的
     * 临时回退，两者绝不并发喂同一 Surface。
     *
     * 关键：曾被 `lockCanvas`（tee 路径）喂过的 MediaCodec 输入 Surface 在多家 OEM（三星）上
     * 会一直保持 `NATIVE_WINDOW_API_CPU` 连接，再当 EGL window 绑就会
     * `eglCreateWindowSurface` / EGL_BAD_ALLOC（already connected）。所以每次（重）挂 GL
     * 都必须新造一个输入 Surface。
     */
    private fun bindGlOrTee(fps: Int, forceFreshSurface: Boolean = false) {
        val w = encodeW
        val h = encodeH
        val tag = policy.logTag
        var glReady = session.awaitCompositor(GL_WAIT_MS)
        if (!glReady && policy.rearmDisplay()) {
            glReady = session.awaitCompositor(GL_WAIT_MS)
            if (glReady) Log.i(tag, "video feed display re-armed by policy")
        }
        if (glReady) {
            tee.setGlExclusive(true)
            if (!forceFreshSurface &&
                session.isEncoderBound() &&
                encoder.hasSurfaceInput() &&
                encoder.isRunningAt(w, h, fps)
            ) {
                Log.i(tag, "video feed=$FEED_GL (kept)")
                cancelRebindRetry()
                feedMode = FEED_GL
                return
            }
            for (attempt in 1..GL_BIND_MAX) {
                session.detachEncoder()
                encoder.start(w, h, fps)
                val surface = encoder.inputSurfaceOrNull()
                if (surface == null) {
                    Log.w(tag, "GL bind: no surface input attempt=$attempt")
                    continue
                }
                if (session.attachEncoder(surface, w, h, fps)) {
                    Log.i(tag, "video feed=$FEED_GL attempt=$attempt")
                    cancelRebindRetry()
                    feedMode = FEED_GL
                    return
                }
                Log.w(tag, "GL attachEncoder failed attempt=$attempt")
            }
            Log.w(tag, "GL attachEncoder exhausted — ${if (policy.testPatternFallback) FEED_TEE + " + retry" else "no feed (attach failed)"}")
        } else {
            Log.w(tag, "Host GL not ready")
        }
        if (!policy.testPatternFallback) {
            // 不出测试图案：编码器保持 Surface 输入（无供给 = 画面停住），
            // GL 晚到时 onGlAvailable 会换 fresh Surface 重挂。
            if (!encoder.isRunningAt(w, h, fps) || !encoder.hasSurfaceInput()) {
                encoder.start(w, h, fps)
            }
            feedMode = FEED_IDLE
            return
        }
        tee.setGlExclusive(false)
        if (!encoder.isRunningAt(w, h, fps) || !encoder.hasSurfaceInput()) {
            encoder.start(w, h, fps)
        }
        tee.start(encoder, w, h, fps)
        feedMode = FEED_TEE
        Log.i(tag, "video feed=$FEED_TEE")
        scheduleRebindRetry()
    }

    /**
     * GL 晚于 SETUP 就绪 / Host 被拆：换 fresh Surface 重挂（Canvas 会污染旧 Surface）。
     * 已在 main 上由调用方派发。
     */
    private fun onGlChanged(available: Boolean) {
        main.post {
            if (!armed || supplyFps == 0 || encoder.currentFps() == 0) return@post
            val tag = policy.logTag
            if (available) {
                if (!policy.canRecaptureCodec()) {
                    Log.w(tag, "video feed skip GL rebind — wire is feeding")
                    return@post
                }
                cancelRebindRetry()
                bindGlOrTee(supplyFps, forceFreshSurface = true)
            } else {
                bindGlOrTee(supplyFps)
            }
        }
    }

    private var rebindRetries = 0

    private val rebindRunnable = object : Runnable {
        override fun run() {
            if (!armed) return
            if (!policy.canRecaptureCodec()) {
                Log.w(policy.logTag, "GL rebind skip — wire is feeding")
                return
            }
            if (session.isEncoderBound()) {
                rebindRetries = 0
                return
            }
            rebindRetries++
            if (rebindRetries > GL_REBIND_MAX) {
                Log.w(
                    policy.logTag,
                    "GL rebind gave up after $GL_REBIND_MAX tries — still $FEED_TEE",
                )
                return
            }
            Log.i(policy.logTag, "GL rebind retry $rebindRetries/$GL_REBIND_MAX")
            bindGlOrTee(supplyFps, forceFreshSurface = true)
        }
    }

    private fun scheduleRebindRetry() {
        main.removeCallbacks(rebindRunnable)
        if (!armed) return
        main.postDelayed(rebindRunnable, GL_REBIND_DELAY_MS)
    }

    private fun cancelRebindRetry() {
        rebindRetries = 0
        main.removeCallbacks(rebindRunnable)
    }

    companion object {
        const val FEED_GL = "gl-compositor"
        const val FEED_TEE = "tee-canvas"
        const val FEED_IDLE = "idle"

        /** 等 Host GL 就绪（不代劳 boot——boot 尺寸是协议知识）。 */
        private const val GL_WAIT_MS = 5_000L

        /** attach GL 的尝试次数（与原 CarPlay 路径一致）。 */
        private const val GL_BIND_MAX = 3

        /** tee 回退后重挂 GL 的节拍与上限（GL 起不来就停在测试图案，由上层策略收尾）。 */
        private const val GL_REBIND_DELAY_MS = 1_000L
        private const val GL_REBIND_MAX = 15

        /** 工作线程等 main 上编解码器动作的上限（超了音频会领先画面）。 */
        private const val ARM_SYNC_WAIT_MS = 8_000L
    }
}
