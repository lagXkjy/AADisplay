# 最小代码面审计（可安全删减清单）

日期：2026-02-19 · 范围：`aa-display/src`（133 文件）+ `lib-stub` · `vendor/aare-aap` 为 vendor 派生协议库（13 文件 / 2934 行，含 license 头），**不在删减范围**。

方法：全仓词法引用扫描（3 轮传递消解）+ AIDL/资源/属性语法（Kotlin `.foo` ≙ `getFoo()`）人工复核。
**本文件只是清单，未改任何代码。** 每项落地前仍须按 AGENTS.md §5 过全局链路评估 + `:aa-display:assembleDebug` + 真机联调。

## A. 高置信死代码（零引用，✅ 已于 2026-02-19 删除，assembleDebug 通过）

落地时连带清理的传递孤儿：`SPEECH_CHANNEL_MASK`（仅声明）、`PLAYBACK_CAPTURE_USAGES`（仅 KDoc 引用）、重复 KDoc 块、2 个孤立 import（`PixelFormat`/`AudioPlaybackCaptureConfiguration`）、`RtspSession` 的 `onCadenceGap = null` 赋值。Audi modesChanged 互斥警告浓缩为 realign 块上一行注释，防后人加回钩子。

| # | 位置 | 内容 | 说明 |
|---|------|------|------|
| A1 | `xposed/carplay/CarPlayAudioCapture.kt:1280` | `openPlaybackCaptureRecord(...)`（~40 行） | 全仓 0 调用；playback-capture 路径已弃用（现走 RemoteSubmix + field-poke bind） |
| A2 | 同上 `:1325` | `releaseSeedRemoteSubmix(seed)` | 0 调用 |
| A3 | 同上 `:1335` | `attachProjectionVirtualDisplay(proj, handler)`（~50 行） | 0 调用。注意其内部调用 `releaseProjectionVirtualDisplay()`——后者另有 4 处**活**调用，勿连带删 |
| A4 | 同上 `:1960` | `ensureRemoteSubmixDeviceSeedLocked()`（~25 行） | 0 调用；KDoc 自述 "field-poke bind no longer depends on this"，调用点已在早前重构移除 |
| A5 | `carplay/CarPlayRtspSession.kt:1937` | `align16(v)` 单行 | 0 调用 |
| A6 | `carplay/CarPlayBonjour.kt` | `fun startDiscovery() = startCtrlDiscovery()` 别名 | 0 调用（"predates the AirPlay split" 遗留） |
| A7 | `carplay/CarPlayAacAudioEgress.kt:76` | `@Volatile var onCadenceGap` 钩子 + `:236` 的 invoke 块 | 全仓唯一赋值是 `RtspSession` 的 `= null`，`?.invoke()` 永假 → 字段 + 调用块均死 |
| A8 | `res/values/ids.xml` | `drag_last_x` / `drag_last_y` / `pane_was_focused` | 0 引用（代码与 res 互引均无） |

小计净删 **174 行**（含 AGENTS.md 准则 +1）。删除 A1–A4 后 `projectionVirtualDisplay`/`projectionImageReader` 字段永不被赋值、`releaseProjectionVirtualDisplay()` 变 no-op —— 属**二期**清理（触及 4 处活 teardown 调用点，需单独真机回归 AAP/CP 断连路径），不与 A 批混删。

## B. 已删：5 个 AIDL 方法全链（✅ 2026-02-19 删除，assembleDebug 通过）

`ICoreManager.aidl` 42 → 37 方法。删除链：AIDL 声明 + `CoreManager` 客户端 shim + `CoreManagerService` override + 传递孤儿：

- `SplitDisplayController`：`moveTaskIdAsync` / `moveTaskIdToPaneAsync` / `moveTaskIdOnHandler` / `reorderPaneStack` / `reorderPaneStackOnHandler`（-103 行）
- `SplitOwnership.clearPanePackageForTask`（唯一调用者在上面，连带删）
- `DisplayDpiStore` HU-报告密度持久化整对：`saveLastHuReported`/`loadLastHuReported`/`loadHu*`/`parseHuReportedDpi`/`cachedHuReportedDpi`/`invalidateCache`/两个 key（-81 行；旧设备残留的 `HuReportedDensityDpi` prop / Settings 值无人再读，无害）
- `CoreManagerService.mLastReportedHostDensityDpi` 字段；`resolveReportedHostDensityDpi` 退化为 `return clientReported`

保留：`controller.setFocusedPane`（`touchPane` 活路径）。⚠️ ordinal 前移：Binder 两端同 APK 且改后需重启，无跨版本风险；`moveTaskId`（Recents 滑到手机）当前无调用入口，如未来恢复需重新加回 AIDL 链。

## C. 复核为活代码、勿删（扫描疑似项）

- `CoreApi.kt`（顶层 `val`）、`xposed/CoreManager.kt`、`xposed/util/Utils.kt`（顶层 `fun log/logDebug` 被广泛 import）
- `lib-stub/` 全部 9 个隐藏 API stub（`IInputManager`/`DisplayManagerHidden`/`ActivityManagerHidden`/`ITaskStackListener`/`IActivityTaskManager`/`TaskSnapshot`/`InputFilter`/`IWindowManager`/`PowerManagerHidden`）——逐一确认在 `Instances.kt`/`SplitVdLifecycle.kt`/`SplitTaskStackListener.kt`/`PhoneHidRedirect.kt` 使用
- 全部 12 个非 values 资源（5 个初扫疑似项均被 layout/manifest/mipmap 互引证实存活）
- `EgressChannel` LEGACY_PREFS 迁移、`HeadUnitNetwork.joinLegacy`（SDK<Q 分支，minSdk 33 下为死分支但属防御性 compat，删前自定夺——**本次未列入**）
- `CarPlayAacAudioEgress` 诊断计数器（silenceSends 等，文件内有周期性读取）

