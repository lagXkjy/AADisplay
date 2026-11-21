package io.github.nitsuya.aa.display.carplay

import io.github.nitsuya.aa.display.media.host.MediaClock
import android.os.Process
import android.util.Log
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.carplay.protocol.BinaryPlist
import io.github.nitsuya.aa.display.carplay.protocol.HkdfSha512
import io.github.nitsuya.aa.display.carplay.protocol.RtspMessage
import io.github.nitsuya.aa.display.media.EgressMediaSource
import io.github.nitsuya.aa.display.media.pcm.PcmKind
import io.github.nitsuya.aa.display.media.pcm.PcmLatency
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * CarPlay realtime audio egress (SETUP type 100).
 *
 * Two profiles against DiPlay:
 * - **media** — `audioType=media`, bit **0x8000** = PCM/48000/16/2
 * - **speech** — `audioType=speech`, bit **0x10** = PCM/16000/16/1 (nav / voice prompts)
 *
 * Wire: UDP datagram = 12-byte RTP + ChaCha20-Poly1305 ciphertext+tag + 8-byte LE nonce;
 * AAD = RTP bytes 4..12 (timestamp+SSRC). LPCM samples are big-endian on the wire.
 *
 * PCM comes from the media facade ([EgressMediaSource.openPcm]) — i.e. **raw s16**, before
 * any RTP / ChaCha. The facade owns the capture pull + drop-to-live ring; RTP packaging,
 * key derivation and pacing stay here. Streams are exclusive — never feed the same PCM to
 * both media and speech. Gaps send silence.
 */
