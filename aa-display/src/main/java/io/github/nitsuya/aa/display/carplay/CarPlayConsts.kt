package io.github.nitsuya.aa.display.carplay

import io.github.nitsuya.aa.display.media.host.HostEncodeConsts

/**
 * Wireless CarPlay Source constants for the AADisplay egress path.
 * Protocol shapes follow publicly documented wireless CarPlay / AirPlay control
 * conventions; no third-party CarPlay firmware is vendored here.
 * External read-only refs (iAP2 / auth / Bonjour): docs/CARPLAY_REFS.md
 * (45clouds/WirelessCarPlay, MIT — do not copy binaries/PDFs into this tree).
 *
 * Host encode / GL supply constants live in [HostEncodeConsts]; aliases below keep
 * existing protocol-side references compiling without behavior change.
 */
object CarPlayConsts {
    const val TAG = HostEncodeConsts.TAG

    const val ACTION_CONNECT = "io.github.nitsuya.aa.display.carplay.CONNECT"
    const val ACTION_STOP = "io.github.nitsuya.aa.display.carplay.STOP"

    /** Bonjour / NSD type used by wireless CarPlay control (phone advertises). */
    const val BONJOUR_TYPE = "_carplay-ctrl._tcp."

    /**
     * Accessory AirPlay endpoint (HU advertises). Audi MIB3 often never sends
     * `0x4301`; dial host:port comes from this discovery instead.
     */
    const val AIRPLAY_BONJOUR_TYPE = "_airplay._tcp."

    const val NOTIFICATION_CHANNEL_ID = "carplay_projection"
    const val NOTIFICATION_ID = 0x0C01

    const val DEFAULT_VIDEO_WIDTH = HostEncodeConsts.DEFAULT_VIDEO_WIDTH
    const val DEFAULT_VIDEO_HEIGHT = HostEncodeConsts.DEFAULT_VIDEO_HEIGHT
    const val DEFAULT_VIDEO_FPS = HostEncodeConsts.DEFAULT_VIDEO_FPS
    const val DEGRADED_VIDEO_FPS = HostEncodeConsts.DEGRADED_VIDEO_FPS
    const val I_FRAME_INTERVAL_SEC = HostEncodeConsts.I_FRAME_INTERVAL_SEC
    const val DEGRADE_RATE_FRACTION = HostEncodeConsts.DEGRADE_RATE_FRACTION
    const val CONTENT_SLOW_FPS = HostEncodeConsts.CONTENT_SLOW_FPS
    const val CONTENT_FAST_FPS = HostEncodeConsts.CONTENT_FAST_FPS
    const val CONTENT_CADENCE_WINDOW_MS = HostEncodeConsts.CONTENT_CADENCE_WINDOW_MS
    const val CONTENT_SLOW_WINDOWS = HostEncodeConsts.CONTENT_SLOW_WINDOWS
    const val CONTENT_FAST_WINDOWS = HostEncodeConsts.CONTENT_FAST_WINDOWS
    const val ENCODE_WIDTH = HostEncodeConsts.ENCODE_WIDTH
    const val ENCODE_HEIGHT = HostEncodeConsts.ENCODE_HEIGHT
    const val ENCODE_UI_DENSITY_DPI = HostEncodeConsts.ENCODE_UI_DENSITY_DPI

    /**
     * iPhone / Source advertises this SDP UUID so the accessory can dial back (reconnect path).
     * @see IAP2_ACCESSORY_RFCOMM_UUID
     */
    const val IAP2_PHONE_RFCOMM_UUID = "00000000-deca-fade-deca-deafdecacafe"

    /**
     * Accessory / HU (diplay) advertises this UUID; Source dials it on first connect.
     * Audi MMI also dials this record inbound, so the phone listens on it as well as …cafe.
     */
    const val IAP2_ACCESSORY_RFCOMM_UUID = "00000000-deca-fade-deca-deafdecacaff"

    /**
     * Wireless CarPlay capability UUID (EIR AD type 0x07 / SDP). VAG btstack sets the
     * wireless-CarPlay bit only when this UUID is present; iAP2 RFCOMM UUIDs alone are not enough.
     */
    const val WIRELESS_CARPLAY_CAPABILITY_UUID = "ec884348-cd41-40a2-9727-575d50bf1fd3"
}