## D. 备注：`assets/xposed_init`

manifest 已补 `xposedinit` meta-data（修复 LSPosed 显示 Legacy）。资产文件 `src/main/assets/xposed_init` 此后 LSPosed 不再读取，仅对原版 Xposed 有意义；类名双写一处，属标准兼容写法，保留不动。

## 结论

代码库整体很紧：**133 个源码文件零整文件死代码**，可安全删减集中在 CarPlay 音频捕获的一次重构残留（~130 行）。无结构性冗余可合并；后续按 AGENTS.md §5.4 维持"新增前找既有实现"即可。

## E. 2026-11 轮新发现（CarPlayAudioCapture 拆分 + 泄漏修复，详见 [CARPLAY_AUDIOCAPTURE_SPLIT.md](CARPLAY_AUDIOCAPTURE_SPLIT.md)）

| # | 位置 | 内容 | 状态 |
|---|------|------|------|
| E1 | `CarPlayAudioCapture.tryUpgradeToAudioPolicyRenderLocked` 失败分支 | **Bug，已修**：`renderArm.projection`（register-only）已赋入字段，失败回滚只释放 record×2/policy，projection 未 `stop()`；`enableLocked` 用局部 null 覆盖字段 → system 侧滞留至 binder 死亡。回滚补 `stop()`+置空。该分支当前不可达（arm 无条件置 `audioPolicyRenderUnavailable=true`），属潜伏风险修复，现活路径零影响 | ✅ 已修复（assembleDebug/Release 通过） |
| E2 | `CarPlayAudioCapture.ignoringProjectionStop` | 只写不读 flag（声明 + 5 对 true/false 写 = 11 行；其守护的 MediaProjection onStop 回调链早已不存在） | ✅ 2026-11 已删（只写无消费者，零行为影响） |
| E3 | `CarPlayAudioCapture` `projectionVirtualDisplay`/`projectionImageReader` 字段 + `releaseProjectionVirtualDisplay()` | A3（`attachProjectionVirtualDisplay`）删除后字段永不被赋值；现存 5 处调用点（enableLocked×2 / startMediaRecordLocked / disableLocked / tryUpgrade）全 no-op | ✅ 2026-11 已删（2 字段 + no-op 函数 + 5 调用点 + 2 import，净 -29 行；调用点全 no-op 故零影响，下一轮真机可顺带过 CP 断连） |

## F. 2026-12 全量重扫（140 文件 / 43.7k 行，✅ 已删，assembleDebug 通过）

方法：全仓词法引用扫描（fun/val/var 945 候选 + 顶层类/嵌套类 87 候选 + AIDL 39 方法）逐一人工复核。
整类/整文件零死代码（`XposedInit`/`AapUsbAccessoryActivity`/`ExtractError.*`/`ConsumeResult.Packet` 等均为 manifest/限定名误报）；AIDL 初扫 4 个“零引用”方法实为 `CoreApi.xxx` Kotlin 属性语法（≙ `getXxx()`，词法不可见）的活调用，全部保留；资源（drawable/strings/xml）全部有引用。真死代码仅 6 处小残留：

| # | 位置 | 内容 | 状态 |
|---|------|------|------|
| F1 | `aap/AapDisplayBridge.kt` | `val videoWidth/videoHeight get() = width/height` 别名 | ✅ 已删（-2 行） |
| F2 | `egress/ChannelOrchestrator.kt` | `fun isSwitchInProgress()` getter | ✅ 已删（`switchInProgress` flag 本身有活读，保留） |
| F3 | `xposed/CoreManagerService.kt` | `DisplayProfile.isLandscape` 计算属性 | ✅ 已删 |
| F4 | `xposed/carplay/CarPlayAudioCapture.kt` | `fun isDesired()` getter + KDoc | ✅ 已删（`desired` flag 活，保留） |
| F5 | `aap/cert/AaApkKeyExtractor.kt` | `Candidate.saltOff`/`certOff` 两字段 + 2 处构造参数 | ✅ 已删（从未被读；`cand.dex/salt/enc` 活） |

合计净 **-12 行**，不触及 Binder 契约 / ordinal / 反射 / 持久化 key，零行为影响。

## G. 2026-12 轮：`ClusterArtStore` Bitmap 缓存死链（✅ 已删，assembleDebug 通过）

历史遗留：早期消费方曾直接取 Bitmap，后统一为 JPEG 字节跨进程（`loadJpegBytes` / `CoreApi.getClusterArtJpeg`），Bitmap 解码缓存整链成孤儿。

| # | 位置 | 内容 | 状态 |
|---|------|------|------|
| G1 | `ClusterArtStore.loadBitmap(resolver)` + `loadBitmap(context)` | 全仓 0 调用 | ✅ 已删 |
| G2 | `cachedBitmap` / `cachedRevision` 字段 + `evictBitmapCache()`（+ `clear()` 内调用） | 仅 G1 读写 | ✅ 已删 |
| G3 | `readRevision` / `artFile` 可见性 `fun` → `private fun` | 0 外部引用（消费方自读 Settings key / 常量） | ✅ 已降 |
| G4 | `METADATA_KEY_DISPLAY_ICON` 常量 | 0 引用（仅 `_URI` 变体存活；顺带清理） | ✅ 已删 |

