# 画面采集 / 音频采集 链审计（结构拆分后分块审计，供最终审计核对）

**审计对象**（拆分后的取数块，未含协议线路层）：

| 块 | 文件（行数） |
|----|--------------|
| 门面 | `media/EgressMediaSource.kt`(41) · `media/EgressVideoFeed.kt`(425) |
| 画面 | `media/host/`：`HostGlCompositor`(1377) · `HostVideoEncoder`(551) · `DefaultHostDisplaySession`(579) · `HostDisplaySession`(131) · `FrameEgressTee`(231) · `HostEncodeConsts`(64) · `MediaClock`(69) · `gles/*`(304) |
| PCM 门面 | `media/pcm/AudioPullRing`(326) · `PcmStream`(123) |
| 音频采集 | `xposed/audio/`：`SystemAudioCapture`(838) · `AudioTapPolicy`(553) · `PhoneAudioMute`(617) · `MediaProjectionAcquire`(289) · `AudioTapFormats`(93) · `PcmRing`(110) |
| 消费端（只核对契约与生命周期） | `aap/AapDisplayBridge` · `aap/AapAudioEgress` · `carplay/CarPlaySourceSession` · `carplay/CarPlayHostBoot` · `carplay/CarPlayAudioEgress` · `carplay/CarPlayAacAudioEgress` · `carplay/CarPlayRtspSession` |

方法：两条链逐类通读（VD→OES→GLES→MediaCodec→`AvcSink`；system tap→`PcmRing`→Binder pull→`AudioPullRing`→`PcmStream`→泵），查**契约漂移 / 归属与生命周期 / 崩溃半径 / 热路径卫生**；跨文件引用与 import 边界扫描；`./gradlew :aa-display:assembleDebug --offline` 通过。**审计后已按 §9 补齐可安全落地的条目**（本文保留原始分析、根因与当时判断，便于最终审计追溯）。

---

## 1. 结论

**采集语义本身正常，链路闭合**：取数只有门面一个门、水位/时钟/环契约在各层一致、无门面旁路、无泄漏新路径。可以先前的 L 轮（编码链）与 I 轮（音频泵）结论仍成立。

**但「采集块」自身有两个结构性缺口 + 一个窄竞态**，都不在 happy path 上、都需要跨通道或异常路径才现形：

**审计后已补齐其中可安全落地的部分**（M1 / M2 / M3 / M4 / A2 / D1–D5 + §6.1 不变量取证告警），详见 §9；其余（M5 / M6 同步 / M7 / A1 / D6 改值 / D7）保持留观，需真机定夺。

| 级别 | 项 | 一句话 | 状态 |
|------|----|--------|------|
| **P1** | M1 | 画面门面（编码器 + GL attach）**没有归属门**：另一通道的 `disarm` 会拆掉正在出画那一路的画面 | ✅ 已修（门面 `ownerKey` + `disarm(reason, ownerKey)`） |
| **P1** | M2 | app 进程侧 pump / 门面 Handler **无崩溃半径守卫**（K 轮只覆盖了 system_server）：GL pump 里 `evaluateRate()` 及其协议回调在 try 之外，一次抛错 = 整个 AADisplay 进程被杀 | ✅ 已修（tick 分块 try + GL 线程 UEH + 门面包裹协议 lambda） |
| **P2** | M3 | `FrameEgressTee` 的 `pumpHandler` 是跨线程共享字段，旧 pump 线程的 `finally` 会置空新 pump 的 handler → 测试图案静默停摆 | ✅ 已修（identity 检查） |
| **P2** | M4 | `HostVideoEncoder.start()` 无条件分配 buffer 模式转换槽（≈10 MB @1280×720），Surface 模式下**永不使用**，且在 main looper 上分配+清零 | ✅ 已修（挪到 buffer 模式分支） |
| P2 | M5 | `bindGlOrTee` 在主线程上最坏阻塞 ~9 s（GL 线程卡死时：3 次绑定 × detach 1 s + attach 2 s） | 📝 留观（改法要么换专用串行 executor，要么削 await，两者都伤自愈；见 §9.3） |
| P2 | M6 | 中途改编码尺寸时三处不同步（VD 尺寸 / GL 合成画布+layout / 已向车机发送的 avcC）；需 HU 会话中途改 `/info` 才触发 | 🟡 局部已补：加了尺寸漂移 WARN 取证；同步改法留观 |
| P3 | M7 | 编码器 drain 线程无 `URGENT_AUDIO`（714f3af 只给音频侧提了优先级），背压路径不对称 | 📝 留观（会改变进程内调度竞争，视频侧提优先级可能反过来挖音频洞） |
| P3 | A1 | CarPlay 泵 `pcm.clear()` 只清本地环，上游 system 环（≤60 ms）未排空 → 「drop-live」后头几包仍是旧内容 | 🟡 **AAP 侧已闭合**（N 轮：drop-to-live 改 `flushPreTx` 排上游 + ts 重播种，见 `AUDIT_MINIMAL_CODE.md` §N）；CarPlay 仍留观 |
| P3 | A2 | `AapAudioEgress.peakSample` 低字节缺 `and 0xff`（依赖大数据量取 max 才不出错，属「侥幸正确」） | ✅ 已修（与采集侧写法统一） |
| P3 | D1–D5, D8 | 文档/契约漂移与死代码（详见 §5） | ✅ 已修 |
| P3 | D6–D7 | AAP `canRecaptureCodec` 默认值语义 / AAP 泵逐包分配 | 🟡 D6 已写清语义（值未改）；D7 留观 |

**处置口径**：能在源码层零真机风险定夺的已改；需要 Audi MIB3 / DiPlay 实测才能判收益或风险的（优先级、尺寸同步、排空、逐包池）一律先留观，不在源码层盲试——与 L-B 的处置一致。

---

## 2. 已核对确认（最终审计可照此逐项打勾）

### 2.1 画面采集

