package io.github.nitsuya.aa.display.media.host

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.egress.ProjectionSessionGate
import io.github.nitsuya.aa.display.ui.aa.split.SplitPane
import io.github.nitsuya.aa.display.util.LastSplitStore
import io.github.nitsuya.aa.display.xposed.IVirtualDisplayCreatedListener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single process-scoped Host display session shared by AAP and wireless CarPlay.
 * Protocol packages must not duplicate this GL / split-VD choreography.
 */
internal class DefaultHostDisplaySession : HostDisplaySession {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val started = AtomicBoolean(false)
    private val bootLock = Any()

    @Volatile
    private var compositor: HostGlCompositor? = null

    @Volatile
    private var primarySurface: Surface? = null

    @Volatile
    private var secondarySurface: Surface? = null

    @Volatile
    private var displayId: Int = Display.INVALID_DISPLAY

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeOwnerKey: String = ""

    @Volatile
    private var activeHooks: HostSessionHooks = HostSessionHooks()

    /** Media facade rate report + GL availability edge (set once by EgressVideoFeed). */
    @Volatile
    private var glRateReport: ((Int, Float) -> Unit)? = null

    @Volatile
    private var glFeedListener: GlFeedListener? = null

    @Volatile
    private var pendingCreateW = 0

    @Volatile
    private var pendingCreateH = 0

    @Volatile
    private var pendingCreateDpi = 0

    @Volatile
    private var pendingCreateRatio = SplitPane.DEFAULT_RATIO

    /**
     * Content rect (insets + size) last applied to the GL compositor.
     * [pendingContentW] / [pendingContentH] <= 0 = full canvas (no margins).
     */
    private var pendingContentLeft = 0
    private var pendingContentTop = 0
    private var pendingContentW = 0
    private var pendingContentH = 0

    @Volatile
    private var encodeCanvasW = 0

    @Volatile
    private var encodeCanvasH = 0

    private var vdCreateRetries = 0

    private val vdCreateRetryRunnable = Runnable { retryCreateSplitDisplayIfNeeded() }

    private val syncLayoutRunnable = Runnable { syncLayoutFromCore() }

    private val listener = object : IVirtualDisplayCreatedListener.Stub() {
        override fun onAvailableDisplay(displayId: Int, create: Boolean) {
            this@DefaultHostDisplaySession.displayId = displayId
            vdCreateRetries = 0
            mainHandler.removeCallbacks(vdCreateRetryRunnable)
            val tag = activeHooks.logTag
            Log.i(tag, "HostDisplaySession onAvailableDisplay id=$displayId create=$create")
            if (activeOwnerKey.isNotEmpty() &&
                ProjectionSessionGate.isOwnedByOther(activeOwnerKey)
            ) {
                Log.i(tag, "onAvailableDisplay skip pane rebind — other egress owns displays")
                return
            }
            primarySurface?.let { CoreApi.setPaneSurface(SplitPane.PRIMARY, it) }
            secondarySurface?.let { CoreApi.setPaneSurface(SplitPane.SECONDARY, it) }
            if (create) {
                scheduleSyncLayoutFromCore()
            }
            activeHooks.onDisplayAvailable?.invoke(displayId, create)
        }
    }

    override fun isRunning(): Boolean = compositor != null && started.get()

    override fun isOwnedBy(ownerKey: String): Boolean =
        ownerKey.isNotEmpty() && activeOwnerKey == ownerKey && isRunning()

    override fun setGlRateReport(report: ((Int, Float) -> Unit)?) {
        glRateReport = report
        compositor?.onRateReport = { target, actual -> report?.invoke(target, actual) }
    }

    override fun setGlFeedListener(listener: GlFeedListener?) {
        glFeedListener = listener
    }