净 **-52 行**。消费链不变：`CoreManagerService` → `loadJpegBytes`；`AapNowPlaying` / `CarPlayNowPlaying` 自读 `SETTINGS_ART_MEDIA_ID` / `SETTINGS_ART_REVISION`；Settings.Global key 与 `/data/system/aadisplay_cluster_art.jpg` 文件契约均未动。

## H. 2026-12 轮：CarPlayAudioCapture 过期链路清理（✅ 已删，assembleDebug 通过）



背景：`01a9e88`（音频通道恢复 REMOTE_SUBMIX）arm 时**无条件**置

`audioPolicyRenderUnavailable=true`，但 watchdog 的 ring 溢出分支仍走 in-place RENDER

升级（`88533d6` 把 `11ac603` 引入的 force rearm 恢复替换掉了）⇒ 升级门恒关、整条

RENDER 升级链路不可达；同时 11ac603 的溢出恢复（force rearm）随之静默丢失。



| # | 内容 | 状态 |

|---|------|------|

| H1 | `tryUpgradeToAudioPolicyRenderLocked`（~90 行；唯一调用方即恒死的溢出升级分支） | ✅ 已删 |

| H2 | `audioPolicyRenderUnavailable` 字段 + arm 置 true / disarm 置 false / 升级置 false 三写点 | ✅ 已删 |

| H3 | watchdog 溢出分支：恒死 in-place 升级 → **恢复 11ac603 原行为** force rearm（teardown + 重建 tap + 清 ring；REARM_MIN_GAP_MS 限速、清环后 dropDelta 归零，自愈限频） | ✅ **本轮唯一行为变化**（旧行为为 no-op） |

| H4 | `mediaProjection` 字段（现行 arm 恒 null）+ `openSpeechRecord` 读字段 | ✅ 已删（改传 null ⇔ 现值，等价；Acquire 仍经 `CarPlayAudioPolicy.openSpeechMix` 活用） |

| H5 | `startMediaRecordLocked` 休眠 playback-capture fallback + Pair 第二值（恒≡入参） | ✅ 已删（签名改直返 record） |

| H6 | 不可达 "audio-policy-render" 分支：watchdog render 静音日志、`dropStandaloneSpeechPolicy` 的 render 共享判据、applyArmMute render 分支 | ✅ 已删 |

| H7 | 过期注释/KDoc：`Never deferred-upgrade away`、`Next session may retry RENDER`、`to retry audio-policy-render`、`A projection left over`、类头 RENDER/APC deferred-upgrade 段等 | ✅ 改写 |



保留（有意 dormant，未动）：`CarPlayPhoneMute` 整机 + 类内 `playback-capture` mute 分支

（split 文档明确保留的 dormant 策略，另见 [CARPLAY_AUDIOCAPTURE_SPLIT.md](CARPLAY_AUDIOCAPTURE_SPLIT.md) §3.3）。



| # | 遗留记录 | 说明 |

|---|---------|------|

| H8 | `CarPlayAudioPolicy.openRenderArm` + `AudioPolicyRenderArm` | H1 删除后全仓**零引用** helper。是否删除待与 split 文档 unused-helpers 保留决策一并自定夺，本轮未动（跨文件） |



⚠️ 回归重点（H3 行为变化）：无线 CarPlay 音乐播放 + system_server 负载尖峰（ring 溢出

≥50KB/30s）→ 应见 `force rearm` 日志 + ≤1 次短重建，**不得**循环 rearm。

## I. 2026-11 轮：音频出画链路审计（system tap → Binder → 三套泵）

链路通读审计（`CarPlayAudioCapture` / `CarPlayPcmRing` / `AudioPullRing` / `CarPlayAudioEgress` / `CarPlayAacAudioEgress` / `AapAudioEgress` / RTSP 建流与 re-SETUP / `CarPlayPhoneMute`）。结论：**无致命 bug**；帧对齐、rearm 限速、watchdog 重入、focus 状态机、re-SETUP 密钥/序号均验证闭合。落地 2 项小修 + 1 项留档：

| # | 位置 | 内容 | 状态 |
|---|------|------|------|
| I1 | `carplay/CarPlayAacAudioEgress.txLoop` | **加固**：pacer 逐包分配（`ByteBuffer` nonce + `doFinal` 输出 + datagram + `DatagramPacket` + 逐包 `SecretKeySpec`，≈200 alloc/s）→ 会话级预分配 + in-place 加密 + tag-only final（照抄 PCM egress 已验证的零分配不变量；余 16B tag/包）。`stripAdtsIfPresent`（copyOfRange 分配）改 `adtsHeaderBytes` 偏移 + 拷入复用 scratch（au 被留作 hold 重发，不可就地加密）。wire 字节序不变（rtp\|\|cipher\|\|tag\|\|8B nonce），日志语义不变（head 取加密前明文） | ✅ 已修（零行为变化，待 Audi 真机顺带回归） |
| I2 | `xposed/carplay/CarPlayAudioCapture` | `totalMediaPulled` / `totalSpeechPulled` 普通 `Long` 多 Binder 线程 `+=` → `AtomicLong`（对齐同文件 `mediaWrittenBytes`；纯诊断计数，零行为影响） | ✅ 已修 |
| I3 | `util/AudioPullRing.flushUpstream` | **留档不改**：300ms latch 超时分支会清 `flushRequested` 并返回 0，worker 若正卡在 >300ms 的 Binder pull 上则 flush 延迟、泵可能先发出 pre-flush backlog（起跑多 ~100–200ms，drop-to-live 语义可吸收）。触发需 system_server 严重拥塞 + 恰在 pre-TX 窗口，不可复现；改则需给三个 egress 共用的公共路径增加"超时后补 clear"状态逻辑，违反最小代码面。记录为已知边界 | 📝 不改 |