- [x] **只有门面持编码器 / GL attach**：`HostVideoEncoder(` / `AudioPullRing(` / `CoreApi.pullCarPlay*` 在 `media/` 之外**零命中**（grep 验证）。协议侧只递 `AvcSink` + 尺寸/帧率 + 线路事实。
- [x] **Canvas tee 与 GLES 互斥**：`setGlExclusive(true)` 同步停 pump；`bindGlOrTee` 每次重挂都 `detachEncoder` → `encoder.start()`（新输入 Surface）→ `attachEncoder`，正好对应三星 `EGL_BAD_ALLOC`「曾被 `lockCanvas` 喂过的 Surface 不能再当 EGL window」规则（`EgressVideoFeed.kt:289–330` 注释与实现一致）。
- [x] **线路上出画时不回收 MediaCodec**：`canRecaptureCodec` 在 `armMain` / `onGlChanged` / `rebindRunnable` 三个入口都判（CarPlay 传 `rtsp?.isStreaming() != true`；AAP 用默认 `true`——见 M6/D4 备注）。
- [x] **PTS 域一致**：`MediaClock`（elapsedRealtime epoch）→ AVC PTS、AAP 音频 ts、CarPlay PCM RTP 播种；重挂后 `lastPtsNs=0` 重新播种仍单调（`nextPresentationTimeNs` 保 `minStep`）。例外清单（屏帧头墙钟 NTP、AAC 每流 0 基）已在 KDoc 列明，未被代码违反。
- [x] **无 `KEY_REPEAT_PREVIOUS_FRAME_AFTER`**（QTI C2 复读灌 USB / 1e9 纳秒饿死的两段历史都规避），静止节拍由 GL `staticHold`（仅 CarPlay）承担：hold 期间不 swap、恢复时全屏 clear+重绘，不依赖 `BUFFER_PRESERVED` —— 推理成立。
- [x] **静态帧判定读计数器在 `evaluateContentCadence` 之前**（`drawFrame` 顺序正确：`staticFrame` 在 `HostGlCompositor.kt:659`、`evaluateContentCadence` 在 `:665`、hold 早退在 `:666`）。
- [x] **CSD 处理闭合**：`CarPlayRtspSession.sendVideoAccessUnit` 缓存 `lastCodecConfig`，egress 未发过 config 时先补发再发帧；会话内不重发中途 config（Audi 会拆控制通道）。AAP 侧 `sendCodecConfig` + 帧前 10 B 头 + 包装缓冲池化。
- [x] **降级/内容限帧不打架**：`contentLimited()` 上报 target=eff，会话（`onRateReport`）在 content-cap 时复位迟滞，不会误判链路故障去回收 codec。
- [x] **GL 线程无逐帧分配**（除 `applyPaneBufferSize` 真变化时的 ST 缓冲重分配与 chrome 脏帧 `texImage2D`）；cursor 独立小纹理；quiet 期 shell pull 12 tick 一次。
- [x] **Host 归属门已生效**（6e41933）：`isOwnedBy` / `stop(ownerKey)` / `requestCreateSplitDisplay` / `onAvailableDisplay` 四处都判 `isOwnedByOther`，另一路 settle 不再拆掉出画路的 pane SurfaceTexture（SurfaceFlinger `dequeueBuffer -19` 那条已闭环）。

### 2.2 音频采集

- [x] **线格式单一真源**：`AudioTapFormats`（48k/2ch、16k/1ch、bytes/ms、环容量与水位）→ `PcmStreams.open` 只配对 `PcmKind`↔率/声道 → 泵只读 `pcm.sampleRate/channels`，SETUP 的 `audioFormatBit` 只是声明并在建流时核对（L1/L2 未回退）。
- [x] **两路内容互斥不混**：media 只 `REMOTE_SUBMIX`（含高德 `FLAG_NO_MEDIA_PROJECTION` 的 USAGE_MEDIA TTS），speech 只 AudioPolicy `AudioMix`（nav/assistant），**绝不开第二个 remotesubmix**（DiPlay 重音）。speech 起不来就静音，不复制 media。
- [x] **帧对齐**：reader 对奇数读长做整帧下限（media 4 B / speech 2 B），环 trim 全部 4 B 对齐，`pull` 的取用不会 shift s16 对。
- [x] **SPSC 环无死循环**：`PcmRing.pull` 的 `chunk = min(take-off, available, capacity-tail)` 与 `write` 的向上取整 drop 都按注释修好；实际数据量（读 3840 B / pull 64 KB，容量 384 KB / 1.15 MB）永不触发两处防御性 clamp（见 D3）。
- [x] **arm/disarm 归属与聚合**：tap 只跟 `reportCarPlaySessionLive`（CarPlay ∪ AAP 聚合）走；`setCarPlayAudioEgressEnabled(false)` 在 `carPlaySessionLive` 仍真时忽略（软重连不弹手机音量）；zombie arm（app 进程没了）由 watchdog 走完整 session-end。
- [x] **看门狗判定顺序闭合**：desired → app 存活 → pull 超时(5min，rearm keep-mute) → unarmed rearm → reader 死/窗口零写入（`READER_DEAD_REARM_MAX=3` 封顶）→ remotesubmix `dropDelta≥50KB` force rearm；`captureHandler === handler` 防双 tick；`readerDeadStreak` 故意不在 `pruneArmingStateLocked` 复位（注释与实现一致）。
- [x] **重入/身份**：arm 窗口统一 `Binder.clearCallingIdentity()`（MediaProjection / REMOTE_SUBMIX / AudioPolicy 都查 calling uid）；`opLock` 从不跨 `setStreamVolume` 持有（VOLUME_CHANGED 同步派发死锁历史保持）；mute 引擎只用 gate lambda 快照。
- [x] **本地环把 Binder 挪出节奏线程**：单 puller（64 KB 粗拉、8 ms 空闲节拍）→ 泵本地读（`readInto` 零分配）；worker 是**唯一写者**，`flushUpstream` 在 worker 上执行 + 有界等待（I3 边界仍成立）；按出口的 `PcmLatency`（AAP TIGHT 100/20，CarPlay LOOSE 300/50）。
- [x] **单消费者不变量未被破坏**：CarPlay 每个 egress 自带 `PcmStream`，`slot.getAndSet(egress)?.stop()` 先停旧 puller；AAC 与 PCM media 由 HU 能力二选一（`mib3`）；re-SETUP 先停三路；AAP 用进程静态 `MEDIA`/`GUIDANCE`（一个 `AapSourceSession` ↔ 一个 `AapAudioEgress`，`sessionRef` 门保证不并存）。→ 见 §6 不变量。
- [x] **mute 只在 playback-capture**：现活路径恒 `remote-submix` ⇒ `PhoneAudioMute` 整机 dormant（split 文档已声明），arm 路径反而显式 `clearHeldMute`，不饿死 tap。

