package io.github.nitsuya.aa.display.media.pcm

import io.github.nitsuya.aa.display.CoreApi

/**
 * 底层 PCM 采集的两路内容，与 system_server 采集环一一对应。
 * 互斥内容：media 与 speech 永不同环（DiPlay 混出重音）。
 */
enum class PcmKind {
    /** USAGE_MEDIA / GAME / NOTIFICATION* / … 混音：48 kHz stereo s16。 */
    MEDIA,

    /** USAGE_NAVIGATION_GUIDANCE / ASSISTANT / SONIFICATION：16 kHz mono s16。 */
    SPEECH,
}

/**
 * 本地 drop-to-live 环水位（毫秒）。按该出口车机的缓冲预算选，不改动采集侧契约。
 */
class PcmLatency(val capacityMs: Int, val highMs: Int, val lowMs: Int) {
    companion object {
        /**
         * 紧贴采集环（system 环 [LIVE_HIGH_MS] 就修剪）：环再胖只会变成固定 A/V 滞后，
         * 不会补回已被丢掉的内容。视频永远取最新帧，所以音频也宁可短跳。
         */
        val TIGHT = PcmLatency(600, 100, 20)

        /** 出口自带更大的抖动预算（RTP 节奏 + 车机声明缓冲深度），允许更高积压再削。 */
        val LOOSE = PcmLatency(600, 300, 50)
    }
}

/**
 * 门面给上层的 PCM：**原始 s16 PCM**（未编码、未加 RTP、未加密）。
 *
 * 节奏（20 ms 包）、静音填充、二次编码（AAC 等）、打包与线路加密都留在上层；
 * Binder 往返（[AudioPullRing] 的 puller 线程）、水位与 pre-TX 排空在门面内。
 *
 * 取用方**不要**再自己 new [AudioPullRing] 或调 `CoreApi.pullCarPlay*Audio`。
 */
class PcmStream internal constructor(
    val kind: PcmKind,
    val label: String,
    val sampleRate: Int,
    val channels: Int,
    private val ring: AudioPullRing,
    private val rawPull: (Int) -> ByteArray,
) {
    /** 每毫秒字节数（s16），供节奏 / 落后量换算。 */
    val bytesPerMs: Int = (sampleRate.toLong() * channels * 2 / 1000L).coerceAtLeast(1L).toInt()

    /** 当前本地环内字节数（节奏线程上的取证用）。 */
    val availableBytes: Int
        get() = ring.availableBytes

    /** 为保持 live 而丢掉的本地字节数。 */
    val droppedBytes: Long
        get() = ring.droppedBytes

    /** 慢 pull 次数 / 最慢一次耗时：本地环没饿但上游环已被修剪的取证标记。 */
    val slowPulls: Long
        get() = ring.slowPulls

    val maxPullMs: Long
        get() = ring.maxPullMs

    fun start() = ring.start()

    fun stop() = ring.stop()

    /** 丢掉本地已缓冲的内容——这么旧的内容不会再上线。 */
    fun clear() = ring.clear()

    /**
     * 上线前把上游采集环排空（首包必须是 live 音频）。
     * @return 从上游环丢弃的字节数。
     */
    fun flushPreTx(): Int = ring.flushUpstream()

    /** 读最多 [maxBytes] 原始 PCM；环空时最多阻塞 [timeoutMs]。可能短读，缺的由上层填静音。 */
    fun read(maxBytes: Int, timeoutMs: Long = 16L): ByteArray = ring.read(maxBytes, timeoutMs)

    /** 读进调用方复用缓冲（节奏线程零分配）。返回实际字节数，超时则短读。 */
    fun readInto(dst: ByteArray, timeoutMs: Long = 16L): Int = ring.readInto(dst, timeoutMs)

    /**
     * 直接从**上游采集环**取（不进本地环、不经 puller）：给「手机是否还在出声」这类
     * 侦测 / 排空用，不参与 20 ms 节奏。
     *
     * 这会吃掉采集环里的内容——正在出画的泵**不要**用它，泵走 [read] / [readInto]。
     */
    fun drainUpstream(maxBytes: Int): ByteArray = rawPull(maxBytes)

    /** 一行取证串（可直接拼进 egress 周期日志）。 */
    fun diagnostics(): String =
        "avail=${availableBytes}B ringDrop=${droppedBytes}B slowPulls=$slowPulls maxPullMs=${maxPullMs}ms"
}

/**
 * 由 [io.github.nitsuya.aa.display.media.EgressMediaSource.openPcm] 调用：把
 * [AudioPullRing] + `CoreApi` pull + 采样率魔数收在一处。
 */
object PcmStreams {
    /**
     * 线格式（镜像 system 侧 `xposed/audio/AudioTapFormats` 的 DiPlay wire format）。
     * 改这里必须同步采集侧与协议 SETUP，否则 SETUP 与实际环内容不一致 → 车机静音。
     */
    private const val MEDIA_SAMPLE_RATE = 48_000
    private const val MEDIA_CHANNELS = 2
    private const val SPEECH_SAMPLE_RATE = 16_000
    private const val SPEECH_CHANNELS = 1

    fun open(kind: PcmKind, label: String, latency: PcmLatency = PcmLatency.TIGHT): PcmStream {
        val rate = if (kind == PcmKind.MEDIA) MEDIA_SAMPLE_RATE else SPEECH_SAMPLE_RATE
        val channels = if (kind == PcmKind.MEDIA) MEDIA_CHANNELS else SPEECH_CHANNELS
        val bytesPerMs = (rate.toLong() * channels * 2 / 1000L).toInt()
        // AIDL 方法名冻结（pullCarPlay* 历史上服务 CarPlay，现 AAP / CarPlay 共用）。
        val pull = { max: Int ->
            if (kind == PcmKind.MEDIA) CoreApi.pullCarPlayAudio(max) else CoreApi.pullCarPlaySpeechAudio(max)
        }
        val ring = AudioPullRing(
            label,
            capacityBytes = bytesPerMs * latency.capacityMs,
            highWatermarkBytes = bytesPerMs * latency.highMs,
            lowWatermarkBytes = bytesPerMs * latency.lowMs,
            pull = pull,
        )
        return PcmStream(kind, label, rate, channels, ring, pull)
    }
}