另记录（已有文档覆盖，不重复）：`CarPlayPhoneMute` 整机为有意 dormant（H 节保留项）；`AapAudioEgress.runMediaWatch` 越环直拉 system 环仅在焦点授予瞬间有 ≤60ms 竞态，属 drop-to-live 语义内，可忽略。

## J. 全量审计轮（2026-11 末：142 文件 / 46.3k 行，✅ 已全部落地）

方法：顶层/成员声明引用扫描（注释剥离 + 跨文件词法）+ `lintDebug` 全量 + 资源引用扫描 + GL/音频热路径复核 + 未提交 diff 审查。
**J1–J8 已全部落地**：assembleDebug / assembleRelease + `lintDebug` 通过，lint **59 → 44**（UseKtx×9 / ObsoleteSdkInt×3 / UnknownIssueId×2 / WakelockTimeout×1 清零；剩余 44 项为有意项——HardcodedText zh-only / MissingPermission×4 已逐一确认为系统路径 / TrustAll·ECB 在 vendor jar / 版本类提示 sideload 不适用）。

### J-A. 死代码（✅ 已删）

| # | 位置 | 内容 | 落地 |
|---|------|------|------|
| J1 | `carplay/HostGlCompositor` | `isStaticHold()` 单行死 getter（`staticHoldActive` 活，保留） | ✅ -1 行 |
| J2 | `carplay/CarPlayWifiHandoff` | `switchToListenHold(ssid)` private 零调用（KDoc 引用改写；`:305` 历史注释保留） | ✅ -19 行 |
| J3 | `xposed/carplay/CarPlayAudioPolicy` | RENDER true-route 整簇：`openRenderArm` + `mediaCaptureUsagesForRender` + `AudioPolicyRenderArm`（H8 待决项，决策：删） | ✅ -171 行；连带 `CarPlayAudioFormats` 两处 KDoc 改写（悬空引用 + 过期 "RENDER" 措辞） |
| J4 | `aap/wireless/WirelessAutoStarter` | 公开 companion `headUnitIn` 零调用（KDoc 面向未来 receiver 的 API 预留，无消费者） | ✅ 仅删 `headUnitIn`（-21 行）+ `ParcelUuid` import。**注意**：`deviceOf` 在 receiver `onReceive` 为活调用，保留（首轮误删已回滚） |

### J-B. lint 落地（✅）

| # | 位置 | 内容 | 落地 |
|---|------|------|------|
| J5 | `CarPlayBluetoothLink.deviceExtra` / `CarPlayRuntimePerms` / `CarPlayBootArm` | 3 处 `SDK_INT >= 33` 恒真（minSdk 33）else 死分支 | ✅ 折叠，连带清理 2 个 `Build` import |
| J6 | `build.gradle.kts` + `AndroidManifest.xml` ×2 | `ForegroundServicesPolicy` 在 AGP 9.x 已**整条移除**（lint-checks 32.3.1 现存 `ForegroundServiceType`/`ForegroundServicePermission`；AGP jar 常量池无旧 id）→ suppress 失效 | ✅ 3 处 suppress 全删（当前无任何 FGS 检查触发，零影响） |
| J7 | `aap/AapSourceSession` | `cpuWakeLock.acquire()` 无 timeout | ✅ 加 4h 双保险（会话 close 仍为主释放路径，注释标明） |
| J8 | GlCompositor×3 / ChromePainter / AppPickerOverlay / VideoEncoder / FrameEgressTee | UseKtx ×9 一次收口 | ✅ `save/translate/restore`→`withTranslation`×2、`save/clipRect/restoreToCount`→`withClip`×1、`Bitmap.createBitmap`→KTX 顶层 `createBitmap`×4（KTX 版为顶层函数，调用去 `Bitmap.` 前缀）、`createScaledBitmap`→KTX `Bitmap.scale`×1（KTX 无 createScaledBitmap 同名）。wire/GL 语义不变 |

### J-C. 复核为活/有意、未动

- 成员扫描 29 个"零引用"候选其余 25 个：`ITaskStackListener`/`DeathRecipient`/`handleLoadPackage`/NSD 回调/`VideoListener` 等无 `override` 的接口实现（系统回调，活）；`HeadUnitNetwork.joinLegacy` 为 §C 防御性 compat，维持
- 资源（string/id/drawable/color/style/bool/integer/dimen）**零未引用**；AIDL 全活；`HostGlCompositor` 热路径零逐帧分配
- TrustAll×3 / ECB 在 vendor jar 或 AAP 证书协议；PrivateApi×2 为 Xposed 反射设计内
- 未提交 diff（I 轮）审查通过：**AAP 静默 3s 关流为行为变化**，真机回归要点：AAP 导航语音 3s 静默后车机恢复自身音频、语音恢复可重新拉起