### 2.3 块边界（拆分后）

- [x] `media/` 不 import `aap/` / `carplay/`；`xposed/audio/` 只 import `xposed.util.*` + `CoreManagerService`（zombie 拆会话），无协议依赖；协议包不反向进 system_server。
- [x] AIDL 名称冻结（`pullCarPlay*` / `reportCarPlaySessionLive` 复用），`setGlFeedListener` / `awaitCompositor` / `attachEncoder` 只在 `media` ↔ `media.host` 之间，未泄漏到协议。
- [ ] 观察项（非缺陷）：`media/host` 依赖 `ui.aa.split` 的 `SplitPane` / `PaneAppStack` / `SplitAppEntry` / `HidSplitLayout`（纯几何与栈类型，无 View）。日后若拆 `ui` 包，这些中性几何类型宜下沉到独立包，别让 `media.host` 继续往 `ui.*` 上靠。

---

## 3. P1 发现（已在 §9.2 / §9.1 落地；下面保留根因与触发分析）

### M1 — 画面门面没有归属门，另一通道可拆掉正在出画的画面

- **位置**：`media/EgressVideoFeed.kt:217 disarm(reason)`（无 owner 概念，只判 `armed`）；调用点 `carplay/CarPlaySourceSession.kt:109`（`releaseHostPipeline`）、`:644`（`stop`）、`aap/AapDisplayBridge.kt:228`（`tearDown`）。
- **对照**：`HostDisplaySession` 已经补了归属门（`isOwnedBy` / `stop(ownerKey)` / `ProjectionSessionGate.isOwnedByOther`，见 6e41933），`ProjectionSessionGate` KDoc 明确写「A channel must neither destroy **nor stop** the shared session while another owner is live」。**编码器 + encoder Surface attach 同样是共享会话的一部分，却没有这道门。**
- **触发**：两通道媒体态短暂并存时，迟到的 release/tearDown。最具体的一条：CarPlay `releasePhoneAudio`（HU media 没了的 4 s debounce，`PHONE_AUDIO_RELEASE_DELAY_MS=4000`）到点执行时，先 `reportOwnerLive(false)` —— 若此时 AAP 是 live，聚合位仍为真（system 侧 tap/音量都正确保持），**但接着无条件 `feed.disarm()`**：把 AAP 的 `sink` 置 null、`detachEncoder`、`encoder.stop()`。`CarPlayHostBoot.stop()` 被 owner 门挡掉，门面却没有。
- **影响**：AAP 画面冻结在最后一帧（编码器已停），门面 `feedMode=idle` / `armed=false`，GL pump 停了（不烧 GPU，但 pane 缓冲开始积压）；AAP 不会自愈——只有下一次 `startFor` 才会重新 `arm`。现场表现 = 「AA 有声音、画面死了」，比 Host 被拆更难归因。
- **最小改法**（择一，都约 5–15 行）：
  1. 门面带 owner：`arm(..., policy=VideoFeedPolicy(ownerKey = ProjectionSessionGate.OWNER_*))`，`disarm(reason, ownerKey)` 内比对当前 owner，不同则只记一行日志跳过（与 `HostDisplaySession.stop` 完全同形，日志口径也一致）。
  2. 或在三个 release 点前判 `ProjectionSessionGate.isOwnedByOther(self)` 再决定要不要 `disarm`（改动更散，门面仍不可验证）。
  倾向 1：契约在门面里，调用点无法漏。

### M2 — 采集块的崩溃半径没有守卫（K 轮的覆盖面没跟着拆到 app 进程侧）

- **位置与机制**：
  - `HostGlCompositor.renderTick`（`:208–222`）：`drawFrame()` 在 try 里，**`evaluateRate()` 不在**；`evaluateRate` → `onRateReport` → `DefaultHostDisplaySession.glRateReport` → `EgressVideoFeed.onRate` → **协议回调**（`CarPlaySourceSession.onRateReport` → `applySupplyFps` → `feed.setSupplyFps` …；AAP 自适应码率同路）。
  - `HandlerThread("host-gl-compose")`（原 `carplay-gl-compose`，共享栈线程名已中性化） 没有 `uncaughtExceptionHandler` → 走 `RuntimeInit` 装的默认 handler → **整个 AADisplay 进程被 `killProcess`**（K 轮在 system_server 侧论证过的同一机制，app 进程同样适用）：FGS / 协议会话 / 画面+声音全没，system 侧 tap 变僵尸（由 watchdog 在 ≤30 s 内按 session-end 收）。
  - 顺带：`HostGlCompositor.stop()` 的 release 消息只有 `try{...}finally{countDown}`，没有 catch（`releaseGl` 内多数调用已各自包，但整段裸奔）；`EgressVideoFeed` 上 main 的 `bindGlOrTee` / `armMain` / `rebindRunnable` 也没包，而 `policy.rearmDisplay()` 是**协议侧 lambda**（`CarPlayHostBoot.ensureStartedSync`）——在 main 上抛 = 进程死。
  - `FrameEgressTee.render` 的 `evaluateRate()` 同样在 try 外，但 pump 线程自带 UEH → 进程不死，pump 会死（见 M3）。
- **⚠ 修法注意（别照 K 轮直接换 SafeHandler）**：`renderTick` 的**重新投递在 Runnable 末尾**，消息级 catch（`SafeHandler.dispatchMessage`）虽然保住 looper，但那次 tick 的 `postDelayed(this, …)` 不会执行 → pump 照样停摆，只是不死。必须把 catch 收进 tick 体内（`evaluateRate()` 与 `drawFrame()` 同一 try，或 tick 用 `try { … } finally { 重投递 }`），并给 GL `HandlerThread` 补 UEH 兜底日志。
- **概率**：低（回调链上都是字段读写与日志）。但这是**架构性**问题：采集节拍线程直接调用协议策略回调，没有隔离层；门面把 `onRateReport` / `rearmDisplay` / `canRecaptureCodec` 三个协议 lambda 直接插进自己的节拍路径，等于把协议的全部抛面搬进了 pump 线程。
- **最小改法**：① `renderTick` / tee tick 的 try 扩到 `evaluateRate()`（各 1 行）；② 门面内包 lambda：`onRate()`、`policy.canRecaptureCodec()`、`policy.rearmDisplay()` 三处 `runCatching` + 一行日志（约 6 行），使协议异常不进入采集节拍线程与 main。