    override fun awaitCompositor(waitMs: Long): Boolean {
        if (compositor != null) return true
        // Off-main only: a boot queued behind us on the main looper cannot run, so waiting
        // there would stall the pump and still come back empty.
        if (waitMs <= 0L || Looper.myLooper() == Looper.getMainLooper()) return false
        val deadline = SystemClock.uptimeMillis() + waitMs
        while (compositor == null && SystemClock.uptimeMillis() < deadline) {
            try {
                Thread.sleep(GL_AWAIT_POLL_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
        return compositor != null
    }

    override fun isEncoderBound(): Boolean = compositor?.isEncoderAttached() == true

    override fun detachEncoder() {
        compositor?.detachEncoder()
    }

    override fun isContentLimited(): Boolean = compositor?.isContentLimited() == true

    override fun releaseOrphansIfIdle(ownerKey: String, reason: String) {
        if (isRunning()) return
        if (ProjectionSessionGate.isCarPlayLive()) {
            Log.i(
                HostEncodeConsts.TAG,
                "releaseOrphansIfIdle($reason) skipped — secondary egress live",
            )
            return
        }
        Log.i(HostEncodeConsts.TAG, "HostDisplaySession releaseOrphansIfIdle reason=$reason")
        runCatching { CoreApi.setPaneSurface(SplitPane.PRIMARY, null) }
        runCatching { CoreApi.setPaneSurface(SplitPane.SECONDARY, null) }
        runCatching { CoreApi.onDestroyDisplay() }
    }

    override fun ensureStartedSync(
        context: Context,
        params: HostBootParams,
        timeoutMs: Long,
    ): Boolean {
        activeHooks = params.hooks
        activeOwnerKey = params.ownerKey
        if (isRunning()) {
            params.hooks.onCompositorReady?.invoke()
            return true
        }
        val app = context.applicationContext
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startMain(app, params)
            return isRunning()
        }
        if (timeoutMs <= 0L) {
            mainHandler.post { startMain(app, params) }
            return isRunning()
        }
        val done = CountDownLatch(1)
        mainHandler.post {
            try {
                startMain(app, params)
            } finally {
                done.countDown()
            }
        }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            Log.w(
                params.hooks.logTag,
                "HostDisplaySession ensureStartedSync timed out ${timeoutMs}ms",
            )
        }
        return isRunning()
    }

    private fun startMain(app: Context, params: HostBootParams) {
        synchronized(bootLock) {
            activeHooks = params.hooks
            activeOwnerKey = params.ownerKey
            if (isRunning()) {
                params.hooks.onCompositorReady?.invoke()
                return
            }
            if (started.get() && compositor == null) {
                Log.w(params.hooks.logTag, "HostDisplaySession boot already in progress")
                return
            }
            if (!started.compareAndSet(false, true)) {
                params.hooks.onCompositorReady?.invoke()
                return
            }
            appContext = app
            val tag = params.hooks.logTag
            val encodeW = params.width.coerceAtLeast(16)
            val encodeH = params.height.coerceAtLeast(16)
            encodeCanvasW = encodeW
            encodeCanvasH = encodeH
            val insetX = params.contentInsetX.coerceAtLeast(0)
            val insetY = params.contentInsetY.coerceAtLeast(0)
            val contentW = when {
                params.contentWidth > 0 -> params.contentWidth.coerceAtLeast(16)
                else -> (encodeW - insetX * 2).coerceAtLeast(16)
            }
            val contentH = when {
                params.contentHeight > 0 -> params.contentHeight.coerceAtLeast(16)
                else -> (encodeH - insetY * 2).coerceAtLeast(16)
            }
            val dpi = resolveEncodeDpi(params.densityDpi)
            if (params.invalidateExistingBeforeCreate) {
                if (ProjectionSessionGate.isOwnedByOther(params.ownerKey)) {
                    Log.i(tag, "pre-boot destroy skipped — other egress owns displays")
                } else {
                    runCatching { CoreApi.onDestroyDisplay() }
                        .onFailure { Log.w(tag, "pre-boot onDestroyDisplay failed", it) }
                }
            }
            HostAppPickerOverlay.bindContext(app)
            if (params.prefetchPicker) {
                HostAppPickerOverlay.prefetch()
            }
            val paneW = (contentW / 2).coerceAtLeast(16)
            val gl = HostGlCompositor(staticHold = params.staticHold)
            try {
                gl.start(paneW, contentH, dpi)
                if (insetX > 0 || insetY > 0 || contentW != encodeW || contentH != encodeH) {
                    gl.setContentRect(insetX, insetY, contentW, contentH)
                }
            } catch (e: Throwable) {
                Log.e(tag, "HostDisplaySession GL boot failed", e)
                started.set(false)
                return
            }
            val primary = gl.primarySurface()
            val secondary = gl.secondarySurface()
            if (primary == null || secondary == null) {
                Log.e(tag, "HostDisplaySession GL pane surfaces missing")
                gl.stop()
                started.set(false)
                return
            }
            compositor = gl
            gl.onRateReport = { target, actual -> glRateReport?.invoke(target, actual) }
            primarySurface = primary
            secondarySurface = secondary
            HostInputBridge.shellWidthPx = contentW
            HostInputBridge.shellHeightPx = contentH
            HostInputBridge.densityDpi = dpi
            val snap = loadSnapshot(app)
            val bootRatio = resolveBootRatio(snap)
            HostInputBridge.primaryRatio = bootRatio
            val fs = snap?.fullscreenPane?.takeIf { SplitPane.isFullscreenPane(it) }
                ?: SplitPane.FULLSCREEN_NONE
            HostInputBridge.fullscreenPane = fs
            syncGlBuffers(gl, bootRatio, contentW, contentH, dpi, fs)
            HostImeChip.bind(app)
            gl.bindHidCursorDrawable(app)
            params.hooks.onCompositorReady?.invoke()
            glFeedListener?.onGlAvailable()
            pendingCreateW = contentW
            pendingCreateH = contentH
            pendingCreateDpi = dpi
            pendingCreateRatio = bootRatio
            pendingContentLeft = insetX
            pendingContentTop = insetY
            pendingContentW = contentW
            pendingContentH = contentH
            vdCreateRetries = 0
            requestCreateSplitDisplay("boot")
            mainHandler.removeCallbacks(vdCreateRetryRunnable)
            mainHandler.postDelayed(vdCreateRetryRunnable, VD_CREATE_RETRY_MS)
            Log.i(
                tag,
                "HostDisplaySession started content=${contentW}x$contentH " +
                    "encode=${encodeW}x$encodeH dpi=$dpi ratio=$bootRatio " +
                    "fullscreen=$fs staticHold=${params.staticHold}",
            )
        }
    }

    private fun requestCreateSplitDisplay(reason: String) {
        val primary = primarySurface
        val secondary = secondarySurface
        if (primary == null || secondary == null) return
        val tag = activeHooks.logTag
        if (activeOwnerKey.isNotEmpty() &&
            ProjectionSessionGate.isOwnedByOther(activeOwnerKey)
        ) {
            Log.i(tag, "requestCreateSplitDisplay($reason) skip — other egress owns displays")
            return
        }
        try {
            CoreApi.onCreateSplitDisplay(
                pendingCreateW,
                pendingCreateH,
                pendingCreateDpi,
                pendingCreateRatio,
                primary,
                secondary,
                listener,
            )
            Log.i(tag, "HostDisplaySession onCreateSplitDisplay ($reason)")
        } catch (e: Throwable) {
            Log.e(tag, "HostDisplaySession onCreateSplitDisplay failed ($reason)", e)
        }
    }

    private fun retryCreateSplitDisplayIfNeeded() {
        if (!started.get() || compositor == null) return
        if (displayId != Display.INVALID_DISPLAY) return
        val tag = activeHooks.logTag
        if (vdCreateRetries >= VD_CREATE_RETRY_MAX) {
            Log.w(tag, "HostDisplaySession VD create gave up after $VD_CREATE_RETRY_MAX tries")
            return
        }
        vdCreateRetries++
        Log.w(
            tag,
            "HostDisplaySession VD create retry $vdCreateRetries/$VD_CREATE_RETRY_MAX " +
                "(CoreApi bridge may have been cold)",
        )
        requestCreateSplitDisplay("retry-$vdCreateRetries")
        mainHandler.postDelayed(vdCreateRetryRunnable, VD_CREATE_RETRY_MS)
    }

    private fun loadSnapshot(app: Context): LastSplitStore.Snapshot? =
        runCatching {
            LastSplitStore.invalidateCache()
            LastSplitStore.load(app.contentResolver)
        }.getOrNull()

    private fun resolveBootRatio(snap: LastSplitStore.Snapshot?): Float {
        val live = runCatching { CoreApi.splitRatio }.getOrNull()?.takeIf { it > 0f }
        if (live != null) return SplitPane.clampRatio(live)
        val fromSnap = snap?.primaryRatio?.takeIf { it > 0f }
        if (fromSnap != null) return SplitPane.clampRatio(fromSnap)
        return SplitPane.DEFAULT_RATIO
    }

    private fun syncGlBuffers(
        gl: HostGlCompositor,
        ratio: Float,
        width: Int,
        height: Int,
        densityDpi: Int,
        fullscreenPane: Int = HostInputBridge.fullscreenPane,
    ) {
        if (SplitPane.isFullscreenPane(fullscreenPane)) {
            gl.syncPaneBuffers(width, width, height)
            return
        }
        val gap = SplitPane.dividerPx(densityDpi)
        val usable = (width - gap).coerceAtLeast(2)
        val left = (usable * ratio).toInt().coerceAtLeast(1)
        val right = (usable - left).coerceAtLeast(1)
        gl.syncPaneBuffers(left, right, height)
    }

    override fun resizeShell(
        width: Int,
        height: Int,
        densityDpi: Int,
        contentInsetX: Int,
        contentInsetY: Int,
        contentWidth: Int,
        contentHeight: Int,
    ): Boolean {
        val w = width.coerceAtLeast(16)
        val h = height.coerceAtLeast(16)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return resizeShellMain(w, h, densityDpi, contentInsetX, contentInsetY, contentWidth, contentHeight)
        }
        val ok = AtomicBoolean(false)
        val done = CountDownLatch(1)
        mainHandler.post {
            try {
                ok.set(resizeShellMain(w, h, densityDpi, contentInsetX, contentInsetY, contentWidth, contentHeight))
            } finally {
                done.countDown()
            }
        }
        done.await(3, TimeUnit.SECONDS)
        return ok.get()
    }

