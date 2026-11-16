package io.github.nitsuya.aa.display.carplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.egress.ProjectionSessionGate
import io.github.nitsuya.aa.display.media.host.HostBootParams
import io.github.nitsuya.aa.display.media.host.HostDisplaySessions
import io.github.nitsuya.aa.display.media.host.HostInputBridge
import io.github.nitsuya.aa.display.media.host.HostRecentsOverlay
import io.github.nitsuya.aa.display.media.host.HostSessionHooks
import io.github.nitsuya.aa.display.ui.aa.split.SplitPane
import io.github.nitsuya.aa.display.util.LastSplitStore

/**
 * CarPlay-side [HostBootParams] + default-app launch for [HostDisplaySessions.shared].
 * GL / VD lifecycle lives in media/host — not here.
 */
object CarPlayHostBoot {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val session get() = HostDisplaySessions.shared

    @Volatile
    private var appContext: Context? = null

    fun bootParams(): HostBootParams = HostBootParams(
        ownerKey = ProjectionSessionGate.OWNER_CARPLAY,
        width = CarPlayConsts.ENCODE_WIDTH,
        height = CarPlayConsts.ENCODE_HEIGHT,
        staticHold = true,
        hooks = HostSessionHooks(
            onCompositorReady = {
                CarPlayWheelController.onRecentsToggle = { HostRecentsOverlay.toggle() }
            },
            onDisplayAvailable = { _, create ->
                if (create) scheduleDefaultApps()
            },
            logTag = CarPlayConsts.TAG,
        ),
    )

    fun isRunning(): Boolean = session.isRunning()

    /**
     * Host up **and armed by CarPlay**. The session is a process singleton AAP uses too,
     * so [isRunning] is not CarPlay state: with a live AAP picture it made the
     * orchestrator's "settle CarPlay" path issue a CarPlay STOP that killed AAP's picture.
     */
    fun isCarPlayHostRunning(): Boolean =
        session.isOwnedBy(ProjectionSessionGate.OWNER_CARPLAY)

    fun ensureStarted(context: Context) {
        appContext = context.applicationContext
        session.ensureStartedSync(context, bootParams(), timeoutMs = 0L)
    }

    fun ensureStartedSync(context: Context, timeoutMs: Long = 5_000L): Boolean {
        appContext = context.applicationContext
        return session.ensureStartedSync(context, bootParams(), timeoutMs)
    }

    fun resizeShell(width: Int, height: Int): Boolean =
        session.resizeShell(width, height)

    fun applyConfiguredDpi() = session.applyConfiguredDpi()

    fun stop(reason: String) =
        session.stop(ProjectionSessionGate.OWNER_CARPLAY, reason)

    fun releaseOrphansIfIdle(reason: String) =
        session.releaseOrphansIfIdle(ProjectionSessionGate.OWNER_CARPLAY, reason)

    private fun scheduleDefaultApps() {
        mainHandler.postDelayed({
            if (!session.isRunning()) return@postDelayed
            val ctx = appContext ?: return@postDelayed
            runCatching { LastSplitStore.invalidateCache() }
            val snap = runCatching { LastSplitStore.load(ctx.contentResolver) }.getOrNull()
            snap?.primaryRatio?.let { r ->
                val clamped = r.coerceIn(SplitPane.MIN_RATIO, SplitPane.MAX_RATIO)
                if (Math.abs(clamped - HostInputBridge.primaryRatio) > 0.02f) {
                    HostInputBridge.primaryRatio = clamped
                    runCatching { CoreApi.setSplitRatio(clamped) }
                }
            }
            snap?.fullscreenPane?.takeIf { SplitPane.isFullscreenPane(it) }?.let { fs ->
                HostInputBridge.fullscreenPane = fs
                runCatching { CoreApi.setSplitFullscreen(fs) }
            }
            val defaults = arrayOf(
                "com.google.android.apps.maps",
                "com.android.chrome",
            )
            for (pane in intArrayOf(SplitPane.PRIMARY, SplitPane.SECONDARY)) {
                val stored =
                    if (pane == SplitPane.PRIMARY) snap?.primaryPackage else snap?.secondaryPackage
                val candidate = stored?.takeIf { it.isNotBlank() } ?: defaults[pane]
                try {
                    val currentPkg = CoreApi.getPanePackage(pane)
                    if (currentPkg.isNullOrEmpty()) {
                        CoreApi.startActivityOnPane(candidate, 0, pane)
                        Log.i(CarPlayConsts.TAG, "CarPlayHostBoot launched $candidate into pane=$pane")
                    } else {
                        Log.i(CarPlayConsts.TAG, "CarPlayHostBoot pane=$pane keeps $currentPkg")
                    }
                } catch (e: Throwable) {
                    Log.w(CarPlayConsts.TAG, "CarPlayHostBoot pane=$pane launch failed", e)
                }
            }
        }, DEFAULT_APP_LAUNCH_DELAY_MS)
    }

    private const val DEFAULT_APP_LAUNCH_DELAY_MS = 400L
}