---

## 4. P2 / P3 发现（状态见 §1 表：M3 / M4 / A2 已修，M6 只加了取证 WARN，M5 / M7 / A1 留观）

| # | 位置 | 现象与根因 | 触发条件 / 概率 | 建议 |
|---|------|-----------|----------------|------|
| **M3** | `media/host/FrameEgressTee.kt:128 / 186 / 192` | `pumpHandler` 是实例字段：新 pump 线程先 `pumpHandler = handler` 再 `post(pumpTick)`；**旧** pump 线程退出时的 `finally { pumpHandler = null }` 会把它置空 → `pumpTick` 里 `val handler = pumpHandler ?: return` 直接返回，不再重投递 → tee 永不再喂帧（`feedMode` 仍显示 `tee-canvas`，画面冻在最后测试图案）。旧线程只有在 `encodeCanvas`/`lockCanvas` 卡住（codec 输入队列满 = 线路停摆时）才会晚退出。 | 停→启（`setGlExclusive(true)` 后 GL 绑定失败回到 tee）+ 旧 pump 恰卡在 `lockCanvas`。窄，但和「HU 不读 TCP」的现场重叠。**rebind retry（1 s × 15）能自愈**，超上限后不可自愈。 | 局部 handler（tick 用捕获的 handler 重投递）或 `if (pumpHandler === handler) pumpHandler = null`。1 行。 |
| **M4** | `media/host/HostVideoEncoder.kt:80–81`（在 `:96 surfaceOk` 之前） | `start()` 先无条件分配 `argbSlots`/`nv12Slots`：1280×720 ≈ **10.1 MB**（7.4 MB ARGB + 2.8 MB NV12），**Surface 输入路径完全不用它们**；且在 main looper 上分配+清零（≈10 MB memset）。`bindGlOrTee` 每次绑定/重挂都会 `start()`（最多 3 次尝试 × 15 次 rebind）。 | 每次（重）挂 GL 都发生，常态 1 次/会话；GL 反复失败时几十次 → 数百 MB 瞬时垃圾 + main 卡顿。 | 把两处 slot 分配挪到 `surfaceOk == false` 分支（或 `start()` 末尾按 `surface == null` 条件分配）。语义等价，因为 `encodeBitmap` 只在 `hasSurfaceInput()==false` 时被 tee 调用。 |
| **M5** | `media/EgressVideoFeed.kt:310–330` × `HostGlCompositor.attachEncoder`(2 s await) / `detachEncoder`(1 s await) | 编解码器动作串行到 main（门面 KDoc 的设计），但 attach/detach 都要**在 main 上等 GL 线程**：`GL_BIND_MAX=3` → 最坏 3×(1 s+2 s) ≈ **9 s 主线程阻塞**。GL 线程若卡在 GPU/`eglSwapBuffers`（编码器不排空时会发生），main 跟着卡 → FGS 进程 ANR / 状态页无响应。 | 需要 GL 线程真卡死（本身就是画面故障），非独立故障。 | 不改（改法要么把 codec 动作搬到专用单线程 executor——大改；要么缩 await/尝试次数——削弱自愈）。列为留观；若现场见「GL 绑定失败 + UI 无响应」日志再定。 |
| **M6** | `DefaultHostDisplaySession.resizeShellMain` / `HostGlCompositor.setContentRect`(仅 boot 调) / `attachEncoder`(唯一改 `encodeW/H` 处)；`EgressVideoFeed.armMain` 的 skip-while-live 早退；`CarPlayRtspSession.sendVideoAccessUnit` 的 `hasSentConfig()` | 会话中途改编码尺寸时三处不同步：① `resizeShell` 只改 system 侧 VD 尺寸与 pane ST 缓冲，而 GL 的 `encodeWidth/Height` + `contentLeft/top/layoutW/H` 只在 `attachEncoder` 更新——若那一次 `arm` 因「线路上正在出画」跳过回收，GL 仍按旧 layout 每帧把 pane ST 缓冲拉回旧尺寸（`drawFrame` 里的 `applyPaneBufferSize`），VD 新尺寸内容被拉伸；② 等真回收时若同一 screen egress 已 `hasSentConfig()`，新 avcC 会被「skip mid-stream CONFIG」丢掉 → 车机用旧 SPS 解新尺寸 AU。 | 需 HU 在会话中途改 `/info`（MIB3 恒定，DiPlay 不变）→ 现实概率低，但 Audi 1412×654 这类「boot 用常量、SETUP 用 /info」的路径已经证明尺寸确实会二次变化。 | 先只加**取证日志**：`resizeShell` 与 `attachEncoder` 尺寸不一致、且 `hasSentConfig()==true` 时打一行 WARN（<5 行）。真正的同步改法（尺寸变化也重挂 fresh Surface + 重发 config）需 Audi 真机才能验。 |
| **M7** | `HostVideoEncoder.kt:167`（`host-avc-drain` 裸线程，原 `carplay-avc-drain`）、`137`（converter） | 音频侧（system reader / puller / 三个泵）全部 `THREAD_PRIORITY_URGENT_AUDIO`（714f3af 明确为「治随机短断」），视频 drain 线程没提优先级。drain 慢 → 输出缓冲积压 → `GraphicBufferSource` 反压 → GL `eglSwapBuffers` 节流 → 帧率掉 +（关键）音频泵在同一进程里与它抢 CPU。 | 进程内负载尖峰时（C2 + GL + 协议 pump + iAP2 同时）。 | 留观：drain 线程用 `THREAD_PRIORITY_URGENT_DISPLAY`（或音频同级）理论对称，但会改变进程内调度竞争，须真机看 `HostGlCompositor rate` / `short read deficit` 两侧是否同时改善再定。 |
| **A1** | `carplay/CarPlayAudioEgress.kt:195`（`pcm.clear()`） | 泵落后 >80 ms 时只清**本地**环，上游 system 环（≤60 ms）没排空 → realign 后头几包仍是旧内容（≈3 包）。`PcmStream.flushPreTx()` 是 worker 串行 + 300 ms 有界等，若在泵上调用会自己造成一次停顿。 | 泵被 GL/C2/TCP 挤慢时（日志 `audio cadence drop-live`）。 | 留观（与 I3 同类：为几条边界加状态逻辑不值）。若要修：清本地环后由 puller 侧做一次 drain-on-request（复用 `flushRequested`，但跳过 latch 等待），须先过全局链路评估。 |
| **A2** | `aap/AapAudioEgress.kt:239` | `pcm[i].toInt() or (pcm[i+1].toInt() shl 8)`：低字节未 `and 0xff` → 低字节 ≥0x80 时该样本被算成 `低字节-256`（绝对值 ≤128，可低至 1）。64 KB 缓冲里靠其它样本取 max 才不显错，属侥幸正确。`SystemAudioCapture` 的同类峰值扫描写法是对的（`and 0xff`）。 | 只影响 `AUDIBLE_PEAK=32`（≈-40 dBFS）这一个「手机是否还在出声」判据；实际几乎不会误判。 | 补 `and 0xff`（1 处，与采集侧统一写法）。无真机依赖。 |

