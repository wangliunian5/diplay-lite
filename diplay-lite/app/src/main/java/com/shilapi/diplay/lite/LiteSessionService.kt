package com.shilapi.diplay.lite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Base64
import android.view.WindowManager
import com.shilapi.xcertplay.CarPlayFailureClass
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayDeviceInfo
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplaySettings
import com.shilapi.xcertplay.vehicle.EcarxMediaCenterBridge
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.diag.AnchorLog
import com.shilapi.xcertplay.location.AndroidCarPlayLocationProvider
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.LockdownPairRecord
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Suppress("DEPRECATION")
class LiteSessionService : Service() {

    private var controller: CarPlayController? = null

    @Volatile private var currentStage: LiteLog.Stage = LiteLog.Stage.UsbEnum

    private var btProbeReceiver: BroadcastReceiver? = null

    private fun registerBtProbe() {
        if (btProbeReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val profile = when (intent?.action) {
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> "A2DP"
                    BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> "HFP"
                    else -> return
                }
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                val stateLabel = when (state) {
                    BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
                    BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
                    BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
                    BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
                    else -> state.toString()
                }
                val device = runCatching {
                    intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                }.getOrNull()
                val name = runCatching { device?.name }.getOrNull()
                LiteLog.log(
                    "bt",
                    "探针 $profile $stateLabel device=${device?.address ?: "unknown"} name=$name",
                )
            }
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            }

            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            btProbeReceiver = receiver
            LiteLog.log("bt", "探针已挂（A2DP/HFP 连接状态广播）")
        }.onFailure {
            LiteLog.log("bt", "探针挂载失败：${it.message}")
        }
    }

    private fun unregisterBtProbe() {
        val receiver = btProbeReceiver ?: return
        btProbeReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    private var requestedChannel = "car"

    private var mediaSink: AndroidMediaSink? = null

    @Volatile private var userStopped = false
    private var mediaEngine: CarPlayMediaEngine? = null

    private var ecarxBridge: EcarxMediaCenterBridge? = null

    private var rootMicFallbackSource: Fe6RootMicSource? = null

    private fun fe6VoiceFallbackActive(): Boolean {
        if (!Fe6Device.isFe6()) return false
        return runCatching { LiteConfig.load(this).rootMicFallback }.getOrDefault(false)
    }

    private fun activeRootMicSource(): Fe6RootMicSource? {
        if (!fe6VoiceFallbackActive()) return null
        rootMicFallbackSource?.let { return it }
        return Fe6RootMicSource(this) { LiteLog.log("media", it) }.also { created ->
            rootMicFallbackSource = created
            LiteLog.log(
                "media",
                "fe6 voice fallback ON: model=${Fe6Device.describe()} " +
                    "keepAlive=true rootCapture=lazy",
            )
        }
    }

    private val sessionListener = object : AirPlaySessionListener {
        override fun onSessionActive(session: AirPlaySession) {
            userStopped = false
            LiteState.phase = LiteState.Phase.ACTIVE
            LiteState.statusText = "CarPlay 会话已激活"

            LiteState.statusCode = LiteState.UiStateCode.S13
            LiteState.coarse = LiteState.UiStateCode.S13.coarse
            LiteLog.log("airplay", "会话已激活 peer=${session.host}")
            markStage(LiteLog.Stage.AirPlayEstablish, "session active peer=${session.host}")
        }

        override fun onSessionEnded(session: AirPlaySession) {
            LiteState.phase = LiteState.Phase.IDLE

            val endedState = when {
                userStopped -> "会话已结束" to LiteState.UiStateCode.S14
                requestedChannel == "usb" ->
                    "连接已断开，重新接入可自动恢复" to LiteState.UiStateCode.S15
                else ->

                    "连接已断开，尝试重连中。" to LiteState.UiStateCode.S16
            }
            LiteState.statusText = endedState.first
            LiteState.statusCode = endedState.second
            LiteState.coarse = endedState.second.coarse
            LiteLog.log("airplay", "会话已结束 userStopped=$userStopped")

            currentStage = LiteLog.Stage.UsbEnum

            LiteLog.endSession()

            AnchorLog.onSessionEnded()
        }

        override fun onTransportError(message: String) {
            LiteLog.log("airplay", "传输错误：$message")
        }

        override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
            LiteLog.log("airplay", "设备信息 name=${info.name} model=${info.model}")
        }

        override fun onHostUiRequested(session: AirPlaySession) {
            LiteLog.log("airplay", "手机请求回到车机界面")
        }

        override fun onDebugLog(message: String) {
            LiteLog.log("airplay", message)

            if (message.contains("first frame rendered")) {
                markStage(LiteLog.Stage.FirstFrame, "first frame rendered")

                LiteLog.log("anchor", AnchorLog.firstFrame())
            }

            if (message.contains("recovery stalled: keyframe requested")) {
                LiteLog.failure(
                    LiteLog.Stage.FirstFrame,
                    LiteLog.FailureClass.KeyframeStall,
                    message,
                )
            }

            if (message.contains("ncm inbound stalled") || message.contains("wired NCM bridge error")) {
                Thread { WiredUsbForensics.snapshot(reason = message.take(120)) }.start()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun sendTouch(contacts: List<AirPlayContact>, sticky: Boolean): Boolean =
        controller?.sendTouch(contacts, sticky) == true

    fun isWirelessSessionAlive(): Boolean = controller?.isWirelessSessionAlive() == true

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        current = this

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        LiteState.running = true
        LiteState.phase = LiteState.Phase.CONNECTING
        LiteState.statusText = "正在初始化…"

        LiteState.statusCode = LiteState.UiStateCode.S02
        LiteState.coarse = LiteState.UiStateCode.S02.coarse
        LiteLog.log("service", "前台会话服务已启动")

        LiteLog.log("service", "构建标识 version=${buildVersion()} apk=${apkStamp()}")

        intent?.getStringExtra(EXTRA_CHANNEL)?.let { requestedChannel = it }
        registerBtProbe()

        val forceProbe = intent?.getBooleanExtra(EXTRA_FORCE_USB_PROBE, false) == true
        val slowSuMillis = if (BuildConfig.DEBUG) {
            intent?.getIntExtra(EXTRA_FORCE_SLOW_SU, 0)?.toLong() ?: 0L
        } else {
            0L
        }
        WiredUsbForensics.start(
            onlyUsb = requestedChannel == "usb" || forceProbe,
            slowSuMillis = slowSuMillis,
        )

        ClusterDisplayProbe.probe(this)

        T3NetProbe.schedule(this, "session")

        LiteLog.beginSession()
        startController()
        return START_STICKY
    }

    override fun onDestroy() {

        userStopped = true

        LiteSteeringKeys.detach()

        WiredUsbForensics.stop()
        unregisterBtProbe()

        val teardownCallback = consumeTeardownCallback()
        controller?.let {
            closingController = it
            teardownCallback?.let { callback -> it.onTeardownComplete = callback }
            it.close()
        }
        controller = null
        mediaSink?.close()
        mediaSink = null
        mediaEngine = null
        ecarxBridge?.close()
        ecarxBridge = null
        LiteVideoBridge.bindSink(null)
        LiteState.running = false
        LiteState.phase = LiteState.Phase.IDLE
        LiteState.statusText = "未连接"

        LiteState.statusCode = LiteState.UiStateCode.S01
        LiteState.coarse = LiteState.UiStateCode.S01.coarse
        stopForeground(true)

        LiteLog.endSession()
        LiteLog.log("service", "会话服务已停止")

        LiteLog.flushNow()
        current = null
        super.onDestroy()
    }

    private fun startController() {

        closingController?.let { closing ->
            closingController = null
            closing.awaitClosed(2000)
        }

        controller?.let { old ->
            controller = null
            LiteSteeringKeys.detach()
            old.close()
            old.awaitClosed(2000)
        }
        mediaSink?.close()
        mediaSink = null
        mediaEngine = null
        ecarxBridge?.close()
        ecarxBridge = null
        LiteVideoBridge.bindSink(null)
        val config = LiteConfig.load(this)
        val usb = requestedChannel == "usb"
        val relay = requestedChannel == "relay"

        val p2p = requestedChannel == "p2p"

        if (usb || p2p) {

        } else if (relay && config.relaySsid.isBlank()) {
            fail("当前是中继热点模式，未配置SSID，无法连接", LiteState.UiStateCode.S27)
            return
        } else if (!relay && config.ssid.isBlank()) {
            fail("当前是车机热点模式，未配置SSID，无法连接", LiteState.UiStateCode.S27)
            return
        }
        val ssid = if (usb || p2p) "" else if (relay) config.relaySsid else config.ssid
        val passphrase = if (usb || p2p) "" else if (relay) config.relayPassword else config.password
        val security = if (usb) {
            ManualHotspotSecurity.OPEN
        } else if (relay) {

            if (passphrase.isEmpty()) ManualHotspotSecurity.OPEN else ManualHotspotSecurity.WPA2
        } else {
            mapSecurity(config.security)
        }
        if (!usb && !p2p && security != ManualHotspotSecurity.OPEN && passphrase.length !in 8..63) {
            fail("热点密码需 8-63 位（当前 ${passphrase.length} 位）", LiteState.UiStateCode.S27)
            return
        }
        ensureMfiDirectory()
        val identity = loadOrCreateIdentity()
        val deviceId = deviceIdOf(identity)
        val btMac = localBluetoothAddress() ?: deviceId

        val full = if (config.resolutionMode == "manual") manualMetrics(config) else screenMetrics()

        val fps = AirPlayDisplaySettings.sanitizeFps(config.videoFps)
        val size = scaleDisplay(full, config.videoScalePercent)

        val declared = if (size.second * 8 < size.first * 3) {
            val snapped = size.first * 3 / 8
            LiteLog.log("service", "fe6t1 声明覆盖: ${size.first}x${size.second} -> ${size.first}x${snapped} (官方 8:3)")
            size.first to snapped
        } else size
        LiteLog.log(
            "service",
            "构造 CarPlayController deviceId=$deviceId btMac=$btMac " +
                "screen=${size.first}x${size.second} full=${full.first}x${full.second} " +
                "fps=$fps scale=${config.videoScalePercent}% speakerForCalls=${config.speakerForCalls} " +
                "softDecode=${config.softwareVideoDecoder} " +
                "audioStream(media/nav)=${config.mediaAudioStream}/${config.navAudioStream} " +
                "avPath=${config.avPathMode} variant=${config.btAudioInfoVariant} " +
                "channel=$requestedChannel ssid=$ssid security=$security",
        )

        val bridge = EcarxMediaCenterBridge(this) { LiteLog.log("media", it) }
        ecarxBridge = bridge
        bridge.activate()
        val sink = AndroidMediaSink(
            videoWidth = declared.first,
            videoHeight = declared.second,

            preferSoftwareHevcDecoder = config.softwareVideoDecoder,
            onAudioDiagnostic = { LiteLog.log("media", it) },
            onPhoneChannelActive = ::onPhoneChannelActive,

            navigationDuckPercent = { LiteConfig.load(this).navDuckPercent },

            mediaBufferMillis = config.mediaBufferMillis,

            audioPrebufferEnabled = config.audioPrebuffer,

            videoVsyncPacing = true,

            videoNoCoalesce = config.videoNoCoalesce,
            mediaStreamOverride = config.mediaAudioStream,
            navStreamOverride = config.navAudioStream,

            callsRoutedToMedia = { LiteConfig.load(this).speakerForCalls },

            voiceRoutedToMedia = { LiteConfig.load(this).voiceRoutedToMedia },

            onVideoOutputSizeChanged = { w, h ->
                LiteLog.log("media", "video output size coded=${w}x${h}")
                LiteVideoBridge.notifyVideoSize(w, h)
            },

            microphoneSystemSnapshot = {
                val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                "mode=${am.mode} scoOn=${am.isBluetoothScoOn} a2dpOn=${am.isBluetoothA2dpOn} " +
                    "wiredHeadset=${am.isWiredHeadsetOn} speakerphoneOn=${am.isSpeakerphoneOn}"
            },

            networkDiagnostics = { wifiLinkSnapshot() },

            microphoneMuteRestore = {
                val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                if (am.isMicrophoneMute) {
                    @Suppress("DEPRECATION") am.setMicrophoneMute(false)

                    val after = am.isMicrophoneMute
                    "was-muted→unmute issued, readback=${if (after) "still-muted" else "clean"}"
                } else {
                    "clean"
                }
            },

            rootMicSource = activeRootMicSource(),
            keepAliveUplink = fe6VoiceFallbackActive(),

            microphoneGainDb = { LiteConfig.micGainDbOf(this) },

            onMediaPlaybackStarted = { bridge.onCarPlayMediaStarted() },

            onMediaStall = { this@LiteSessionService.controller?.notifyWirelessMediaStall() },
        )

        val engine = CarPlayMediaEngine(
            sink = sink,
            microphoneEnabled = true,
            aecEnabled = config.aecEnabled,
        )
        mediaSink = sink
        mediaEngine = engine

        sink.setScreenStreamActiveChangedListener { type, active ->
            if (type == 110 && !active) LiteVideoBridge.notifyVideoSize(0, 0)
        }
        LiteVideoBridge.bindSink(sink)
        val newController = try {
            CarPlayController(
                context = this,
                config = CarPlayRuntimeConfig(
                    hostMac = deviceId.split(":").map { it.toInt(16).toByte() }.toByteArray(),
                    identification = Iap2IdentificationConfig(
                        name = "DiPlay Lite",
                        modelIdentifier = "DiPlay",
                        manufacturer = "DiPlay",
                        serialNumber = "DIPLAY-" + deviceId.replace(":", ""),
                        firmwareVersion = "0.1.0",
                        hardwareVersion = "1.0",
                        carPlayUsbInterfaceNumber = 3,

                        locationInformationEnabled = config.locationReportingEnabled,
                    ),
                    label = "DiPlay Lite",
                    hostName = "diplay-" + deviceId.replace(":", "").lowercase(),

                    transport = if (usb) CarPlayTransport.WIRED else CarPlayTransport.WIRELESS,

                    wirelessHotspotMode = when {
                        usb -> WirelessHotspotMode.MANUAL_IPV4
                        relay -> WirelessHotspotMode.RELAY
                        p2p -> WirelessHotspotMode.WIFI_P2P
                        else -> WirelessHotspotMode.MANUAL_IPV4
                    },
                    manualHotspotSsid = if (usb || p2p) null else ssid,
                    manualHotspotPassphrase = when {
                        usb -> null
                        relay -> passphrase.takeIf { it.isNotEmpty() }
                        p2p -> null
                        security == ManualHotspotSecurity.OPEN -> null
                        else -> config.password
                    },
                    manualHotspotSecurity = security,

                    manualHotspotChannel = if (usb || relay) 0 else config.carIpv4Channel,
                    wirelessBluetoothDeviceAddress = config.bluetoothAddress.takeIf { it.isNotBlank() },

                    wirelessBluetoothLastGoodAddress = LiteConfig.bluetoothLastGoodAddress(this)
                        .takeIf { it.isNotBlank() },

                    wiredNcmGuardEnabled = BuildConfig.WIRED_NCM_GUARD_ENABLED,

                    wiredKernelNcmExperiment = config.wiredKernelNcmExperiment,

                    userspaceNetworkEnabled = config.wiredUserspaceNcmExperiment,

                    usbBtDongle = config.usbBtDongle,

                    usbBtDongleName = config.usbBtDongleName,

                    videoVsyncPacing = true,

                    videoNoCoalesce = config.videoNoCoalesce,

                    locationReportingEnabled = config.locationReportingEnabled,
                ),
                airPlayConfig = AirPlayConfig(

                    deviceName = config.carIconName.ifBlank { "DiPlay Lite" },
                    deviceId = deviceId,
                    btMac = btMac,
                    sourceVersion = "950.7.1",
                    main = AirPlayDisplayConfig(
                        widthPixels = declared.first,
                        heightPixels = declared.second,
                        fps = fps,
                    ),

                    rightHandDrive = config.statusBarEdge == "right",
                    dockEdge = when (config.statusBarEdge) {
                        "right" -> 2
                        "bottom" -> 1
                        else -> null
                    },
                    manufacturer = "DiPlay",
                    model = "DiPlay",

                    oemLabel = config.carIconName.ifBlank { "DiPlay Lite" },

                    microphone = true,

                    opusEncoderAvailable = false,

                    disableAudioOutput = false,

                    btAudioInfoVariant = config.btAudioInfoVariant,

                    icons = listOfNotNull(CarIconStore.loadIcon(this@LiteSessionService)),
                ),
                identity = identity,
                pairings = createPairingStore(),
                listener = sessionListener,
                media = engine,

                locationProvider = if (config.locationReportingEnabled) {
                    AndroidCarPlayLocationProvider(this)
                } else {
                    null
                },
                reportStatus = ::onStatus,

                loadPairRecord = { loadLockdownPairRecord() },
                savePairRecord = { saveLockdownPairRecord(it) },
                clearPairRecord = { clearLockdownPairRecord() },

                rememberWirelessBluetoothAddress = { LiteConfig.saveBluetoothLastGoodAddress(this, it) },
            )
        } catch (error: IllegalArgumentException) {
            fail("配置不合法：${error.message}", LiteState.UiStateCode.S27)
            return
        } catch (error: Exception) {
            fail("初始化失败：${error.message}", LiteState.UiStateCode.S27)
            return
        }
        controller = newController
        newController.start()

        LiteSteeringKeys.attach(this, newController)
    }

    private fun onStatus(status: CarPlayStatus) {
        LiteLog.log("carplay", "状态：$status")

        if (status !is CarPlayStatus.Failed) {
            val next = stageOfStatus(status)
            if (next == LiteLog.Stage.Permission || next == LiteLog.Stage.Credential) {

                currentStage = next
            } else if (next != null) {
                markStage(next, "status=$status")
            }
        }

        LiteState.reenumerating = status is CarPlayStatus.WaitingForReenumeration
        when (status) {

            is CarPlayStatus.DiscoveringMfi -> connecting("正在加载 MFi 证书", LiteState.UiStateCode.S03)
            is CarPlayStatus.MfiReady -> connecting("MFi 证书就绪", LiteState.UiStateCode.S04)
            is CarPlayStatus.StartingHotspot -> connecting("正在加入车机热点…", LiteState.UiStateCode.S05)
            is CarPlayStatus.HotspotReady -> connecting("网络就绪 ssid=${status.ssid} band=${bandLabelCn(status.band)}", LiteState.UiStateCode.S06)
            is CarPlayStatus.WaitingForPairedIphone -> connecting("等待 iPhone 连接热点", LiteState.UiStateCode.S07)
            is CarPlayStatus.AttachingNetwork -> connecting("正在下发网络配置", LiteState.UiStateCode.S08)
            is CarPlayStatus.ConnectingBluetooth -> connecting("蓝牙 iAP2 握手中", LiteState.UiStateCode.S09)
            is CarPlayStatus.RunningWireless -> connecting("无线链路建立中", LiteState.UiStateCode.S10)
            is CarPlayStatus.WirelessActive -> {
                LiteState.phase = LiteState.Phase.ACTIVE
                LiteState.statusText = "无线 CarPlay 已激活"
                LiteState.statusCode = LiteState.UiStateCode.S11
                LiteState.coarse = LiteState.UiStateCode.S11.coarse
            }

            is CarPlayStatus.DiscoveringIphone -> connecting("正在查找 USB 连接的 iPhone…", LiteState.UiStateCode.S17)
            is CarPlayStatus.WaitingForIphone -> connecting("请用数据线连接 iPhone 到车机 USB 口", LiteState.UiStateCode.S18)
            is CarPlayStatus.RequestingIphonePermission -> connecting("请在弹窗中允许 USB 访问 iPhone", LiteState.UiStateCode.S19)
            is CarPlayStatus.WaitingForReenumeration -> connecting("iPhone 重新枚举中，请保持连接…", LiteState.UiStateCode.S20)
            is CarPlayStatus.SelectingConfiguration -> connecting("正在配置USB", LiteState.UiStateCode.S21)
            is CarPlayStatus.OpeningDataPaths -> connecting("正在打开 USB 数据通道", LiteState.UiStateCode.S22)
            is CarPlayStatus.Pairing -> connecting("正在配对（首次较慢，请勿拔线）", LiteState.UiStateCode.S23)
            is CarPlayStatus.ConnectingControl -> connecting("正在建立有线控制通道…", LiteState.UiStateCode.S24)
            is CarPlayStatus.RunningControl -> connecting("有线链路建立中", LiteState.UiStateCode.S25)
            is CarPlayStatus.ControlEnded -> {
                LiteState.phase = LiteState.Phase.IDLE
                LiteState.statusText = "控制通道已结束"
                LiteState.statusCode = LiteState.UiStateCode.S12
                LiteState.coarse = LiteState.UiStateCode.S12.coarse

                LiteLog.endSession()
            }

            is CarPlayStatus.RecoveryHint -> {
                val hotspotOff = status.reason == CarPlayStatus.RecoveryReason.HotspotOff
                connecting(
                    status.message,
                    if (hotspotOff) LiteState.UiStateCode.S26 else LiteState.UiStateCode.S28,
                )

                if (hotspotOff) {
                    HotspotRecovery.snapshot(this, "hotspot-wait")
                    HotspotRecovery.requestAsync(this, "hotspot-wait")
                }
            }
            is CarPlayStatus.Failed -> {

                val failureClass = if (status.failureClass != CarPlayFailureClass.Unknown) {
                    toLiteFailureClass(status.failureClass)
                } else {
                    classifyFailure(status.message)
                }
                LiteLog.failure(currentStage, failureClass, status.message)
                LiteState.failureClass = failureClass
                fail(localizeFailure(status.message), LiteState.UiStateCode.S27)
            }
        }
    }

    private fun markStage(next: LiteLog.Stage, detail: String) {
        if (next == currentStage) return
        currentStage = next
        LiteLog.stage(next, detail)
    }

    private fun stageOfStatus(status: CarPlayStatus): LiteLog.Stage? = when (status) {
        is CarPlayStatus.DiscoveringIphone,
        is CarPlayStatus.WaitingForIphone -> LiteLog.Stage.UsbEnum
        is CarPlayStatus.RequestingIphonePermission -> LiteLog.Stage.Permission
        is CarPlayStatus.WaitingForReenumeration,
        is CarPlayStatus.SelectingConfiguration,
        is CarPlayStatus.OpeningDataPaths -> LiteLog.Stage.ConfigSwitch
        is CarPlayStatus.Pairing,
        is CarPlayStatus.ConnectingControl,
        is CarPlayStatus.ConnectingBluetooth -> LiteLog.Stage.Iap2Handshake

        is CarPlayStatus.AttachingNetwork -> LiteLog.Stage.Credential
        is CarPlayStatus.RunningWireless -> null
        is CarPlayStatus.RunningControl,
        is CarPlayStatus.WirelessActive -> LiteLog.Stage.Tunnel
        else -> null
    }

    private fun toLiteFailureClass(failureClass: CarPlayFailureClass): LiteLog.FailureClass =
        when (failureClass) {
            CarPlayFailureClass.BtNoResponse -> LiteLog.FailureClass.BtNoResponse
            CarPlayFailureClass.ClaimBusy -> LiteLog.FailureClass.ClaimBusy
            CarPlayFailureClass.CredTimeout -> LiteLog.FailureClass.CredTimeout
            CarPlayFailureClass.TunnelTimeout -> LiteLog.FailureClass.TunnelTimeout
            CarPlayFailureClass.KeyframeStall -> LiteLog.FailureClass.KeyframeStall
            CarPlayFailureClass.Iap2Timeout -> LiteLog.FailureClass.Iap2Timeout
            CarPlayFailureClass.Unknown -> LiteLog.FailureClass.Unknown
        }

    private fun classifyFailure(message: String): LiteLog.FailureClass {
        val m = message.lowercase()
        return when {
            "keyframe" in m || "key frame" in m || "render stall" in m ->
                LiteLog.FailureClass.KeyframeStall
            "tunnel" in m || "handoff timed out" in m -> LiteLog.FailureClass.TunnelTimeout
            "credential" in m || "first tcp" in m || "0 tcp" in m ||
                "join-stagnation" in m ||
                "pair failed" in m || "pairing failed" in m || "auth failed" in m ->
                LiteLog.FailureClass.CredTimeout
            "could not claim usbmux" in m || "claim failed" in m || "ebusy" in m ->
                LiteLog.FailureClass.ClaimBusy
            "bluetooth" in m || "rfcomm" in m || "bt socket" in m ||
                "page timed out" in m || "page failed" in m || "no page response" in m ->
                LiteLog.FailureClass.BtNoResponse
            "iap2" in m -> LiteLog.FailureClass.Iap2Timeout
            else -> LiteLog.FailureClass.Unknown
        }
    }

    private fun connecting(text: String, code: LiteState.UiStateCode) {
        LiteState.phase = LiteState.Phase.CONNECTING

        LiteState.failureClass = LiteLog.FailureClass.Unknown

        LiteState.statusCode = code
        LiteState.coarse = code.coarse

        LiteState.statusText = if (requestedChannel == "usb") text else text + wirelessRetrySuffix()
    }

    private fun wirelessRetrySuffix(): String {
        val attempt = controller?.wirelessAutoRetryAttempt() ?: 0
        return when {
            attempt <= 0 -> ""
            attempt <= 5 -> "（自动重试 $attempt/5）"
            else -> "（自动重试中，低频续试）"
        }
    }

    private fun bandLabelCn(band: String): String = when (band) {
        "relay" -> "中继网络"
        else -> band
    }

    private fun localizeFailure(message: String): String {
        val m = message.lowercase()
        return when {
            "relay_unreachable" in m -> {
                val gateway = Regex("gateway (\\S+)").find(message)?.groupValues?.get(1) ?: "网关"

                "中继网络不通：网关 $gateway 对 ping 与 TCP 均无应答（已排除「只是禁ping」）。通常是路由器开了AP隔离（设备间禁止互访），或iPhone没连同一个随身WiFi；请关闭AP隔离或换一个热点后重试"
            }

            "could not join relay network" in m ->
                "加入中继网络超时：请核对随身WiFi名称/密码；若确认无误，多半是热点开了WPA3（老车机不支持，请改WPA2/AES）或DHCP较慢，可再试一次"
            "relay ssid is not configured" in m -> "当前是中继热点模式，未配置SSID，无法连接"

            "adding relay network" in m -> {

                val relaySsid = Regex("relay network '([^']+)'").find(message)?.groupValues?.get(1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val hint = if (relaySsid != null) "「$relaySsid」" else "该热点"
                    "添加中继网络失败：Android 11+ 已禁止第三方App自动连Wi-Fi，密码本身没问题。请先在系统Wi-Fi设置里连上$hint，再回到本App点连接"
                } else {
                    "添加中继网络失败：请核对随身WiFi密码"
                }
            }
            "enabling relay network" in m -> "启用中继网络失败，请重试"
            "wi-fi is off" in m -> "车机Wi-Fi未开启：中继模式需先打开Wi-Fi"
            "car hotspot is off" in m -> "车机热点未开启：请到车机设置打开热点后重试"

            "bluetooth adapter half-dead" in m ->
                "本机蓝牙未真正初始化（系统蓝牙栈异常，蓝牙地址为空/全零）：请检查车机系统蓝牙设置，或重启车机后重试"
            "bluetooth adapter not on" in m ->
                "车机蓝牙未开启：请先打开蓝牙后重试"
            "rfcomm connect failed" in m -> {
                val fast = Regex("fastFail=(\\d+)").find(message)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val slow = Regex("timeout=(\\d+)").find(message)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                when {

                    fast > 0 && slow > 0 ->
                        "蓝牙连接先超时后快速失败：请关闭再打开 iPhone 蓝牙（或重新配对该 iPhone）后重试"
                    fast > 0 ->
                        "蓝牙连接被本机拒绝：请关闭再打开 iPhone 蓝牙（或重新配对该 iPhone）后重试"
                    slow > 0 ->
                        "iPhone无应答：请关闭再打开 iPhone 蓝牙（或重新配对该 iPhone）后重试"
                    else ->
                        "蓝牙连接失败：请关闭再打开 iPhone 蓝牙（或重新配对该 iPhone）后重试"
                }
            }

            "wi-fi p2p is unsupported" in m ->
                "该机型不支持 Wi-Fi Direct（P2P）：请在「自动连接方式」改用「车机热点」或「中继热点」"
            "p2p_unsupported" in m ->
                "该机型不支持 Wi-Fi Direct（P2P）：请在「自动连接方式」改用「车机热点」或「中继热点」"
            "manual hotspot ssid is not configured" in m -> "当前是车机热点模式，未配置SSID，无法连接"
            "could not establish" in m && "hotspot" in m ->
                "建立网络失败：${message.substringAfterLast(": ", message)}"
            "bluetooth adapter is unavailable" in m -> "蓝牙适配器不可用"
            "bluetooth is not enabled" in m -> "蓝牙未开启，请打开车机蓝牙"
            "no longer paired" in m -> "所选iPhone已取消配对，请重新在配置页选择"
            "no unambiguous bonded iphone" in m || "pair one iphone" in m ->
                "未找到已配对的iPhone：请先与iPhone配对"
            "multiple connected iphones" in m -> "发现多台已连接的iPhone：请只保留一台连接"
            "multiple bonded iphones" in m -> "多台已配对iPhone均未连接：请先连上其中一台"
            "handoff timed out" in m -> "连接建立超时（画面握手未完成），请重试"

            "first tcp timeout (relay)" in m ->
                "iPhone已收到Wi-Fi凭证但未连入。中继模式请检查：① 路由器是否开启「无线隔离/访客隔离」（最常见原因，需关闭）；② iPhone与本机连的是同一个WiFi（名字完全一致）；③ 在iPhone的WiFi设置中忽略本网络后重连，再点重试"
            "first tcp timeout" in m ->
                "iPhone迟迟未连入车机网络：请确认iPhone已加入热点/随身WiFi且蓝牙已开启；系统会自动重试（旧记录约40秒后过期）"
            "control channel closed before tunnel" in m -> "iPhone提前断开控制通道，请重试或关开iPhone蓝牙"

            "usb host is unavailable" in m -> "此设备不支持 USB 主机模式，无法使用有线连接"
            "iphone usb permission was denied" in m -> "iPhone USB 权限被拒绝，请重新连接并允许"
            "iphone usb permission was not granted" in m -> "未授予 iPhone USB 权限，请点重连后再允许"
            "did not expose a complete carplay usb configuration" in m ->
                "iPhone 未暴露 CarPlay USB 配置：请拔插数据线（换原装线）后重试"

            "no carplay usb configuration" in m ->
                "iPhone 未切换到 CarPlay USB 模式：请解锁 iPhone、点「信任」，拔插数据线重试"
            "could not switch iphone usb configuration" in m ->
                "无法切换 iPhone USB 配置：请拔插数据线或重启 iPhone 后重试"
            "could not claim usbmux" in m ->
                "USB 控制通道被占用：请拔插数据线后重试，若反复出现请重启车机"

            "could not claim the ncm" in m ->
                "车机系统占用了iPhone的网络接口，有线模式在此车机不可用：请改用无线中继连接"

            "permission has not been granted" in m || "permission was not granted" in m ->
                "iPhone USB 授权未生效：请弹出「USB 连接方式/相册」选择时勿选传输照片，回本应用点允许后重试"
            "could not open the iphone" in m ->
                "无法打开 iPhone USB 连接：若弹出图库或 USB 连接方式选择请关闭，勿选传输照片，拔插数据线重试"

            "did not re-enumerate" in m ->
                "iPhone 未重新枚举：请拔插数据线（或换线/换USB口）、点亮iPhone屏幕点「信任」后重试"
            "does not expose an ncm function" in m ->
                "iPhone 网络共享未就绪：请在 iPhone 上锁屏再解锁，或重插数据线后重试"
            "could not attach the ncm" in m -> "USB 网络通道建立失败，请拔插数据线重试"
            "timed out during wired iap2" in m -> "有线控制握手超时，请拔插数据线重试"
            "usbmux operation failed" in m -> "iPhone USB 通信异常，请拔插数据线重试"
            else -> "连接失败：$message"
        }
    }

    private fun fail(text: String, code: LiteState.UiStateCode) {
        LiteState.phase = LiteState.Phase.FAILED
        LiteState.statusCode = code
        LiteState.coarse = code.coarse
        LiteState.statusText = text
        LiteLog.log("service", "失败：$text")

        LiteLog.endSession()
    }

    private fun ensureMfiDirectory(): File {
        val directory = File(filesDir, LocalMfiAuthenticationClient.DIRECTORY)
        if (!directory.exists()) directory.mkdirs()
        for (name in MFI_FILES) {
            val target = File(directory, name)
            if (target.exists()) continue
            assets.open("${LocalMfiAuthenticationClient.DIRECTORY}/$name").use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output) }
            }
            LiteLog.log("service", "已释放 MFi 证书 $name（${target.length()} 字节）")
        }
        return directory
    }

    private fun loadOrCreateIdentity(): AirPlayIdentity {
        val prefs = getSharedPreferences(IDENTITY_PREFS, MODE_PRIVATE)
        val privateKey = prefs.getString(KEY_PRIVATE_KEY, null)
        val publicKey = prefs.getString(KEY_PUBLIC_KEY, null)
        val pairingId = prefs.getString(KEY_PAIRING_ID, null)
        if (privateKey != null && publicKey != null && pairingId != null) {
            return AirPlayIdentity(
                privateKey = Base64.decode(privateKey, Base64.NO_WRAP),
                publicKey = Base64.decode(publicKey, Base64.NO_WRAP),
                pairingId = pairingId,
            )
        }
        val identity = AirPlayIdentity.generate()
        prefs.edit()
            .putString(KEY_PRIVATE_KEY, Base64.encodeToString(identity.privateKey, Base64.NO_WRAP))
            .putString(KEY_PUBLIC_KEY, Base64.encodeToString(identity.publicKey, Base64.NO_WRAP))
            .putString(KEY_PAIRING_ID, identity.pairingId)
            .apply()
        LiteLog.log("service", "已生成 AirPlay 身份 pairingId=${identity.pairingId}")
        return identity
    }

    private fun deviceIdOf(identity: AirPlayIdentity): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(identity.publicKey).copyOf(6)
        bytes[0] = ((bytes[0].toInt() and 0xfc) or 0x02).toByte()
        return bytes.joinToString(":") { "%02X".format(it.toInt() and 0xff) }
    }

    private fun localBluetoothAddress(): String? = try {
        BluetoothAdapter.getDefaultAdapter()?.address
            ?.takeIf { it.isNotBlank() && !it.startsWith("02:00:00:00:00:00") }
    } catch (_: Exception) {
        null
    }

    private fun createPairingStore(): PairingStore {
        val prefs = getSharedPreferences(PAIRING_PREFS, MODE_PRIVATE)
        val store = PairingStore { identifier, publicKey ->
            prefs.edit()
                .putString(identifier, Base64.encodeToString(publicKey, Base64.NO_WRAP))
                .apply()
        }
        for ((identifier, value) in prefs.all) {
            val encoded = value as? String ?: continue
            try {
                store.save(identifier, Base64.decode(encoded, Base64.NO_WRAP))
            } catch (_: IllegalArgumentException) {

            }
        }
        return store
    }

    private fun loadLockdownPairRecord(): LockdownPairRecord? {
        val prefs = getSharedPreferences(WIRED_PAIRING_PREFS, MODE_PRIVATE)
        val hostId = prefs.getString("host_id", null) ?: return null
        val systemBuid = prefs.getString("system_buid", null) ?: return null
        val wifiMac = prefs.getString("wifi_mac", null) ?: return null
        fun pem(key: String): ByteArray? = prefs.getString(key, null)?.let {
            try {
                Base64.decode(it, Base64.NO_WRAP)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val devicePublicKey = pem("device_public") ?: return null
        val deviceCertificate = pem("device_cert") ?: return null
        val hostPrivateKey = pem("host_private") ?: return null
        val hostCertificate = pem("host_cert") ?: return null
        val rootPrivateKey = pem("root_private") ?: return null
        val rootCertificate = pem("root_cert") ?: return null
        return try {
            LockdownPairRecord.restore(
                hostId = hostId,
                systemBuid = systemBuid,
                wifiMacAddress = wifiMac,
                devicePublicKeyPem = devicePublicKey,
                deviceCertificatePem = deviceCertificate,
                hostPrivateKeyPem = hostPrivateKey,
                hostCertificatePem = hostCertificate,
                rootPrivateKeyPem = rootPrivateKey,
                rootCertificatePem = rootCertificate,
            )
        } catch (error: IllegalArgumentException) {
            LiteLog.log("service", "有线配对记录损坏，忽略并重新配对：${error.message}")
            null
        }
    }

    private fun saveLockdownPairRecord(record: LockdownPairRecord) {
        getSharedPreferences(WIRED_PAIRING_PREFS, MODE_PRIVATE).edit()
            .putString("host_id", record.hostId)
            .putString("system_buid", record.systemBuid)
            .putString("wifi_mac", record.wifiMacAddress)
            .putString("device_public", Base64.encodeToString(record.devicePublicKeyPem, Base64.NO_WRAP))
            .putString("device_cert", Base64.encodeToString(record.deviceCertificatePem, Base64.NO_WRAP))
            .putString("host_private", Base64.encodeToString(record.hostPrivateKeyPem, Base64.NO_WRAP))
            .putString("host_cert", Base64.encodeToString(record.hostCertificatePem, Base64.NO_WRAP))
            .putString("root_private", Base64.encodeToString(record.rootPrivateKeyPem, Base64.NO_WRAP))
            .putString("root_cert", Base64.encodeToString(record.rootCertificatePem, Base64.NO_WRAP))
            .apply()
        LiteLog.log("service", "已保存有线 Lockdown 配对记录 hostId=${record.hostId}")
    }

    private fun clearLockdownPairRecord() {
        getSharedPreferences(WIRED_PAIRING_PREFS, MODE_PRIVATE).edit().clear().apply()
        LiteLog.log("service", "已清除有线 Lockdown 配对记录")
    }

    private fun mapSecurity(value: String): ManualHotspotSecurity = when (value) {
        "WPA2-WPA3" -> ManualHotspotSecurity.WPA3_TRANSITION
        "WPA3" -> ManualHotspotSecurity.WPA3
        "OPEN" -> ManualHotspotSecurity.OPEN
        else -> ManualHotspotSecurity.WPA2
    }

    private fun onPhoneChannelActive(active: Boolean) {
        val audio = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        val speakerRouted = LiteConfig.load(this).speakerForCalls
        try {
            if (speakerRouted) {

                LiteLog.log(
                    "media",
                    "通话声音路由 active=$active mediaRoute=true " +
                        "mode=${audio.mode} speakerphone=${audio.isSpeakerphoneOn}",
                )
            } else {
                if (active) {
                    audio.mode = AudioManager.MODE_IN_COMMUNICATION
                    audio.setSpeakerphoneOn(false)
                } else {
                    audio.setSpeakerphoneOn(false)
                    audio.mode = AudioManager.MODE_NORMAL
                }
                LiteLog.log(
                    "media",
                    "通话声音路由 active=$active mediaRoute=false " +
                        "mode=${audio.mode} speakerphone=${audio.isSpeakerphoneOn}",
                )
            }
        } catch (error: Exception) {
            LiteLog.log("media", "通话声音路由设置失败 active=$active speakerRouted=$speakerRouted ${error.message}")
        }
    }

    private fun wifiLinkSnapshot(): String {
        val wifi = getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return "wm=unavailable"
        return try {
            val info = wifi.connectionInfo ?: return "wm=no-info"
            val rssi = info.rssi
            val linkSpeed = info.linkSpeed
            val frequency =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) info.frequency else 0

            val ip = ipv4Text(info.ipAddress)
            val apNote =
                if (info.ipAddress == 0) " note=ap-mode(no-sta-uplink;values-unavailable)" else ""
            "rssi=${if (rssi in -120..0) "${rssi}dBm" else "?"} " +
                "link=${if (linkSpeed > 0) "${linkSpeed}Mbps" else "?"} " +
                "freq=${if (frequency > 0) "${frequency}MHz" else "?"} " +
                "ip=$ip$apNote"
        } catch (error: Throwable) {
            "wm-error=${error.javaClass.simpleName}"
        }
    }

    private fun ipv4Text(value: Int): String =
        "${value and 0xff}.${(value shr 8) and 0xff}." +
            "${(value shr 16) and 0xff}.${(value shr 24) and 0xff}"

    @Suppress("DEPRECATION")
    private fun screenMetrics(): Pair<Int, Int> {
        val manager = getSystemService(WINDOW_SERVICE) as? WindowManager
        val display = manager?.defaultDisplay ?: return DEFAULT_SCREEN
        val width = display.width
        val height = display.height
        if (width <= 0 || height <= 0) return DEFAULT_SCREEN

        val portrait = LiteConfig.load(this).orientationMode == "portrait"
        return if (portrait) {
            if (width > height) height to width else width to height
        } else {
            if (width > height) width to height else height to width
        }
    }

    private fun manualMetrics(config: LiteConfig): Pair<Int, Int> {
        val longSide = maxOf(config.manualWidth, config.manualHeight)
        val shortSide = minOf(config.manualWidth, config.manualHeight)
        return if (config.orientationMode == "portrait") shortSide to longSide else longSide to shortSide
    }

    private fun scaleDisplay(full: Pair<Int, Int>, percent: Int): Pair<Int, Int> {
        val value = percent.coerceIn(LiteConfig.MIN_SCALE_PERCENT, LiteConfig.MAX_SCALE_PERCENT)
        if (value >= LiteConfig.MAX_SCALE_PERCENT) {

            return scaleEven(full.first, 100) to scaleEven(full.second, 100)
        }

        return scaleEven(full.first, value) to align16(scaleEven(full.second, value))
    }

    private fun align16(pixels: Int): Int = ((pixels + 15) / 16) * 16

    private fun scaleEven(pixels: Int, percent: Int): Int {
        val scaled = (pixels.toLong() * percent + 50L) / 100L
        val value = scaled.toInt().coerceAtLeast(2)
        return if (value % 2 == 0) value else value - 1
    }

    private fun buildVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }

    private fun apkStamp(): String {
        val path = applicationInfo?.sourceDir ?: return "unknown"
        val file = File(path)
        if (!file.exists()) return file.name
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(file.lastModified()))
        return "${file.name}@$stamp"
    }

    private fun buildNotification(): Notification {

        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager?.getNotificationChannel(CHANNEL_ID) == null) {
                manager?.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "CarPlay 会话", NotificationManager.IMPORTANCE_LOW),
                )
            }
            return Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("DiPlay Lite")
                .setContentText("CarPlay 会话保持中")
                .setOngoing(true)
                .build()
        }
        return Notification.Builder(this)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("DiPlay Lite")
            .setContentText("无线 CarPlay 会话保持中")
            .setOngoing(true)
            .getNotification()
    }

    companion object {
        private const val NOTIFICATION_ID = 1

        private const val CHANNEL_ID = "session"

        @Volatile
        var current: LiteSessionService? = null

        @Volatile
        private var closingController: CarPlayController? = null

        @Volatile
        private var pendingTeardownCallback: Runnable? = null

        fun armTeardownCallback(callback: Runnable) {
            pendingTeardownCallback = callback
        }

        private fun consumeTeardownCallback(): Runnable? {
            val callback = pendingTeardownCallback
            pendingTeardownCallback = null
            return callback
        }

        private const val IDENTITY_PREFS = "diplay_lite_identity"
        private const val PAIRING_PREFS = "diplay_lite_pairings"
        private const val WIRED_PAIRING_PREFS = "diplay_lite_wired_pairing"
        private const val KEY_PRIVATE_KEY = "private_key"
        private const val KEY_PUBLIC_KEY = "public_key"
        private const val KEY_PAIRING_ID = "pairing_id"
        const val EXTRA_CHANNEL = "channel"

        const val EXTRA_FORCE_USB_PROBE = "forceUsbProbe"

        const val EXTRA_FORCE_SLOW_SU = "forceSlowSu"
        private val MFI_FILES = listOf("identity.pk8", "certificate.p7b")
        private val DEFAULT_SCREEN = 800 to 480
    }
}
