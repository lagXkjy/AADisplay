# AGENTS.md — AADisplay

面向后续 AI / 开发者的项目地图与改动约束。改代码前先建立心智模型，避免误动隐藏 API、Binder 桥、VirtualDisplay / AAP / CarPlay 等高风险区域。

**运行时执行顺序（进程、开机→出画、IPC、触控、会话）**：[docs/EXECUTION.md](docs/EXECUTION.md)。改显示 / IPC / 钩子 / 触控 / 生命周期前必读。

## 1. 项目概述

AADisplay 是 [Nitsuya/AADisplay](https://github.com/Nitsuya/AADisplay) 的生产向 fork：通过 **LSPosed** 在系统侧创建 **VirtualDisplay**，把选定手机应用投到 **Android Auto** 车机界面，并提供 AA 侧 UI/DPI/按键等兼容钩子。

| 项 | 说明 |
|----|------|
| 平台 | 仅 Android 手机；出口为 Android Auto 和/或无线 CarPlay（无 iOS / Web / Desktop） |
| 最低系统 | Android 13+（`minSdk 33`），`compileSdk` / `targetSdk` 36 |
| 运行前提 | Root + LSPosed（或兼容 Xposed）；**System Framework 必选**。出口仅 **AAP / CarPlay**（Google gearhead 投屏已下线）。无 gearhead APK 时默认无线 CarPlay |
| AA 包名 | `com.google.android.projection.gearhead`（可选；**仅** AAP 证书提取；勿再勾 LSPosed gearhead） |
| 许可证 | GPLv3（见 `LICENSE`） |
| 版本号 | `2.2`（`versionCode 20002`，不再绑定 AA/gearhead 版本）；历史曾用 `0.3#…-rN`（以 `aa-display/build.gradle.kts` 为准） |

本仓库 **无 CI、无有效自动化测试**；真机 + LSPosed + Android Auto 联调是主验证方式。

## 2. 仓库地图

| 路径 | 用途 |
|------|------|
| `aa-display/` | 主 APK / Xposed 模块（UI、钩子、AIDL、服务） |
| `aa-display/libs/` | 本地二进制：Xposed API jar — **勿随意替换** |
| `aa-display/src/main/assets/xposed_init` | Xposed 入口类名 |
| `aa-display/src/main/aidl/` | Binder 接口与 parcelable 模型 |
| `lib-stub/` | 隐藏 Framework API 的 Rikka Refine stubs（`compileOnly`） |
| `CHANGELOG.md` / `docs/archive/` | 行为变更与真机验证记录；**用户说明见 [README.md](README.md)**，历史版本快照见 `docs/archive/` |
| `settings.gradle.kts` | 仅 `:aa-display`、`:lib-stub` |

### 主包结构（`io.github.nitsuya.aa.display`）

| 目录 | 职责 |
|------|------|
| `xposed/` | `XposedInit`、Binder 桥、`CoreManager` / `CoreManagerService` |
| `xposed/hook/` | system_server 钩子（`AndroidHook`、`Vd*`、`PhoneHid*` 等；**无** gearhead `Aa*Hook`） |
| `ui/base/` | `BaseActivity`（ViewBinding + edge-to-edge insets；原 vendored `duzhaokun123.template` 已内化，反射 inflate 改为 `bind()` 抽象方法） |
| `ui/main/` | 手机端激活状态页（`MainActivity`，`CATEGORY_INFO`；无桌面图标，经 LSPosed 打开；CarPlay 控件经 `carplay/CarPlayStatusUi` 绑定） |
| `ui/aa/` | 双 VD 分屏控制器与协作类（Host GL / AAP 出画；Car SDK 壳已删） |
| `ui/window/` | 显示会话策略（`DisplaySessionPolicy`：Delay Destroy / keep-awake；二次出口 live 门控；手机悬浮 UI 已移除） |
| `ui/aa/split/` | 双 VD / 分屏门面 `SplitDisplayController` + 协作类（`SplitVdLifecycle` / `SplitLaunchRestore` / `SplitOwnership` / `SplitInputRecents` / `SplitImeController` / `PaneAppStack` / `SplitLockedPeelController` 等；每窗最多 3 应用保活） |
| `egress/` | 二次出口中性层：`EgressChannel`（通道选择持久化，契约冻结）＋ `ProjectionSessionGate`（CarPlay ∪ AAP 会话是否存活；AIDL 仍名 CarPlay）＋ `ProjectionEgress`（协议后端契约/注册表）＋ `ChannelOrchestrator`（注册表驱动切换，不 import 协议包） |
| `media/`（根） | 出画**媒体门面** `EgressMediaSource`：`video`（`EgressVideoFeed`：进程单例，持 `HostVideoEncoder` + GL attach / tee 回退 / 重挂重试，给上层**原始 AVC AU**）+ `openPcm`（`PcmStream`，给**原始 s16 PCM**）。协议不得自己拿编码器 / 合成器 / 拉环 |
| `media/host/` | 共享 Host **显示**黑盒：`HostDisplaySession`（GL/VD 武装·resize·dpi·stop 接口，外加只给门面的 GL feed 钩子）+ GL 合成 / AVC / chrome / 触控桥（AAP+CarPlay 复用；`HostEncodeConsts`） |
| `media/pcm/` | `PcmStream` / `PcmStreams`（门面内：对 `CoreApi` pull + 水位）包裹 `AudioPullRing`；真实采集在 `xposed/audio` |
| `carplay/` | 无线 CarPlay Source：协议 / FGS / session 编排 / 状态页绑定（出画经 `media/host`） |
| `xposed/audio/` | system_server 侧中性音频捕获栈，AAP / CarPlay 共享（`SystemAudioCapture` / `PcmRing` / `AudioTapFormats` / `AudioTapPolicy` / `MediaProjectionAcquire` / `PhoneAudioMute`；非协议栈） |
| `xposed/carplay/` | system_server 侧 CarPlay 专属能力（`CarPlayProcessBoost` / `CarPlayBootArm`；非协议栈） |
| `util/` | `LastSplitStore`、广播常量、触控改写等 |
| `model/` | 最近任务等模型 |

外部 / 派生依赖：

- Xposed API（`libs/*.jar`，`compileOnly`）；反射/挂钩工具为本模块 `xposed/util/Reflect.kt`（已移除 EzXHelper / jitpack）
- QAuxiliary 派生（AGPLv3，保留署名头）已内化至 `xposed/util/`：`Initiator`、`CommonContextWrapper`（+ `SavedInstanceStatePatchedClassReferencer`）
- 原 vendored `duzhaokun123.template`（UI 基类）与 `io.github.qauxv` 源码树已删除，分别内化至 `ui/base/` 与 `xposed/util/`

## 3. 架构与关键入口

```mermaid
flowchart LR
  XposedInit --> AndroidHook
  MainActivity --> CoreApi
  CoreApi -->|"system_server"| CoreManagerService
  CoreApi -->|"其它进程"| CoreManager
  CoreManager -->|"PMS bridge AADD"| CoreManagerService
  CoreManagerService --> SplitDisplayController
  CoreManagerService --> DisplaySessionPolicy
```

### Xposed 入口与路由

- 入口：`aa-display/src/main/assets/xposed_init` → `io.github.nitsuya.aa.display.xposed.XposedInit`
- `handleLoadPackage` 路由（见 `XposedInit.kt`）：

| 条件 | Hook |
|------|------|
| `packageName == "android"` 且 `appInfo == null` | `AndroidHook`（system_server：VirtualDisplay、Binder 桥等） |
| 其余包（含 gearhead） | 不注入钩子；AA 出画走 AAP / CarPlay |

Google gearhead DexKit 钩子（`Aa*Hook` / Frx Maps·TTS / Coolwalk UI）**已删除**；遗留说明见 [docs/GEARHEAD_LEGACY.md](docs/GEARHEAD_LEGACY.md)。

### 跨进程 IPC

- 门面：`CoreApi`（`CoreApi.kt`）—— **只有真正的 system_server**（`AndroidHook.isReadyForSystemHooks()`）才用 `CoreManagerService.instance`；其余一律 `CoreManager` 经 PMS 桥拿 Binder。不要用 `uid == 1000`（三星等 OEM 系统应用也是 1000）
- 契约：`ICoreManager.aidl`（创建/销毁显示、Surface、启停任务、按键/触摸、最近任务）
- 桥接：`AndroidHook` 注入 `IPackageManager.onTransact`，magic code **`AADD`**，把 `CoreManagerService` binder 交给应用进程（仅本模块 uid）

跨进程显示能力 **必须** 经 `CoreApi` / `ICoreManager`，不要在 AA 或普通 App 进程直接操作 VirtualDisplay。

### 配置

本模块**不再使用** `aadisplay_config` SharedPreferences / XSharedPreferences 镜像。
行为为代码内常量（如 Delay Destroy = 180s、Auto Open / Restore Last Split 始终开启）。
分屏快照仍走 `LastSplitStore`（`Settings.Global` + `/data/system/aadisplay_last_split.properties`），与旧 prefs 无关。
每窗可保活最多 3 个应用（`PaneAppStack`）；快照除栈顶 package 外另存有序栈 CSV（`*_stack` keys）。
App 进程**不申请 Magisk `su`**（已移除 libsu）；VirtualDisplay 等能力经 Xposed → system_server。

### LSPosed scope

见 `aa-display/src/main/res/values/arrays.xml`：仅 `android` + 本模块包。Google gearhead 投屏已硬下线（见 [docs/GEARHEAD_LEGACY.md](docs/GEARHEAD_LEGACY.md)）。`EgressChannel`：已装 AA 默认 `CHANNEL_AAP`，未装默认 `CHANNEL_CARPLAY`；`CHANNEL_AA` 仅迁移哨兵（契约：files `aadisplay_carplay_channel` / 通道数值 id 冻结；BootArm 读 `/data/system/aadisplay_egress_channel`，经 Binder 同步，不用 Settings.Global）。
仪表歌词：QQ 音乐车载（`com.tencent.qqmusiccar`）+ QQ 音乐 HD（`com.tencent.qqmusicpad`）+ 汽水（`com.luna.music`）——三源同时只能一个播放。音视频互斥：`AvMediaArbiter`；`ClusterLyricMirror` → `ClusterLyricStore` → AAP `AapNowPlaying` / CarPlay NP（见 `docs/CLUSTER_LYRIC_CLOCK.md`）。

## 4. 构建与验证

本机已有 Gradle / JDK / SDK，**禁止再下发行包或另起隔离缓存**。Agent 编译必须走用户家目录的现成工具链。

```bash
export GRADLE_USER_HOME="$HOME/.gradle"
./gradlew :aa-display:assembleDebug
./gradlew :aa-display:assembleRelease
./gradlew :aa-display:lintDebug
```

| 项 | 说明 |
|----|------|
| 技术栈 | Kotlin 为主 + 少量 Java；AGP / Kotlin / Gradle 以根 `build.gradle.kts` 与 wrapper 为准；源码目标 **Java 11**（`jvmTarget=11`），本机用已装 JDK 即可 |
| UI | ViewBinding + 平台 theme（无 Material / AppCompat）；**无 Compose**，不要擅自引入 |
| Release 签名 | 环境变量 `KEY_ANDROID` + 根目录 `key.jks`；未设置则回退 debug 签名 |
| 产物名 | `aa-display-${versionName}.apk`（`#` 替换为 `-`） |
| 密钥 | **勿提交** `key.jks` 与密码 |

### 本机工具链（勿下载、勿改 `GRADLE_USER_HOME`）

| 项 | 路径 / 值 |
|----|-----------|
| `GRADLE_USER_HOME` | `$HOME/.gradle`（必须显式 export；沙箱默认家目录会让 wrapper 重新拉 `gradle-9.5.1-bin.zip`） |
| Wrapper | `gradle/wrapper/gradle-wrapper.properties` → **Gradle 9.5.1**，已缓存在 `~/.gradle/wrapper/dists/gradle-9.5.1-bin/` |
| 依赖缓存 | `~/.gradle/caches`（AGP、Kotlin 等；不要换缓存目录） |
| JNI | `jniLibs.useLegacyPackaging = false`（JNI `.so` 未压缩，适配 16KB 页） |
| JDK | 已装 **Amazon Corretto 22**（`/Users/jiangqiang/Library/Java/JavaVirtualMachines/corretto-22.0.2/Contents/Home`）；另有 Microsoft JDK 17。不要再装/下载 JDK |
| Android SDK | `local.properties` → `sdk.dir=/Users/jiangqiang/Library/Android/sdk` |

Cursor / Agent 调用 `./gradlew` 时：

1. 先 `export GRADLE_USER_HOME="$HOME/.gradle"`
2. 向 Shell 申请 **`all` 权限**（关掉沙箱）。否则读不到用户 Gradle 缓存与 SDK，wrapper 会去下发行包
3. 不要设置独立的 `GRADLE_USER_HOME`、不要 `--gradle-user-home`、不要删 `~/.gradle/wrapper/dists`
4. `JAVA_HOME` 可空，系统默认即 Corretto 22；不要为了 Java 11 再下一套 JDK（bytecode 目标已是 11）

Debug 联调可 `adb install -r aa-display/build/outputs/apk/debug/aa-display-*.apk`；改 `system_server` 侧钩子仍须重启设备。

安装验证流程：

1. 安装 APK
2. LSPosed 启用模块：**System Framework** 必选（无需勾 gearhead）
3. 重启设备
4. 在 LSPosed → AADisplay 打开状态页查看激活状态（无桌面图标）
5. 连 AAP 或无线 CarPlay，验证双屏分屏、触控、任务切换、断开后约 180s 延迟销毁

查阅 `CHANGELOG.md`、`README.md` 与 `docs/archive/` 中的稳定性约束（如 display profile lock、TaskView）。

## 5. 编码与改动硬规则

### 开发规范补充

任何代码增删改，须先经**全局链路评估**（进程边界、IPC、钩子、生命周期、持久化契约等；见 [docs/EXECUTION.md](docs/EXECUTION.md)），确认必要性后再实施。严禁未经充分论证随意加代码，避免非必要依赖与潜在风险。

1. **审慎变更，杜绝冗余** — 只改任务所需；不引入与目标无关的抽象、依赖或文档。
2. **缺陷修复须溯本求源** — 不满足于表面现象的临时修补。须追查根因：引入时机、触发条件、原始设计意图及当时的全局考量；从根源消除缺陷，避免「打补丁式」修复导致代码熵增。
3. **源头治理，长效维护** — 方案应立足系统整体架构，在源头清理与重构，而非层层叠加补丁；防范补丁累积造成的复杂度飙升与可维护性下降，保持代码库清晰、健壮、可演进。
4. **最小代码面** — 同等功能下用最少代码：更少分支 / 更短生命周期 / 更少 IPC 与钩子路径，即更少故障面。新增前先找可复用的既有实现；顺手的冗余/死代码记录至 [docs/AUDIT_MINIMAL_CODE.md](docs/AUDIT_MINIMAL_CODE.md)，删减仍须先过全局链路评估，不顺手即改。

### 具体约束

- **最小改动**：只改任务所需文件；不擅自加 Compose、CI、大范围重构或无关文档。
- **语言**：新逻辑优先 Kotlin。
- **新钩子**：仅 system_server / 本模块需要时 `object` 继承 `BaseHook`；`tagName` 使用 `AAD_*` 前缀；日志标签沿用 `AADisplay_*` / `AAD_*`。**不要**再加 gearhead DexKit `Aa*Hook`。
- **禁止随意重命名**（跨进程 / 对外契约）：
  - Binder magic `AADD`
  - `ICoreManager` / 其它 AIDL 方法签名与 parcelable
  - `xposed_scope` 数组项（除非明确要扩展作用域）
  - `LastSplitStore` 持久化 key 名（已有设备上的 snapshot）
  - `ClusterLyricStore` Settings.Global key（`aadisplay_cluster_np_*`）
- **隐藏 API**：变更走 `lib-stub` + Rikka Refine；勿在主模块硬编码未 stub 的 framework 类。
- **混淆**：ProGuard 已 keep `io.github.nitsuya.aa.display.**`；新增反射 / Xposed 目标仍需评估 AA 版本与混淆差异。
- **资源 package id**：工程保留 `0x64`（Xposed 友好），勿随意改。
- **QAuxiliary 派生代码**（`xposed/util/Initiator`、`CommonContextWrapper`）：保留 AGPL 署名头；行为（ClassLoader 语义）非必要不改。

## 6. 按场景的改动指引

### 行为常量（勿再加 prefs UI）

需要可调行为时优先用代码常量或 `LastSplitStore`；不要重新引入 `aadisplay_config` SharedPreferences 管线。

### Android Auto 出口

走 AAP（`aap/`），勿恢复 gearhead 钩子。遗留壳与证书提取见 [docs/GEARHEAD_LEGACY.md](docs/GEARHEAD_LEGACY.md)、[docs/AAP_NATIVE.md](docs/AAP_NATIVE.md)。

### 显示尺寸 / 生命周期

优先阅读：

- `xposed/CoreManagerService.kt`
- `ui/aa/split/SplitDisplayController.kt`（双 VD 创建 / 分屏 / Surface / 任务）
- `media/host/HostDisplaySession.kt`（显示武装）／`media/EgressVideoFeed.kt`（AVC 画面源）／`aap/AapDisplayBridge.kt`／`carplay/CarPlayHostBoot.kt`（协议侧参数与 hooks）

注意 CHANGELOG 中的 **display profile lock**、固定 **Delay Destroy = 180s**、TaskView 稳定性相关行为，避免重引入重连闪烁或过早销毁。

### 显示会话策略

- `ui/window/DisplaySessionPolicy.kt`（原 `DisplayWindow`）：Delay Destroy = 180s、双 VD keep-awake；无手机悬浮 UI
- 通过 `CoreApi` 操作任务，不直接碰 system VirtualDisplay

### 新增出画协议（扩展入口）

1. 新协议包（参考 `carplay/` / `aap/`：协议 / FGS / 状态 UI）；**取画 / 取声只经 `media/EgressMediaSource`**：画面 `video.arm(sink, w, h, fps, policy)` 拿原始 AVC AU，声音 `openPcm(kind, …)` 拿原始 PCM，之后线路打包 / 二次编码在协议侧；显示武装用 `media/host/HostDisplaySession`（boot / resize / dpi）。协议栈只跑在 App 进程，不进 system_server，也**不得**直接 new `HostVideoEncoder` / `AudioPullRing` 或调 `CoreApi.pullCarPlay*Audio`。**两条必须遵守的门面契约**：`VideoFeedPolicy.ownerKey` 用自己在 `ProjectionSessionGate` 的 owner，`disarm(reason, ownerKey)` 同带（画面出口是进程单例，**谁武装谁拆**，否则会被别路拆或拆掉别路）；一个 `PcmKind` 同时**只有一个 puller**（system 侧环是消费型，两 puller 会分食同一 PCM），并存时门面会打 `AADisplay_PcmStreams` WARN。详见 [docs/AUDIT_MEDIA_CAPTURE.md](docs/AUDIT_MEDIA_CAPTURE.md) §6
2. `egress/EgressChannel.kt` 加通道常量（不复用退役 id；**不动** files 文件名 / 既有数值 id）；经 `reportEgressChannel` 同步 `/data/system/aadisplay_egress_channel`；`xposed/carplay/CarPlayBootArm` 若需后台 arm 再补镜像读取
3. FGS companion 实现 `egress/ProjectionEgress`（`channelId` / `isArmed` / `arm` / `stopAndAwait` / `finishHost`）并注册进 `ProjectionEgressRegistry` —— `ChannelOrchestrator` 切换/互斥编排自动生效，无需改 `when`
4. `egress/ProjectionSessionGate` 加 owner key（参 `OWNER_AAP`）；AIDL `reportCarPlaySessionLive` 名称冻结复用
5. 状态页加卡片（`ui/main/MainActivity` + `CarPlayStatusUi` 模式）；仅当需要 LSPosed 钩子时动 `arrays.xml` scope

### 虚拟屏多应用栈（Max 3）

- `ui/aa/split/PaneAppStack.kt`：每窗底→顶有序栈；栈顶 = 显示；满则挤底
- Launch / move 为压栈置顶，不再替换杀进程；Recent 左/中列底栏「添加应用」；同栈拖顶切换
- `LastSplitStore` 持久化有序栈；restore 按栈序拉起后再置顶

### 车机 Recent 任务列

- `media/host/HostRecentsOverlay.kt`（Host GL 三列 Recents）
- 入口：分屏分隔条 / peel 长按

### 扩展 IPC

1. 先改 `ICoreManager.aidl`（及必要 model AIDL）
2. 同步实现 `CoreManagerService` 与 `CoreManager` 客户端
3. UI / Hook 只经 `CoreApi` 调用

## 7. 安全与合规边界

- AAP 证书从已装 gearhead APK 提取（`aap/cert`）；勿扩展为通用恶意签名绕过或无关攻击能力。
- 不提交 `key.jks`、密钥、含隐私的用户设备日志。
- 新增依赖须兼容 **GPLv3**。
- 不添加与任务无关的遥测 / 后门 / 未说明的网络上报。

## 8. 快速查阅索引

| 需求 | 从这里开始 |
|------|------------|
| 开发规范 / 改动原则 | §5「开发规范补充」；全局链路见 [docs/EXECUTION.md](docs/EXECUTION.md) |
| 全链路执行顺序（AI） | [docs/EXECUTION.md](docs/EXECUTION.md) |
| Xposed 入口 / 包路由 | `xposed/XposedInit.kt` |
| 系统 VirtualDisplay / Binder 桥 | `xposed/hook/AndroidHook.kt`、`CoreManagerService.kt` |
| VD DPI pin / Metrics 镜像 / 竖屏 letterbox 铺满 / Presentation 拦截 / IME 落屏 | `xposed/hook/VdDensityPin.kt`、`VdMetricsMirror.kt`、`VdOrientationFill.kt`、`PanePresentationGuard.kt`、`VdImeDisplayPin.kt` |
| 手机蓝牙键鼠（操作 / 双窗 / 分隔条 / 堆栈） | [docs/EXECUTION.md](docs/EXECUTION.md) §10.1；`xposed/hook/PhoneHidRedirect.kt` |
| **Android Auto（AAP，默认 AA 出口）** | [docs/AAP_NATIVE.md](docs/AAP_NATIVE.md)；`aap/`（`AapProjectionService` / `PhoneCertStore` / `AaApkKeyExtractor`）；`vendor/aare-aap`；通道 `EgressChannel.CHANNEL_AAP`；出画见 [docs/EXECUTION.md](docs/EXECUTION.md) §14.3 |
| **gearhead 原路（已硬下线）** | [docs/GEARHEAD_LEGACY.md](docs/GEARHEAD_LEGACY.md)；[`archive/gearhead-aa/`](archive/gearhead-aa/) |
| 无线 CarPlay 出口（与 AAP 双轨） | [docs/EXECUTION.md](docs/EXECUTION.md) §14（§14.1 播放链路速查 + 包边界）；**建连时序** [docs/CARPLAY_CONNECT.md](docs/CARPLAY_CONNECT.md)；**连热点仍走流量** [docs/CARPLAY_WIFI_CELLULAR.md](docs/CARPLAY_WIFI_CELLULAR.md)；协议外参 [docs/CARPLAY_REFS.md](docs/CARPLAY_REFS.md)；`carplay/`、`media/host`、`media/pcm`、`egress/ProjectionSessionGate`（二次出口 live）、`xposed/carplay/`；iAP2 → `protocol/Iap2Session.kt` |
| **有线 CarPlay（USB fake-iPhone，已下线）** | 归档 [`archive/usb-carplay/`](archive/usb-carplay/)（`usb-gadget` / 文档 / pair 实验室）；App 侧 `CarPlayUsb*` 代码已删除，`CHANNEL_CARPLAY_USB` 仅保留为迁移哨兵（残留 `cp-usb` 回落 `defaultChannel()`） |
| 重连分辨率结算 | `CoreManagerService.resolveDisplayProfile`（锁定客户端上报尺寸；Coolwalk FacetBar 已删，历史见 [docs/archive/COOLWALK_FACETBAR.md](docs/archive/COOLWALK_FACETBAR.md)） |
| 仪表横条歌词 | `xposed/cluster/ClusterLyricMirror.kt`；AAP `AapNowPlaying` / CarPlay NP |
| 音视频单发声 / 三源仪表 | `util/AvMediaArbiter.kt`、`util/MusicAppClassifier.kt`；`SplitBuriedPlayback` |
| **仪表歌词换句 / 0:00 / 跳秒（试验备忘）** | [docs/CLUSTER_LYRIC_CLOCK.md](docs/CLUSTER_LYRIC_CLOCK.md) |
| 底层画面 / PCM 取数（门面） | `media/EgressMediaSource.kt`；`media/EgressVideoFeed.kt`（`AvcSink` / `VideoFeedPolicy`）；`media/pcm/PcmStream.kt` |
| **画面 / 音频采集链审计（拆分后分块）** | [docs/AUDIT_MEDIA_CAPTURE.md](docs/AUDIT_MEDIA_CAPTURE.md)：`media/` + `media/pcm` + `xposed/audio/` 逐项确认清单、已落地的**画面出口归属门**与 **pump / 门面 崩溃半径收口**、不变量清单、真机日志基线与留观项 |
| 车机画面与触控（AAP/CP） | `media/host`（`HostDisplaySession` / `HostGlCompositor` / `HostInputBridge`）、`aap/AapDisplayBridge`、`carplay/CarPlayHostBoot` |
| 车机画面与触控（遗留 Car SDK 壳） | **已删除**；见 [docs/GEARHEAD_LEGACY.md](docs/GEARHEAD_LEGACY.md) |
| 显示会话策略（Delay Destroy / keep-awake） | `ui/window/DisplaySessionPolicy.kt` |
| 虚拟屏多应用栈（Max 3） | `ui/aa/split/PaneAppStack.kt`、`SplitDisplayController.kt` 及同目录协作类 |
| **应用 Open/Close 链路与卡顿** | [docs/OPEN_CLOSE_LAG.md](docs/OPEN_CLOSE_LAG.md) |
| 分屏 VD / restore / reclaim | `SplitVdLifecycle.kt`、`SplitLaunchRestore.kt`、`SplitOwnership.kt` |
| 手机状态页（LSPosed 打开） | `ui/main/MainActivity.kt` |
| 分屏快照 | `util/LastSplitStore.kt` |
| IPC 契约 | `aidl/.../ICoreManager.aidl` |
| 隐藏 API stubs | `lib-stub/` |
| 作用域 | `res/values/arrays.xml` |
| 版本号 | `aa-display/build.gradle.kts` |