---

## 5. 卫生 / 契约漂移（D 组；D1–D5 已按 §9.1 零行为改动落地，D6 只定调语义，D7 留观）

| # | 位置 | 内容 |
|---|------|------|
| D1 | `media/EgressVideoFeed.kt`（`AvcSink` KDoc）+ `HostVideoEncoder.kt:34–38`（构造 KDoc）与 `:413–416` | 三处都写「`bytes` 是池化缓冲，回调返回即回收」，但 `drainOnce` 明确**每帧精确尺寸新分配** `ByteArray(info.size)`（且注释说明是刻意的：消费端按 `array.size == AU 长度` 处理）。契约描述与实现相反：消费端其实可以保留该数组。→ 要么把 KDoc 改成「每帧新分配、按 `bytes.size` 为 AU 长度、勿改数组内容」，要么真做池化（后者要动 `AapDisplayBridge`/`CarPlayRtspSession` 的复制策略，不建议顺手做）。 |
| D2 | `HostVideoEncoder.kt:52, 230, 329, 460` | `frameIndex` 只写不读（4 处）→ 死字段。 |
| D8 | `HostGlCompositor.kt`（落地 D2 时顺带查出） | 同类死代码：`frameIndex` 只写不读——`encodeOes` 的 PTS 明确走 `MediaClock`（原注释即「not frameIndex」），计数器只增到进程结束。**注意** `FrameEgressTee.frameIndex` 是活的（画测试图案文字 + 每 3 帧换图案），别一并删。 |
| D3 | `xposed/audio/PcmRing.kt:71`（`if (available > capacity) available = capacity`）+ `media/pcm/AudioPullRing.kt`（`write` 内同款向下取整 drop 的 `drop > available` 分支） | 在实参下不可达（drop 需求 = `available + srcLen - cap ≤ available`，因 `srcLen` 已先截到 `cap`）。保留作防御可以，但两处口径不同（一处有 clamp、一处没有），宜统一或注释「仅防御，实参不可达」。 |
| D4 | `media/pcm/AudioPullRing.kt:13, 134` | KDoc 两处写 system 环「≤100 ms」，实际 `AudioTapFormats.LIVE_HIGH_MS = 60`（同文件 `SLOW_PULL_MS=40` 的注释按 60 推）。→ 改文案。 |
| D5 | `media/pcm/PcmStream.kt:56`（`bytesPerMs`）与 `AudioTapFormats.*_BYTES_PER_MS` | L1 已收口线格式，但 `PcmStream` 仍自己再算一遍 bytes/ms（`PcmStreams.open` 里第三处也算）。三处公式相同、单位不同（`Long.toInt` vs `val`）。可让 `PcmStreams.open` 直接把 `AudioTapFormats` 的 bytes/ms 传进 `PcmStream`，彻底一处。 |
| D6 | `media/EgressVideoFeed.kt` 中 AAP 侧 `VideoFeedPolicy`（`AapDisplayBridge.kt:194–197`）未设 `canRecaptureCodec` → 默认 `{ true }`：AAP 会话在**线路出画中**也可能被 GL 事件/`setSupplyFps`/rebind 触发 codec 回收并重发 CSD。AAP 的 aare 通道有 `sendCodecConfig` + 帧 key 标志，历史上（`contentLimited` / `setPressureFps` 走 GL pump 不回收）没出过事，但这个"默认允许"与注释里「严格车机当非法流拆链」的风险描述并不对称。→ 至少在 `VideoFeedPolicy` KDoc 写清「AAP 依赖 HU/库能在任意时刻吃 CSD」，或让 AAP 也传 `canRecaptureCodec = { video 通道未出画 }`。属**语义澄清**，改值须真机 DHU 验证。 |
| D7 | `aap/AapAudioEgress.kt:425` | 每包 `ByteArray(10 + bytesPerPacket)`（48k 立体声 ≈96 KB/s 垃圾）在 `URGENT_AUDIO` 泵上。注释已说明为何不能复用（`MediaSinkChannel.sendData` 可能不复制就入队）。可用 `AapDisplayBridge` 那套归还池（`releaseFrameBuf`）同形收口；属卫生，不改语义。 |

---

## 6. 需要在最终审计里显式保留的**不变量**（不是 bug，是没写进代码的前提）