### J-D. 结论

本轮净删 ~230 行死代码 + lint 卫生 15 项清零。无结构性冗余、无泄漏新路径。真机回归重点：① AAP 静默关流（I 轮行为变化）② CarPlay 分屏 chrome（withTranslation 块）③ AAP 会话持锁（4h 超时）。

## K. 2026-11 末轮：system_server 崩溃半径（✅ K1–K6 已落地）

方法：把 system_server 侧**所有执行入口**清点一遍——协程 scope / `GlobalScope`、`Handler` 构造点（主 looper + 自有 HandlerThread）、钩子与 binder 回调——再对照平台源码定后果：`Looper.loopOnce()` 对 `dispatchMessage` 的异常只 rethrow（`android/os/Looper.java`），而 `RuntimeInit.commonInit()` 给**每个 zygote 进程（含 system_server）**装 `KillApplicationHandler`，其 `finally` = `Process.killProcess(myPid()); System.exit(10)`（`com/android/internal/os/RuntimeInit.java`）。→ 一个漏抛 = 软重启；本模块开机即注入，确定性抛错每次开机重演。

### K-A. 落地

| # | 位置 | 内容 | 状态 |
|---|------|------|------|
| K1 | `xposed/util/CrashGuard.kt`（新） | `SafeHandler`（覆写 `dispatchMessage` —— Runnable / token 消息 / `handleMessage` 的唯一漏斗）+ `crashGuard`（`CoroutineExceptionHandler`），统一日志标签 `AAD_CrashGuard` | ✅ |
| K2 | `xposed/CoreManagerService.kt` | `runMain` / `runIO`（`GlobalScope`，全模块系统侧协程入口）加 `crashGuard`；`mMainHandler` → `SafeHandler` | ✅ |
| K3 | `ui/aa/split/SplitDisplayController.kt` | `scope` 加 `crashGuard`；`mHandler` → `SafeHandler` ⇒ 本文件 + 各协作类（`SplitLaunchRestore` / `SplitOwnership` / `SplitImeController` / `SplitVdLifecycle` / `SplitPresentationGuard` / `SplitHidChromeController` / `SplitLockedPeelController` / `SplitTaskStackListener`）**40+ 个 post / postDelayed / postAtTime 点零改动收口** | ✅ |
| K4 | `ui/window/DisplaySessionPolicy.kt` | `mMainScope` 加 `crashGuard`（`mPolicyScope` 早已有 handler，不动） | ✅ |
| K5 | `xposed/cluster/ClusterArtStore`（主 + art 线程）、`ClusterLyricMirror`、`xposed/carplay/CarPlayBootArm` / `CarPlayProcessBoost` / `ThreadRealtimeBoost` / `CarPlayAudioCapture`、`xposed/hook/PhoneHidRedirect`（3 处） | 系统侧 12 个 Handler 构造点全换 `SafeHandler`（8 个 system_server 主 looper + 4 个自有 HandlerThread）；顺带清 3 处失效 `android.os.Handler` import | ✅ 每处 1 行 |
| K6 | `xposed/carplay/CarPlayBootArm.kt` | `tryArm` 重试封顶：`ARM_RETRY_MAX=4` + 退避 2/4/8/16s，超限只记一行并等下一次触发广播（BT ON / user-unlock / pkg-replace）。此前失败路径把 `lastArmElapsed` 清 0 ⇒ 连 1.5s debounce 都失效，system_server **每 2s 永久**尝试拉 FGS（用户 force-stop 后依旧尝试） | ✅ |

净变化：1 个新小文件 + 9 个文件各 1–2 行；happy path 行为不变。`assembleDebug` / `assembleRelease` 通过，`lintDebug` **仍 44**（分布不变）。

### K-B. 未覆盖（留档，须单独过全局链路评估）

| # | 位置 | 说明 |
|---|------|------|
| K7 | `xposed/audio/SystemAudioCapture.kt`（原 `CarPlayAudioCapture`）media / speech reader（`Thread { }` 主体） | `record.read` 已 try，但**环写 + 峰值扫描 + `buf.copyOf` 在 try 之外** → 抛错同样 `killProcess`。**已收口，见 §K-C** |
| K8 | 同上：`scheduleRearm` 无 capture looper 时的 `aad-cp-audio-rearm`，与 enable 失败的 `aad-cp-audio-rearm-retry` 裸线程 | 同 K7；有 `REARM_MIN_GAP_MS` + `desired` 门，非无限循环。**已收口，见 §K-C** |
| K9 | `ui/window/DisplaySessionPolicy.kt` 的 `interactiveMonitor.onReceive` | 系统 Receiver 派发不经我们的 Handler；体内 `keepVirtualDisplayAwake` / MIUI 写 / `acquireMonitor` 已各自 try，但仍有裸路径（`aaPaneDisplayIds()` 等）。**已整体收口，见 §K-C**；同类且更大的坑见 §K-D |
| K10 | `SplitTaskStackListener`（`ITaskStackListener.Stub`） | **不致命**：binder 把 `RuntimeException` 转成「Uncaught exception from API call」回传调用方，不杀进程 ⇒ 未包（仅噪音日志） |
| K11 | `CoreManagerService.onCreateSplitDisplay` 里 `SplitDisplayController { try…finally }` | `crashGuard` 只吞崩溃，**没有**改变失败语义：`mSplitController` 在 `onConnected` 之前就已赋值，`createVirtualDisplay` 抛错后留下半成品控制器（之后走「软重连」分支可重新 `notifyDisplayAvailable` 自愈，但若 VD 从未建成则无自愈路径）。失败语义修复属下一轮 |

