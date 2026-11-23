package io.github.nitsuya.aa.display.media.host

/**
 * Shared Host encode / GL supply constants (AAP + CarPlay).
 * Protocol-only constants stay in [io.github.nitsuya.aa.display.carplay.HostEncodeConsts].
 */
object HostEncodeConsts {
    /**
     * Deliberately kept historical (both AAP and CarPlay render through this stack, and the
     * documented log baselines / user filters match this tag). Do **not** use this tag — or
     * the `host-*` thread names — to identify the egress channel; identify it via
     * `AAD_Aap` / `AADisplay_ChannelOrch` / `AADisplay_Egress` logs instead.
     */
    const val TAG = "AADisplay_CarPlay"

    /** Default test / fallback encode size before HU negotiates. */
    const val DEFAULT_VIDEO_WIDTH = 1920
    const val DEFAULT_VIDEO_HEIGHT = 720

    /**
     * Negotiated / supplied frame rate. The DiPlay host ignores the SETUP `fps` field (its
     * decoder runs at its own 30..60 user setting), but the supply side must still produce
     * 60 frames/s so a 60-configured host is never starved; other hosts (CarPlay Simulator)
     * pace off the SETUP value.
     */
    const val DEFAULT_VIDEO_FPS = 60

    /** Degraded supply rate when the link / encoder cannot hold [DEFAULT_VIDEO_FPS]. */
    const val DEGRADED_VIDEO_FPS = 30

    /**
     * Periodic IDR interval (seconds). CSM Audi.11 uses 1s with High@IDR (not
     * intra-refresh). Intra-refresh-only (I_FRAME_INTERVAL=-1) left Audi black and
     * killed control ~8s later. DiPlay can also request an IDR via `forceKeyFrame`.
     */
    const val I_FRAME_INTERVAL_SEC = 1

    /** Sustained actual-fps below this share of target triggers the 60→30 downgrade. */
    const val DEGRADE_RATE_FRACTION = 0.5f

    /**
     * Content-driven supply cap (GlCompositor). When OES arrivals stay below
     * [CONTENT_SLOW_FPS] (e.g. Douyin ~25 Hz HEVC), tick 60→30 so we stop
     * re-encoding duplicate frames. Recover when content climbs above
     * [CONTENT_FAST_FPS]. Does not recycle MediaCodec — only the GL pump interval.
     */
    const val CONTENT_SLOW_FPS = 36f
    const val CONTENT_FAST_FPS = 50f
    /** 2 s windows × 2 → ~4 s to engage the content cap. */
    const val CONTENT_CADENCE_WINDOW_MS = 2_000L
    const val CONTENT_SLOW_WINDOWS = 2
    const val CONTENT_FAST_WINDOWS = 3

    /**
     * AVC encode resolution. The HU decodes whatever the source sends and scales to its
     * display; the buffer-input RGB→NV12 conversion cost scales with pixel count, so encode
     * at 1280x720 instead of the 1920x720 composite (panes stay 960x720, scaled into the
     * 1280x720 canvas). 16-aligned so the encoder buffer size equals the tee canvas
     * (no per-frame rescale in the encoder).
     */
    const val ENCODE_WIDTH = 1280
    const val ENCODE_HEIGHT = 720

    /**
     * Density for Host overlay Views measured in encode pixels.
     * 160 → 1dp=1px on 1280×720 so AA picker dp/sp match the car canvas.
     */
    const val ENCODE_UI_DENSITY_DPI = 160
}