1. **一个 `PcmKind` 同时只有一个 puller**。system 侧 `PcmRing` 与 `AudioPullRing` 都是**消费型**环（`pull` 即取走），两个消费者会分食同一 PCM（两路各半、各自短读补静音 → 双路都烂）。当前由三重事实保证：AAP 单会话单 `AapAudioEgress`（进程静态 `Profile`）、CarPlay 每 egress 一条流且 `slot.getAndSet().stop()` 先停旧、`ChannelOrchestrator` XOR。**新增协议 / 允许双通道并行 / 在门面里做 fan-out 时，这条必须先上硬保护**。**已加取证告警**：`PcmStreams.noteLive/noteDead` 在 `PcmStream.start/stop` 记账，同一 kind 出现两个不同实例的活跃流即打一行 `AADisplay_PcmStreams` WARN（不自动拆、不改变现有时序；现有建流顺序不会误报，因为告警在 `start()` 时点而旧流已在 `getAndSet().stop()` 里停）。更进一步的硬门（在门面里拒绝第二个 `start()`）会破坏「先建新流、后停旧流」的正常顺序，故仍不做。
   - **2025-11-21 真机命中（DiPlay 音频卡顿）**：不变量确实被破，但入口不是 fan-out，而是 **egress 生命周期**——`CarPlayAudioEgress.stop()` 旧语义靠 `running` CAS，**先到的 stop 会静默丢失**，而 `setupAudioStream` 是 `slot.getAndSet().stop()` → `egress.start()` 两步；iAP 在两步之间断开 → egress 被摘出 slot（stop 丢失）后又 `start()`，puller 从此无人拆（后续重连也不死）。当时的取证告警也只记「每 kind 最近一个」，孤儿被后一次 `noteLive` 覆盖 → 只响过一次。已收口：两条 CarPlay 流（PCM `CarPlayAudioEgress` + AAC `CarPlayAacAudioEgress`）加一次性 `stopped` 闩（stop 幂等且闩住后到的 start）+ worker `finally` 自拆（带代次门，老一代不能拆新一代的流，保住 MIB3 claim 阶段重试）；门面 `liveByKind` 改**集合**，孤儿全程可见（`PCM MEDIA has N live streams`）。硬门仍不在门面做。
2. **共享 Host 显示 = 谁武装谁拆**（已代码化）；**画面门面（编码器/attach）也是同一资源** —— M1 修复后也已代码化（`VideoFeedPolicy.ownerKey` + `disarm(reason, ownerKey)`），门面上的跳过日志与 `HostDisplaySession` 同口径。
3. **`MediaClock` 的四个时钟域例外**（L-B1）未变；任何一路改时间戳前先对齐 KDoc 列表。
4. **`dormant` 的 mute / playback-capture / RENDER 升级路径**仍是有意保留（split 文档 §3），别在采集审计里当死代码删。
5. **K7 / K8（system_server 采集 reader / rearm 裸线程）曾成立 —— 已收口**：两个 reader 的环写 + 峰值扫描 + `copyOf` 已套 try（一次抛错只丢一帧；连续 `RING_FAULT_MAX=50` 次退出循环，之后 watchdog 见 `windowWritten <= 0` / 线程死 → force rearm 重建整个 tap），`aad-cp-audio-*` 四处裸线程加 `guardWorkerThread`（新原语，见 `xposed/util/CrashGuard.kt`）。记录在 `docs/AUDIT_MINIMAL_CODE.md` **§K-C**（条目已按新文件名更新）。**同类的「framework 主动派发进 system_server」入口仍有数处未收**（`PhoneAudioMute.volumeReceiver` 的 `shouldEnforce`/`enforceNow`、`CoreManagerService` 车机权限 rx 及其中的 `BluetoothProfile.ServiceListener`、`CarPlayBootArm` rx、`SplitDisplayController.packageReceiver`），登记在 **§K-D**，判为下一轮的独立一批（一类一个原语，不手写 try）。K11（`onCreateSplitDisplay` 半成品控制器）与 I3（`flushUpstream` 300 ms latch 超时）仍成立、仍不改。

---

## 7. 真机核对清单（确认「采集正常」的最小日志集，装好模块 + 重启后）

| 链路点 | 期望日志（TAG） |
|--------|-----------------|
| Host 武装 | `HostDisplaySession started content=… encode=… dpi=… ratio=… staticHold=`（`AADisplay_CarPlay`），随后 `HostDisplaySession onAvailableDisplay id=… create=true` |
| 门面取画 | `video feed arm encode=WxH@Ffps gl=true` → `video feed=gl-compositor attempt=1`（**不得**长期 `feed=tee-canvas`） |
| 编码器 | `AVC encoder WxH@Ffps input=surface`（**不得**见 `input=buffer`，见 M4 关联的 `AVC worker … convertAvg=`）；`AVC gop=1s profile=High bitrate=…` |
| 供给节拍 | `HostGlCompositor rate ~X fps target=60 negotiated=60`（X 接近 target；出现 `contentCap` 属内容限帧，不是故障） |
| 静止保持（CarPlay） | `static hold: encoder idle (…)` + `static hold released (… ticks)` 成对出现 |
| 音频采集 arm | `armed: media=remote-submix speech=audio-policy-mix … phoneMuted=false …`（`AAD_CarPlayAudioCap`；speech 起不来只应见 `no speech tap — leaving speech silent`，**不得**见第二个 remotesubmix） |
| 采集活着 | 每 30 s：`watchdog media=remote-submix … pulledMedia=…KB dropDelta=0KB pcmPeak>0 muteThread=false`；`pcmPeak=0` 且 `pulledMedia>0` = tap 静默（车机侧会是空 AAC/静音） |
| 供给缺口取证 | `CarPlay … audio short read deficit=…ms avail=…B ringDrop=…B`（手机侧环饿）/ `pull … took …ms (slowPulls=…)`（Binder 慢、上游环被削）/ 车侧 `underflow=` `droppedChunks`（线路侧）。AAP 侧同名 `AapAudio … short read deficit` |
| 拆链 | `video feed disarm reason=…` + `HostDisplaySession stop reason=… displayId=…` 成对；**只应出现一次**，另一路后到时应见 `stop skip — armed by '…'`（若见 `video feed disarm` 早于出画路的 stop，就是 M1 现场） |

本轮已改代码（见 §9），所以基线里新增了这几行可用于确认补齐生效：`video feed disarm skip — armed by '…', request '…'`、`video feed disarm reason=… owner=… cbFailures=0`、`AVC gop=…` 之后**不再有** `AVC worker … convertAvg=`（Surface 模式常态）、`PCM MEDIA has TWO live streams`（不应出现；现同形改名为 `PCM <kind> has N live streams`，N≥2）不应出现；`audio TX/arm refused — stream already released` 不应在**正常会话**出现（它只在「释放与建流抢同一步」时出现，出现即表示未拆的孤儿已被拦住）、`HostGlCompositor rate report failed` / `video feed sink threw`（不应出现）。