### K-C. B4（2026-11-16，与 M 卷同一批）：K7 / K8 / K9 已落地

| 项 | 改法 | 语义保住的地方 |
|----|------|----------------|
| K7 | 两个 reader 的 `if (n > 0)` 体（PCM 拷贝 / 环写 / 峰值扫描 / first-non-zero 日志）套 try：一次抛错只丢**这一帧**，成功后计数清零；连续 `RING_FAULT_MAX=50` 次才退出循环（首个带栈、之后每 `RING_FAULT_LOG_EVERY=20` 次一行） | `record.read` 的 try / break 语义**未动**；退出后 watchdog 靠 `windowWritten <= 0` / reader 线程死 检到并 force rearm（`READER_DEAD_REARM_MAX` 已有封顶）——即「丢一帧 → 修不好就重建 tap」而不是「整机软重启」 |
| K7 backstop | 两 reader 的**线程本体**（优先级设置、缓冲分配等在 try 外的部分）加 `guardWorkerThread(...)` | 不改循环体，只挡进程级默认 UEH |
| K8 | `aad-cp-audio-rearm`（无 capture looper 的路径 = tap 从没起来过，最病态）与 `aad-cp-audio-rearm-retry` 加 `guardWorkerThread` | posted 到 `captureHandler` 那条早就是 `SafeHandler`（K2），本次只补裸线程那条 |
| K9 | `interactiveMonitor.onReceive(context, intent)` 整个套 try + `AAD_CrashGuard` 日志 | 内部 2 参 `onReceive(context, action)` 无其它调用者（已 grep），框架入口是唯一漏斗；屏状态下一个 SCREEN_ON / monitor tick 会自行重申，不值得为它软重启 |

新增原语（一处，供后续复用）：`xposed/util/CrashGuard.kt` 的 **`guardWorkerThread(thread, what)`** —— `SafeHandler`（posted 任务）与 `crashGuard`（协程）都覆盖不到的裸线程；`CrashGuard` KDoc 的覆盖面段已同步，写明「体内已自带 catch 的线程不要重复套」。

**有意不并入的裸线程**（复核过，非遗漏）：

- `xposed/audio/PhoneAudioMute.kt` 的 `aad-cp-audio-mute`：每 tick 已自带 try，**且早已有自有 UEH**（UEH 里还要把 `muteEnforceActive` 复位，通用 helper 不该带这份状态）
- `ui/aa/split/SplitLaunchRestore.kt` 两处（restore-P/S、restore-wait）与 `SplitDisplayController.kt` 的 `AADisplay-close`：线程体本身已被 `try/catch(Throwable) + finally` 全包裹，外面只剩 `latch.await()` / `Handler.post`（后者由 `SafeHandler` 兜）

净变化：1 个新 helper + 4 处 `guardWorkerThread` + 2 处 reader 体内 try + 1 处 Receiver 整体 try。happy path 行为与既有日志格式不变（新行只在故障路径出现）。`assembleDebug` / `assembleRelease` 通过，`lintDebug` **仍 44**（分布不变，零新增项）。

真机回归（接在上面三条之后）：

4. 正常会话 logcat 过滤 `AAD_CrashGuard` 应**零命中**；若见 `uncaught in aad-cp-audio-media [...]` 或 `media capture frame dropped faults=`，说明以前那里是软重启、现在降级为丢帧 + 可 grep 日志，随后应看到 `watchdog: media reader stalled … force rearm` 把 tap 重建回来。

### K-D. 下一轮候选：**进程内注册、由 framework 主动派发**的回调（K9 只是其中一处）

K 轮收的是「我们自己 post / launch / new Thread」那侧；反过来，**由 framework 调进 system_server 里我们代码**的入口不经过 `SafeHandler`，抛错同样落到进程级默认 UEH。本轮补 K9 时把这类站点全扫了一遍，登记待单独评估（不顺手改）：

| 站点 | 现状 | 备注 |
|------|------|------|
| `ui/window/DisplaySessionPolicy.kt` `interactiveMonitor` | ✅ 本轮已整体包 | — |
| `xposed/audio/PhoneAudioMute.kt` `volumeReceiver`（`VOLUME_CHANGED_ACTION`） | 🟡 `getStreamVolume` / `isStreamMute` 有 `runCatching`，但 `shouldEnforce()` 与 `enforceNow()` **裸**（恰是 OEM 反射最密的一段） | 与 K9 同类，收口 = 包整个 `onReceive` |
| `xposed/CoreManagerService.kt` `armHeadUnitAccessWatch` rx | 🟡 `setAccess` 自带 try ✓、`abortBroadcast()` 自带 try ✓；但 `device.address` / `ACTION_PAIRING_REQUEST` 分支，以及其中注册的 `BluetoothProfile.ServiceListener.onServiceConnected`，未包 | ServiceListener 那条是**另一个 binder 回调入口**，比 rx 本身更值得看 |
| `xposed/carplay/CarPlayBootArm.kt` rx | 🟡 `tryArm` 的 `startForegroundService` 有 try ✓；`isCarPlayChannelSelected`（Settings.Global）/ `isBluetoothOn`（BluetoothAdapter）在 try 外 | 低危，但同一类 |
| `ui/aa/split/SplitDisplayController.kt` `packageReceiver` | 🟡 体内只有 `PmCaches.invalidate*`，未包 | 低危 |
| binder 回调（`SplitTaskStackListener` 等） | K10 已判：binder 把 RuntimeException 转回调用方，不杀进程 | 仅噪音日志 |
| `media/host/HostImeChip.kt` rx | **不属本类** —— 跑在 App 进程，抛错只杀自己 | 别按 system_server 口径收 |

