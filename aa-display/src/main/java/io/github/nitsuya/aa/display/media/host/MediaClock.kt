package io.github.nitsuya.aa.display.media.host

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared stream timeline for Host video + protocol audio (AAP / CarPlay).
 *
 * DiPlay paces video from the screen-header NTP field and audio from RTP timestamps.
 * Independent counters starting at 0 (and audio SETUP after the encoder is already
 * running) make audio lead/lag the picture. Both sides read the same
 * [elapsedRealtimeNanos] epoch instead.
 *
 * 谁骑这个 epoch、谁**故意**不骑（改任何一路时间戳前先对齐这张表，别按「共享 epoch」想当然）：
 *
 * - MediaCodec AVC PTS（AAP / CarPlay 共用）— 本 epoch（[videoTimestampNs]）
 * - AAP 音频包 ts — 本 epoch（µs，样本锁定步进；[reset] 后靠 [epochGeneration] 重播种）
 * - CarPlay PCM 音频 RTP 播种 — 本 epoch（[rtpTimestamp]），之后按每包样本数步进
 * - CarPlay 屏帧头字节 8..16 — **墙钟 NTP 32.32**，不是本 epoch（见
 *   `ScreenStreamEgress.putWallNtp3232Le`：MIB3 会把相对时间的帧全丢掉，DiPlay 会自愈但原厂车机不会）
 * - CarPlay AAC（type 102）RTP — **每条流从 0 起**，与本 epoch 无关（MainAudio claim 比画面晚
 *   ~2 s，从本类播种会让 Audi 把整条流按那个偏移压住 → 声比画晚）
 *
 * 后两条是协议侧要求的例外：A/V 对齐在那两条上靠车机自己的 `latencyMs` / `audioLatencyMs`
 * 缓冲，不靠本类。要统一必须真机（Audi MIB3 / DiPlay）复测，勿在此盲改线路上基。
 */
object MediaClock {
    private val epochElapsedNs = AtomicLong(0L)
    /** Bumps on [reset] / [clear] so sample-locked pumps can re-seed onto the new epoch. */
    private val epochGen = AtomicLong(0L)

    /** Mark t=0 for a new RECORD / screen arm. Safe to call again on re-SETUP. */
    fun reset() {
        epochElapsedNs.set(SystemClock.elapsedRealtimeNanos())
        epochGen.incrementAndGet()
    }

    fun clear() {
        epochElapsedNs.set(0L)
        epochGen.incrementAndGet()
    }

    fun isRunning(): Boolean = epochElapsedNs.get() != 0L

    /** Generation of the current epoch; sample-locked audio compares this each packet. */
    fun epochGeneration(): Long = epochGen.get()

    fun ensureRunning() {
        epochElapsedNs.compareAndSet(0L, SystemClock.elapsedRealtimeNanos())
    }

    /** Nanoseconds since [reset], for MediaCodec / screen NTP 32.32. */
    fun videoTimestampNs(): Long {
        val epoch = epochElapsedNs.get()
        if (epoch == 0L) return 0L
        return (SystemClock.elapsedRealtimeNanos() - epoch).coerceAtLeast(0L)
    }

    /**
     * RTP media timestamp (sample units) for [sampleRate] Hz PCM.
     *
     * 秒 / 纳秒分开乘：先前 `elapsed_ns * rate` 直接相乘，48 kHz 下约 **53 分钟**就把 Long 乘溢出，
     * 于是长会话里较晚的音频 re-SETUP（MainAudio 归还后 `restartAudioStreams`）会播种出一个垃圾
     * RTP 时间戳。分开算与原式数值完全相同（误差 < 1 个样本），但不会溢出。
     */
    fun rtpTimestamp(sampleRate: Int): Int {
        val rate = sampleRate.coerceAtLeast(1)
        val elapsed = videoTimestampNs()
        val seconds = elapsed / NANOS_PER_SECOND
        val nanos = elapsed % NANOS_PER_SECOND
        val samples = seconds * rate + (nanos * rate) / NANOS_PER_SECOND
        return samples.toInt() and 0x7fffffff
    }

    private const val NANOS_PER_SECOND = 1_000_000_000L
}