---

## 8. 修改批次与结果

| 批次 | 内容 | 真机依赖 | 结果 |
|------|------|---------|------|
| B1（安全、可先做） | M2 的 tick 分块 try + GL 线程 UEH + 门面包裹协议 lambda；M3 pumpHandler identity；M4 slot 挪位；A2；D1–D5 | 无 | ✅ 已落地（§9.1） |
| B2（结构性小改） | M1 门面 ownerKey（与 `HostDisplaySession.stop(ownerKey)` 同形）+ §6.1 取证告警 | 需 AAP+CarPlay 双通道并存切换回归（见 §7 拆链行） | ✅ 已落地（§9.2），待真机顺带确认 |
| B3（需真机定夺） | M6 尺寸中途变更**同步**、M7 drain 优先级、A1 drop-live 排空、D6 AAP `canRecaptureCodec` 取值、D7 AAP 泵缓冲池 | Audi MIB3 + DiPlay 双测 | 📝 未做；仅 M6 的取证 WARN 已加、D6 的语义已写清 |
| B4（K 轮尾巴，不依赖真机） | system_server 采集 reader / rearm 裸线程 + 屏状态 Receiver 的崩溃半径（K7 / K8 / K9） | 无（system_server 侧改动，装包后需重启） | ✅ 已落地，见 `AUDIT_MINIMAL_CODE.md` §K-C；同类剩余见 §K-D |

---

## 9. 本轮已落地（补齐）

### 9.1 零真机风险项

| # | 文件 | 改动 |
|---|------|------|
| M2a | `media/host/HostGlCompositor.kt` | `renderTick` 里 `evaluateRate()` 拆成自己的 try/catch —— 协议帧率策略抛错不再带走这一拍的重投递，也不杀单条 GL pump（原注释与日志口径保持）。**注意**：不能用消息级 `SafeHandler` 代替（K 轮那种），因为 tick 的重投递在 Runnable 末尾，消息级 catch 会吞掉它 |
| M2b | 同上 | `host-gl-compose`（原 `carplay-gl-compose`）`HandlerThread` 补 `uncaughtExceptionHandler`（兜底日志）。作用是把「整进程被 `KillApplicationHandler` 杀掉（画面+声音+会话全没，system 侧 tap 变僵尸）」降级为「这一路画面停摆，等下次 HU release / 通道切换重新武装」。**没有**试图在 UEH 里做状态自愈（改 `encoderAttached` / 调 `stop()` 会在正在解栈的线程上留 GL 泄漏或死锁）——见 §9.3 |
| M2c | `media/host/HostGlCompositor.kt` | `stop()` 的 release 消息补 `catch`（原来只有 `try/finally`） |
| M2d | `media/EgressVideoFeed.kt` | 三个协议 lambda 在门面内包裹：`canRecaptureCodec()` → 私有 `canRecapture(reason)`（**抛错按 false**：宁可不回收也不做有风险的回收，四个调用点统一走它）；`rearmDisplay()` → `runCatching … getOrDefault(false)`；`onRateReport` → `onRate()` 内 try/catch。`AvcSink.onAccessUnit` 也在门面 try 内 —— 协议 sink 抛错只丢这一帧，不再打死编码器 drain 线程（一次抛错即永久停摆的旧风险）。新增取证计数 `cbFailures`（sink + 帧率上报共用，首次抛错打完整栈，`disarm` 日志里带 `cbFailures=`） |
| M3 | `media/host/FrameEgressTee.kt` | pump 线程 `finally` 改成 identity 检查（`if (pumpHandler === handler)`），旧 pump 线程退出不再误空新 pump 的 handler；tick 里 `evaluateRate()` → `evaluateRateSafe()`（抛错不影响重投递） |
| M4 | `media/host/HostVideoEncoder.kt` | ARGB/NV12 转换槽从 `start()` 顶部挪到 `if (surface == null)`（buffer 模式）分支：Surface 模式（常态）每次（重）挂省掉 ≈10 MB 分配+清零（1280×720），main looper 上少一次 10 MB memset。`stop()` **不**主动释放槽（若在 buffer 模式用过，会保留到下次 `start()`）——刻意不动：释放会与在飞的 `convertSlot` 抢索引，换来 AIOOBE 噪声日志，而 buffer 模式本身已是罕见回退 |
| A2 | `aap/AapAudioEgress.kt` | `peakSample` 低字节加 `and 0xff`，与 `xposed/audio/SystemAudioCapture` 的峰值写法对齐（`0x0AFF` 这类样本从前会被读成 1） |
| D1 | `media/EgressVideoFeed.kt`（`AvcSink`）+ `HostVideoEncoder` 构造 KDoc | 「池化缓冲、返回即回收」改成实际契约：每帧**新分配、长度恰等于 AU**；可同步写线或复制走，不得改内容 / 当可复用缓冲 |
| D2 + D8 | `media/host/HostVideoEncoder.kt`、`media/host/HostGlCompositor.kt` | 删两处只写不读的 `frameIndex`（encoder：声明 + 2 处 `++` + `stop()` 复位；GL：声明 + `++`，并把「not frameIndex」注释改成「not a frame counter」以保留那句设计意图） |
| D3 | `media/pcm/AudioPullRing.kt` + `xposed/audio/PcmRing.kt` | 两处环 drop/clamp 不对称处补注释：说明「防御性、实参下不可达」并要求两处公式改动时同步 |
| D4 | `media/pcm/AudioPullRing.kt`（2 处）+ `aap/AapAudioEgress.kt`（1 处） | 「system 环 ≤100 ms」→ `≤ LIVE_HIGH_MS`(60 ms) |
| D5 | `media/pcm/PcmStream.kt` | `bytesPerMs` 不再自算，由 `PcmStreams.open` 从 `AudioTapFormats.{MEDIA,SPEECH}_BYTES_PER_MS` 带入，环容量/水位与上层换算共用同一个数（第三处公式消失） |
| D6 | `media/EgressVideoFeed.kt`（`canRecaptureCodec` KDoc） | 写清 AAP 用默认 `true` 的依据与「改这条默认值要真机 DHU 复测」；取值未改 |
| §6.1 | `media/pcm/PcmStream.kt` | 单 puller-per-kind 不变量的**取证告警**（`liveByKind` + `noteLive/noteDead`，`AADisplay_PcmStreams` WARN）。不做硬门的原因：CarPlay 的正常建流顺序就是「先 open 新流、后停旧流」，硬门会误拒新流 |
| §6.1 追加（2025-11-21） | `carplay/CarPlayAudioEgress.kt`、`carplay/CarPlayAacAudioEgress.kt`、`media/pcm/PcmStream.kt` | 真机命中的孤儿 puller：两路 CarPlay 流加外部释放闩（`stop()` 幂等、闩住后到的 `start()`）+ 泵/编码/pacer `finally` 自拆（`lifecycle` 锁 + worker 代次门，自拆不自 interrupt），取证 `liveByKind` 单值→集合。线路 / 节奏 / 握手 / claim 时序未动 |