下一轮口径建议：**一类一个原语**（如 `SafeReceiver` / `guardReceiver`），而不是每站手写 try——现存站点里多数是「体内部分 try + 体外裸」，手写只会继续漏。

真机回归要点：
1. 装模块 + 重启，logcat 过滤 `AAD_CrashGuard` —— 正常会话应**零命中**；一旦命中，说明原先会软重启、现在已降级为可观测日志。
2. CarPlay 通道下把本 App force-stop：开机 arm 至多重试 4 次（2/4/8/16s）后静默，等 BT ON / 解锁 / 重装才再试（不再 2s 一次刷 system_server）。
3. 分屏 / 触控 / IME / Recent / 仪表歌词等原有路径行为不变（Handler 只多一层 try，消息与 token 语义未改）。

## L. 2026-11 轮：出画 / 出音编码链复核（门面 + AAP + CarPlay，✅ 已落地）

方法：沿「双 VD → GLES → MediaCodec → AvcSink」与「system tap → PcmRing → AudioPullRing → 三套泵」两条链逐类通读，找**契约漂移**与**只写状态**，而非新增抽象。

| # | 位置 | 内容 | 状态 |
|---|------|------|------|
| L1 | `xposed/audio/AudioTapFormats` + `media/pcm/PcmStreams` + `carplay/CarPlayAudioEgress.Profile` | **PCM 线格式三处各写一份 48000/16000/2/1**（采集侧、App 门面、CarPlay `Profile`）。现收口：`AudioTapFormats` 增 `MEDIA_CHANNELS` / `SPEECH_CHANNELS` 并自算 bytes/ms；`PcmStreams.open` 直接从它取数（删本地 4 个魔数）；`Profile` 删 `sampleRate` / `channels` 字段，包长 / RTP 步进 / deficit 全部改读门面 `pcm.sampleRate/channels`——SETUP 只留 `audioFormatBit` 作**声明** | ✅ 单一真源，wire 零变化 |
| L2 | `carplay/CarPlayAudioEgress.start` / `CarPlayAacAudioEgress.start` | **建流核对**：PCM 侧核对 `audioFormatBit ↔ PcmKind`（配错 = 车机按错速率解包 → 静音/杂音，原先日志看不出来）；AAC 侧核对「协商率/声道 ↔ 门面 PCM 实际内容」——本路径**无重采样器**（`RtspSession` 现在强制 48 kHz 只有一行注释守着），率不一致会从第一帧起跑调/时长错位 | ✅ 两处一次性 `Log.e`，happy path 零变化 |
| L3 | `media/host/MediaClock.rtpTimestamp` | **Bug（已修）**：`elapsed_ns * rate` 直接相乘，48 kHz 下约 **53 分钟**把 Long 乘溢出 → 长会话里较晚的音频 re-SETUP（MainAudio 归还后 `restartAudioStreams`）播种出垃圾 RTP 时间戳。改秒/纳秒分开乘（数值与原式完全相同，误差 <1 样本），并补「谁骑本 epoch、谁故意不骑」清单（屏帧头 = 墙钟 NTP；CarPlay AAC = 每流 0 基） | ✅ `assembleDebug` 通过；DiPlay 真机顺带回归（需 >50 min 会话 + 中途音源切走切回才见差异） |
| L4 | `CarPlayAudioEgress.bytesPerMs` / `activeEgresses`、`CarPlayAacAudioEgress.bytesPerMs` | 只写不读字段 ×3（`bytesPerMs` 赋值即终点；`activeEgresses` 只有 inc/dec，无读者——采集 arm 实际由 `reportCarPlaySessionLive` 门控）。顺带把 `AapAudioEgress.pump` 里自己算的 ms 换算改读门面 `PcmStream.bytesPerMs`（否则门面同名属性反而无人读） | ✅ 已删（含 1 个孤立 import） |
| L5 | `carplay/protocol/RtpH264Packetizer` + `CarPlayRtspSession.sendVideoAccessUnit` | **复核为活路径，勿删**：词法扫描会把它当死代码——真车机走 `ScreenStreamEgress`（type-110 `dataPort`），但入站客户端（CarPlay Simulator / diplay）以 `Transport: interleaved` SETUP 我们监听的 `_carplay-ctrl` 时用它打 RTP（`docs/CARPLAY_MAC_TEST.md` 工作流）；`splitNals` 另被 `ScreenStreamEgress` 两处复用。已在两处 KDoc 标注归属 | 📝 仅补注释 |

### L-B. 复核后**故意不改**的三条（改则须真机 Audi / DiPlay 复测，勿在源码层盲试）

