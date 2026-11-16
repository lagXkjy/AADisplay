package io.github.nitsuya.aa.display.media.host

import android.content.Context
import android.view.Surface

/**
 * Protocol ↔ Host display boundary: GL compositor + split VirtualDisplays.
 *
 * This interface is only for **display** boot / resize / dpi / stop — the protocol owns
 * the negotiate (size, insets, density, ownerKey). Turning the display into media bytes
 * does **not** happen here: take [io.github.nitsuya.aa.display.media.EgressMediaSource]
 * (AVC sink + raw PCM) instead — encoder lifecycle, GL attach / Canvas-tee fallback,
 * rebind retries and the capture rings all stay inside that facade.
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
    /**
     * AAP: mark the previous display session as gone (CoreApi.onDestroyDisplay → 180 s
     * Delay Destroy) before (re)creating, so the dpi reload starts from a clean state.
     * The subsequent create resumes the session (soft reconnect / hard create) and
     * cancels the countdown — the VDs are NOT destroyed eagerly; they are only released
     * if the session genuinely ends.
     */
    val invalidateExistingBeforeCreate: Boolean = false,
    /** AAP: warm launchable list while GL boots. */
    val prefetchPicker: Boolean = false,
    val hooks: HostSessionHooks = HostSessionHooks(),
)

class HostSessionHooks(
    /** Fired whenever the GL compositor is (re)booted — CarPlay wires wheel Recents. */
    val onCompositorReady: (() -> Unit)? = null,
    /** After VD ready; [create] true means a fresh split display. */
    val onDisplayAvailable: ((displayId: Int, create: Boolean) -> Unit)? = null,
    val logTag: String = HostEncodeConsts.TAG,
)

interface HostDisplaySession {
    fun isRunning(): Boolean

    /**
     * Running **and armed by [ownerKey]**.
     *
     * The Host is one process singleton shared by every egress, so [isRunning] alone is
     * not "my picture" — it is true while the *other* channel owns the GL / split VDs.
     * A protocol-side "is my Host up?" check must therefore ask this, not [isRunning]:
     * otherwise settling an **idle** other channel tears down the one that is painting.
     */
    fun isOwnedBy(ownerKey: String): Boolean

    /**
     * Boots GL + split VDs and returns when ready (or [timeoutMs] elapses).
     * [timeoutMs] <= 0: run sync on main, or post without waiting off-main.
     */
    fun ensureStartedSync(
        context: Context,
        params: HostBootParams,
        timeoutMs: Long = 5_000L,
    ): Boolean

    /**
     * [contentInsetX] / [contentInsetY] / [contentWidth] / [contentHeight] re-apply the
     * HU-visible content rect (HUIG margins). All four zeros = "keep the current rect"
     * (CarPlay's plain call passes nothing); 0 width/height = full canvas minus insets.
     */
    fun resizeShell(
        width: Int,
        height: Int,
        densityDpi: Int = 0,
        contentInsetX: Int = 0,
        contentInsetY: Int = 0,
        contentWidth: Int = 0,
        contentHeight: Int = 0,
    ): Boolean

    /** Status-page DPI apply while Host is live; no-op when idle. */
    fun applyConfiguredDpi()

    fun attachEncoder(surface: Surface, encodeW: Int, encodeH: Int, fps: Int): Boolean

    fun setPressureFps(fps: Int)

    fun updateDensityDpi(dpi: Int)

    // ---- GL feed hooks for [io.github.nitsuya.aa.display.media.EgressVideoFeed]. ----
    // The compositor type stays in media.host: the facade only binds / unbinds an encoder
    // Surface and reads neutral feed state. Protocols must not reach these through
    // a compositor reference.

    /**
     * Is the GL compositor ready to bind an encoder Surface? Waits at most [waitMs] for a
     * boot that is already in flight (never boots the Host itself — the size/insets are
     * protocol knowledge). Never blocks on the main looper: a boot queued behind the
     * caller cannot run, so [GlFeedListener.onGlAvailable] covers the late case.
     */
    fun awaitCompositor(waitMs: Long): Boolean

    fun isEncoderBound(): Boolean

    fun detachEncoder()

    /** GL pump self-caps on slow content (not a link fault) — supply-rate hysteresis input. */
    fun isContentLimited(): Boolean

    /** (targetFps, actualFps) every 10 s, from whichever producer owns the Surface. */
    fun setGlRateReport(report: ((Int, Float) -> Unit)?)

    /** Host GL booted / torn down; the facade rebinds (fresh Surface) or falls back. */
    fun setGlFeedListener(listener: GlFeedListener?)

    /**
     * Tear down this channel's Host. Only the egress that armed the session ([ownerKey]
     * == the boot's ownerKey) may do it — a stop from the other channel is a no-op: the
     * shared GL / pane Surfaces belong to the live owner (see [stop] impl).
     */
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

/** Host GL availability edge for the media facade (late boot after SETUP / teardown). */
interface GlFeedListener {
    fun onGlAvailable()

    fun onGlGone()
}