### 9.2 结构性小改（M1）

| # | 文件 | 改动 |
|---|------|------|
| M1a | `media/EgressVideoFeed.kt` | `VideoFeedPolicy` 新增 `ownerKey`；`arm()` 把它记进 `feedOwner`；`disarm(reason, ownerKey = "")` 在 owner 不符时整段跳过并打 `video feed disarm skip — armed by '…', request '…' reason=…`（与 `HostDisplaySession.stop` 同口径）。空 owner = 无条件（兼容无归属调用） |
| M1b | `aap/AapDisplayBridge.kt` | `ensureFeedArmed` 带 `ownerKey = OWNER_AAP`；`tearDown` 用 `disarm("aap-bridge", OWNER_AAP)` |
| M1c | `carplay/CarPlaySourceSession.kt` | `ensureEncoderMain` 带 `ownerKey = OWNER_CARPLAY`；`releaseHostPipeline` / `stop` 两处 `disarm` 带 owner |

语义要点：画面出口只有一个编码器实例，所以「AAP 的 disarm」在 CarPlay 拥有出口时本来就没有可拆的东西——跳过才是对的；反过来 CarPlay 迟到 release（4 s debounce）不再能拆掉 AAP 的画面。交接仍靠 `arm()` 覆盖 `feedOwner`，与 `ProjectionSessionGate` 的 XOR 前提一致。

### 9.3 刻意不改的部分（本轮判过，理由记下）

1. **`DefaultHostDisplaySession` / `EgressVideoFeed` 在 main looper 上的裸 post 不套 `SafeHandler`**。app 进程侧一次未接住的抛错代价是「会话死 + FGS `START_STICKY` 重启」，与 system_server 侧「整机软重启」不同量级；而消息级 catch 会顺手吞掉 `vdCreateRetryRunnable` / `renderTick` 这类**末尾重投递**，把「崩一次」变成「静默停摆」，反而更难查。真正需要收口的采集节拍线程与门面 lambda 已在 §9.1 处理。
2. **GL 线程 UEH 里不做状态自愈**（见 M2b）。代价要知道：pump 线程一旦真的死了，之后 `stop()` 的 release 消息投不到 → latch 空等 2 s、GL 对象（program / FBO / OES texture / window surface）不回收。这是「线程死亡」这一病态路径下的额外成本，换来的是进程与会话存活；根因仍应按 UEH 日志修协议侧。
3. **M6 的 CSD 侧只留注释不加第二条 WARN**：在 `CarPlayRtspSession` 记「已发过的 avcC」再比对，是在协议层加状态；其噪声曲线（level/SPS 变化是否常见）只有 Audi 真机能判。arm 侧的尺寸漂移 WARN 已足够先把问题暴露出来。
4. **M5 / M7 / A1 / D7** 留观，理由见 §1 与 §4。

### 9.4 验证与真机回归要点

- `./gradlew :aa-display:assembleDebug` / `:aa-display:assembleRelease` 通过；`lintDebug` 仍 **44**（分布不变，本次改动**零新增项**；两条 `PrivateApi` 仍是 `MediaProjectionAcquire` / `PhoneAudioMute` 的既有反射设计项）。
- **另有 B4 一批**（同批落地，system_server 侧）：`SystemAudioCapture` 两 reader 体内 try + 4 处 `guardWorkerThread` + `DisplaySessionPolicy` 屏 Receiver 整体包 —— 见 `docs/AUDIT_MINIMAL_CODE.md` §K-C（含该侧真机回归要点：正常会话 `AAD_CrashGuard` 应零命中）。
- 回归清单（在原 §7 基线之上）：
  1. **AAP 正常出画出声**：`video feed=gl-compositor attempt=1`、`AVC encoder … input=surface`、`video feed disarm reason=… owner=aap cbFailures=0`（`cbFailures` 必须为 0；非 0 说明协议 sink/上报曾有抛错被门面兜住）。
  2. **CarPlay 正常出画出声**：同上 `owner=cp`；Audi 会话不得出现 `video feed skip codec recycle` 后画面尺寸错（若出现带 `but encoder runs another size` 的行，就是 M6 现场，记下 HU 型号 + `/info`）。
  3. **双通道切换**（AAP↔CarPlay，正反两个方向）：后到的那一一路应见 `video feed disarm skip — armed by '…'`，**不得**出现「画面冻结 + 另一路 disarm」组合（M1 原现场）。
  4. **CarPlay HU 断开后立刻接 AA**（4 s debounce 窗口内）：AAP 画面不得被 CarPlay 的迟到 release 拆掉。
  5. **音频**：`AADisplay_PcmStreams` WARN 全程不应出现；出现即说明两路同 kind 并存（立刻查建流/停流顺序）。
  6. **顺带确认卫生项**：不应见 `AVC worker … convertAvg=`（Surface 模式）；不应见 `HostGlCompositor rate report failed` / `FrameEgressTee rate report failed` / `HostGlCompositor render thread uncaught`（后三条是本轮新加的兜底日志，命中就说明协议层有真 bug，且画面停摆而非进程被杀）。
