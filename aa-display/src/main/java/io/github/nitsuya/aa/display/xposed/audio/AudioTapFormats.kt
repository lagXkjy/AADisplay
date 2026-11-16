package io.github.nitsuya.aa.display.xposed.audio

import android.media.AudioAttributes
import android.media.AudioFormat

/**
 * Stream formats shared by the capture stack (serves both AAP and CarPlay): [SystemAudioCapture] (rings,
 * readers), [AudioTapPolicy] (mix build) and the manual AudioRecord fallback.
 *
 * DiPlay wire formats:
 * - **media**  — PCM_FORMAT[0x8000] = 48 kHz stereo (SETUP `audioType=media`)
 * - **speech** — PCM_FORMAT[0x10]   = 16 kHz mono   (SETUP `audioType=speech`)
 *
 * 这是全仓 **PCM 线格式的唯一真源**：App 侧媒体门面
 * ([io.github.nitsuya.aa.display.media.pcm.PcmStreams]) 也从这里取采样率/声道，不再另写一份，
 * 所以协议 SETUP 的声明不可能与采集环实际内容漂移（漂移 = 车机静音）。
 */
internal object AudioTapFormats {
    /** DiPlay entertainment media: PCM_FORMAT[0x8000] = 48 kHz stereo. */
    const val MEDIA_SAMPLE_RATE = 48_000
    /** AudioRecord / playback-capture use IN masks. */
    const val MEDIA_CHANNEL_MASK = AudioFormat.CHANNEL_IN_STEREO
    /** AudioMix RENDER/LOOP_BACK mixes use OUT masks (CTS / AOSP). */
    const val MEDIA_MIX_CHANNEL_MASK = AudioFormat.CHANNEL_OUT_STEREO
    /** DiPlay voice bit PCM_FORMAT[0x10] = 16 kHz mono. */
    const val SPEECH_SAMPLE_RATE = 16_000
    const val SPEECH_MIX_CHANNEL_MASK = AudioFormat.CHANNEL_OUT_MONO

    /**
     * s16 声道数。上面的 channel mask 必须与这里的计数一致：环容量/水位、协议包长、
     * SETUP 声明全部只读这两个数。
     */
    const val MEDIA_CHANNELS = 2
    const val SPEECH_CHANNELS = 1

    val MEDIA_BYTES_PER_MS: Int = MEDIA_SAMPLE_RATE * MEDIA_CHANNELS * 2 /* s16 */ / 1000
    val SPEECH_BYTES_PER_MS: Int = SPEECH_SAMPLE_RATE * SPEECH_CHANNELS * 2 /* s16 */ / 1000

    /**
     * Hard cap ~200ms @ 48 kHz stereo s16. Prefer a short skip over lip-lag; a taller
     * ring only let Binder stalls ship stale PCM while video always takes the latest frame.
     */
    val MEDIA_RING_BYTES: Int = MEDIA_BYTES_PER_MS * 200
    /** Hard cap ~400ms @ 16 kHz mono s16. */
    val SPEECH_RING_BYTES: Int = SPEECH_BYTES_PER_MS * 400

    /**
     * Drop-to-live hysteresis: trim when backlog exceeds [LIVE_HIGH_MS], down to
     * [LIVE_LOW_MS] (under DiPlay audioLatencyMs). Keep the floor near one–two packets
     * so a matched producer/consumer cannot sit forever at ~200ms of sticky latency.
     * Applied on both write and pull so capture drops stale PCM before TX recovers.
     */
    const val LIVE_HIGH_MS = 60
    const val LIVE_LOW_MS = 20
    val MEDIA_HIGH_WATERMARK_BYTES: Int = MEDIA_BYTES_PER_MS * LIVE_HIGH_MS
    val MEDIA_LOW_WATERMARK_BYTES: Int = MEDIA_BYTES_PER_MS * LIVE_LOW_MS
    val SPEECH_HIGH_WATERMARK_BYTES: Int = SPEECH_BYTES_PER_MS * LIVE_HIGH_MS
    val SPEECH_LOW_WATERMARK_BYTES: Int = SPEECH_BYTES_PER_MS * LIVE_LOW_MS

    const val MEDIA_READ_BYTES = 3_840 // 20 ms @ 48 kHz stereo s16
    const val SPEECH_READ_BYTES = 640 // 20 ms @ 16 kHz mono s16

    /**
     * Media usages that never trip CAPTURE_VOICE_COMMUNICATION_OUTPUT; the voice/call
     * subset ([MEDIA_CAPTURE_USAGES_VOICE]) needs that grant, which Samsung
     * system_server does not hold.
     */
    val MEDIA_CAPTURE_USAGES_BASE = intArrayOf(
        AudioAttributes.USAGE_MEDIA,
        AudioAttributes.USAGE_GAME,
        AudioAttributes.USAGE_UNKNOWN,
        AudioAttributes.USAGE_NOTIFICATION,
        AudioAttributes.USAGE_NOTIFICATION_EVENT,
        AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
        AudioAttributes.USAGE_ALARM,
        AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
    )

    val MEDIA_CAPTURE_USAGES_VOICE = intArrayOf(
        AudioAttributes.USAGE_VOICE_COMMUNICATION,
        AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
    )

    /** Full list for logging / mute commentary (the voice subset included). */
    val MEDIA_CAPTURE_USAGES = MEDIA_CAPTURE_USAGES_BASE + MEDIA_CAPTURE_USAGES_VOICE

    /** Nav / assistant on the 16 kHz speech CarPlay stream (DiPlay; skipped on MIB3). */
    val SPEECH_CAPTURE_USAGES = intArrayOf(
        AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
        AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
        AudioAttributes.USAGE_ASSISTANT,
    )
}
