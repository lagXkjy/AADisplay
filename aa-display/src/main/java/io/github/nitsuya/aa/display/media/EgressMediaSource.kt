package io.github.nitsuya.aa.display.media

import io.github.nitsuya.aa.display.media.pcm.PcmLatency
import io.github.nitsuya.aa.display.media.pcm.PcmKind
import io.github.nitsuya.aa.display.media.pcm.PcmStream
import io.github.nitsuya.aa.display.media.pcm.PcmStreams

/**
 * 出画媒体**门面**：底层（双 VD → GLES 合成 → MediaCodec AVC，以及 system_server 采集环 →
 * PCM）到协议层的唯一取数入口。
 *
 * 门面给的是**原始编码数据**：
 * - [video]：AVC access unit（未加线路包装、未加密、未二次编码）
 * - [openPcm]：s16 PCM 字节（未编码、未打包）
 *
 * 上层（`aap/`、`carplay/`、未来新协议）只从这两个出口取数，然后按自己线路再做
 * **二次处理 / 二次编码**（RTP、SRTP/ChaCha、线路头、AAC 转码、复用）。上层**不得**再直接
 * 持有 [io.github.nitsuya.aa.display.media.host.HostVideoEncoder]、
 * [io.github.nitsuya.aa.display.media.host.HostGlCompositor]、
 * [io.github.nitsuya.aa.display.media.pcm.AudioPullRing] 或调 `CoreApi.pullCarPlay*Audio` —
 * 编码器 Surface 生命周期、GL attach / Canvas tee 回退与重挂重试、采集环水位与 pull 契约
 * 全部锁在门面里。
 *
 * Host 显示会话的**武装**（boot / resize / dpi）仍由协议侧经
 * [io.github.nitsuya.aa.display.media.host.HostDisplaySession] 决定（尺寸、inset、ownerKey
 * 是协议知识）；门面只负责把已武装的显示取成 AVC。
 */
object EgressMediaSource {
    /**
     * 进程内单例画面源（同一时刻只有一路出画，见 `egress/EgressChannel` 互斥）。
     * 协议会话换 sink 即可复用，不需要重新挂载编码器 / GL。
     */
    val video: EgressVideoFeed = EgressVideoFeed()

    /**
     * 打开一路 PCM 取用。[label] 只用于线程名与日志；[latency] 选本地水位（按该出口的车机
     * 缓冲预算），采集侧 drop-to-live 契约不变。用完必须 `stop()`。
     */
    fun openPcm(kind: PcmKind, label: String, latency: PcmLatency = PcmLatency.TIGHT): PcmStream =
        PcmStreams.open(kind, label, latency)
}
