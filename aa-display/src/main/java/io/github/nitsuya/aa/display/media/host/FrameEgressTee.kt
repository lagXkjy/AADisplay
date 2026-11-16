package io.github.nitsuya.aa.display.media.host

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Paints a test pattern into [HostVideoEncoder] at a fixed supply cadence.
 *
 * Temporary Canvas fallback only. CarPlay video is exclusive to [HostGlCompositor]
 * (Host). Until Host attaches, this pump keeps the encoder fed so a SETUP that races
 * Host boot is not a black stream.
 *
 * Host GPU path owns the encoder Surface when [setGlExclusive] is true — this tee must
 * not [HostVideoEncoder.encodeCanvas] then.
 *
 * Scheduling: a dedicated pump thread with its own [Looper] posts one frame every
 * `1000/fps` ms via [Handler] — **not** [android.view.Choreographer]. Host-only /
 * FGS-background sessions have no visible window; OEM Choreographer vsync then collapses
 * to ~10–15 Hz.
 *
 * The delivered frame rate is reported every 10 s through [onRateReport] so the session
 * can drop the supply to [HostEncodeConsts.DEGRADED_VIDEO_FPS] when the link cannot hold
 * [HostEncodeConsts.DEFAULT_VIDEO_FPS].
 */
class FrameEgressTee {
    /** (targetFps, actualFps) after each 10 s evaluation window. */
    var onRateReport: ((Int, Float) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val glExclusive = AtomicBoolean(false)
    private val outBitmap = AtomicReference<Bitmap?>(null)
    private var encoder: HostVideoEncoder? = null
    private var width = HostEncodeConsts.DEFAULT_VIDEO_WIDTH
    private var height = HostEncodeConsts.DEFAULT_VIDEO_HEIGHT
    private var fps = HostEncodeConsts.DEFAULT_VIDEO_FPS
    private var frameIntervalMs = 1_000L / HostEncodeConsts.DEFAULT_VIDEO_FPS
    private var frameIndex = 0

    private val deliveredFrames = AtomicInteger(0)
    private var windowStart = 0L

    private var pumpThread: Thread? = null
    private var pumpHandler: Handler? = null
    private val pumpTick = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val handler = pumpHandler ?: return
            val tickStart = SystemClock.uptimeMillis()
            try {
                scheduleFrame()
            } catch (e: Throwable) {
                Log.e(HostEncodeConsts.TAG, "FrameEgressTee pump failed", e)
            }
            evaluateRateSafe()
            if (!running.get()) return
            val nextAt = tickStart + frameIntervalMs
            val delay = (nextAt - SystemClock.uptimeMillis()).coerceAtLeast(1L)
            handler.postDelayed(this, delay)
        }
    }

    /**
     * When true, Host [HostGlCompositor] owns the encoder Surface — [start] is a no-op
     * and any in-flight pump stops so Canvas and GLES never contend.
     */
    fun setGlExclusive(exclusive: Boolean) {
        glExclusive.set(exclusive)
        if (exclusive) stop()
    }

    /**
     * Start/stop mutate state the pump thread reads; DiPlay re-SETUP drives them from
     * worker threads, so all mutation is serialized onto the main looper.
     */
    fun start(encoder: HostVideoEncoder, width: Int, height: Int, fps: Int = HostEncodeConsts.DEFAULT_VIDEO_FPS) {
        val run = {
            startInternal(encoder, width, height, fps)
        }
        if (isMainLooper()) run() else mainHandler.post(run)
    }

    private fun startInternal(encoder: HostVideoEncoder, width: Int, height: Int, fps: Int): Unit {
        if (glExclusive.get()) {
            Log.i(HostEncodeConsts.TAG, "FrameEgressTee start skipped (glExclusive)")
            return
        }
        stopInternal()
        this.encoder = encoder
        this.width = width.coerceAtLeast(1)
        this.height = height.coerceAtLeast(1)
        this.fps = fps.coerceIn(1, 120)
        this.frameIntervalMs = (1_000L / this.fps).coerceAtLeast(1L)
        frameIndex = 0
        deliveredFrames.set(0)
        windowStart = SystemClock.uptimeMillis()
        running.set(true)
        startPumpThread()
        Log.i(HostEncodeConsts.TAG, "FrameEgressTee start ${width}x$height @${this.fps}fps feed=tee-canvas")
    }

    fun stop() {
        val run = { stopInternal() }
        if (isMainLooper()) run() else mainHandler.post(run)
    }

    private fun stopInternal() {
        running.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        val pump = pumpHandler
        pump?.let { handler ->
            handler.post {
                handler.removeCallbacks(pumpTick)
                handler.looper.quitSafely()
            }
        }
        pumpThread = null
        pumpHandler = null
        encoder = null
        outBitmap.get()?.recycle()
        outBitmap.set(null)
    }

    private fun scheduleFrame() {
        if (glExclusive.get()) return
        val enc = encoder ?: return
        if (enc.hasSurfaceInput()) {
            try {
                enc.encodeCanvas { drawTestPattern(it) }
                deliveredFrames.incrementAndGet()
            } catch (e: Throwable) {
                Log.e(HostEncodeConsts.TAG, "FrameEgressTee pump failed", e)
            }
        } else {
            val b = outBitmap.get()?.takeIf { it.width == width && it.height == height && !it.isRecycled }
                ?: createBitmap(width, height, Bitmap.Config.ARGB_8888).also { outBitmap.set(it) }
            drawTestPattern(Canvas(b))
            val reusable = b === outBitmap.get()
            try {
                enc.encodeBitmap(b)
                deliveredFrames.incrementAndGet()
            } finally {
                if (!reusable) b.recycle()
            }
        }
    }

    private fun drawTestPattern(canvas: Canvas) {
        canvas.drawColor(Color.rgb(20, 24, 40))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.rgb(40, 120, 220)
        canvas.drawRect(0f, 0f, width.toFloat(), height / 3f, paint)
        paint.color = Color.WHITE
        paint.textSize = (height / 18f).coerceAtLeast(24f)
        canvas.drawText(
            "AADisplay CarPlay egress  frame=$frameIndex",
            width / 20f,
            height / 2f,
            paint,
        )
        paint.textSize = (height / 24f).coerceAtLeast(18f)
        canvas.drawText(
            "mode=test-pattern",
            width / 20f,
            height / 2f + paint.textSize * 1.6f,
            paint,
        )
    }

    private fun startPumpThread() {
        val t = Thread(
            {
                var handler: Handler? = null
                try {
                    Looper.prepare()
                    handler = Handler(Looper.myLooper()!!)
                    pumpHandler = handler
                    handler?.post(pumpTick)
                    Looper.loop()
                } catch (e: Throwable) {
                    if (running.get()) Log.e(HostEncodeConsts.TAG, "FrameEgressTee pump thread died", e)
                } finally {
                    // 只清自己那个 handler：旧 pump 线程退出时新 pump 可能已就位，
                    // 无条件置空会让新 pump 的 `pumpHandler ?: return` 直接退出。
                    if (pumpHandler === handler) pumpHandler = null
                }
            },
            "carplay-tee-pump",
        ).apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e ->
                if (running.get()) Log.e(HostEncodeConsts.TAG, "FrameEgressTee pump uncaught", e)
            }
        }
        pumpThread = t
        t.start()
    }

    /** Every 10 s: report the delivered frame rate vs target so the session can degrade. */
    private fun evaluateRate() {
        val now = SystemClock.uptimeMillis()
        val dt = now - windowStart
        if (dt < RATE_WINDOW_MS) return
        val actual = deliveredFrames.get() * 1000f / dt
        deliveredFrames.set(0)
        windowStart = now
        frameIndex++
        if (frameIndex % 3 == 0) {
            Log.i(
                HostEncodeConsts.TAG,
                "FrameEgressTee rate ~${"%.1f".format(actual)}fps target=${encoder?.currentFps() ?: fps} " +
                    "encDrops=${encoder?.dropCount() ?: 0L}",
            )
        }
        onRateReport?.invoke(fps, actual)
    }

    /** 帧率上报走协议回调：抛错不能带走这一拍的重投递（pump 一旦不重排就永远停摆）。 */
    private fun evaluateRateSafe() {
        try {
            evaluateRate()
        } catch (e: Throwable) {
            Log.e(HostEncodeConsts.TAG, "FrameEgressTee rate report failed", e)
        }
    }

    private fun isMainLooper(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    companion object {
        private const val RATE_WINDOW_MS = 10_000L
    }
}
