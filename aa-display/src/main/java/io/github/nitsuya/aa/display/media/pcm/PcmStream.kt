package io.github.nitsuya.aa.display.media.pcm

import android.util.Log
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.xposed.audio.AudioTapFormats
import java.util.concurrent.ConcurrentHashMap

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
    val label: String,
    val kind: PcmKind,
    val sampleRate: Int,
    val channels: Int,
    /**
     * 每毫秒字节数（s16），供节奏 / 落后量换算。由 [PcmStreams] 从采集侧单一真源
     * ([io.github.nitsuya.aa.display.xposed.audio.AudioTapFormats]) 带入，门面不另算一份。
     */
    val bytesPerMs: Int,
    private val ring: AudioPullRing,
    private val rawPull: (Int) -> ByteArray,
) {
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

    fun start() {
        PcmStreams.noteLive(kind, this)
        ring.start()
    }

    fun stop() {
        PcmStreams.noteDead(kind, this)
        ring.stop()
    }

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

}

/**
 * 由 [io.github.nitsuya.aa.display.media.EgressMediaSource.openPcm] 调用：把
 * [AudioPullRing] + `CoreApi` pull + 采样率/声道与 [PcmKind] 的配对收在一处。
 */
object PcmStreams {
    /**
     * 线格式单一真源：[io.github.nitsuya.aa.display.xposed.audio.AudioTapFormats]（采集侧）。
     * 门面不再自带一份数字——以前两边各写 48000/16000，改一边就使 SETUP 与实际环内容
     * 不一致（车机静音）。这里只把采样率/声道与 [PcmKind] 配对。
     */
    fun open(kind: PcmKind, label: String, latency: PcmLatency = PcmLatency.TIGHT): PcmStream {
        val media = kind == PcmKind.MEDIA
        val rate = if (media) AudioTapFormats.MEDIA_SAMPLE_RATE else AudioTapFormats.SPEECH_SAMPLE_RATE
        val channels = if (media) AudioTapFormats.MEDIA_CHANNELS else AudioTapFormats.SPEECH_CHANNELS
        // bytes/ms 也只从采集侧取一次：本地环容量/水位与上层节奏换算共用同一个数。
        val bytesPerMs = if (media) AudioTapFormats.MEDIA_BYTES_PER_MS else AudioTapFormats.SPEECH_BYTES_PER_MS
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
        return PcmStream(label, kind, rate, channels, bytesPerMs, ring, pull)
    }

    /**
     * 取证不变量（**只告警、不自动拆**）：一个 [PcmKind] 同时只应该有一个活跃流。
     * system 侧采集环是**消费型**的（`pull` 即取走），两个 puller 会把同一份 PCM 分食
     * → 两路都是短读补静音的碎音频。当前靠三重事实保证不并存：AAP 单会话单
     * [io.github.nitsuya.aa.display.aap.AapAudioEgress]、CarPlay 建流时
     * `slot.getAndSet(egress)?.stop()` 先停旧、`egress/ChannelOrchestrator` 的通道 XOR。
     * 新增协议 / 允许双通道并行 / 在门面里做 fan-out 时，这条必须先上保护。
     * 详见 docs/AUDIT_MEDIA_CAPTURE.md §6.1。
     *
     * 这里存**集合而不是「最近一个」**：单值记录会被后一次 `start()` 覆盖，一个从未
     * `stop()` 的孤儿流（egress 生命周期泄漏）就再也看不到——而它正好在背面分食同一个环
     * （真机上表现为半包静音补位 / 音频卡顿）。集合能让孤儿在整个会话期间可见。
     */
    private val liveByKind = ConcurrentHashMap<PcmKind, MutableSet<PcmStream>>()

    internal fun noteLive(kind: PcmKind, stream: PcmStream) {
        val live = liveByKind.computeIfAbsent(kind) { ConcurrentHashMap.newKeySet() }
        live.add(stream)
        if (live.size > 1) {
            Log.w(
                TAG,
                "PCM $kind has ${live.size} live streams (${live.joinToString("', '") { it.label }}) — " +
                    "the capture ring has one consumer; both pullers will split the same PCM. " +
                    "Check the old egress stop order (a start() that lost its stop()) / a new protocol fan-out.",
            )
        }
    }

    internal fun noteDead(kind: PcmKind, stream: PcmStream) {
        liveByKind.compute(kind) { _, live ->
            live?.remove(stream)
            if (live.isNullOrEmpty()) null else live
        }
    }

    private const val TAG = "AADisplay_PcmStreams"
}
