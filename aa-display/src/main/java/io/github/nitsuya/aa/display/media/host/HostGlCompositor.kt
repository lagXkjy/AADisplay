package io.github.nitsuya.aa.display.media.host

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.Drawable
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.R
import io.github.nitsuya.aa.display.media.host.gles.EglCore
import io.github.nitsuya.aa.display.media.host.gles.EglWindowSurface
import io.github.nitsuya.aa.display.media.host.gles.GlUtil
import io.github.nitsuya.aa.display.ui.aa.split.SplitPane
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * GPU zero-copy Host compositor: dual VirtualDisplay → [SurfaceTexture] (OES) → GLES
 * split composite → MediaCodec [createInputSurface] at a fixed supply cadence.
 *
 * Replaces the CPU ImageReader → sticky Bitmap path that capped content refresh ≈30 Hz
 * and starved the Canvas pump. Render owns the encoder Surface exclusively while attached —
 * [FrameEgressTee] must not [HostVideoEncoder.encodeCanvas] the same surface.
 */
class HostGlCompositor(
    /**
     * CarPlay host only: fully-static hold. While the composed output cannot have
     * changed (no OES arrivals + unchanged chrome key), skip redraw + swapBuffers —
     * the C2 encoder then produces no output, the screen RTP pauses, and the HU keeps
     * the last decoded frame (audio RTP / control keep-alive stay independent). AAP
     * keeps the legacy always-swap behavior (USB repeat history). Default off.
     */
    private val staticHold: Boolean = false,
) {
    /** (targetFps, actualFps) after each 10 s window window. */
    var onRateReport: ((Int, Float) -> Unit)? = null

    private val running = AtomicBoolean(false)
    private val encoderAttached = AtomicBoolean(false)
    private val primarySurfaceRef = AtomicReference<Surface?>(null)
    private val secondarySurfaceRef = AtomicReference<Surface?>(null)

    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    private var eglCore: EglCore? = null
    private var offscreenSurface: android.opengl.EGLSurface? = null
    private var encoderWindow: EglWindowSurface? = null

    private var texIds = intArrayOf(0, 0)
    private var surfaceTextures = arrayOfNulls<SurfaceTexture>(2)
    private var paneSurfaces = arrayOfNulls<Surface>(2)
    private val frameAvailable = booleanArrayOf(false, false)
    private val texMatrix = FloatArray(16)

    private var oesProgram = 0
    private var tex2dProgram = 0
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uMvpLoc = -1
    private var uTexMatrixLoc = -1
    private var aPositionLoc2d = -1
    private var aTexCoordLoc2d = -1
    private var uMvpLoc2d = -1
    private var uTexMatrixLoc2d = -1

    private var overlayTexId = 0
    private var overlayBitmap: Bitmap? = null
    /**
     * HID cursor: own small texture + quad, NOT part of the overlay atlas. A moving tip
     * used to change [ChromeKey] every tick → full 720p Canvas redraw + ~3.7 MB
     * texImage2D; now only a ~16 KB sprite re-upload on ticks where the tip moved.
     */
    private var cursorTexId = 0
    private var cursorBitmap: Bitmap? = null
    private var cursorGpuSynced = false
    private var lastCursorX = Int.MIN_VALUE
    private var lastCursorY = Int.MIN_VALUE
    private val cursorQuadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
    /**
     * True after the GPU overlay texture matches [overlayBitmap]. Cleared on GL recreate /
     * bitmap resize so the first chrome frame always uploads.
     */
    private var chromeGpuSynced = false
    /** Last chrome content signature that was drawn + uploaded; skip idle full-frame uploads. */
    private var lastChromeKey: ChromeKey? = null
    private val imeChipLayout = RectF()
    /** Last pulled shell state; reused on quiet ticks that skip the Binder pull ([dueForHidPull]). */
    private var lastHidState = HidShellPull()
    /** Ticks since the last shell pull; armed so the first tick always pulls. */
    private var quietTicks = QUIET_PULL_TICKS
    /** Phone BT mouse sprite (Lucide); loaded once when [bindHidCursorDrawable] is called. */
    private var hidCursorDrawable: Drawable? = null
    private var lastHidOpenRecentsSeq = Float.NaN
    private var lastHidFlipSeq = Float.NaN
    private val mainHandler = Handler(Looper.getMainLooper())

    private var encodeWidth = HostEncodeConsts.ENCODE_WIDTH
    private var encodeHeight = HostEncodeConsts.ENCODE_HEIGHT
    /**
     * HUIG content rect inside the codec frame (margins cropped by the HU).
     * VD / chrome / touch use [layoutWidth]×[layoutHeight]; encoder stays full size.
     */
    @Volatile private var contentLeft = 0
    @Volatile private var contentTop = 0
    @Volatile private var layoutWidth = 0
    @Volatile private var layoutHeight = 0
    /** Matches [SplitDisplayController.mDensityDpi] so divider / pane strips == VD buffers. */
    @Volatile
    private var densityDpi: Int = 160
    private val paneBufferW = intArrayOf(0, 0)
    private val paneBufferH = intArrayOf(0, 0)
    /** Negotiated / attachEncoder supply rate (HU preference). */
    private var fps = HostEncodeConsts.DEFAULT_VIDEO_FPS
    /**
     * Congestion / thermal pressure cap from the session (0 = unset).
     * [effectiveFps] = min(negotiated, pressure, contentCap).
     */
    @Volatile
    private var pressureFps = 0
    /** True while OES content arrival stays well below negotiated 60 Hz. */
    @Volatile
    private var contentLimited = false
    private var frameIntervalMs = 1_000L / HostEncodeConsts.DEFAULT_VIDEO_FPS
    /** Last EGL presentation time submitted to the encoder surface (ns). */
    private var lastPtsNs = 0L

    private val deliveredFrames = AtomicInteger(0)
    private var windowStart = 0L
    private var rateLogTick = 0

    /** Per-pane OES arrival counts for the current content-cadence window. */
    private val oesPaneArrivals = intArrayOf(0, 0)
    private var contentWindowStart = 0L
    private var contentSlowWindows = 0
    private var contentFastWindows = 0

    /** True while the pump is in fully-static hold (no frame presented to the encoder). */
    @Volatile
    private var staticHoldActive = false
    private var staticTicks = 0


    /**
     * Pending forced frames. Bumped from any thread on layout / encoder changes
     * (AtomicInteger); consumed (getAndSet(0)) only on the GL thread in [drawFrame].
     */
    private val forceFrames = AtomicInteger(0)

    private val mvpMatrix = FloatArray(16)
    private val identityTex = GlUtil.IDENTITY_MATRIX.copyOf()

    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(FULL_RECT.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(FULL_RECT)
            position(0)
        }
    private val texCoordBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(TEX_COORDS)
            position(0)
        }
    /**
     * Canvas (picker / Recents / chrome) is top-down in bitmap space; after
     * [GLUtils.texImage2D] + MediaCodec, it needs a V flip relative to OES panes
     * (which already stand upright via SurfaceTexture transform alone).
     */
    private val overlayTexCoordBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(TEX_COORDS_FLIPPED.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(TEX_COORDS_FLIPPED)
            position(0)
        }

    private val renderTick = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val handler = renderHandler ?: return
            val tickStart = SystemClock.uptimeMillis()
            try {
                drawFrame()
            } catch (e: Throwable) {
                Log.e(HostEncodeConsts.TAG, "HostGlCompositor draw failed", e)
            }
            // 帧率上报会直接跑协议回调（降帧 / 自适应码率策略）：它抛错不得带走这一拍
            // 的重投递，也不得让单条 GL pump 死（画面从此冻结，门面还以为 feed=gl）。
            try {
                evaluateRate()
            } catch (e: Throwable) {
                Log.e(HostEncodeConsts.TAG, "HostGlCompositor rate report failed", e)
            }
            if (!running.get()) return
            val nextAt = tickStart + frameIntervalMs
            val delay = (nextAt - SystemClock.uptimeMillis()).coerceAtLeast(1L)
            handler.postDelayed(this, delay)
        }
    }

    fun primarySurface(): Surface? = primarySurfaceRef.get()
    fun secondarySurface(): Surface? = secondarySurfaceRef.get()
    fun isEncoderAttached(): Boolean = encoderAttached.get()

    /**
     * True while the GL pump is capped at [HostEncodeConsts.DEGRADED_VIDEO_FPS] because
     * VirtualDisplay content is arriving slower than negotiated 60 Hz (video apps).
     * Sessions must not treat the resulting under-delivery vs 60 as link failure.
     */
    fun isContentLimited(): Boolean = contentLimited

    /**
     * Session congestion / thermal pressure cap. Pass 0 to clear.
     * Does not recycle MediaCodec — only changes the GL tick interval.
     */
    fun setPressureFps(fps: Int) {
        val next = if (fps <= 0) 0 else fps.coerceIn(1, 120)
        if (pressureFps == next) return
        pressureFps = next
        val handler = renderHandler
        if (handler == null) {
            applyEffectiveFpsLocked()
            return
        }
        handler.post { applyEffectiveFpsLocked() }
    }

    /**
     * Boots the GL render thread, creates dual OES pane Surfaces for VirtualDisplay sinks.
     * Encoder binding happens later via [attachEncoder] once MediaCodec is ready.
     *
     * @param densityDpi same dpi passed to [CoreApi.onCreateSplitDisplay] so
     * [SplitPane.dividerPx] matches system_server pane sizing.
     */
    fun start(paneWidth: Int, paneHeight: Int, densityDpi: Int = 160) {
        if (!running.compareAndSet(false, true)) return
        this.densityDpi = densityDpi.coerceAtLeast(1)
        val thread = HandlerThread("carplay-gl-compose", Thread.MAX_PRIORITY).also { it.start() }
        // 兜底：HandlerThread 无自有 UEH 时，一次未接住的抛错会走默认 handler
        // (KillApplicationHandler) → 整个 AADisplay 进程被杀，画面 + 声音全没。
        // 这里只记日志，代价是这一路画面停摆（下次 SETUP / GL 事件可重建）。
        thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e ->
            Log.e(HostEncodeConsts.TAG, "HostGlCompositor render thread uncaught", e)
        }
        renderThread = thread
        val handler = Handler(thread.looper)
        renderHandler = handler
        val ready = CountDownLatch(1)
        var bootError: Throwable? = null
        handler.post {
            try {
                bootGl(paneWidth.coerceAtLeast(16), paneHeight.coerceAtLeast(16))
            } catch (e: Throwable) {
                bootError = e
                Log.e(HostEncodeConsts.TAG, "HostGlCompositor boot failed", e)
                running.set(false)
                // The caller drops this compositor on the thrown error — release the
                // partially-created GL state and quit the render thread, which would
                // otherwise leak a live looper thread per failed boot.
                try {
                    releaseGl()
                } catch (_: Throwable) {
                }
                thread.quitSafely()
            } finally {
                ready.countDown()
            }
        }
        ready.await(3, TimeUnit.SECONDS)
        bootError?.let { throw it }
        if (!running.get()) return
        activeInstance = this
        // Do not start the 60 Hz renderTick until [attachEncoder] — Host can warm
        // dual OES panes without burning GPU while waiting for screen SETUP.
        windowStart = SystemClock.uptimeMillis()
        Log.i(
            HostEncodeConsts.TAG,
            "HostGlCompositor start panes=${paneWidth}x$paneHeight dpi=${this.densityDpi} " +
                "primary=${primarySurfaceRef.get() != null}",
        )
    }

    /** Keep in lockstep with VD dpi after a status-page override. */
    /** Load Lucide pointer once for Host chrome overlay (phone BT mouse). */
    fun bindHidCursorDrawable(context: Context) {
        if (hidCursorDrawable != null) return
        hidCursorDrawable = runCatching {
            ContextCompat.getDrawable(context.applicationContext, R.drawable.ic_hid_cursor_pointer)
                ?.mutate()
        }.getOrNull()
    }

    fun updateDensityDpi(dpi: Int) {
        densityDpi = dpi.coerceAtLeast(1)
        forceFrames.addAndGet(2)
    }

    fun currentDensityDpi(): Int = densityDpi

    /**
     * Place dual-pane + chrome inside the HU-visible content rect of the encode
     * buffer. Pass zeros / full encode size when the HU reports no margins.
     */
    fun setContentRect(left: Int, top: Int, width: Int, height: Int) {
        contentLeft = left.coerceAtLeast(0)
        contentTop = top.coerceAtLeast(0)
        layoutWidth = width.coerceAtLeast(0)
        layoutHeight = height.coerceAtLeast(0)
        forceFrames.addAndGet(3)
        Log.i(
            HostEncodeConsts.TAG,
            "HostGlCompositor contentRect=${contentLeft},${contentTop} " +
                "${layoutW()}x${layoutH()} encode=${encodeWidth}x$encodeHeight",
        )
    }

    private fun layoutW(): Int =
        layoutWidth.takeIf { it > 0 }?.coerceAtMost(encodeWidth) ?: encodeWidth

    private fun layoutH(): Int =
        layoutHeight.takeIf { it > 0 }?.coerceAtMost(encodeHeight) ?: encodeHeight

    /**
     * Keep OES [SurfaceTexture] default buffers in lockstep with VD pane sizes after a
     * ratio settle. Without this, grow-side panes keep producing at the old buffer size
     * and DiPlay stretches UI vs video (ADB: VD/Window already match, image still wrong).
     */
    fun syncPaneBuffers(primaryW: Int, secondaryW: Int, height: Int) {
        val handler = renderHandler ?: return
        val pw = primaryW.coerceAtLeast(1)
        val sw = secondaryW.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        handler.post {
            applyPaneBufferSize(0, pw, h)
            applyPaneBufferSize(1, sw, h)
            forceFrames.addAndGet(3)
        }
    }

    /**
     * Binds [surface] as the GLES draw target. Runs on the GL thread and waits so callers
     * can detect [eglCreateWindowSurface] failures (e.g. Surface previously CPU-fed via
     * [Surface.lockCanvas]) and mint a fresh MediaCodec input Surface.
     *
     * @return true when the encoder window is live
     */
    fun attachEncoder(surface: Surface, width: Int, height: Int, fps: Int): Boolean {
        val handler = renderHandler ?: return false
        val ok = AtomicBoolean(false)
        val run = Runnable {
            try {
                detachEncoderLocked()
                encodeWidth = width.coerceAtLeast(16)
                encodeHeight = height.coerceAtLeast(16)
                this.fps = fps.coerceIn(1, 120)
                // Keep an existing pressure cap across re-attach (AAP congestion); reset
                // content cadence so a fresh stream re-measures OES arrival.
                contentLimited = false
                contentSlowWindows = 0
                contentFastWindows = 0
                oesPaneArrivals[0] = 0
                oesPaneArrivals[1] = 0
                contentWindowStart = SystemClock.uptimeMillis()
                applyEffectiveFpsLocked()
                val core = eglCore ?: return@Runnable
                encoderWindow = EglWindowSurface(core, surface)
                encoderAttached.set(true)
                deliveredFrames.set(0)
                lastPtsNs = 0L
                forceFrames.set(2)
                lastHidState = HidShellPull()
                quietTicks = QUIET_PULL_TICKS
                windowStart = SystemClock.uptimeMillis()
                handler.removeCallbacks(renderTick)
                handler.post(renderTick)
                ok.set(true)
                Log.i(
                    HostEncodeConsts.TAG,
                    "HostGlCompositor attachEncoder ${encodeWidth}x$encodeHeight@${this.fps}fps",
                )
            } catch (e: Throwable) {
                Log.e(HostEncodeConsts.TAG, "HostGlCompositor attachEncoder failed", e)
                encoderAttached.set(false)
                ok.set(false)
            }
        }
        if (Looper.myLooper() == handler.looper) {
            run.run()
        } else {
            val done = CountDownLatch(1)
            handler.post {
                try {
                    run.run()
                } finally {
                    done.countDown()
                }
            }
            if (!done.await(2, TimeUnit.SECONDS)) {
                Log.e(HostEncodeConsts.TAG, "HostGlCompositor attachEncoder timed out")
                return false
            }
        }
        return ok.get()
    }

    fun detachEncoder() {
        val handler = renderHandler
        if (handler == null) {
            encoderAttached.set(false)
            return
        }
        val done = CountDownLatch(1)
        handler.post {
            try {
                detachEncoderLocked()
            } finally {
                done.countDown()
            }
        }
        done.await(1, TimeUnit.SECONDS)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        if (activeInstance === this) activeInstance = null
        val handler = renderHandler
        val thread = renderThread
        if (handler != null) {
            val done = CountDownLatch(1)
            handler.post {
                try {
                    handler.removeCallbacks(renderTick)
                    releaseGl()
                } catch (e: Throwable) {
                    Log.w(HostEncodeConsts.TAG, "HostGlCompositor release failed", e)
                } finally {
                    done.countDown()
                }
            }
            done.await(2, TimeUnit.SECONDS)
            thread?.quitSafely()
        }
        renderHandler = null
        renderThread = null
        primarySurfaceRef.set(null)
        secondarySurfaceRef.set(null)
        encoderAttached.set(false)
        onRateReport = null
        pressureFps = 0
        contentLimited = false
        contentSlowWindows = 0
        contentFastWindows = 0
        oesPaneArrivals[0] = 0
        oesPaneArrivals[1] = 0
        contentWindowStart = 0L
        lastHidState = HidShellPull()
        quietTicks = QUIET_PULL_TICKS
        hidCursorDrawable = null
        lastHidOpenRecentsSeq = Float.NaN
        lastHidFlipSeq = Float.NaN
        Log.i(HostEncodeConsts.TAG, "HostGlCompositor stopped")
    }

    /** min(negotiated, pressure, contentCap) — GL tick + PTS step use this. */
    private fun effectiveFps(): Int {
        val pressure = pressureFps.takeIf { it > 0 } ?: fps
        val contentCap = if (contentLimited) HostEncodeConsts.DEGRADED_VIDEO_FPS else fps
        return minOf(fps, pressure, contentCap).coerceIn(1, 120)
    }

    private fun applyEffectiveFpsLocked() {
        val eff = effectiveFps()
        frameIntervalMs = (1_000L / eff).coerceAtLeast(1L)
    }

    private fun bootGl(paneWidth: Int, paneHeight: Int) {
        val core = EglCore(flags = EglCore.FLAG_RECORDABLE)
        eglCore = core
        val offscreen = core.createOffscreenSurface(16, 16)
        offscreenSurface = offscreen
        core.makeCurrent(offscreen)

        oesProgram = GlUtil.createProgramOes()
        tex2dProgram = GlUtil.createProgram2d()
        if (oesProgram == 0 || tex2dProgram == 0) {
            throw RuntimeException("GLES program link failed")
        }
        aPositionLoc = GLES20.glGetAttribLocation(oesProgram, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(oesProgram, "aTextureCoord")
        uMvpLoc = GLES20.glGetUniformLocation(oesProgram, "uMVPMatrix")
        uTexMatrixLoc = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix")
        aPositionLoc2d = GLES20.glGetAttribLocation(tex2dProgram, "aPosition")
        aTexCoordLoc2d = GLES20.glGetAttribLocation(tex2dProgram, "aTextureCoord")
        uMvpLoc2d = GLES20.glGetUniformLocation(tex2dProgram, "uMVPMatrix")
        uTexMatrixLoc2d = GLES20.glGetUniformLocation(tex2dProgram, "uTexMatrix")

        for (i in 0..1) {
            val texId = GlUtil.createExternalTexture()
            texIds[i] = texId
            val st = SurfaceTexture(texId)
            st.setDefaultBufferSize(paneWidth, paneHeight)
            paneBufferW[i] = paneWidth
            paneBufferH[i] = paneHeight
            st.setOnFrameAvailableListener({
                synchronized(frameAvailable) { frameAvailable[i] = true }
            }, renderHandler)
            surfaceTextures[i] = st
            val surface = Surface(st)
            paneSurfaces[i] = surface
            if (i == 0) primarySurfaceRef.set(surface) else secondarySurfaceRef.set(surface)
        }
        overlayTexId = GlUtil.createTexture2d()
        cursorTexId = GlUtil.createTexture2d()
        cursorGpuSynced = false
        chromeGpuSynced = false
        lastChromeKey = null
    }

    private fun applyPaneBufferSize(pane: Int, width: Int, height: Int) {
        if (pane !in 0..1) return
        if (paneBufferW[pane] == width && paneBufferH[pane] == height) return
        val st = surfaceTextures[pane] ?: return
        try {
            st.setDefaultBufferSize(width, height)
            paneBufferW[pane] = width
            paneBufferH[pane] = height
            Log.i(
                HostEncodeConsts.TAG,
                "HostGlCompositor pane[$pane] buffer → ${width}x$height",
            )
        } catch (e: Throwable) {
            Log.w(HostEncodeConsts.TAG, "pane[$pane] setDefaultBufferSize failed", e)
        }
    }

    /** Same math as [io.github.nitsuya.aa.display.ui.aa.split.SplitVdLifecycle.computePaneSizes]. */
    private fun splitStripSizes(ratio: Float): Pair<Int, Int> {
        val (left, _, right) = HostChromePainter.splitStrip(layoutW(), ratio, densityDpi)
        return left to right
    }

    private fun detachEncoderLocked() {
        renderHandler?.removeCallbacks(renderTick)
        try {
            encoderWindow?.release()
        } catch (_: Throwable) {
        }
        encoderWindow = null
        encoderAttached.set(false)
        // Keep a current context so SurfaceTexture updateTexImage still works.
        offscreenSurface?.let { eglCore?.makeCurrent(it) }
    }

    private fun releaseGl() {
        detachEncoderLocked()
        for (i in 0..1) {
            try {
                paneSurfaces[i]?.release()
            } catch (_: Throwable) {
            }
            paneSurfaces[i] = null
            try {
                surfaceTextures[i]?.release()
            } catch (_: Throwable) {
            }
            surfaceTextures[i] = null
            if (texIds[i] != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(texIds[i]), 0)
                texIds[i] = 0
            }
        }
        if (overlayTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(overlayTexId), 0)
            overlayTexId = 0
        }
        if (cursorTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(cursorTexId), 0)
            cursorTexId = 0
        }
        overlayBitmap?.recycle()
        overlayBitmap = null
        cursorBitmap?.recycle()
        cursorBitmap = null
        chromeGpuSynced = false
        lastChromeKey = null
        if (oesProgram != 0) {
            GLES20.glDeleteProgram(oesProgram)
            oesProgram = 0
        }
        if (tex2dProgram != 0) {
            GLES20.glDeleteProgram(tex2dProgram)
            tex2dProgram = 0
        }
        offscreenSurface?.let {
            try {
                eglCore?.releaseSurface(it)
            } catch (_: Throwable) {
            }
        }
        offscreenSurface = null
        try {
            eglCore?.release()
        } catch (_: Throwable) {
        }
        eglCore = null
    }

    private fun drawFrame() {
        // Drain pending OES frames even when encoder is not yet attached (avoid queue stall).
        for (i in 0..1) {
            val pending = synchronized(frameAvailable) {
                val v = frameAvailable[i]
                frameAvailable[i] = false
                v
            }
            if (!pending) continue
            oesPaneArrivals[i]++
            try {
                surfaceTextures[i]?.updateTexImage()
            } catch (e: Throwable) {
                Log.w(HostEncodeConsts.TAG, "updateTexImage pane=$i failed", e)
            }
        }

        if (!encoderAttached.get()) return
        val window = encoderWindow ?: return

        // Quiet shell (no cursor / peel / Recents / picker / car-side gesture) pulls the
        // system_server snapshot every [QUIET_PULL_TICKS] ticks instead of every frame —
        // a static screen otherwise burns 2 Binder round trips per tick (120 IPC/s).
        // Edge events (openRecents / flip seqs) are delta-dispatched on pull, so the
        // catch-up pull just fires them a few ticks late.
        val hid = if (dueForHidPull()) {
            pullHidShellState().also { lastHidState = it }
        } else {
            lastHidState
        }
        val key = buildChromeKey(hid)
        // Consume layout/encoder force tokens even though we always redraw below.
        val forced = forceFrames.getAndSet(0) > 0
        // Fully-static detection: read arrival counters BEFORE [evaluateContentCadence]
        // (its 2 s window evaluation resets them). No OES frame + unchanged chrome +
        // no force token ⇒ the composite output is unchanged — safe to hold the buffer.
        val staticFrame = !forced && key == lastChromeKey &&
            oesPaneArrivals[0] == 0 && oesPaneArrivals[1] == 0
        // Content-cadence throttle (60→30 when VD apps produce slowly). Always redraw +
        // swap on each tick — EGL window surfaces are not BUFFER_PRESERVED, and
        // KEY_REPEAT_PREVIOUS_FRAME_AFTER previously starved HUs or flooded AAP USB.
        // Cheap wins stay: quiet HID pull + chrome dirty-region upload + tick interval.
        evaluateContentCadence(hid, key, forced)
        if (staticHold && staticFrame) {
            // Hold: no redraw, no swap. EGL back/front buffers keep the last frame
            // (we never swap while holding, so the app-owned buffer is untouched);
            // the encoder starves → no RTP video → HU keeps the last decoded frame.
            // Any OES arrival / chrome key change / force token exits on the next tick.
            staticTicks++
            if (staticTicks == STATIC_HOLD_TICKS && !staticHoldActive) {
                staticHoldActive = true
                Log.i(HostEncodeConsts.TAG, "static hold: encoder idle (no OES + static chrome ${staticTicks * (frameIntervalMs)}ms)")
            }
            return
        }
        if (staticHoldActive) {
            staticHoldActive = false
            Log.i(HostEncodeConsts.TAG, "static hold released (content / chrome change after ${staticTicks} ticks)")
        }
        staticTicks = 0
        window.makeCurrent()

        GLES20.glViewport(0, 0, encodeWidth, encodeHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val ox = contentLeft.coerceIn(0, (encodeWidth - 1).coerceAtLeast(0))
        val oy = contentTop.coerceIn(0, (encodeHeight - 1).coerceAtLeast(0))
        val lw = layoutW()
        val lh = layoutH()

        val fs = HostInputBridge.fullscreenPane
        val seamX: Int
        val chromeFullscreen: Boolean
        if (SplitPane.isFullscreenPane(fs) && HostInputBridge.peelPreviewActive) {
            // AA peel drawer: both VDs stay full-size; scissor reveals L/R strips.
            // Do not scale into strips (that is split-mode preview).
            val ratio = HostInputBridge.primaryRatio.coerceIn(0f, 1f)
            val gap = SplitPane.dividerPx(densityDpi)
            val usable = (lw - gap).coerceAtLeast(2)
            val leftW = (usable * ratio).toInt().coerceIn(0, usable)
            val rightW = (usable - leftW).coerceAtLeast(0)
            applyPaneBufferSize(0, lw, lh)
            applyPaneBufferSize(1, lw, lh)
            drawPeelClipPreview(ox, oy, lw, lh, leftW, gap, rightW)
            seamX = leftW + gap / 2
            // Morph peel tab → full split seam while dragging (AA setPeelDragSplitVisual).
            chromeFullscreen = false
        } else if (SplitPane.isFullscreenPane(fs)) {
            // Both VDs stay full-size while fullscreen (AA dual full buffers) so peel
            // can reveal the buried pane without a first-frame buffer resize flash.
            applyPaneBufferSize(0, lw, lh)
            applyPaneBufferSize(1, lw, lh)
            val paneIdx = if (fs == SplitPane.PRIMARY) 0 else 1
            drawPane(paneIdx, ox, oy, lw, lh)
            seamX = -1
            chromeFullscreen = true
        } else {
            val raw = HostInputBridge.primaryRatio.coerceIn(0f, 1f)
            val gap = SplitPane.dividerPx(densityDpi)
            val usable = (lw - gap).coerceAtLeast(2)
            // HID divider drag past 20/80: morph both full panes (peel-style) so the
            // seam can reach fullscreen-enter edges instead of hard-stopping.
            if (raw < SplitPane.MIN_RATIO || raw > SplitPane.MAX_RATIO) {
                val leftW = (usable * raw).toInt().coerceIn(0, usable)
                val rightW = (usable - leftW).coerceAtLeast(0)
                applyPaneBufferSize(0, lw, lh)
                applyPaneBufferSize(1, lw, lh)
                drawPeelClipPreview(ox, oy, lw, lh, leftW, gap, rightW)
                seamX = leftW + gap / 2
                chromeFullscreen = false
            } else {
                val (leftW, rightW) = splitStripSizes(raw)
                // Keep ST buffers == VD pane sizes (grow/shrink) every frame is cheap (no-op if same).
                applyPaneBufferSize(0, leftW, lh)
                applyPaneBufferSize(1, rightW, lh)
                drawPane(0, ox, oy, leftW, lh)
                drawPane(1, ox + leftW + gap, oy, rightW, lh)
                seamX = leftW + gap / 2
                chromeFullscreen = false
            }
        }
        drawChromeLayer(hid, key, seamX, chromeFullscreen, ox, oy, lw, lh)

        // Shared media clock (not a frame counter): audio RTP uses the same epoch so DiPlay
        // can keep lip-sync when audio SETUP starts after the encoder is already running.
        MediaClock.ensureRunning()
        val ptsNs = nextPresentationTimeNs()
        window.setPresentationTime(ptsNs)
        if (window.swapBuffers()) {
            deliveredFrames.incrementAndGet()
        } else {
            // Swap failed — force one redraw next tick so the frame is not lost.
            forceFrames.addAndGet(1)
        }
    }

    /**
     * Engage / release the content fps cap from OES arrival rate. Interactive chrome
     * (cursor, peel, Recents, picker, forced layout) temporarily lifts the cap so
     * overlays stay smooth.
     */
    private fun evaluateContentCadence(hid: HidShellPull, key: ChromeKey, forced: Boolean) {
        if (fps <= HostEncodeConsts.DEGRADED_VIDEO_FPS) {
            if (contentLimited) {
                contentLimited = false
                contentSlowWindows = 0
                contentFastWindows = 0
                applyEffectiveFpsLocked()
            }
            return
        }
        val interactive = forced ||
            hid.cursorVisible ||
            hid.peelPreview ||
            key.showPicker ||
            key.showRecents ||
            SplitPane.isValid(key.imePane)
        if (interactive) {
            contentSlowWindows = 0
            contentFastWindows = 0
            if (contentLimited) {
                contentLimited = false
                applyEffectiveFpsLocked()
            }
            // Still count arrivals so the next quiet window starts clean.
            oesPaneArrivals[0] = 0
            oesPaneArrivals[1] = 0
            contentWindowStart = SystemClock.uptimeMillis()
            return
        }
        val now = SystemClock.uptimeMillis()
        if (contentWindowStart == 0L) {
            contentWindowStart = now
            return
        }
        val dt = now - contentWindowStart
        if (dt < HostEncodeConsts.CONTENT_CADENCE_WINDOW_MS) return
        val contentFps = maxOf(oesPaneArrivals[0], oesPaneArrivals[1]) * 1000f / dt
        oesPaneArrivals[0] = 0
        oesPaneArrivals[1] = 0
        contentWindowStart = now
        when {
            contentFps < HostEncodeConsts.CONTENT_SLOW_FPS -> {
                contentSlowWindows++
                contentFastWindows = 0
                if (!contentLimited && contentSlowWindows >= HostEncodeConsts.CONTENT_SLOW_WINDOWS) {
                    contentLimited = true
                    applyEffectiveFpsLocked()
                    Log.i(
                        HostEncodeConsts.TAG,
                        "HostGlCompositor content ${"%.1f".format(contentFps)}fps → tick 30 " +
                            "(negotiated=$fps pressure=${pressureFps.takeIf { it > 0 } ?: "-"})",
                    )
                }
            }
            contentFps >= HostEncodeConsts.CONTENT_FAST_FPS -> {
                contentFastWindows++
                contentSlowWindows = 0
                if (contentLimited && contentFastWindows >= HostEncodeConsts.CONTENT_FAST_WINDOWS) {
                    contentLimited = false
                    applyEffectiveFpsLocked()
                    Log.i(
                        HostEncodeConsts.TAG,
                        "HostGlCompositor content ${"%.1f".format(contentFps)}fps → tick $fps",
                    )
                }
            }
            else -> {
                contentSlowWindows = 0
                contentFastWindows = 0
            }
        }
    }

    /** Strictly monotonic PTS for MediaCodec Surface input (avoids GraphicBufferSource drops). */
    private fun nextPresentationTimeNs(): Long {
        val clock = MediaClock.videoTimestampNs()
        val minStepNs = (1_000_000_000L / effectiveFps()).coerceAtLeast(1L)
        val next = when {
            lastPtsNs <= 0L -> clock.coerceAtLeast(minStepNs)
            clock > lastPtsNs -> clock
            else -> lastPtsNs + minStepNs
        }
        lastPtsNs = next
        return next
    }

    /**
     * Content signature for chrome / layout, built once per tick in [drawFrame]. The
     * seam formula mirrors [drawChromeLayer] (fullscreen = -1, else divider position)
     * so any visible layout / chrome change flips the skip decision.
     */
    private fun buildChromeKey(hid: HidShellPull): ChromeKey {
        val ox = contentLeft.coerceIn(0, (encodeWidth - 1).coerceAtLeast(0))
        val oy = contentTop.coerceIn(0, (encodeHeight - 1).coerceAtLeast(0))
        val lw = layoutW()
        val lh = layoutH()
        val gap = SplitPane.dividerPx(densityDpi)
        val usable = (lw - gap).coerceAtLeast(2)
        val fs = HostInputBridge.fullscreenPane
        val raw = HostInputBridge.primaryRatio.coerceIn(0f, 1f)
        val leftW = when {
            hid.peelPreview ->
                (usable * hid.peelRatio.coerceIn(0f, 1f)).toInt().coerceIn(0, usable)
            SplitPane.isFullscreenPane(fs) -> 0
            raw < SplitPane.MIN_RATIO || raw > SplitPane.MAX_RATIO ->
                (usable * raw).toInt().coerceIn(0, usable)
            else -> splitStripSizes(raw).first
        }
        val seam = if (SplitPane.isFullscreenPane(fs) && !hid.peelPreview) -1 else leftW + gap / 2
        return ChromeKey(
            seam = seam,
            fullscreen = if (hid.peelPreview) false else SplitPane.isFullscreenPane(fs),
            ox = ox,
            oy = oy,
            lw = lw,
            lh = lh,
            dpi = densityDpi,
            showPicker = HostAppPickerOverlay.isVisible(),
            showRecents = HostRecentsOverlay.isVisible(),
            imePane = HostImeChip.pane,
            imeLabel = HostImeChip.label,
            ratioQ = (HostInputBridge.primaryRatio * 1000f).toInt(),
            peelQ = if (hid.peelPreview) (hid.peelRatio * 1000f).toInt() else -1,
        )
    }

    /**
     * Fullscreen peel drag preview: draw both panes at content size and
     * scissor to L/R strips (Host peel preview).
     * Window scissor origin is bottom-left.
     */
    private fun drawPeelClipPreview(
        ox: Int,
        oy: Int,
        lw: Int,
        lh: Int,
        leftW: Int,
        gap: Int,
        rightW: Int,
    ) {
        // Buffer Y grows down; GL scissor Y grows up from the bottom of the encode frame.
        val scissorY = (encodeHeight - oy - lh).coerceAtLeast(0)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        if (leftW > 0) {
            GLES20.glScissor(ox, scissorY, leftW, lh)
            drawPane(0, ox, oy, lw, lh)
        }
        if (rightW > 0) {
            val x = (ox + leftW + gap).coerceAtMost(ox + lw)
            val w = rightW.coerceAtMost((ox + lw - x).coerceAtLeast(0))
            if (w > 0) {
                GLES20.glScissor(x, scissorY, w, lh)
                drawPane(1, ox, oy, lw, lh)
            }
        }
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
    }

    private fun drawPane(pane: Int, x: Int, y: Int, w: Int, h: Int) {
        val texId = texIds[pane]
        if (texId == 0) return
        val st = surfaceTextures[pane] ?: return
        // SurfaceTexture transform already includes the VD buffer orientation; an extra
        // flipV here inverted apps on DiPlay while Canvas chrome/picker stayed mismatched.
        st.getTransformMatrix(texMatrix)

        // NDC for this pane strip inside the full encode frame (Y: buffer-top → NDC +1).
        val left = (x.toFloat() / encodeWidth) * 2f - 1f
        val right = ((x + w).toFloat() / encodeWidth) * 2f - 1f
        val top = 1f - (y.toFloat() / encodeHeight) * 2f
        val bottom = 1f - ((y + h).toFloat() / encodeHeight) * 2f
        Matrix.setIdentityM(mvpMatrix, 0)
        // Scale+translate unit quad (-1..1) into pane NDC.
        val sx = (right - left) / 2f
        val sy = (top - bottom) / 2f
        val tx = (right + left) / 2f
        val ty = (top + bottom) / 2f
        Matrix.translateM(mvpMatrix, 0, tx, ty, 0f)
        Matrix.scaleM(mvpMatrix, 0, sx, sy, 1f)

        GLES20.glUseProgram(oesProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniformMatrix4fv(uMvpLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 8, vertexBuffer)
        texCoordBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 8, texCoordBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    /**
     * Divider / peel (always) + Recents / picker overlays into one Canvas texture.
     * [seamX] is local to the content rect; &lt; 0 means fullscreen peel mode.
     * Drawn into the content rect of the encode frame so HU margin crop keeps chrome aligned.
     *
     * Also pulls [CoreApi.getHidCursorOverlay] each frame (AaDisplayActivity poll replacement):
     * phone BT cursor tip, locked-peel preview, Recents open, live split ratio / fullscreen.
     *
     * Idle frames (static divider / peel, no cursor, no shell overlay) reuse the previous
     * GPU texture — skip Canvas clear/redraw and the overlay upload entirely.
     * On a key change, always [android.opengl.GLUtils.texImage2D] the full overlay:
     * a prior texSubImage2D dirty-rect path fought GLUtils' Y flip + overlay
     * TEX_COORDS_FLIPPED (upside-down cursor, trails, seam stuck). Recents / picker
     * and quiet-shell Binder decimation still carry the win; cursor bandwidth is
     * secondary to a correct atlas.
     */
    private fun drawChromeLayer(
        hid: HidShellPull,
        key: ChromeKey,
        seamX: Int,
        fullscreen: Boolean,
        ox: Int,
        oy: Int,
        lw: Int,
        lh: Int,
    ) {
        val showPicker = key.showPicker
        val showRecents = key.showRecents
        val chromeFs = if (hid.peelPreview) false else fullscreen
        val chromeSeam = if (hid.peelPreview) {
            val gap = SplitPane.dividerPx(densityDpi)
            val usable = (lw - gap).coerceAtLeast(2)
            val leftW = (usable * hid.peelRatio.coerceIn(0f, 1f)).toInt().coerceIn(0, usable)
            leftW + gap / 2
        } else {
            seamX
        }
        val imePane = key.imePane
        val imeLabel = key.imeLabel
        val bmp = ensureOverlayBitmap()
        val liveShell = showPicker || showRecents
        val dirty = liveShell ||
            !chromeGpuSynced ||
            key != lastChromeKey
        if (dirty) {
            val canvas = Canvas(bmp)
            canvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
            canvas.withTranslation(ox.toFloat(), oy.toFloat()) {
              if (chromeFs) {
                  HostChromePainter.drawPeelTab(canvas, lw, lh)
              } else if (chromeSeam >= 0) {
                  HostChromePainter.drawSplitDivider(canvas, lw, lh, chromeSeam)
              }
              if (!showRecents && !showPicker && SplitPane.isValid(imePane)) {
                  if (HostChromePainter.layoutHideImeChip(
                          imeChipLayout,
                          lw,
                          lh,
                          densityDpi,
                          imePane,
                          chromeFs,
                          HostInputBridge.primaryRatio,
                          imeLabel,
                      )
                  ) {
                      HostChromePainter.drawHideImeChip(
                          canvas,
                          imeChipLayout,
                          densityDpi,
                          imeLabel,
                      )
                  }
              }
              if (showRecents) {
                  HostRecentsOverlay.draw(canvas, lw, lh)
              }
              if (showPicker) {
                  HostAppPickerOverlay.draw(canvas, lw, lh)
              }
              // HID cursor is NOT painted here — it is a separate small texture quad
              // ([drawHidCursorLayer]) so tip movement does not dirty the full atlas.
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
            android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            lastChromeKey = key
            chromeGpuSynced = true
        }

        Matrix.setIdentityM(mvpMatrix, 0)
        GLES20.glUseProgram(tex2dProgram)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
        GLES20.glUniformMatrix4fv(uMvpLoc2d, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc2d, 1, false, identityTex, 0)
        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc2d)
        GLES20.glVertexAttribPointer(aPositionLoc2d, 2, GLES20.GL_FLOAT, false, 8, vertexBuffer)
        overlayTexCoordBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc2d)
        GLES20.glVertexAttribPointer(aTexCoordLoc2d, 2, GLES20.GL_FLOAT, false, 8, overlayTexCoordBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc2d)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc2d)
        // Cursor quad above the overlay (same identity tex matrix + flipped V coords).
        if (hid.cursorVisible) {
            drawHidCursorLayer(hid.cursorX, hid.cursorY, ox, oy)
        }
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    /**
     * Phone BT mouse tip as its own small GL texture + quad. Re-uploads the ~16 KB
     * sprite only on ticks where the quantized tip moved (or dpi / GL changed); a
     * still cursor costs one quad draw. Tip is in content-local px; [ox]/[oy] map it
     * into the encode frame (same space as the overlay).
     */
    private fun drawHidCursorLayer(cursorX: Float, cursorY: Float, ox: Int, oy: Int) {
        val d = densityDpi.coerceAtLeast(160) / 160f
        val sizePx = (HostChromePainter.CURSOR_SIZE_DP * d).toInt().coerceAtLeast(1)
        val qX = cursorX.toInt()
        val qY = cursorY.toInt()
        val moved = qX != lastCursorX || qY != lastCursorY
        val bmp = ensureCursorBitmap(sizePx)
        if (moved || !cursorGpuSynced) {
            if (cursorTexId == 0) return
            bmp.eraseColor(android.graphics.Color.TRANSPARENT)
            HostChromePainter.drawHidCursor(
                Canvas(bmp),
                HostChromePainter.HOTSPOT_X_DP * d,
                HostChromePainter.HOTSPOT_Y_DP * d,
                densityDpi,
                hidCursorDrawable,
            )
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, cursorTexId)
            android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            lastCursorX = qX
            lastCursorY = qY
            cursorGpuSynced = true
        }

        val tipX = ox + qX
        val tipY = oy + qY
        val left = tipX - HostChromePainter.HOTSPOT_X_DP * d
        val top = tipY - HostChromePainter.HOTSPOT_Y_DP * d
        val w = sizePx
        val h = sizePx
        // NDC in the full encode frame (mirrors [drawPane]; Y: buffer-top → NDC +1).
        val nLeft = left / encodeWidth * 2f - 1f
        val nRight = (left + w) / encodeWidth * 2f - 1f
        val nTop = 1f - top / encodeHeight * 2f
        val nBottom = 1f - (top + h) / encodeHeight * 2f
        cursorQuadBuffer.rewind()
        cursorQuadBuffer.put(nLeft).put(nBottom)
        cursorQuadBuffer.put(nRight).put(nBottom)
        cursorQuadBuffer.put(nLeft).put(nTop)
        cursorQuadBuffer.put(nRight).put(nTop)
        cursorQuadBuffer.position(0)
        Matrix.setIdentityM(mvpMatrix, 0)
        GLES20.glUseProgram(tex2dProgram)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, cursorTexId)
        GLES20.glUniformMatrix4fv(uMvpLoc2d, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc2d, 1, false, identityTex, 0)
        GLES20.glEnableVertexAttribArray(aPositionLoc2d)
        GLES20.glVertexAttribPointer(aPositionLoc2d, 2, GLES20.GL_FLOAT, false, 8, cursorQuadBuffer)
        overlayTexCoordBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc2d)
        GLES20.glVertexAttribPointer(aTexCoordLoc2d, 2, GLES20.GL_FLOAT, false, 8, overlayTexCoordBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc2d)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc2d)
    }

    private fun ensureCursorBitmap(sizePx: Int): Bitmap {
        val existing = cursorBitmap
        if (existing != null && !existing.isRecycled && existing.width == sizePx) {
            return existing
        }
        existing?.recycle()
        val bmp = createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).also {
            cursorBitmap = it
        }
        cursorGpuSynced = false
        return bmp
    }

    /**
     * Content signature for chrome dirty upload. The HID cursor is not part of it —
     * tip movement redraws only the small cursor texture ([drawHidCursorLayer]), never
     * the full overlay atlas.
     */
    private data class ChromeKey(
        val seam: Int,
        val fullscreen: Boolean,
        val ox: Int,
        val oy: Int,
        val lw: Int,
        val lh: Int,
        val dpi: Int,
        val showPicker: Boolean,
        val showRecents: Boolean,
        val imePane: Int,
        val imeLabel: String,
        val ratioQ: Int,
        val peelQ: Int,
    )

    private fun ensureOverlayBitmap(): Bitmap {
        val existing = overlayBitmap
        if (existing != null &&
            !existing.isRecycled &&
            existing.width == encodeWidth &&
            existing.height == encodeHeight
        ) {
            return existing
        }
        existing?.recycle()
        chromeGpuSynced = false
        cursorGpuSynced = false
        lastChromeKey = null
        forceFrames.addAndGet(2)
        return createBitmap(encodeWidth, encodeHeight, Bitmap.Config.ARGB_8888).also {
            overlayBitmap = it
        }
    }

    private data class HidShellPull(
        val cursorVisible: Boolean = false,
        val cursorX: Float = 0f,
        val cursorY: Float = 0f,
        val peelPreview: Boolean = false,
        val peelRatio: Float = 0.5f,
    )

    /**
     * Shell-state pull cadence: per frame while any interactive chrome is live (phone BT
     * cursor, peel preview, Recents / picker, car-side finger gesture); every
     * [QUIET_PULL_TICKS] ticks while quiet. A fully static screen then costs ~12 IPC/s
     * instead of 120.
     */
    private fun dueForHidPull(): Boolean {
        val s = lastHidState
        val active = s.cursorVisible || s.peelPreview ||
            HostRecentsOverlay.isVisible() || HostAppPickerOverlay.isVisible() ||
            HostInputBridge.isChromeGestureActive()
        if (active) {
            quietTicks = 0
            return true
        }
        if (quietTicks >= QUIET_PULL_TICKS) {
            quietTicks = 0
            return true
        }
        quietTicks++
        return false
    }

    /**
     * One Binder pull per *due* encode frame ([dueForHidPull] decimates quiet ticks) —
     * replaces AaDisplayActivity's 16 ms poll of [CoreApi.getHidCursorOverlay]. Applies
     * live split/fullscreen into [HostInputBridge] so phone HID chrome stays in sync
     * with VD sizes.
     *
     * Prefers the combined [CoreApi.hidShellSnapshot] (snapshot + drained shell touches
     * in one round trip). A pre-reboot system_server stub lacks it — fall back to the
     * legacy two-call path.
     */
    private fun pullHidShellState(): HidShellPull {
        var snap: FloatArray
        var shellTouches: FloatArray
        val combined = runCatching { CoreApi.hidShellSnapshot() }.getOrNull()
        if (combined != null && combined.size >= 11) {
            snap = combined
            shellTouches = if (combined.size > 11) combined.copyOfRange(11, combined.size) else FloatArray(0)
        } else {
            val s = runCatching { CoreApi.hidCursorOverlay }.getOrNull() ?: return HidShellPull()
            snap = s
            shellTouches = runCatching { CoreApi.drainHidShellTouches() }.getOrNull() ?: FloatArray(0)
        }
        dispatchHidShellTouches(shellTouches)
        if (HostRecentsOverlay.isVisible() || HostAppPickerOverlay.isVisible()) {
            val keys = runCatching { CoreApi.drainHidChromeKeys() }.getOrNull() ?: FloatArray(0)
            dispatchHidShellKeys(keys)
        }
        val fingerChrome = HostInputBridge.isChromeGestureActive()
        if (!fingerChrome && snap.size >= 11) {
            // Allow 0..1 so HID divider edge-drag preview can pass MIN/MAX.
            val ratio = snap[9].coerceIn(0f, 1f)
            val fs = snap[10].toInt()
            if (HostInputBridge.primaryRatio != ratio) {
                HostInputBridge.primaryRatio = ratio
            }
            if (HostInputBridge.fullscreenPane != fs) {
                HostInputBridge.fullscreenPane = fs
            }
        }
        if (snap.size >= 9 && snap[8] != lastHidOpenRecentsSeq) {
            lastHidOpenRecentsSeq = snap[8]
            // Seq starts at 0; only open on a real bump from system_server.
            if (snap[8] > 0f) {
                mainHandler.post { HostRecentsOverlay.open() }
            }
        }
        if (snap.size >= 8 && snap[6] != lastHidFlipSeq) {
            lastHidFlipSeq = snap[6]
            val pane = snap[7].toInt()
            if (snap[6] > 0f && SplitPane.isFullscreenPane(pane)) {
                HostInputBridge.fullscreenPane = pane
            }
        }
        val peel = snap.size >= 6 && snap[4] > 0.5f
        if (peel) {
            HostInputBridge.peelPreviewActive = true
            HostInputBridge.primaryRatio = snap[5].coerceIn(0f, 1f)
        } else if (HostInputBridge.peelPreviewActive && !fingerChrome) {
            // Clear HID-driven preview when system_server drops the bit; leave finger chrome alone.
            HostInputBridge.peelPreviewActive = false
        }
        return HidShellPull(
            cursorVisible = snap.isNotEmpty() && snap[0] > 0.5f,
            cursorX = snap.getOrElse(1) { 0f },
            cursorY = snap.getOrElse(2) { 0f },
            peelPreview = peel,
            peelRatio = if (peel) snap[5] else 0.5f,
        )
    }

    /**
     * Phone BT mouse → Host Recents / picker (replaces retired AaDisplay View inject).
     * Dispatch on main so overlay launch / dismiss stay ordered.
     */
    private fun dispatchHidShellTouches(touches: FloatArray) {
        if (touches.isEmpty()) return
        val copy = touches.copyOf()
        mainHandler.post {
            var i = 0
            while (i + 2 < copy.size) {
                val action = copy[i].toInt()
                val x = copy[i + 1].coerceIn(0f, 1f)
                val y = copy[i + 2].coerceIn(0f, 1f)
                i += 3
                runCatching { HostInputBridge.injectNormalized(x, y, action) }
            }
        }
    }

    /**
     * 飞鼠 remote d-pad / OK → Host Recents / picker focus + confirm (system_server
     * queues them while shell capture is on). Flat triplets: action, keyCode, repeat.
     * Only ACTION_DOWN (incl. repeats) are dispatched; the overlays are single-event.
     */
    private fun dispatchHidShellKeys(keys: FloatArray) {
        if (keys.isEmpty()) return
        val copy = keys.copyOf()
        mainHandler.post {
            var i = 0
            while (i + 2 < copy.size) {
                val action = copy[i].toInt()
                val keyCode = copy[i + 1].toInt()
                i += 3
                if (action != 0) continue
                if (HostAppPickerOverlay.isVisible()) {
                    runCatching { HostAppPickerOverlay.onKey(keyCode) }
                } else if (HostRecentsOverlay.isVisible()) {
                    runCatching { HostRecentsOverlay.onKey(keyCode) }
                }
            }
        }
    }

    private fun evaluateRate() {
        if (!encoderAttached.get()) return
        val now = SystemClock.uptimeMillis()
        val dt = now - windowStart
        if (dt < RATE_WINDOW_MS) return
        val actual = deliveredFrames.get() * 1000f / dt
        deliveredFrames.set(0)
        windowStart = now
        val eff = effectiveFps()
        if (staticHold && staticHoldActive) {
            // Hold ticks present nothing by design — report zero deficit so the session
            // does not degrade supply (pressure tick interval) for an apparent starvation.
            onRateReport?.invoke(eff, eff.toFloat())
            return
        }
        rateLogTick++
        if (rateLogTick % 3 == 0) {
            val extras = buildString {
                if (contentLimited) append(" contentCap")
                if (pressureFps > 0) append(" pressure=$pressureFps")
            }
            Log.i(
                HostEncodeConsts.TAG,
                "HostGlCompositor rate ~${"%.1f".format(actual)}fps " +
                    "target=$eff negotiated=$fps$extras",
            )
        }
        // Report effective tick target so sessions don't treat content-capped 30
        // as a failed 60 supply. Link degrade still uses drop counts separately.
        onRateReport?.invoke(eff, actual)
    }

    companion object {
        private const val RATE_WINDOW_MS = 10_000L
        /** Quiet-tick shell pull interval (60 fps → 5 Hz). Edge events catch up on the next pull. */
        private const val QUIET_PULL_TICKS = 12

        /** Fully-static ticks before the pump stops presenting to the encoder (~0.5 s at 60). */
        private const val STATIC_HOLD_TICKS = 30

        /** Live Host or AAP compositor — divider settle syncs pane buffers through this. */
        @Volatile
        private var activeInstance: HostGlCompositor? = null

        fun activeOrNull(): HostGlCompositor? = activeInstance

        // Full-screen triangle strip in NDC: x,y
        private val FULL_RECT = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f,
        )

        // Texture coords matching typical SurfaceTexture upright content after transform.
        private val TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
        )

        /** Canvas overlay only — flip V so picker/chrome match upright OES panes. */
        private val TEX_COORDS_FLIPPED = floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f,
        )
    }
}