1. **CarPlay 屏与音频的时钟域不同**：屏帧头用墙钟 NTP 32.32（MIB3 丢相对时间帧，DiPlay 会自愈但原厂不会）；PCM 音频 RTP 从 `MediaClock` 播种；AAC 每条流从 0 起（MainAudio claim 比画面晚 ~2 s，从 `MediaClock` 播种会被 Audi 整条压住）。三者只在「AVC PTS + AAP 音频 ts + PCM 播种」上同域，其余靠车机 `latencyMs` / `audioLatencyMs` 缓冲吸收。属既有协议外参设计，已在 `MediaClock` KDoc 列表化，防后人按「共享 epoch」想当然改坏。
2. `HostVideoEncoder` 的 **buffer-input 回退**（Java 逐像素 ARGB→NV12，慢）与 `FrameEgressTee` 每帧 `drawColor(BLACK)`：前者是 Surface 输入不可用时的安全网（含自身 `AVC worker … convertAvg=` 取证），后者是 OEM 缓冲环闪旧帧的防护。删任一条 = 削掉已验证的回退/防护，不做。
3. `EgressVideoFeed` 的 `ARM_SYNC_WAIT_MS=8s` 同步等 main 上 codec 动作：超时只打「audio may lead video」不 abort——已有取证，无更优的最小改法。

---

## M 轮（画面 / 音频采集块）另开一卷

采集块（`media/` + `media/pcm/` + `xposed/audio/` + 协议取数边界）的终审放在
[docs/AUDIT_MEDIA_CAPTURE.md](AUDIT_MEDIA_CAPTURE.md)：条目编为 M1–M7 / A1–A2 / D1–D7，
含已核对清单、本轮已落地（§9）、刻意不改与留观清单、真机日志基线。本卷的 I / J / K / L
结论仍按原处引用（`AUDIT_MEDIA_CAPTURE.md` 内一律用 `I3` / `J-B` / `K2` 这类旧编号回指，
不复述、不搬表，避免两处真相）。

## N. 2026-12 轮：AAP 音频时间线锁样本时钟（修「音频慢几百 ms / 越听越慢」，✅ 已落地）

**现场 → 根因**（**不是时钟漂移**——画面与音频同骑 `MediaClock` epoch；是三个结构性问题叠加，域都对、参照系错）：

1. **恒定「慢几百 ms」**：旧音频 ts 打在**发送时刻**（`ts = now`），但内容已穿 remotesubmix 采集（L1，设备相关、无 instrumentation）+ system 环（20~60ms）+ 本地环（20~100ms）；视频 PTS 打在合成时刻（内容年龄 ≈ 0）。HU 按 ts 播放两路 → 恒定差 = 管线深度。
2. **「一直慢」**：泵开环节拍（`nextPacketAt += 20ms` + `Thread.sleep` 逐包过冲 δ）+ ts 每包按真实 now 打 → 音频**时间线**推进 20/(20+δ) < 内容速率，分钟级累积；resync 只认 >20ms 的 miss，小过冲永不触发。
3. **「卡顿一下又同步」**：PACING MISS（晚 >20ms）清本地环 + 重设锚点 → 短暂静默 + 内容跳回接近 live（但只清本地环，上游 20~60ms floor 仍在 = A1 半同步）。
4. **旧 `avMs` 探针无效**：`最新视频pts − 音频ts` 两个都是「now」，相减 ≈ 0，量不出内容偏移。

**修**（`AapAudioEgress.pump` 一处；AAP 8B µs 帧头域不变——仍 MediaClock µs，只是值从「发送时刻」变「内容时刻」；AIDL / system_server / 采集侧 / CarPlay 全不动。CarPlay PCM RTP 本就是「播种 + 样本步进」，天然无此漂移，方向互证）：

- **ts 样本锁定**：开流播种一次（`flushPreTx` 后内容 ≈ live，环深记为 A/V 偏移种子），之后每包 `+samples/rate` 步进（48k/16k 下都恰 20,000µs，无累积误差）→ 时间线锁样本时钟，漂移归零、单调；泵过冲只变送达抖动，由 HU 缓冲吸收（`PACING LATE` 语义相应改注）。
- **drop-to-live 带 ts 重播种**：触发 ① 唤醒晚 >20ms（原 PACING MISS，顺带 `flushPreTx` 排空上游环——AAP 侧闭合 A1）；② **on-time 唤醒但环深 >120ms**（新增；trim 只在越限时削，深环无 miss 时旧实现是「一直慢」真凶）；③ silent-hold 恢复 re-seed。两种 drop 共用 3s 冷却防连环跳变。
- **`avMs` 探针改语义**：种子环深 + 当前环深（正 = 听到音频慢，应稳在几十 ms、分钟级不增）；旧「两个 now 相减」删除，顺带删写死探针链 `videoPtsRef` / `lastVideoPtsUs`（L4 同类只写不读）。

**代码修不了的部分**：L1（remotesubmix 采集延迟）仍是未量化的常量偏移，会在 `ts seed: contentDepth=` 与 `avMs` 里显形；标定要真机（已知节拍/峰值回放，反推 tap 到达时刻）。若真机 `avMs` 仍数百 ms（环深+种子只有几十）→ 那部分就是 L1，届时在泵层加 per-device 补偿常数，勿在采集侧加缓冲。

**回归点**：`AapAudio … ts seed: contentDepth=…ms`（每开流一次）；`PACING MISS … re-seeded` / `PACING DEPTH …` 应为低频（3s 冷却）；`pkt=…` 行 `avMs` 分钟级不增长（增长 = 又混进发送时刻打点，查新 ts 调用点）；HU `underflow=` 无趋势性上升（drop 后应回落）。