class CarPlayAudioEgress(
    private val host: InetAddress,
    private val dataPort: Int,
    val controlPort: Int,
    private val key: ByteArray,
    private val profile: Profile,
) {
    private val running = AtomicBoolean(false)
    /**
     * 生命周期锁：[start] / [stop] / worker 退出拆流不得交叠（否则老 worker 的 finally
     * 会拆掉新一代刚武装的 PCM 流）。
     */
    private val lifecycle = Any()
    /**
     * **外部释放闩**（releaseMediaStreams / re-SETUP 的 [stop]）。旧语义只有 `running`
     * 的 CAS，**先到的 stop 会因为没有在 running 而整个丢失**：
     * [io.github.nitsuya.aa.display.carplay.CarPlayRtspSession.setupAudioStream] 是
     * `slot.getAndSet(egress)?.stop()` 再 `egress.start()` 两步，会话在两步之间被释放时，
     * egress 会被从 slot 摘掉（stop 丢失）后又 `start()` —— 它的 `AudioPullRing` puller
     * **永远没人拆**。system 采集环是单消费者，两条 cp-media 分食同一份 PCM → 两路都是
     * 半包补静音 → 车机音频卡顿（每 40 ms 一个 20 ms 洞）。所以 stop 必须闩住后到的 start。
     */
    private val stopped = AtomicBoolean(false)
    /**
     * worker 代次。泵线程是这个 PCM 流**唯一**的读者，它退了 puller 必须同死（否则孤儿）；
     * 但只有**仍是当前一代**的 worker 退出才允许拆，老一代的 finally 不能拆新一代刚武装的流。
     */
    // 只在 [lifecycle] 锁内读写，不需要原子类。
    private var generation = 0
    @Volatile
    private var worker: Thread? = null
    @Volatile
    private var txSocket: DatagramSocket? = null

    /**
     * 门面的 PCM 流：到手就是**原始 s16 PCM**（未打包 / 未加密）。门面里的 puller 线程
     * 把 Binder 往返挪出 RTP 节奏线程；RTP + ChaCha seal 是本类的事。
     */
    private val pcm = EgressMediaSource.openPcm(
        profile.kind,
        "cp-${profile.label}",
        PcmLatency.LOOSE,
    )

    val isRunning: Boolean
        get() = running.get()

    fun start() {
        synchronized(lifecycle) {
            if (stopped.get()) {
                Log.i(
                    CarPlayConsts.TAG,
                    "CarPlay ${profile.label} audio TX start refused — stream already released " +
                        "(session torn down between SETUP and start)",
                )
                return
            }
            if (running.get()) return
            running.set(true)
            // SETUP 向车机声明的是 [Profile.audioFormatBit]，而包长 / RTP 步进按门面 PCM 实际
            // 内容算。bit ↔ PcmKind 配错（或采集侧改了率但 bit 没改）只会让车机按错速率解我们
            // 的包 → 静音 / 杂音，且日志上看不出来。建流时一次性核对。
            val expectedBit = expectedFormatBitFor(profile.kind)
            if (expectedBit != profile.audioFormatBit) {
                Log.e(
                    CarPlayConsts.TAG,
                    "CarPlay ${profile.label} audio wire mismatch: audioFormat=" +
                        "0x${profile.audioFormatBit.toString(16)} but the ${pcm.sampleRate}Hz/" +
                        "${pcm.channels}ch stream expects 0x${expectedBit.toString(16)} " +
                        "— HU will decode our packets wrong (silence / 杂音)",
                )
            }
            // Re-assert capture arm (session live already arms; this recovers after
            // MediaProjection onStop). Do not pair with disable on stop — DiPlay soft
            // reconnect TEARDOWNs UDP briefly and must not unmute the phone speaker.
            try {
                CoreApi.setCarPlayAudioEgressEnabled(true)
            } catch (e: Throwable) {
                Log.w(CarPlayConsts.TAG, "setCarPlayAudioEgressEnabled(true) failed — silence expected", e)
            }
            pcm.start()
            val startGeneration = ++generation
            worker = thread(name = "carplay-audio-tx-${profile.label}", isDaemon = true) {
                pump(startGeneration)
            }
            Log.i(
                CarPlayConsts.TAG,
                "CarPlay ${profile.label} audio TX started → $host:$dataPort (control=$controlPort)",
            )
        }
    }

    fun stop() {
        // 闩在 running 之前：未 start 的 egress 也要拆（幂等），并让后到的 start() 变 no-op。
        synchronized(lifecycle) {
            if (!stopped.compareAndSet(false, true)) return
            running.set(false)
            // Close UDP so send() cannot block the TX thread after TEARDOWN; interrupt
            // alone does not cancel an in-flight Binder pull.
            try {
                txSocket?.close()
            } catch (_: Throwable) {
            }
            txSocket = null
            pcm.stop()
            // 自拆时不能自断（worker finally 里调 stop 就是这种情况）。
            worker?.takeIf { it !== Thread.currentThread() }?.interrupt()
            worker = null
            // Capture stays armed while CarPlayProjectionService reports session live;
            // reportCarPlaySessionLive(false) is the only disarm path for soft reconnect.
            Log.i(CarPlayConsts.TAG, "CarPlay ${profile.label} audio TX stopped")
        }
    }

    /**
     * 泵线程退出收口：它退了就把 puller 同死拆干，否则采集环会被后续会话的流分食
     * （单消费者）。正常 [stop] 已经拆过 → 这里 no-op；老一代泵（被新流取代）也不能拆
     * 新一代的流。本类的 start 只发生一次（re-SETUP 另建新 egress），所以不重新开流。
     */
    private fun pumpExitTeardown(exitGeneration: Int) {
        synchronized(lifecycle) {
            if (stopped.get() || exitGeneration != generation) return
            running.set(false)
            pcm.stop()
            worker?.takeIf { it !== Thread.currentThread() }?.interrupt()
            worker = null
            Log.i(CarPlayConsts.TAG, "CarPlay ${profile.label} audio pump exited — stream torn down")
        }
    }

    private fun pump(exitGeneration: Int) {
        // Same process hosts GL compose / video encode / screen TCP — a single
        // scheduling dip >20 ms must not land in the audio cadence.
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        val socket = CarPlayAccessoryNet.openUdp()
        txSocket = socket
        val target = InetSocketAddress(host, dataPort)
        val rtp = ByteArray(12)
        val ssrc = profile.ssrc
        var sequence = 0
        var nonceCounter = 0L
        val framesPerPacket = (pcm.sampleRate * PACKET_INTERVAL_MS / 1000L).toInt()
        val bytesPerPacket = framesPerPacket * pcm.channels * 2
        val payload = ByteArray(bytesPerPacket)
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        val keySpec = SecretKeySpec(key, "ChaCha20")
        // Packet size is fixed (RTP + s16 samples + Poly1305 tag + nonce) — one buffer
        // for the session: the pacing thread must not allocate per packet.
        val nonceBuf = ByteArray(12)
        val datagram = ByteArray(12 + bytesPerPacket + 16 + 8)
        val udp = DatagramPacket(datagram, 0, target)
        val aad = ByteArray(8)
        var packets = 0
        var pulledTotal = 0L
        var pullFailLogged = false
        var lastShortLogMs = 0L
        var lastMildLateLogMs = 0L
        MediaClock.ensureRunning()
        // Seed RTP from the shared media clock (same epoch as the AVC PTS — **not** the
        // wall NTP in the screen header; see MediaClock KDoc: cross-domain A/V alignment
        // rides the HU's latencyMs / audioLatencyMs buffers), then advance by exactly one
        // packet of samples. Wall-clock RTP on every packet makes DiPlay insert silence
        // whenever the TX thread runs late (resync / Binder stall).
        var rtpTimestamp = MediaClock.rtpTimestamp(pcm.sampleRate)
        // Session-live arms capture before RTSP audio SETUP; the ring fills to LIVE_*
        // while phone mute is already on. Flush that pre-TX backlog so DiPlay does not
        // start ~100–200ms behind the phone tap.
        val flushed = pcm.flushPreTx()
        if (flushed > 0) {
            Log.i(
                CarPlayConsts.TAG,
                "CarPlay ${profile.label} audio flushed pre-TX backlog=${flushed / 1024}KB",
            )
        }
        // Absolute cadence: at most one packet per interval. Mild "catch-up" bursts used
        // to fire several UDP packets in one wall slice and DiPlay's jitter FIFO grew
        // without bound (queue=192 ≈ 3.8s, drop-newest keeps stale PCM).
        var nextPacketAt = System.nanoTime()
        // Media only: DiPlay starts AudioTrack on the first RTP, then createTrack() runs
        // on its worker while we would still be flooding — UDP+queue pin at 192 forever.
        // Arm with one packet, pause so createTrack can finish, then under-send briefly
        // to bleed any residue (we cannot change the HU).
        val paceHuStartup = profile.audioType == "media"
        var huSettlePending = paceHuStartup
        var softPaceUntilNs = 0L
        try {
            while (running.get()) {
                val intervalNs =
                    if (softPaceUntilNs != 0L && System.nanoTime() < softPaceUntilNs) {
                        SOFT_PACE_INTERVAL_NS
                    } else {
                        PACKET_INTERVAL_NS
                    }
                val now = System.nanoTime()
                val sleepNs = nextPacketAt - now
                if (sleepNs > 0L) {
                    val ms = sleepNs / 1_000_000L
                    val ns = (sleepNs % 1_000_000L).toInt()
                    Thread.sleep(ms, ns)
                } else if (-sleepNs >= RESYNC_LATE_NS) {
                    // Past the declared audioLatencyMs budget: buffered content is
                    // stale — drop it (the system ring is already drop-to-live) and
                    // realign the pacer clock.
                    Log.i(
                        CarPlayConsts.TAG,
                        "CarPlay ${profile.label} audio cadence drop-live " +
                            "behindMs=${-sleepNs / 1_000_000L} " +
                            "packet=$packets pulled=${pulledTotal / 1024}KB",
                    )
                    pcm.clear()
                    nextPacketAt = System.nanoTime()
                } else if (sleepNs < -intervalNs) {
                    // 1–3 packets late (GL / video-encode / TCP burst in this process):
                    // the ring holds at most ~60 ms of content (system ring
                    // drop-to-live) — still inside the 80 ms audioLatencyMs budget.
                    // Send ASAP without discarding; the old unconditional clear()
                    // here turned every scheduling dip into an audible glitch.
                    val t = System.currentTimeMillis()
                    if (t - lastMildLateLogMs > 2_000L) {
                        lastMildLateLogMs = t
                        Log.i(
                            CarPlayConsts.TAG,
                            "CarPlay ${profile.label} audio mild-late " +
                                "behindMs=${-sleepNs / 1_000_000L} packet=$packets — " +
                                "sending live (no drop)",
                        )
                    }
                }

                val timestamp = rtpTimestamp
                rtpTimestamp = (rtpTimestamp + framesPerPacket) and 0x7fffffff
                Arrays.fill(payload, 0.toByte())
                val n = try {
                    pcm.readInto(payload, 20)
                } catch (e: Throwable) {
                    if (!pullFailLogged) {
                        pullFailLogged = true
                        Log.w(
                            CarPlayConsts.TAG,
                            "pull ${profile.label} audio failed — silence until bridge recovers",
                            e,
                        )
                    }
                    0
                }
                if (n > 0) {
                    for (i in 0 until n / 2) {
                        val lo = payload[i * 2]
                        payload[i * 2] = payload[i * 2 + 1]
                        payload[i * 2 + 1] = lo
                    }
                    pulledTotal += n
                }
                if (n < bytesPerPacket && System.currentTimeMillis() - lastShortLogMs > 2_000L) {
                    // Short/empty read → packet is silence-padded: the local ring ran dry
                    // (puller starvation or upstream system-ring drop). Throttled marker of
                    // a phone-side supply gap — distinct from the car-side underflow/queue
                    // counters, and from the TX-late "cadence drop-live" marker.
                    lastShortLogMs = System.currentTimeMillis()
                    val deficitMs = (bytesPerPacket - n) * 1_000L / (pcm.sampleRate * pcm.channels * 2L)
                    Log.i(
                        CarPlayConsts.TAG,
                        "CarPlay ${profile.label} audio short read deficit=${deficitMs}ms " +
                            "avail=${pcm.availableBytes}B ringDrop=${pcm.droppedBytes}B " +
                            "pulled=${pulledTotal / 1024}KB",
                    )
                }
                rtp[0] = 0x80.toByte()
                rtp[1] = PAYLOAD_TYPE.toByte()
                rtp[2] = ((sequence ushr 8) and 0xff).toByte()
                rtp[3] = (sequence and 0xff).toByte()
                rtp[4] = ((timestamp ushr 24) and 0xff).toByte()
                rtp[5] = ((timestamp ushr 16) and 0xff).toByte()
                rtp[6] = ((timestamp ushr 8) and 0xff).toByte()
                rtp[7] = (timestamp and 0xff).toByte()
                rtp[8] = ((ssrc ushr 24) and 0xff).toByte()
                rtp[9] = ((ssrc ushr 16) and 0xff).toByte()
                rtp[10] = ((ssrc ushr 8) and 0xff).toByte()
                rtp[11] = (ssrc and 0xff).toByte()

                System.arraycopy(rtp, 4, aad, 0, 8)
                var nc = nonceCounter
                for (i in 0 until 8) {
                    nonceBuf[4 + i] = (nc and 0xff).toByte()
                    nc = nc ushr 8
                }
                nonceCounter++
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(nonceBuf))
                cipher.updateAAD(aad)
                System.arraycopy(rtp, 0, datagram, 0, 12)
                // ciphertext||tag into datagram[12..] — zero alloc, same wire as 2.0
                // doFinal(payload). Cipher.update(buf) is NOT in-place; the prior
                // pattern discarded ciphertext and shipped plaintext+tag (HU silence).
                val sealedLen = cipher.doFinal(payload, 0, bytesPerPacket, datagram, 12)
                System.arraycopy(nonceBuf, 4, datagram, 12 + sealedLen, 8)
                udp.length = 12 + sealedLen + 8
                socket.send(udp)
                sequence = (sequence + 1) and 0xffff
                packets++
                if (packets <= 3 || packets % 500 == 0) {
                    Log.i(
                        CarPlayConsts.TAG,
                        "CarPlay ${profile.label} audio packet=$packets bytes=${datagram.size} " +
                            "ts=$timestamp clockMs=${MediaClock.videoTimestampNs() / 1_000_000L} " +
                            "pulled=${pulledTotal / 1024}KB " +
                            "avail=${pcm.availableBytes}B ringDrop=${pcm.droppedBytes}B",
                    )
                }
                nextPacketAt += intervalNs

                if (huSettlePending && packets == 1) {
                    huSettlePending = false
                    Log.i(
                        CarPlayConsts.TAG,
                        "CarPlay ${profile.label} audio HU settle pause ${HU_SETTLE_MS}ms " +
                            "(DiPlay createTrack window)",
                    )
                    val settleEnd = System.nanoTime() + HU_SETTLE_MS * 1_000_000L
                    while (running.get() && System.nanoTime() < settleEnd) {
                        try {
                            pcm.readInto(payload, 20)
                        } catch (_: Throwable) {
                        }
                        Thread.sleep(PACKET_INTERVAL_MS)
                    }
                    softPaceUntilNs = System.nanoTime() + SOFT_PACE_MS * 1_000_000L
                    nextPacketAt = System.nanoTime()
                    Log.i(
                        CarPlayConsts.TAG,
                        "CarPlay ${profile.label} audio soft-pace ${SOFT_PACE_MS}ms " +
                            "intervalMs=${SOFT_PACE_INTERVAL_NS / 1_000_000L}",
                    )
                }
            }
        } catch (e: Throwable) {
            if (running.get()) Log.w(CarPlayConsts.TAG, "CarPlay ${profile.label} audio TX ended", e)
        } finally {
            if (txSocket === socket) txSocket = null
            try {
                socket.close()
            } catch (_: Throwable) {
            }
            // 泵线程是这个 PCM 流**唯一**的读者：它退了，puller 就必须同死（见
            // [pumpExitTeardown]）。
            pumpExitTeardown(exitGeneration)
            Log.i(CarPlayConsts.TAG, "CarPlay ${profile.label} audio TX thread done packets=$packets")
        }
    }

    /**
     * SETUP bits + which facade PCM stream to read. 本类**不**自带采样率/声道：
     * 包长、RTP 步进、时间戳全部取门面 PCM 流的实际内容（`pcm.sampleRate/channels`），
     * [audioFormatBit] 只是向车机的声明，[expectedFormatBitFor] 运行时核对二者配对。
     */
    class Profile(
        val label: String,
        val audioType: String,
        val audioFormatBit: Long,
        val ssrc: Int,
        val kind: PcmKind,
    )

    companion object {
        private const val PACKET_INTERVAL_MS = 20L
        private const val PACKET_INTERVAL_NS = PACKET_INTERVAL_MS * 1_000_000L
        /**
         * After the first media RTP, DiPlay's audio worker is still in createTrack().
         * Pause so its queue does not fill to 192 (~3.8s) before the consumer runs.
         */
        private const val HU_SETTLE_MS = 1_200L
        /** ~10% under realtime to bleed any residual HU FIFO after settle. */
        private const val SOFT_PACE_INTERVAL_NS = PACKET_INTERVAL_NS * 11 / 10
        private const val SOFT_PACE_MS = 8_000L
        /**
         * Behind this much (~80 ms = [AUDIO_LATENCY_MS]) the buffered PCM is stale
         * and must be dropped; milder lateness sends the still-live content.
         */
        val RESYNC_LATE_NS = PACKET_INTERVAL_NS * 4
        private const val PAYLOAD_TYPE = 96

        /**
         * DiPlay 线路位与门面 [PcmKind] 流的唯一配对位（数字本身只存在
         * [io.github.nitsuya.aa.display.xposed.audio.AudioTapFormats] 一处）。[start] 核对。
         */
        fun expectedFormatBitFor(kind: PcmKind): Long =
            if (kind == PcmKind.MEDIA) AUDIO_FORMAT_PCM_48K_STEREO else AUDIO_FORMAT_PCM_16K_MONO

        val MEDIA = Profile(
            label = "media",
            audioType = "media",
            audioFormatBit = AUDIO_FORMAT_PCM_48K_STEREO,
            ssrc = 0xAAD15A01.toInt(),
            kind = PcmKind.MEDIA,
        )

        val SPEECH = Profile(
            label = "speech",
            audioType = "speech",
            audioFormatBit = AUDIO_FORMAT_PCM_16K_MONO,
            ssrc = 0xAAD15A02.toInt(),
            kind = PcmKind.SPEECH,
        )

        /**
         * Told to DiPlay as stream buffer depth. Slightly above screen [latencyMs] so the
         * HU holds audio until the AVC pipeline (compose→encode→TCP) catches up. Keep
         * tight (near capture LIVE_LOW) — large values make the car permanently behind
         * the phone tap even when TX is live.
         */
        const val AUDIO_LATENCY_MS = 80L

        fun open(
            host: InetAddress,
            setupResponse: RtspMessage,
            sharedSecret: ByteArray,
            streamConnectionId: Long,
            profile: Profile,
        ): CarPlayAudioEgress? {
            val dict = BinaryPlist.asDict(BinaryPlist.decode(setupResponse.body))
            val streams = dict?.get("streams") as? List<*>
            val first = BinaryPlist.asDict(streams?.firstOrNull())
            val dataPort = BinaryPlist.intOf(first?.get("dataPort"))?.toInt()?.and(0xffff) ?: 0
            val controlPort = BinaryPlist.intOf(first?.get("controlPort"))?.toInt()?.and(0xffff) ?: 0
            if (dataPort <= 0) {
                Log.w(CarPlayConsts.TAG, "CarPlay ${profile.label} audio SETUP missing dataPort dict=$dict")
                return null
            }
            val key = HkdfSha512.derive(
                sharedSecret,
                "DataStream-Salt${java.lang.Long.toUnsignedString(streamConnectionId)}",
                "DataStream-Output-Encryption-Key",
                32,
            )
            val egress = CarPlayAudioEgress(host, dataPort, controlPort, key, profile)
            Log.i(
                CarPlayConsts.TAG,
                "CarPlay ${profile.label} audio SETUP ok dataPort=$dataPort controlPort=$controlPort " +
                    "format=0x${profile.audioFormatBit.toString(16)} key=${key.size}B",
            )
            return egress
        }

        /**
         * DiPlay [AudioStreamCodec.PCM_FORMAT] bit for media entertainment:
         * `0x8000` → PCM 48 kHz stereo s16.
         */
        const val AUDIO_FORMAT_PCM_48K_STEREO = 0x8000L

        /**
         * DiPlay voice / speech bit: `0x10` → PCM 16 kHz mono s16 (nav prompts, telephony-adjacent).
         */
        const val AUDIO_FORMAT_PCM_16K_MONO = 0x10L
    }
}
