package io.github.nitsuya.aa.display.carplay

import io.github.nitsuya.aa.display.media.AvcSink
import io.github.nitsuya.aa.display.media.EgressMediaSource
import io.github.nitsuya.aa.display.media.VideoFeedPolicy
import io.github.nitsuya.aa.display.media.host.HostInputBridge
import android.content.Context
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.carplay.profile.CarPlayProfileRegistry
import io.github.nitsuya.aa.display.carplay.profile.CarPlayProfileResolver
import io.github.nitsuya.aa.display.carplay.profile.CarPlaySourceIdentity
import io.github.nitsuya.aa.display.carplay.protocol.Iap2Csm
import io.github.nitsuya.aa.display.carplay.protocol.Iap2Session
import io.github.nitsuya.aa.display.egress.ProjectionSessionGate
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Orchestrates CarPlay Source session: Bonjour + BT iAP2 + Wi‑Fi handoff + RTSP.
 */
class CarPlaySourceSession(
    private val appContext: Context,
) {
    private val running = AtomicBoolean(false)

    /**
     * Identity for iAP/AirPlay declarations: the phone's real display name in the Name
     * fields (display-only on HUs; a real iPhone sends its user-configured name in
     * 0x1D01/0x4E09 and AirPlay SETUP) — the classic BT adapter name is not spoofed,
     * so the car already sees this same name at discovery. Model/Mfr stay iPhone-shaped.
     * Any failure (no resolver value / blank) falls back to the registry default (iPhone).
     */
    private fun sourceIdentity(): CarPlaySourceIdentity {
        val name = runCatching {
            Settings.Global.getString(appContext.contentResolver, Settings.Global.DEVICE_NAME)
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: run {
                Log.w(CarPlayConsts.TAG, "sourceIdentity: no device name — falling back to iPhone identity")
                return CarPlayProfileRegistry.defaultSource()
            }
        return CarPlayProfileRegistry.sourceForDevice(name)
    }

    /**
     * 门面画面源（进程单例）：双 VD → GLES → AVC。本会话只递 sink + 尺寸/帧率策略，
     * 不再自己持编码器 / 合成器 / tee。
     */
    private val feed = EgressMediaSource.video
    private val keyframesLogged = AtomicLong(0)

    /**
     * Current supply frame rate. Starts at [CarPlayConsts.DEFAULT_VIDEO_FPS]; sustained
     * under-delivery drops to [CarPlayConsts.DEGRADED_VIDEO_FPS], and a sustained healthy
     * 30 fps supply climbs back. The DiPlay host decodes at its own user fps setting, so
     * this only throttles our production + bandwidth, never the wire format.
     */
    @Volatile
    private var supplyFps = CarPlayConsts.DEFAULT_VIDEO_FPS
    private var badRateWindows = 0
    private var goodRateWindows = 0
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 门面的画面出口：拿到的是**原始** AVC access unit（未加 RTP 头 / 未 ChaCha seal）。
     * 线路包装、密钥派生、ack 窗口与节奏全部在 [CarPlayRtspSession]。
     */
    private val avcSink = AvcSink { bytes, ptsUs, key, config ->
        val written = rtsp?.sendVideoAccessUnit(bytes, ptsUs, key, config) ?: 0
        if (key || config) {
            val n = keyframesLogged.incrementAndGet()
            if (n <= 5 || n % 30L == 0L) {
                Log.d(
                    CarPlayConsts.TAG,
                    "encoded ${if (config) "config" else "keyframe"} bytes=${bytes.size} " +
                        "ptsUs=$ptsUs packets=$written streaming=${rtsp?.isStreaming() == true}",
                )
            }
        }
    }
    private var bonjour: CarPlayBonjour? = null
    private var bluetooth: CarPlayBluetoothLink? = null
    private var rtsp: CarPlayRtspSession? = null
    private var iap2: Iap2Session? = null
    private var wifiHandoff: CarPlayWifiHandoff? = null
    /** True once we dialed AirPlay (0x4301 or `_airplay._tcp` / gateway fallback). */
    private val airplayDialed = AtomicBoolean(false)
    /** Host / reportLive / audio-capture armed — only after HU dial or screen SETUP. */
    private val mediaPrepared = AtomicBoolean(false)
    @Volatile private var lastWifiSsid: String? = null
    @Volatile private var pendingAudioReleaseReason = ""
    /** Bumped on cancel / reschedule so a dequeued release runnable aborts. */
    private val audioReleaseEpoch = AtomicInteger(0)

    /**
     * HU media gone, but DiPlay often TEARDOWNs and SETUPs again within a couple
     * of seconds. Wait before dropping session-live so phone volume returns on a
     * real disconnect without flashing the speaker on a soft reconnect.
     */
    private val releasePhoneAudio = Runnable {
        val epoch = audioReleaseEpoch.get()
        if (!running.get()) return@Runnable
        if (rtsp?.isStreaming() == true) {
            Log.i(CarPlayConsts.TAG, "skip phone audio release — streaming again")
            return@Runnable
        }
        if (epoch != audioReleaseEpoch.get()) return@Runnable
        val reason = pendingAudioReleaseReason
        Log.i(CarPlayConsts.TAG, "CarPlay HU gone ($reason) — restore phone volume")
        reportOwnerLive(false)
        if (epoch != audioReleaseEpoch.get()) return@Runnable
        releaseHostPipeline(reason)
    }

    /**
     * Stop GL / dual VD / MediaCodec after a real HU drop. FGS + cafe/RTSP listen stay.
     * Next [prepareMediaPipeline] boots Host again.
     */
    private fun releaseHostPipeline(reason: String) {
        if (!mediaPrepared.get() && !CarPlayHostBoot.isRunning()) return
        Log.i(CarPlayConsts.TAG, "release host pipeline ($reason)")
        // 带 owner 拆：上面 reportOwnerLive(false) 后若另一路仍 live，聚合位不会变，
        // 但画面出口属于那一时——不能把它的编码器 / GL attach 拆掉。
        feed.disarm(reason, ProjectionSessionGate.OWNER_CARPLAY)
        CarPlayHostBoot.stop(reason)
        mediaPrepared.set(false)
        airplayDialed.set(false)
        supplyFps = CarPlayConsts.DEFAULT_VIDEO_FPS
        badRateWindows = 0
        goodRateWindows = 0
    }

    fun start(forceOutbound: Boolean = false) {
        if (!running.compareAndSet(false, true)) return
        Log.i(
            CarPlayConsts.TAG,
            "CarPlaySourceSession start (listen-only) forceOutbound=$forceOutbound",
        )
        // Do not set ProjectionSessionGate / reportLive / encoder here — idle AutoArm
        // used to burn ~40% CPU on 720p60 encode + dual VDs with streaming=false.
        airplayDialed.set(false)
        mediaPrepared.set(false)

        supplyFps = CarPlayConsts.DEFAULT_VIDEO_FPS
        badRateWindows = 0
        goodRateWindows = 0

        val rtspSession = CarPlayRtspSession(
            appContext = appContext,
            // Screen SETUP (incl. DiPlay re-SETUP after TCP reset): always mint a fresh
            // MediaCodec input Surface. Keeping a wedged GL→encoder Surface leaves the
            // codec at in=0 while GlCompositor still reports ~60fps — DiPlay freezes.
            onVideoSetup = { w, h ->
                ensureEncoder(w, h, forceSurfaceRefresh = true)
                // Audi MIB3 needs a real IDR immediately after dataPort open; intra-refresh
                // sync frames (~464B) were not enough and the HU timed out the session.
                feed.requestKeyFrame()
            },
            onSessionReady = {
                // Do not ensureEncoder here — a second bindGl/forceFreshSurface mid-stream
                // re-sends CONFIG and Audi drops control within ~3s.
                feed.requestKeyFrame()
                // Store observer + egress: MIB3 Wi‑Fi iAP2 (Audi cluster), else BT (DiPlay).
                // [rtsp] is assigned before SETUP invokes this callback.
                CarPlayNowPlaying.start(appContext)
                val wifiNp = rtsp?.mib3NowPlayingEgress()
                if (wifiNp != null) {
                    CarPlayNowPlaying.attachEgress(wifiNp)
                } else {
                    iap2?.let { CarPlayNowPlaying.attachEgress(it) }
                }
            },
            onTouchEvent = { ev -> HostInputBridge.injectEvent(ev) },
            onForceKeyFrame = { feed.requestKeyFrame() },
            linkSyncBytes = { iap2?.acceptedLinkSync() },
            onHuMediaEnded = { reason -> schedulePhoneAudioRelease(reason) },
        )
        rtsp = rtspSession
        rtspSession.startServer()
        startWirelessTransport(rtspSession, forceOutbound = forceOutbound)
    }

    /**
     * Boots Host GL + dual VDs and reports session live (audio capture / process boost).
     * Idempotent. Call only when the HU is actually connecting — not on AutoArm listen.
     */
    private fun prepareMediaPipeline(reason: String) {
        if (!running.get()) return
        cancelPhoneAudioRelease()
        val first = mediaPrepared.compareAndSet(false, true)
        // Arm the session gate before Host onCreateSplitDisplay so pane creation is live.
        reportOwnerLive(true)
        if (!first && CarPlayHostBoot.isRunning()) return
        Log.i(CarPlayConsts.TAG, "prepareMediaPipeline reason=$reason")
        // 画面源在进程单例门面里：Host 显示一武装，门面自己会收到 GL 就绪事件重挂，
        // 本协议会话不需要重新认领合成器。
        CarPlayHostBoot.ensureStartedSync(appContext, timeoutMs = 5_000L)
    }

    private fun startWirelessTransport(
        rtspSession: CarPlayRtspSession,
        forceOutbound: Boolean = false,
    ) {
        wifiHandoff = CarPlayWifiHandoff(appContext).also { handoff ->
            handoff.onBound = { mac ->
                iap2?.noteAccessoryWifiBound(mac)
                onAccessoryWifiBound(mac)
            }
        }

        val bj = CarPlayBonjour(
            appContext,
            onCtrlResolved = { info -> onBonjourResolved(info) },
            onAirPlayResolved = { info -> onAirPlayEndpoint(info) },
        )
        bonjour = bj

        val sourceIdentity = sourceIdentity()
        val link = CarPlayBluetoothLink(
            appContext,
            onConnected = { iap2?.onTransportConnected() },
            onDisconnected = disconnect@{
                if (iap2?.onTransportClosed() == false) return@disconnect
                // MIB3 NowPlaying rides Wi‑Fi iAP2 after handoff — RFCOMM drop must not
                // tear media or the cluster card. DiPlay still needs a full reset to re-Auth.
                if (rtsp?.mib3NowPlayingEgress() != null) {
                    Log.i(CarPlayConsts.TAG, "iAP RFCOMM closed — keep media/NowPlaying (Wi-Fi iAP)")
                    return@disconnect
                }
                rtsp?.releaseMediaStreams("iap-rfcomm-closed")
                CarPlayNowPlaying.stop()
                airplayDialed.set(false)
            },
            onBytes = { bytes -> iap2?.onBytes(bytes) },
            // Detect/SYN/auth all count as live — mid-negotiate must not be replaced.
            sessionLive = { iap2?.isNegotiatingOrLive() == true },
            sessionPreLink = { iap2?.isPreLinkNegotiating() == true },
            onPeer = { name, address -> iap2?.notePeer(name, address) },
            forceOutbound = forceOutbound,
        )
        bluetooth = link
        iap2 = Iap2Session(
            sendRaw = { bytes -> link.sendRaw(bytes) },
            bluetoothTransportId = { link.localAddress() },
            onLinkReady = {
                Log.i(CarPlayConsts.TAG, "iAP link ready → Identification")
            },
            onIdentificationComplete = {
                Log.i(CarPlayConsts.TAG, "iAP identification done → Auth")
            },
            onAuthComplete = {
                Log.i(CarPlayConsts.TAG, "iAP auth done → WiFi / CarPlayStartSession")
            },
            onWifiConfig = { wifi ->
                lastWifiSsid = wifi.ssid
                // Join only; dial waits for CarPlayStartSession + network ready,
                // or `_airplay._tcp` fallback when MIB3 never sends 0x4301.
                // preferCellular runs inside handoff *after* arm so the accessory
                // SSID keeps allowAutojoin(true) (settings auto-reconnect).
                wifiHandoff?.ensureAccessoryWifi(wifi.ssid, wifi.passphrase, wifi.channel) {}
            },
            onCarPlayStart = { start ->
                val handoff = wifiHandoff
                if (handoff == null || start.ssid.isNullOrBlank()) {
                    dialCarPlayControl(start)
                } else {
                    handoff.ensureAccessoryWifi(start.ssid, start.passphrase, start.channel) {
                        dialCarPlayControl(start)
                    }
                }
            },
            onNowPlayingUpdates = { CarPlayNowPlaying.onUpdatesRequested() },
            onFileTransferDatagram = { dg -> CarPlayNowPlaying.onFileTransferDatagram(dg) },
            sourceIdentity = sourceIdentity,
            onHandshakeStuck = {
                link.dropCurrentPeer(
                    "iap-handshake-stuck",
                    allowInbound = true,
                    stillNegotiating = { iap2?.linkReady != true },
                )
            },
        )
        // Register Bonjour only after [link] is assigned — RTSP often binds before this
        // method returns, so an earlier thread raced `bluetooth == null` and advertised
        // ctrl TXT without `id` (HU then never invites).
        Thread {
            var waits = 0
            while (running.get() && rtspSession.localPort <= 0 && waits < 50) {
                Thread.sleep(20)
                waits++
            }
            val port = rtspSession.localPort
            if (port > 0) {
                val mac = link.localAddress()
                bj.registerControl(port, mac)
            }
            bj.startCtrlDiscovery()
        }.start()
        link.start()
    }

    /**
     * After accessory AP bind: harden ctrl advertisement (real BT MAC on the
     * bound network) and warm `_airplay._tcp` cache. Primary dial stays
     * [dialCarPlayControl] from `0x4301` — mDNS/gateway only if StartSession never arrives.
     */
    private fun onAccessoryWifiBound(staMac: String?) {
        val bj = bonjour ?: return
        val port = rtsp?.localPort ?: 0
        val btMac = bluetooth?.localAddress().orEmpty()
        if (port > 0) {
            bj.registerControl(port, btMac.ifBlank { staMac.orEmpty() }, force = true)
        }
        val localIp = wifiHandoff?.localIpv4OnAccessory(lastWifiSsid)
        bj.airplaySubnetPrefix24 = CarPlayBonjour.prefix24(localIp)
        bj.resetAirPlayCache()
        bj.startAirPlayDiscovery()
        Log.i(
            CarPlayConsts.TAG,
            "WiFi bound → ctrl re-register mac=$btMac airplay /24=${bj.airplaySubnetPrefix24}",
        )
        // Late fallback only: never race StartSession (our proven primary dial).
        Thread({
            try {
                Thread.sleep(8_000)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (!running.get() || airplayDialed.get()) return@Thread
            if (iap2?.hasSeenStartSession() == true) return@Thread
            dialAirPlayFallback("no-0x4301-after-wifi")
        }, "carplay-airplay-fallback").apply { isDaemon = true }.start()
    }

    /** Cache only — do not dial here (would steal StartSession primary path). */
    private fun onAirPlayEndpoint(info: NsdServiceInfo) {
        Log.i(
            CarPlayConsts.TAG,
            "AirPlay mDNS cached ${info.serviceName} ${info.host}:${info.port} (fallback only)",
        )
    }

    private fun dialAirPlayFallback(reason: String) {
        if (!running.get() || airplayDialed.get()) return
        if (iap2?.hasSeenStartSession() == true) return
        val cached = bonjour?.cachedAirPlayEndpoint()
            ?: bonjour?.awaitAirPlayEndpoint(2_000L)
        if (cached?.host != null && cached.port > 0) {
            dialAirPlayHost(cached.host, cached.port, reason)
            return
        }
        val gw = wifiHandoff?.accessoryIpv4Hint(lastWifiSsid)
        if (gw.isNullOrBlank()) {
            Log.w(CarPlayConsts.TAG, "AirPlay fallback: no mDNS endpoint and no gateway ($reason)")
            return
        }
        try {
            dialAirPlayHost(InetAddress.getByName(gw), 7000, "$reason-gw7000")
        } catch (e: Throwable) {
            Log.e(CarPlayConsts.TAG, "AirPlay fallback resolve failed $gw", e)
        }
    }

    private fun dialAirPlayHost(host: InetAddress?, port: Int, reason: String) {
        if (host == null || port <= 0 || port > 65535) return
        if (!airplayDialed.compareAndSet(false, true)) return
        Log.i(CarPlayConsts.TAG, "AirPlay dial $host:$port ($reason) [fallback]")
        prepareMediaPipeline("airplay-fallback")
        val hu = iap2?.currentHuProfile() ?: CarPlayProfileRegistry.defaultHu()
        rtsp?.connectAsAirPlaySource(
            host = host,
            port = port,
            deviceId = null,
            huProfile = hu,
            sourceIdentity = sourceIdentity(),
            phoneMac = bluetooth?.localAddress(),
            wifiMac = wifiHandoff?.staMacForAnnounce(),
        )
    }

    private fun dialCarPlayControl(start: Iap2Csm.CarPlayStart) {
        val port = start.port ?: return
        if (port <= 0 || port > 65535) return
        // Prefer explicit IPv4/global from StartSession; DiPlay sometimes only puts fe80 in
        // 0x4301 — fall back to the accessory AP DHCP/gateway on the joined Wi‑Fi.
        val host = CarPlayWifiHandoff.pickDialHost(start.ipAddresses)
            ?: wifiHandoff?.accessoryIpv4Hint(start.ssid)
            ?: start.ipAddresses.firstOrNull()
        if (host.isNullOrBlank()) {
            Log.i(
                CarPlayConsts.TAG,
                "CarPlayStartSession port=$port without IPv4 — rely on Bonjour / inbound TCP",
            )
            return
        }
        // StartSession is the primary dial. If a late mDNS fallback already
        // reached streaming, keep it; otherwise always prefer 0x4301.
        if (airplayDialed.get() && rtsp?.isStreaming() == true) {
            Log.i(CarPlayConsts.TAG, "StartSession after fallback already streaming — keep")
            return
        }
        airplayDialed.set(true)
        if (host.startsWith("fe80:", ignoreCase = true)) {
            Log.w(
                CarPlayConsts.TAG,
                "CarPlayStartSession dial host is link-local $host — may fail without scope",
            )
        }
        Thread({
            val addr = try {
                InetAddress.getByName(host)
            } catch (e: Throwable) {
                Log.e(CarPlayConsts.TAG, "StartSession resolve failed $host", e)
                return@Thread
            }
            // Handoff / DHCP may still be settling after accessory Wi‑Fi bind.
            var lastErr: Throwable? = null
            for (attempt in 1..12) {
                if (!running.get()) return@Thread
                try {
                    val ssidForBind = start.ssid ?: lastWifiSsid
                    if (!ssidForBind.isNullOrBlank()) {
                        wifiHandoff?.rebindForDial(ssidForBind)
                    }
                    if (!CarPlayAccessoryNet.hasNetwork()) {
                        throw IllegalStateException("accessory Wi-Fi Network not bound")
                    }
                    Log.i(
                        CarPlayConsts.TAG,
                        "AirPlay source dial from StartSession $host:$port " +
                            "deviceId=${start.deviceId} attempt=$attempt mode=wifi",
                    )
                    // Probe reachability before committing the AirPlay handshake thread.
                    CarPlayAccessoryNet.openTcp().use { probe ->
                        probe.connect(java.net.InetSocketAddress(addr, port), 2_500)
                    }
                    // HU reachable — warm Host/VD/audio before SETUP so first frame is ready.
                    prepareMediaPipeline("airplay-dial")
                    val bySsid = CarPlayProfileResolver.matchSsid(start.ssid)
                    val hu = when {
                        bySsid != null &&
                            bySsid.id != CarPlayProfileRegistry.generic.id -> bySsid
                        else -> iap2?.currentHuProfile() ?: CarPlayProfileRegistry.defaultHu()
                    }
                    rtsp?.connectAsAirPlaySource(
                        host = addr,
                        port = port,
                        deviceId = start.deviceId,
                        huProfile = hu,
                        sourceIdentity = sourceIdentity(),
                        phoneMac = bluetooth?.localAddress(),
                        wifiMac = wifiHandoff?.staMacForAnnounce(),
                    )
                    return@Thread
                } catch (e: Throwable) {
                    lastErr = e
                    Log.w(
                        CarPlayConsts.TAG,
                        "AirPlay dial attempt=$attempt failed: ${e.message}",
                    )
                    val ssid = start.ssid
                    if (!ssid.isNullOrBlank() &&
                        (e.message?.contains("accessory Wi-Fi") == true ||
                            !CarPlayAccessoryNet.hasNetwork())
                    ) {
                        try {
                            wifiHandoff?.ensureAccessoryWifi(
                                ssid,
                                start.passphrase,
                                start.channel,
                            ) {}
                        } catch (_: Throwable) {
                        }
                    }
                    try {
                        Thread.sleep(750L)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            }
            Log.e(CarPlayConsts.TAG, "StartSession dial failed $host:$port after retries", lastErr)
        }, "carplay-start-dial").apply { isDaemon = true }.start()
    }

    private fun onBonjourResolved(info: NsdServiceInfo) {
        val host = info.host ?: return
        val port = info.port
        // Ignore our own advertisement.
        if (port == rtsp?.localPort) return
        Log.i(CarPlayConsts.TAG, "dialing resolved CarPlay control $host:$port")
        prepareMediaPipeline("bonjour")
        rtsp?.connect(host, port)
    }

    /**
     * Arms encoder + tee at [CarPlayConsts.ENCODE_WIDTH]x[ENCODE_HEIGHT] regardless of the
     * size in the SETUP record: the HU scales the decoded frame to its own display, while the
     * RGB→NV12 conversion cost scales with pixels, so a fixed lower resolution wins.
     */
    private fun ensureEncoder(width: Int, height: Int, forceSurfaceRefresh: Boolean = false) {
        // Serialized on the main looper: DiPlay re-SETUP drives this from worker threads and
        // a concurrent codec start/stop crashed the app (see EXECUTION.md §14).
        // Must *wait* when called from the RTSP worker — otherwise audio SETUP starts while
        // GL/encoder is still posting, and DiPlay plays PCM seconds before the first AVC.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ensureEncoderMain(width, height, forceSurfaceRefresh)
            return
        }
        val done = CountDownLatch(1)
        mainHandler.post {
            try {
                ensureEncoderMain(width, height, forceSurfaceRefresh)
            } finally {
                done.countDown()
            }
        }
        if (!done.await(8, TimeUnit.SECONDS)) {
            Log.w(CarPlayConsts.TAG, "ensureEncoder sync wait timed out 8s — audio may lead video")
        }
    }

    private fun ensureEncoderMain(width: Int, height: Int, forceSurfaceRefresh: Boolean) {
        if (!running.get()) return
        // Screen SETUP can arrive before dial warm-up finishes — arm Host/live first.
        prepareMediaPipeline("video-setup")
        // MIB3 /info pixels as-is (Audi 1412×654). 16-align made SPS 1424×656 while
        // SETUP/CONFIG stayed 1412×654 — HU black + ~12s airplay-control kill.
        val (encW, encH) = if (
            width > 0 && height > 0 &&
            (width != CarPlayConsts.DEFAULT_VIDEO_WIDTH || height != CarPlayConsts.DEFAULT_VIDEO_HEIGHT)
        ) {
            width.coerceAtLeast(16) to height.coerceAtLeast(16)
        } else {
            CarPlayConsts.ENCODE_WIDTH to CarPlayConsts.ENCODE_HEIGHT
        }
        // Keep split VDs / touch shell == encode canvas (Audi /info 1412×654 vs boot 1280×720).
        // Safe while streaming: only resizes VD buffers, does not recycle MediaCodec.
        CarPlayHostBoot.resizeShell(encW, encH)
        Log.i(
            CarPlayConsts.TAG,
            "ensureEncoder setup=${width}x$height → encode=${encW}x$encH@${supplyFps}fps" +
                if (forceSurfaceRefresh) " forceFreshSurface" else "",
        )
        // 门面自己决定：能不能回收 codec（线路上正在出画就不动）、已在目标尺寸/帧率且 GL
        // 已挂就保持不动、GL 挂不上时 tee 回退 + 重挂重试。会话只给 sink + 尺寸 + 线路事实。
        feed.arm(
            avcSink,
            encW,
            encH,
            supplyFps,
            forceFreshSurface = forceSurfaceRefresh,
            policy = VideoFeedPolicy(
                canRecaptureCodec = { rtsp?.isStreaming() != true },
                onRateReport = { target, actual -> onRateReport(target, actual) },
                // GL 挂了 / 还没起来：让门面回头叫本会话重装 Host（旧路径里
                // resolveGlCompositor 的自愈），不然只能永远停在测试图案。
                rearmDisplay = { CarPlayHostBoot.ensureStartedSync(appContext, 5_000L) },
                logTag = CarPlayConsts.TAG,
                ownerKey = ProjectionSessionGate.OWNER_CARPLAY,
            ),
        )
    }

    /**
     * Pump-thread rate report (10 s window): under-delivery or encoder back-pressure drops
     * the supply 60→30 after [DEGRADE_WINDOWS] bad windows; a healthy 30 fps supply recovers
     * to 60 after [RECOVER_WINDOWS] good ones. The DiPlay host decodes at its own user fps,
     * so this only throttles our production + bandwidth.
     *
     * When the Host GL pump content-caps the tick (slow VD apps like Douyin), the
     * report's target is already 30 — do not treat that as link failure or fight it with
     * a codec recycle. Branch on session [supplyFps], not the effective target.
     */
    private fun onRateReport(targetFps: Int, actualFps: Float) {
        if (!running.get() || feed.currentFps() == 0) return
        if (feed.contentLimited()) {
            // Content is the bottleneck; reset degrade hysteresis so a later quiet
            // UI scene can recover cleanly without a stale bad-window streak.
            badRateWindows = 0
            goodRateWindows = 0
            feed.frameDrops()
            return
        }
        val dropRatePerSec = feed.frameDrops() * 1000f / RATE_REPORT_WINDOW_MS
        // Prefer session supply over compositor effective (may already be pressure-capped).
        val sessionTarget = supplyFps
        val poor = actualFps < sessionTarget * CarPlayConsts.DEGRADE_RATE_FRACTION ||
            dropRatePerSec > sessionTarget * 0.15f
        val good = !poor && actualFps >= sessionTarget * 0.8f
        if (sessionTarget >= CarPlayConsts.DEFAULT_VIDEO_FPS) {
            badRateWindows = if (poor) badRateWindows + 1 else 0
            goodRateWindows = 0
            if (badRateWindows >= DEGRADE_WINDOWS) {
                badRateWindows = 0
                Log.w(
                    CarPlayConsts.TAG,
                    "CarPlay supply degraded 60→30 (rate=${"%.1f".format(actualFps)}fps " +
                        "dropRate=${"%.1f".format(dropRatePerSec)}fps effTarget=$targetFps)",
                )
                applySupplyFps(CarPlayConsts.DEGRADED_VIDEO_FPS)
            }
        } else {
            goodRateWindows = if (good) goodRateWindows + 1 else 0
            badRateWindows = 0
            if (goodRateWindows >= RECOVER_WINDOWS) {
                goodRateWindows = 0
                Log.i(
                    CarPlayConsts.TAG,
                    "CarPlay supply recovered 30→60 (rate=${"%.1f".format(actualFps)}fps)",
                )
                applySupplyFps(CarPlayConsts.DEFAULT_VIDEO_FPS)
            }
        }
    }

    private fun applySupplyFps(fps: Int) {
        supplyFps = fps
        // 门面：GL pump 立即软削（不回收 codec）；真要换帧率它自己重挂，线路上正在
        // 出画则本轮不重挂（等 GL 事件 / 下一次 SETUP）。
        feed.setSupplyFps(fps)
    }

    /** Prompt the 300s Bluetooth discoverable system dialog (pairing / re-pair). */
    fun requestDiscoverableDialog() {
        bluetooth?.requestDiscoverableDialog()
            ?: CarPlayBluetoothLink.launchDiscoverableDialog(appContext)
    }

    private fun schedulePhoneAudioRelease(reason: String) {
        if (!running.get()) return
        audioReleaseEpoch.incrementAndGet()
        pendingAudioReleaseReason = reason
        Log.i(CarPlayConsts.TAG, "schedule phone audio release ($reason)")
        mainHandler.removeCallbacks(releasePhoneAudio)
        mainHandler.postDelayed(releasePhoneAudio, PHONE_AUDIO_RELEASE_DELAY_MS)
    }

    private fun cancelPhoneAudioRelease() {
        audioReleaseEpoch.incrementAndGet()
        mainHandler.removeCallbacks(releasePhoneAudio)
    }

    private fun reportOwnerLive(live: Boolean) {
        val aggregate = ProjectionSessionGate.setOwnerLive(
            ProjectionSessionGate.OWNER_CARPLAY,
            live,
        )
        try {
            CoreApi.reportCarPlaySessionLive(aggregate)
        } catch (e: Throwable) {
            Log.e(CarPlayConsts.TAG, "reportCarPlaySessionLive($aggregate) failed", e)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        cancelPhoneAudioRelease()
        val (sent, bytes) = rtsp?.rtpStats() ?: (0L to 0L)
        Log.i(CarPlayConsts.TAG, "CarPlaySourceSession stop rtpSent=$sent rtpBytes=$bytes")
        feed.disarm("session-stop", ProjectionSessionGate.OWNER_CARPLAY)
        supplyFps = CarPlayConsts.DEFAULT_VIDEO_FPS
        badRateWindows = 0
        goodRateWindows = 0
        CarPlayNowPlaying.stop()
        wifiHandoff?.release()
        wifiHandoff = null
        bluetooth?.stop()
        bluetooth = null
        iap2 = null
        bonjour?.stop()
        bonjour = null
        rtsp?.stop()
        rtsp = null
        mediaPrepared.set(false)
        // Release CP owner only; aggregate report happens in ProjectionService.tearDown.
        ProjectionSessionGate.setOwnerLive(ProjectionSessionGate.OWNER_CARPLAY, false)
    }

    companion object {
        /** Matches the media facade's supply-rate evaluation window. */
        private const val RATE_REPORT_WINDOW_MS = 10_000L

        /** 8 x 10 s of poor supply before the 60 -> 30 downgrade (GL path validation). */
        private const val DEGRADE_WINDOWS = 8

        /** 6 x 10 s of a healthy 30 fps supply before climbing back to 60. */
        private const val RECOVER_WINDOWS = 6

        /** Real HU drop vs DiPlay TEARDOWN→SETUP. Volume stays held inside this window. */
        private const val PHONE_AUDIO_RELEASE_DELAY_MS = 4_000L
    }
}