    private fun resizeShellMain(
        width: Int,
        height: Int,
        densityDpi: Int,
        contentInsetX: Int,
        contentInsetY: Int,
        contentWidth: Int,
        contentHeight: Int,
    ): Boolean {
        synchronized(bootLock) {
            if (!started.get()) return false
            val gl = compositor ?: return false
            // Unspecified rect (all zeros) keeps the currently applied insets, scaled to
            // the (possibly new) canvas. Both protocols store rect = full − 2·inset, so
            // re-deriving from the insets is exact.
            val rectSpecified = contentInsetX != 0 || contentInsetY != 0 ||
                contentWidth != 0 || contentHeight != 0
            val left = if (rectSpecified) contentInsetX.coerceAtLeast(0) else pendingContentLeft
            val top = if (rectSpecified) contentInsetY.coerceAtLeast(0) else pendingContentTop
            val cw = (
                when {
                    !rectSpecified -> width - 2 * pendingContentLeft
                    contentWidth > 0 -> contentWidth
                    else -> width - contentInsetX * 2
                }
            ).coerceAtLeast(16)
            val ch = (
                when {
                    !rectSpecified -> height - 2 * pendingContentTop
                    contentHeight > 0 -> contentHeight
                    else -> height - contentInsetY * 2
                }
            ).coerceAtLeast(16)
            // No-op only when canvas, dpi AND the content rect are all unchanged — an HU
            // can renegotiate margins at the same resolution, and the first resize after
            // boot must not re-issue create/setContentRect for an identical state.
            if (encodeCanvasW == width && encodeCanvasH == height &&
                (densityDpi <= 0 || densityDpi == pendingCreateDpi) &&
                left == pendingContentLeft && top == pendingContentTop &&
                cw == pendingContentW && ch == pendingContentH
            ) {
                return true
            }
            val dpi = resolveEncodeDpi(densityDpi)
            val ratio = HostInputBridge.primaryRatio.coerceIn(
                SplitPane.MIN_RATIO,
                SplitPane.MAX_RATIO,
            )
            encodeCanvasW = width
            encodeCanvasH = height
            // The split VDs follow the content rect (boot semantics: margins are cropped
            // by the HU); the GL canvas stays the full encode size.
            pendingCreateW = cw
            pendingCreateH = ch
            pendingCreateDpi = dpi
            pendingCreateRatio = ratio
            HostInputBridge.shellWidthPx = width
            HostInputBridge.shellHeightPx = height
            HostInputBridge.densityDpi = dpi
            syncGlBuffers(gl, ratio, cw, ch, dpi)
            if (left != pendingContentLeft || top != pendingContentTop ||
                cw != pendingContentW || ch != pendingContentH
            ) {
                gl.setContentRect(left, top, cw, ch)
            }
            pendingContentLeft = left
            pendingContentTop = top
            pendingContentW = cw
            pendingContentH = ch
            requestCreateSplitDisplay("resize-${width}x$height")
            Log.i(
                activeHooks.logTag,
                "HostDisplaySession resizeShell ${width}x$height rect=$left,$top ${cw}x$ch " +
                    "dpi=$dpi ratio=$ratio",
            )
            return true
        }
    }

