package io.github.nitsuya.aa.display.media.host

import android.content.Context
import android.view.Surface

/**
 * Protocol ↔ Host display boundary: GL compositor + split VirtualDisplays.
 *
 * AAP / CarPlay hold this interface only for boot / resize / encoder attach / stop.
 * Encoder lifecycle and NAL sinks stay in the protocol layer; touch stays on
 * [HostInputBridge]; PCM stays on [io.github.nitsuya.aa.display.media.pcm.AudioPullRing].
 *
 * [media.host] must not import `carplay` / `aap` — protocol-specific side effects go
 * through [HostSessionHooks].
 */
data class HostBootParams(
    /** [io.github.nitsuya.aa.display.egress.ProjectionSessionGate] owner key. */
    val ownerKey: String,
    val width: Int,
    val height: Int,
    /** 0 → CoreApi override / [HostEncodeConsts.ENCODE_UI_DENSITY_DPI]. */
    val densityDpi: Int = 0,
    /** CarPlay uses fully-static hold; AAP keeps the always-swap path. */
    val staticHold: Boolean = false,
    /** HUIG content inset (encode canvas → content rect). */
    val contentInsetX: Int = 0,
    val contentInsetY: Int = 0,
    /** 0 → width - 2*insetX / height - 2*insetY. */
    val contentWidth: Int = 0,
    val contentHeight: Int = 0,
    /** AAP: drop Delay-Destroy VDs before recreate so dpi reload is clean. */
    val destroyExistingBeforeCreate: Boolean = false,
    /** AAP: warm launchable list while GL boots. */
    val prefetchPicker: Boolean = false,
    val hooks: HostSessionHooks = HostSessionHooks(),
)

class HostSessionHooks(
    /** Fired whenever GL is (re)bound — CarPlay attaches session / wheel Recents. */
    val onCompositorReady: ((HostGlCompositor) -> Unit)? = null,
    /** Fired at the start of [HostDisplaySession.stop] — CarPlay clears GL attach. */
    val onStopping: (() -> Unit)? = null,
    /** After VD ready; [create] true means a fresh split display. */
    val onDisplayAvailable: ((displayId: Int, create: Boolean) -> Unit)? = null,
    val logTag: String = HostEncodeConsts.TAG,
)

interface HostDisplaySession {
    fun isRunning(): Boolean

    /**
     * Boots GL + split VDs and returns when ready (or [timeoutMs] elapses).
     * [timeoutMs] <= 0: run sync on main, or post without waiting off-main.
     */
    fun ensureStartedSync(
        context: Context,
        params: HostBootParams,
        timeoutMs: Long = 5_000L,
    ): Boolean

    fun resizeShell(width: Int, height: Int, densityDpi: Int = 0): Boolean

    /** Status-page DPI apply while Host is live; no-op when idle. */
    fun applyConfiguredDpi()

    fun attachEncoder(surface: Surface, encodeW: Int, encodeH: Int, fps: Int): Boolean

    fun setPressureFps(fps: Int)

    fun updateDensityDpi(dpi: Int)

    /** Transitional escape for CarPlay tee / rate callbacks — do not spread further. */
    fun compositorOrNull(): HostGlCompositor?

    fun stop(ownerKey: String, reason: String)

    /**
     * Destroy leftover system_server split VDs when Host never started (listen-only).
     * No-op while any secondary egress is live or Host is running.
     */
    fun releaseOrphansIfIdle(ownerKey: String, reason: String)
}

object HostDisplaySessions {
    val shared: HostDisplaySession = DefaultHostDisplaySession()
}