    override fun applyConfiguredDpi() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyConfiguredDpiMain()
        } else {
            mainHandler.post { applyConfiguredDpiMain() }
        }
    }

    private fun applyConfiguredDpiMain() {
        synchronized(bootLock) {
            if (!started.get()) return
            val gl = compositor ?: return
            val dpi = resolveEncodeDpi(0)
            if (dpi == pendingCreateDpi && gl.currentDensityDpi() == dpi) return
            pendingCreateDpi = dpi
            HostInputBridge.densityDpi = dpi
            gl.updateDensityDpi(dpi)
            val w = pendingCreateW.takeIf { it > 0 }
                ?: encodeCanvasW.takeIf { it > 0 }
                ?: HostEncodeConsts.ENCODE_WIDTH
            val h = pendingCreateH.takeIf { it > 0 }
                ?: encodeCanvasH.takeIf { it > 0 }
                ?: HostEncodeConsts.ENCODE_HEIGHT
            val ratio = pendingCreateRatio.coerceIn(SplitPane.MIN_RATIO, SplitPane.MAX_RATIO)
            syncGlBuffers(gl, ratio, w, h, dpi)
            requestCreateSplitDisplay("dpi-$dpi")
            Log.i(activeHooks.logTag, "HostDisplaySession applyConfiguredDpi dpi=$dpi")
        }
    }

    private fun resolveEncodeDpi(preferred: Int): Int {
        if (preferred > 0) return preferred
        val configured = runCatching { CoreApi.vdDensityDpi }.getOrDefault(0)
        return if (configured > 0) configured else HostEncodeConsts.ENCODE_UI_DENSITY_DPI
    }

    override fun attachEncoder(
        surface: Surface,
        encodeW: Int,
        encodeH: Int,
        fps: Int,
    ): Boolean {
        val gl = compositor ?: return false
        return gl.attachEncoder(surface, encodeW, encodeH, fps)
    }

    override fun setPressureFps(fps: Int) {
        val apply = Runnable { compositor?.setPressureFps(fps) }
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run() else mainHandler.post(apply)
    }

    override fun updateDensityDpi(dpi: Int) {
        if (dpi <= 0) return
        val apply = Runnable {
            HostInputBridge.densityDpi = dpi
            compositor?.updateDensityDpi(dpi)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run() else mainHandler.post(apply)
    }

    override fun stop(ownerKey: String, reason: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopMain(ownerKey, reason)
        } else {
            val done = CountDownLatch(1)
            mainHandler.post {
                try {
                    stopMain(ownerKey, reason)
                } finally {
                    done.countDown()
                }
            }
            done.await(3, TimeUnit.SECONDS)
        }
    }

    private fun stopMain(ownerKey: String, reason: String) {
        synchronized(bootLock) {
            if (!started.get() && compositor == null) return
            val tag = activeHooks.logTag
            // The shared Host belongs to whoever armed it. A stop from the other egress
            // must not touch its GL / encoder / panes: it used to abandon the live owner's
            // pane SurfaceTextures while its split VDs stayed (the branch below skips the
            // VD teardown) → SurfaceFlinger spams dequeueBuffer -19 forever, AVC encoder
            // idles, the HU never paints, and nothing re-arms it (the media facade never
            // boots the Host — size / insets are protocol knowledge).
            if (activeOwnerKey.isNotEmpty() && activeOwnerKey != ownerKey) {
                Log.i(
                    tag,
                    "HostDisplaySession stop skip — armed by '$activeOwnerKey', " +
                        "request '$ownerKey' reason=$reason",
                )
                return
            }
            Log.i(tag, "HostDisplaySession stop reason=$reason displayId=$displayId")
            started.set(false)
            mainHandler.removeCallbacks(vdCreateRetryRunnable)
            mainHandler.removeCallbacks(syncLayoutRunnable)
            vdCreateRetries = 0
            val destroyShared = ownerKey.isEmpty() ||
                !ProjectionSessionGate.isOwnedByOther(ownerKey)
            if (destroyShared) {
                HostAppPickerOverlay.close()
                HostAppPickerOverlay.unbind()
                HostImeChip.unbind()
                HostInputBridge.fullscreenPane = SplitPane.FULLSCREEN_NONE
                runCatching { CoreApi.setPaneSurface(SplitPane.PRIMARY, null) }
                runCatching { CoreApi.setPaneSurface(SplitPane.SECONDARY, null) }
                runCatching { CoreApi.onDestroyDisplay() }
            } else {
                Log.i(tag, "HostDisplaySession stop skip shared VD — other egress owns displays")
            }
            try {
                compositor?.stop()
            } catch (_: Throwable) {
            }
            compositor = null
            glFeedListener?.onGlGone()
            primarySurface = null
            secondarySurface = null
            displayId = Display.INVALID_DISPLAY
            appContext = null
            activeOwnerKey = ""
        }
    }

    private fun scheduleSyncLayoutFromCore() {
        mainHandler.removeCallbacks(syncLayoutRunnable)
        mainHandler.post(syncLayoutRunnable)
        mainHandler.postDelayed(syncLayoutRunnable, 400L)
        mainHandler.postDelayed(syncLayoutRunnable, 1200L)
    }

    private fun syncLayoutFromCore() {
        if (!isRunning()) return
        val ratio = runCatching { CoreApi.getSplitRatio() }.getOrNull()
            ?.takeIf { it > 0f }
            ?.coerceIn(SplitPane.MIN_RATIO, SplitPane.MAX_RATIO)
        if (ratio != null) {
            HostInputBridge.primaryRatio = ratio
        }
        val fs = runCatching { CoreApi.getSplitFullscreenPane() }.getOrNull() ?: return
        if (HostInputBridge.fullscreenPane != fs) {
            Log.i(
                activeHooks.logTag,
                "HostDisplaySession sync fullscreen $fs (was ${HostInputBridge.fullscreenPane})",
            )
        }
        HostInputBridge.fullscreenPane = fs
    }

    private companion object {
        const val VD_CREATE_RETRY_MS = 500L
        const val VD_CREATE_RETRY_MAX = 12
        /** Poll cadence while the media facade waits for an in-flight GL boot. */
        const val GL_AWAIT_POLL_MS = 50L
    }
}
