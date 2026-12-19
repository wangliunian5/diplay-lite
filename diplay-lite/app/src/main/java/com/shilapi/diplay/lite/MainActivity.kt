package com.shilapi.diplay.lite

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.VpnService
import android.os.Build
import android.util.Log
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.text.TextUtils
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.shilapi.xcertplay.diag.AnchorLog
import com.shilapi.xcertplay.media.BandwidthMonitor
import com.shilapi.xcertplay.media.CarPlayTouchMapper
import com.shilapi.xcertplay.usbbt.UsbBinderGate
import com.shilapi.xcertplay.usbbt.UsbBtRetryPolicy
import com.shilapi.xcertplay.usbbt.UsbBtStandby
import com.shilapi.xcertplay.network.CarHotspotStatus
import com.shilapi.xcertplay.network.WiredVpnService
import kotlin.math.abs

class MainActivity : Activity() {

    override fun attachBaseContext(newBase: android.content.Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            val config = Configuration(newBase.resources.configuration)
            config.fontScale = 1.2f
            super.attachBaseContext(newBase.createConfigurationContext(config))
        } else {
            super.attachBaseContext(newBase)
        }
    }

    private val handler = Handler()

    private var page = "home"

    private var settingsPage: SettingsPage? = null

    private var settingsCachedRoot: FrameLayout? = null
    private var carIconPage: CarIconPage? = null
    private var hotspotPage: HotspotPage? = null
    private var steeringPage: SteeringPage? = null

    private lateinit var video: SurfaceView

    private var textureVideo: TextureView? = null
    private var textureSurface: Surface? = null

    private var pausedAtElapsedMs = 0L

    private var rootView: FrameLayout? = null

    private var videoStretchMode = false
    private lateinit var panel: View
    private lateinit var ballRoot: View

    private var ballTopMargin: Int? = null
    private var ballRightMargin: Int? = null
    private lateinit var statusDot: View
    private lateinit var statusLine: TextView

    private lateinit var errorCard: View
    private lateinit var errorTextView: TextView
    private lateinit var errorTitleView: TextView

    private lateinit var hotspotJumpButton: Button

    private var hotspotJumpShowsInfo = false

    private var hotspotApRaw: Int? = null
    private var hotspotApProbeAt = 0L

    private var shownCardBranch: String? = null

    private lateinit var errorActionButton: Button

    private lateinit var primaryActionButton: Button
    private lateinit var pickIphoneButton: Button
    private lateinit var disconnectButton: Button

    private lateinit var hintLabel: TextView

    private lateinit var btModeLabel: TextView

    private lateinit var pairGateLabel: TextView

    private var panelVisible = true
    private var lastActive = false

    private var shownActiveChannel: String? = null

    private var shownExtBtState: ExtBtState? = null

    private var shownPhase: LiteState.Phase? = null
    private var shownRunning: Boolean? = null
    private var shownStatus: String? = null

    private var coarseLocked = false

    private var c2SinceElapsed = 0L

    private var shownDisplayText: String? = null

    private var shownStatusCode: LiteState.UiStateCode? = null

    private var autoConnectTried = false

    private var dongleRetryRunning = false
    private var dongleRetryAttempt = 0

    private var userDisconnected = false

    private var usbBtUserStopped = false

    @Volatile
    private var usbBtAutoBroughtUp = false

    private val slowTouchQueueMs = 100L
    private val slowTouchDispatchMs = 50L
    private val slowRenderMs = 120L
    private val slowFrameGapMs = 200L

    @Volatile private var lastUiFrameNs = 0L
    @Volatile private var lastUiHeartbeatNs = 0L
    @Volatile private var lastFrameLogNs = 0L
    @Volatile private var uiProbePaused = true

    private val uiStackSampler = android.os.HandlerThread("xcertplay-ui-stack").apply { start() }
    private val uiStackHandler = android.os.Handler(uiStackSampler.looper)
    @Volatile private var uiStackSampling = false

    private var uiFrameCallback: Choreographer.FrameCallback? = null

    private val uiStackPollMs = 100L

    private val uiHeartbeatMs = 100L

    private val hotspotApProbeMs = 1_000L

    private val hotspotApEnabledState = 13

    private val uiStackDepth = 24

    private var autostartWaitActive = false
    private var autostartDialog: AppDialog? = null
    private var autostartStableSecs = 0
    private var autostartDeadline = 0L

    private val autostartPoll = object : Runnable {
        override fun run() {

            if (!autostartWaitActive || isFinishing) return
            val config = LiteConfig.load(this@MainActivity)

            val btReady = !config.bootAutoBluetooth || runCatching {
                android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
            }.getOrDefault(false)
            val apReady = !config.bootAutoHotspot || runCatching {
                val wifi = getSystemService(WIFI_SERVICE) as? android.net.wifi.WifiManager
                val state = wifi?.let {
                    android.net.wifi.WifiManager::class.java.getMethod("getWifiApState").invoke(it) as Int
                } ?: -1
                state == 13
            }.getOrDefault(false)
            if (btReady && apReady) {
                autostartStableSecs += 1
            } else {
                autostartStableSecs = 0
            }
            autostartDialog?.setMessage(
                "等待勾选的蓝牙或WIFI热点启动…" +
                    (if (autostartStableSecs > 0) "（已就绪，稳定中 $autostartStableSecs/10s）" else ""),
            )
            if (autostartStableSecs >= AUTOSTART_STABLE_SECS) {
                LiteLog.log("ui", "自启等待：勾选项就绪且稳定 ${AUTOSTART_STABLE_SECS}s，发起自动连接")
                finishAutostartWait()
                maybeAutoConnect()
                return
            }
            if (System.currentTimeMillis() >= autostartDeadline) {
                LiteLog.log("ui", "自启等待：超时 ${AUTOSTART_WAIT_TIMEOUT_MILLIS / 1000}s，自动连接已取消")
                autostartWaitActive = false
                autostartDialog?.apply {

                    setMessage(
                        "等待超时：勾选的蓝牙/热点未就绪，自动连接已取消。" +
                            "若每次开机都如此，请在系统「自启动管理」中允许本应用，或手动打开热点/蓝牙后重试。",
                    )
                    setPositiveButton("去打开热点") {
                        SystemSettingsJumps.openHotspotSettings(this@MainActivity)
                    }
                    show()
                }
                autostartDialog = null
                return
            }
            handler.postDelayed(this, 1_000)
        }
    }

    private val refreshTask = object : Runnable {
        override fun run() {
            renderState()
            if (!isFinishing) handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        UsbBtStandby.onPairSuccess = {
            if (LiteConfig.usbBtPowerModeOf(this) == LiteConfig.USB_BT_MODE_DISCOVERABLE) {
                LiteConfig.setUsbBtPowerMode(this, LiteConfig.USB_BT_MODE_CONNECTABLE)
                UsbBtStandby.setDiscoverable(false)
                LiteLog.log("ui", "配对成功，档位已切回仅可连接")
                runOnUiThread { toast("配对成功，已切回仅可连接") }
            }
        }

        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
        )

        hideSystemBars()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyOrientationMode(this, LiteConfig.load(this).orientationMode)
        videoStretchMode = LiteConfig.load(this).resolutionMode == "stretch"
        render()
        installUsbBtPairConfirmHook()

        if (BuildConfig.DEBUG &&
            intent?.getBooleanExtra(LiteSessionService.EXTRA_FORCE_USB_PROBE, false) == true
        ) {
            val slowSu = intent?.getIntExtra(LiteSessionService.EXTRA_FORCE_SLOW_SU, 0) ?: 0
            LiteLog.log("ui", "测试入口：forceUsbProbe=true slowSu=${slowSu}ms（仅 DEBUG 构建）")
            startService(
                Intent(this, LiteSessionService::class.java)
                    .putExtra(LiteSessionService.EXTRA_FORCE_USB_PROBE, true)
                    .putExtra(LiteSessionService.EXTRA_FORCE_SLOW_SU, slowSu),
            )
        }

        if (intent?.getBooleanExtra(EXTRA_AUTOSTART, false) == true) {
            beginAutostartWait()
        }

        if (intent?.getBooleanExtra(EXTRA_AUTOSTART, false) != true) {
            val config = LiteConfig.load(this)
            if (config.bootAutostart &&
                System.currentTimeMillis() - LiteConfig.lastAliveAt(this) > AUTOSTART_HEALTH_GAP_MS &&
                !LiteConfig.autostartHintShown(this)
            ) {
                LiteLog.log("ui", "自启体检提示：疑似 BOOT_COMPLETED 被拦截（一次性）")
                LiteConfig.markAutostartHintShown(this)
            }
        }

        if (intent?.getBooleanExtra(EXTRA_AUTOSTART, false) != true) {
            Thread {
                val cfg = LiteConfig.load(applicationContext)
                val boot = BootReceiver()
                if (cfg.bootAutoHotspot) boot.ensureHotspotOn(applicationContext)
                if (cfg.bootAutoWifi && !cfg.bootAutoHotspot) boot.ensureWifiOn(applicationContext)
                if (cfg.bootAutoBluetooth) boot.ensureBluetoothReady(true)
            }.start()
        }

        LiteVideoBridge.setVideoSizeListener { width, height ->
            runOnUiThread { applyVideoFit(width, height) }
        }
        LiteLog.log("ui", "主界面就绪（原版式视觉：page 路由 + render 整页重建）")
        installUiFrameMonitor()
        startUiStackSampler()

        ClusterDisplayProbe.probe(this)

        ensureCleanVpnState()

        registerUsbDetachReceiver()

        logUsbAttach(intent)

        if (LiteConfig.load(this).usbBtDongle) startDongleSelfCheck()

        requestRequiredRuntimePermissions()
        bootstrapNetworkAdb()
    }

    private fun requestRequiredRuntimePermissions() {
        if (Build.VERSION.SDK_INT < 23) return
        val wanted = mutableListOf(
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
        )

        if (Build.VERSION.SDK_INT >= 31) {
            wanted.add(android.Manifest.permission.BLUETOOTH_CONNECT)
            wanted.add(android.Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            wanted.add(android.Manifest.permission.POST_NOTIFICATIONS)

            wanted.add(android.Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        val missing = wanted.filter {
            checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            LiteLog.log("ui", "运行时权限申请（targetSdk 34）：${missing.joinToString()}")
            requestPermissions(missing.toTypedArray(), 0x151)
        }
    }

    private var usbDetachReceiver: BroadcastReceiver? = null

    private fun registerUsbDetachReceiver() {
        usbDetachReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return

                if (device.vendorId == UsbDongleGuard.VENDOR_ID) {

                    UsbDongleGuard.invalidatePresence()
                    LiteLog.log("usbdongle", "USB 拔出：外置蓝牙 detach ${device.deviceName}，进入掉线重连")
                    autoConnectTried = false

                    if (LiteSessionService.current?.isWirelessSessionAlive() == true) {
                        usbSixFields("usb", "detach", "receiver", "session-alive-skip-retry")
                        LiteLog.log("bt", "B-101 running=${UsbBtStandby.isRunning} | 拔出：会话存活，跳过重连")

                        runCatching { UsbBtStandby.stop() }
                        return
                    }

                    usbSixFields("usb", "detach", "receiver", "reconnect-after-1.0s")
                    Toast.makeText(
                        this@MainActivity,
                        "外置蓝牙已掉线：正在释放旧句柄并自动重连（失败 5 次后停止）",
                        Toast.LENGTH_LONG,
                    ).show()

                    handler.postDelayed({ reconnectDongle() }, 1_000)
                    return
                }
                if (device.vendorId != APPLE_USB_VENDOR_ID) return

                if (LiteState.reenumerating) {
                    LiteLog.log("ui", "USB 拔出：重枚举等待期，忽略（等待新实例出现）")
                    return
                }
                LiteLog.log("ui", "USB 拔出：按用户断开等价清理会话与 VPN")
                autoConnectTried = false
                stopService(Intent(this@MainActivity, LiteSessionService::class.java))
            }
        }

        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(
                usbDetachReceiver,
                IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
                Context.RECEIVER_NOT_EXPORTED,
            )
        } else {
            registerReceiver(usbDetachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED))
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return

        UsbDongleGuard.invalidatePresence()

        logUsbAttach(intent)
        autoConnectTried = false
        usbSixFields("usb", "attach-settle", "receiver", "auto-connect-after-1.5s")

        if (LiteConfig.usbBtDongleOf(this)) {
            if (usbBtUserStopped) {
                LiteLog.log("bt", "B-103 running=${UsbBtStandby.isRunning} | 插回：用户已停止外置蓝牙，不拉起")
            } else {
                syncUsbBtStandby(force = true)
                LiteLog.log("bt", "B-102 running=${UsbBtStandby.isRunning} | 插回：恢复常驻广播")
            }
        }

        handler.postDelayed({ maybeAutoConnect() }, 1_500)
    }

    private fun bootstrapNetworkAdb() {
        Thread {
            try {
                val su = Runtime.getRuntime().exec(arrayOf("su", "-c",
                    "setprop service.adb.tcp.port 5555; stop adbd; start adbd"))
                su.waitFor()
                val check = Runtime.getRuntime().exec(arrayOf("sh", "-c", "getprop service.adb.tcp.port"))
                val value = check.inputStream.bufferedReader().readText().trim()
                LiteLog.log("ui", "adb 自举完成 tcp.port=$value")
            } catch (error: Exception) {
                LiteLog.log("ui", "adb 自举跳过：${error.message}")
            }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        LiteLog.log("ui", "onResume")

        hideSystemBars()

        applyStatusBarEdgeFullScreen()

        applyOrientationMode(this, LiteConfig.load(this).orientationMode)

        videoStretchMode = LiteConfig.load(this).resolutionMode == "stretch"
        handler.post(refreshTask)

        UsbDongleGuard.invalidatePresence()
        syncUsbBtStandby()
        usbSixFields("bt", "resume", if (UsbBtStandby.isRunning) "standby-running" else "standby-stopped", "auto-connect")
        maybeAutoConnect()

        Diagnostics.quickCheckIfDue(this)

        if (LiteState.phase == LiteState.Phase.ACTIVE && page == "home" && panelVisible &&
            ::ballRoot.isInitialized
        ) {
            setPanelVisible(false)
            LiteLog.log("ui", "回前台：激活态自动收回面板（回出画页）")
        }

        lastUiFrameNs = 0L
        lastUiHeartbeatNs = System.nanoTime()
        installUiFrameMonitor()
        handler.removeCallbacks(uiHeartbeat)
        handler.post(uiHeartbeat)
        uiProbePaused = false

        HotspotRecovery.consumeWlanReturn(this)
        HotspotRecovery.requestAsync(this, "resume")

        val pausedForMs = if (pausedAtElapsedMs == 0L) 0L else SystemClock.elapsedRealtime() - pausedAtElapsedMs
        pausedAtElapsedMs = 0L
        logVideoSurface("resume", "pausedMs=$pausedForMs")
        rehangVideoSurfaceIfNeeded(pausedForMs)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        LiteLog.log("ui", "windowFocus hasFocus=$hasFocus")
        logVideoSurface("focus", "hasFocus=$hasFocus")
    }

    override fun onPause() {
        uiProbePaused = true
        removeUiFrameMonitor()
        handler.removeCallbacks(uiHeartbeat)
        super.onPause()
        LiteLog.log("ui", "onPause")
        handler.removeCallbacks(refreshTask)

        pausedAtElapsedMs = SystemClock.elapsedRealtime()
    }

    private fun activeVideoView(): View = textureVideo ?: video

    private fun logVideoSurface(stage: String, extra: String) {
        val texture = textureVideo
        if (texture == null && !::video.isInitialized) {
            LiteLog.log("ui", "surface stage=$stage video=uninitialized $extra")
            return
        }
        val view: View = texture ?: video
        val valid: Boolean
        val frameText: String
        if (texture != null) {
            valid = textureSurface?.isValid == true
            frameText = if (texture.width > 0 && texture.height > 0) {
                "${texture.width}x${texture.height}"
            } else {
                "none"
            }
        } else {
            val holder = video.holder
            valid = holder.surface?.isValid == true

            val frame = holder.surfaceFrame
            frameText = if (frame == null || frame.width() <= 0 || frame.height() <= 0) {
                "none"
            } else {
                "${frame.width()}x${frame.height()}"
            }
        }
        val sample = BandwidthMonitor.snapshots().lastOrNull()
        LiteLog.log(
            "ui",
            "surface stage=$stage valid=$valid frame=$frameText " +
                "view=${view.width}x${view.height} vis=${visibilityLabel(view.visibility)} " +
                "shown=${view.isShown} winVis=${visibilityLabel(view.windowVisibility)} " +
                "focus=${hasWindowFocus()} phase=${LiteState.phase.name} page=$page " +
                "rx=${sample?.rx ?: -1f} vshow=${sample?.shown ?: -1f} $extra",
        )
    }

    private fun visibilityLabel(value: Int): String = when (value) {
        View.VISIBLE -> "visible"
        View.INVISIBLE -> "invisible"
        View.GONE -> "gone"
        else -> "v$value"
    }

    private fun rehangVideoSurfaceIfNeeded(pausedForMs: Long) {

        if (!::video.isInitialized) return
        if (LiteState.phase != LiteState.Phase.ACTIVE) return
        if (page != "home") return
        if (pausedForMs < VIDEO_REHANG_MIN_PAUSE_MS) return
        if (video.holder.surface?.isValid != true) return
        LiteLog.log("ui", "surface rehang: begin pausedMs=$pausedForMs")
        video.visibility = View.INVISIBLE
        video.post {
            if (!::video.isInitialized) return@post
            video.visibility = View.VISIBLE
            LiteLog.log("ui", "surface rehang: done")
            handler.postDelayed({ logVideoSurface("rehang", "pausedMs=$pausedForMs") }, 800L)
        }
    }

    override fun onStop() {
        super.onStop()

        LiteConfig.touchLastAliveAt(this)

        ExternalBtPairingDialog.onHostBackgrounded()
    }

    private fun applyStatusBarEdgeFullScreen() {
        if (LiteConfig.load(this).statusBarEdge == "bottom") hideSystemBars()
    }

    private fun hideSystemBars() {

        window.clearFlags(WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LOW_PROFILE or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        setVendorFullScreen(true)
    }

    private fun setVendorFullScreen(enabled: Boolean) {
        val value = if (enabled) "true" else "false"
        try {
            Class.forName("android.os.SystemProperties")
                .getMethod("set", String::class.java, String::class.java)
                .invoke(null, "sys.force_full_screen", value)
            Log.i("StatusBarProbe", "vc108 sys.force_full_screen=$value set ok")
        } catch (error: Throwable) {
            Log.i("StatusBarProbe", "vc108 sys.force_full_screen set failed: $error")
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.KITKAT) {
            try {
                sendBroadcast(
                    Intent("com.yunos.service.ACTION_SET_SYSTEM_PROPERTY")
                        .putExtra("properties", "sys.force_full_screen")
                        .putExtra("value", value),
                )
            } catch (_: Throwable) {

            }
        }
    }

    override fun onDestroy() {
        uiProbePaused = true
        removeUiFrameMonitor()
        handler.removeCallbacks(uiHeartbeat)
        uiStackHandler.removeCallbacksAndMessages(null)
        uiStackSampler.quit()
        LiteLog.log("ui", "onDestroy（Activity 被销毁，下一次进入会重建 Surface 与解码器）")

        ExternalBtPairingDialog.onHostDestroyed()

        usbDetachReceiver?.let { runCatching { unregisterReceiver(it) } }
        usbDetachReceiver = null
        LiteVideoBridge.setVideoSizeListener(null)

        if (isFinishing) {
            LiteLog.log("usbdongle", "Activity 结束：停止常驻广播并释放 dongle")
            UsbBtStandby.stop()
        } else {
            LiteLog.log("usbdongle", "Activity 重建：保留常驻广播（g=${UsbBtStandby.generationSnapshot}）")
        }
        detachCurrentPage()
        settingsPage = null
        settingsCachedRoot = null

        textureSurface?.let {
            LiteVideoBridge.updateSurface(null)
            it.release()
        }
        textureSurface = null

        setVendorFullScreen(false)
        super.onDestroy()
    }

    private fun applyVideoFit(width: Int, height: Int) {
        val view = activeVideoView()
        val parent = view.parent as? android.view.ViewGroup ?: return

        if (videoStretchMode) {
            if (lpIsFullMatch()) return
            view.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            )
            view.requestLayout()
            return
        }
        if (width <= 0 || height <= 0) {
            if (lpIsFullMatch()) return
            view.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            )
            view.requestLayout()
            return
        }
        val pw = parent.width
        val ph = parent.height
        if (pw <= 0 || ph <= 0) return
        val scale = minOf(pw.toDouble() / width, ph.toDouble() / height)
        val fitW = Math.max(1, Math.round(width * scale).toInt())
        val fitH = Math.max(1, Math.round(height * scale).toInt())
        val lp = view.layoutParams
        if (lp.width == fitW && lp.height == fitH) return
        lp.width = fitW
        lp.height = fitH
        if (parent is FrameLayout) {
            (lp as FrameLayout.LayoutParams).gravity = android.view.Gravity.CENTER
        }
        view.layoutParams = lp
        view.requestLayout()
        LiteLog.log(
            "ui",
            "视频等比适配 coded=${width}x${height} → view=${fitW}x${fitH} panel=${pw}x${ph}",
        )
    }

    private fun lpIsFullMatch(): Boolean {
        val lp = activeVideoView().layoutParams ?: return false
        return lp.width == FrameLayout.LayoutParams.MATCH_PARENT &&
            lp.height == FrameLayout.LayoutParams.MATCH_PARENT
    }

    fun setPage(target: String) {
        if (target == page) return
        detachCurrentPage()
        page = target
        render()
    }

    fun goHome() = setPage("home")

    fun openHotspotPage(mode: String) = setPage("hotspot-$mode")

    private fun detachCurrentPage() {
        when (page) {
            "settings" -> settingsPage?.cleanup()
            "caricon" -> carIconPage?.cleanup()
            "hotspot-car", "hotspot-relay" -> hotspotPage?.cleanup()
            "steering" -> steeringPage?.cleanup()
        }

        carIconPage = null
        hotspotPage = null
        steeringPage = null
    }

    fun launchGalleryPicker() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        try {
            startActivityForResult(Intent.createChooser(intent, "选择图标图片"), REQUEST_GALLERY_PICK)
        } catch (_: Exception) {
            toast("未找到图片选择器")
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (page == "steering") {
            steeringPage?.let { if (it.consumeKeyDown(keyCode, event)) return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event != null &&
            (event.action == KeyEvent.ACTION_UP || (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0))
        ) {
            LiteLog.log(
                "ui",
                "方控监听 code=${event.keyCode} action=${event.action} scan=${event.scanCode} " +
                    "repeat=${event.repeatCount} dev=${event.deviceId} src=${event.source}",
            )

            if (page != "steering") {
                val forward = (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) ||
                    event.action == KeyEvent.ACTION_UP
                if (forward) LiteSteeringKeys.onWindowKeyEvent(event.keyCode, event.action)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {

        if (page == "settings" && settingsPage?.cancelBootConflict() == true) return
        when {

            LiteState.phase == LiteState.Phase.ACTIVE && page == "home" && !panelVisible -> {
                setPanelVisible(true)
                LiteLog.log("ui", "返回键：激活态亮面板（断开入口）")
            }
            page == "caricon" && carIconPage?.onBackKey() == true -> return
            page != "home" && page != "settings" -> setPage("settings")
            page == "settings" -> goHome()
            else -> confirmExit()
        }
    }

    private fun confirmExit() {
        AppDialog.Builder(this)
            .setTitle("退出 DiPlay Lite")
            .setMessage("确认退出软件吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认退出") { _, _ -> finish() }
            .show()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val phase = LiteState.phase

        if (page != "home") {
            if (phase == LiteState.Phase.IDLE) {

                val settings = settingsPage
                val cachedRoot = settingsCachedRoot
                if (page == "settings" && settings != null && cachedRoot != null) {
                    settings.attach(SettingsPage.AttachMode.CONFIG_CHANGE)
                    cachedRoot.requestLayout()
                    LiteLog.log("ui", "旋转：设置页保留输入并重排（不重建）")
                } else {
                    render()
                    LiteLog.log("ui", "旋转：空闲态整页重建（page=$page）")
                }
            } else {
                LiteLog.log("ui", "旋转：子页保持（page=$page phase=$phase）")
            }
            return
        }
        if (phase == LiteState.Phase.ACTIVE || phase == LiteState.Phase.CONNECTING) {
            val root = activeVideoView().parent as? FrameLayout
            if (root != null) {
                root.removeView(panel)
                panel = homePanel()
                root.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

                shownPhase = null
                shownRunning = null
                shownStatus = null
                shownDisplayText = null
                shownExtBtState = null

                if (::ballRoot.isInitialized) {
                    if (ballRoot.parent == null) {
                        val size = dip(46)
                        val lp = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.END)
                        val dmH = resources.displayMetrics.heightPixels
                        lp.topMargin = ballTopMargin ?: (dmH - size - dip(28))
                        lp.rightMargin = ballRightMargin ?: dip(12)
                        ballRoot.layoutParams = lp
                        root.addView(ballRoot, lp)
                        LiteLog.log("ui", "旋转：悬浮球已摘掉，按边距补回")
                    } else {
                        ballRoot.bringToFront()
                    }
                }

                activeVideoView().requestLayout()
                setPanelVisible(panelVisible)
                renderState()
            }
            LiteLog.log("ui", "旋转：会话进行中，仅重建面板（视频 Surface 保持）")
            return
        }
        render()
        LiteLog.log("ui", "旋转：空闲态整页重建（page=$page）")
    }

    private fun dip(value: Int): Int = Ui.dip(this, value)

    private fun isLandscapeUi(): Boolean = LiteConfig.load(this).orientationMode != "portrait"

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(-1, -2)
    }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(-1, -2)
    }

    private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size.toFloat(); setTextColor(color); gravity = Gravity.CENTER_VERTICAL
        typeface = Ui.font(bold)
        setLineSpacing(dip(3).toFloat(), 1f)
    }

    private fun button(title: String, primary: Boolean, height: Int = 46, click: () -> Unit) = Button(this).apply {
        text = title; isAllCaps = false; textSize = 15f
        setTextColor(if (primary) Ui.BG else Ui.TEXT)
        typeface = Ui.FONT_MEDIUM
        val fill = if (primary) Ui.ACCENT else Ui.CARD
        val stroke = if (primary) Ui.ACCENT else Ui.BORDER
        background = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            RippleDrawable(ColorStateList.valueOf(0x336F9FD9), rounded(fill, stroke), null)
        } else {
            rounded(fill, stroke)
        }
        setPadding(dip(12), 0, dip(12), 0); minHeight = dip(height)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) stateListAnimator = null
        setOnClickListener { click() }
    }

    private fun card() = column().apply {
        background = rounded(Ui.CARD, Ui.BORDER)
        setPadding(dip(16), dip(14), dip(16), dip(16))
    }

    private fun rounded(color: Int, stroke: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dip(20).toFloat(); setStroke(dip(1), stroke)
    }

    private fun matchButton(top: Int = 0, height: Int = 50) =
        LinearLayout.LayoutParams(-1, dip(height)).apply { topMargin = dip(top) }

    private fun space(height: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dip(height)) }

    private fun TextView.applyLetterSpacing(spacing: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) letterSpacing = spacing
    }

    private fun ensureRenderRoot(): FrameLayout {
        rootView?.let { return it }
        val root = FrameLayout(this).apply { background = ColorDrawable(Ui.BG) }

        if (LiteConfig.videoTextureViewOf(this)) {
            val texture = TextureView(this)
            texture.isOpaque = true
            texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {

                    surfaceTexture.setDefaultBufferSize(Math.max(1, width), Math.max(1, height))
                    textureSurface?.release()
                    val surface = Surface(surfaceTexture)
                    textureSurface = surface
                    LiteVideoBridge.updateSurface(surface)
                    LiteLog.log("ui", "视频 Surface 就绪 texture=1 ${width}x$height")
                }

                override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                    surfaceTexture.setDefaultBufferSize(Math.max(1, width), Math.max(1, height))
                    logVideoSurface("changed", "texture=1 size=${width}x$height")
                }

                override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {

                    LiteVideoBridge.updateSurface(null)
                    textureSurface?.release()
                    textureSurface = null
                    LiteLog.log("ui", "视频 Surface 销毁 texture=1")
                    return true
                }

                override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
                }
            }
            texture.setOnTouchListener { _, event -> forwardTouch(event) }
            textureVideo = texture
            root.addView(
                texture,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
            )
        } else {
            video = SurfaceView(this)
            video.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    LiteVideoBridge.updateSurface(holder.surface)
                    LiteLog.log("ui", "视频 Surface 就绪")
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {

                    logVideoSurface("changed", "format=$format size=${width}x$height")
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    LiteVideoBridge.updateSurface(null)
                    LiteLog.log("ui", "视频 Surface 销毁")
                }
            })
            video.setOnTouchListener { _, event -> forwardTouch(event) }
            root.addView(
                video,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
            )
        }
        setContentView(root)
        rootView = root
        return root
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val queueMs = SystemClock.uptimeMillis() - ev.eventTime
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && queueMs >= slowTouchQueueMs) {
            LiteLog.log("ui", "触摸排队: ${queueMs}ms page=$page at=(${ev.x.toInt()},${ev.y.toInt()})")
        }
        val startedNs = System.nanoTime()
        val handled = super.dispatchTouchEvent(ev)
        val costMs = (System.nanoTime() - startedNs) / 1_000_000
        if (costMs >= slowTouchDispatchMs) {
            LiteLog.log("ui", "触摸分发: ${costMs}ms action=${ev.actionMasked} page=$page")
        }
        return handled
    }

    private val uiHeartbeat = object : Runnable {
        override fun run() {

            lastUiHeartbeatNs = System.nanoTime()
            handler.postDelayed(this, uiHeartbeatMs)
        }
    }

    private fun installUiFrameMonitor() {
        if (uiFrameCallback != null) return
        val choreographer = runCatching { Choreographer.getInstance() }.getOrNull() ?: return
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {

                lastUiFrameNs = System.nanoTime()

                if (uiFrameCallback === this) {
                    runCatching { choreographer.postFrameCallback(this) }
                }
            }
        }
        uiFrameCallback = callback
        runCatching { choreographer.postFrameCallback(callback) }
    }

    private fun removeUiFrameMonitor() {
        val callback = uiFrameCallback ?: return
        uiFrameCallback = null
        runCatching { Choreographer.getInstance().removeFrameCallback(callback) }
    }

    private fun startUiStackSampler() {
        uiStackHandler.post(object : Runnable {
            override fun run() {
                if (!uiProbePaused) {
                    try {
                        sampleMainThreadIfStuck()
                    } catch (error: Throwable) {

                        LiteLog.log("ui", "主线程阻塞采样失败（${error.javaClass.name}）: ${error.message}")
                    }
                }

                uiStackHandler.postDelayed(this, uiStackPollMs)
            }
        })
    }

    private fun sampleMainThreadIfStuck() {
        val now = System.nanoTime()
        val heartbeatNs = lastUiHeartbeatNs
        if (heartbeatNs == 0L) return
        val heartbeatGapMs = (now - heartbeatNs) / 1_000_000
        if (heartbeatGapMs < slowFrameGapMs) return
        if (uiStackSampling) return
        if (now - lastFrameLogNs < 3_000_000_000L) return
        uiStackSampling = true
        try {
            val frameNs = lastUiFrameNs
            val frameGapMs = if (frameNs == 0L) heartbeatGapMs else (now - frameNs) / 1_000_000

            val raw = android.os.Looper.getMainLooper().thread.stackTrace

            val frames = raw.take(uiStackDepth)
                .map { "${it.className}.${it.methodName}:${it.lineNumber}" }
            val own = frames.filter { it.startsWith("com.shilapi.") }

            if (uiProbePaused) return

            lastFrameLogNs = System.nanoTime()

            LiteLog.log(
                "ui",
                "主线程停顿: heartbeat=${heartbeatGapMs}ms gap=${frameGapMs}ms page=$page",
            )
            LiteLog.log(
                "ui",
                "主线程阻塞采样 gap=${frameGapMs}ms own=${own.size} top=${frames.joinToString(" | ")}",
            )
            if (own.isEmpty()) {

                LiteLog.log(
                    "ui",
                    "主线程阻塞采样：前 ${frames.size} 帧无应用帧（原始栈 ${raw.size} 帧，未覆盖部分需加大 uiStackDepth 再看）",
                )
            }
        } finally {
            uiStackSampling = false
        }
    }

    internal fun render() {
        val startedNs = System.nanoTime()

        val cachedAtEntry = settingsCachedRoot != null
        try {
            renderPanel()
        } finally {
            val costMs = (System.nanoTime() - startedNs) / 1_000_000

            if (costMs >= slowRenderMs) LiteLog.log("ui", "整页重建: ${costMs}ms page=$page")

            LiteLog.log("ui", "render 耗时=${costMs}ms page=$page cached=$cachedAtEntry")
        }
    }

    private fun renderPanel() {
        val root = ensureRenderRoot()

        for (index in root.childCount - 1 downTo 0) {
            if (root.getChildAt(index) !== activeVideoView()) root.removeViewAt(index)
        }

        panel = when (page) {
            "settings" -> {
                val cachedRoot = settingsCachedRoot
                val cachedPage = settingsPage

                val unlockChanged = cachedPage != null &&
                    cachedPage.builtWithFe6Unlock != SettingsPage.fe6MenuUnlocked
                if (cachedRoot != null && cachedPage != null && !unlockChanged) {

                    (cachedRoot.parent as? android.view.ViewGroup)?.removeView(cachedRoot)
                    cachedPage.attach(SettingsPage.AttachMode.REENTER)
                    cachedRoot
                } else {
                    val newPage = SettingsPage(this)
                    settingsPage = newPage
                    newPage.buildRoot().also { settingsCachedRoot = it }
                }
            }
            "caricon" -> {
                val newPage = CarIconPage(this)
                carIconPage = newPage
                newPage.buildRoot()
            }
            "hotspot-car", "hotspot-relay" -> {
                val newPage = HotspotPage(this, page.removePrefix("hotspot-"))
                hotspotPage = newPage
                newPage.buildRoot()
            }
            "steering" -> {

                val newPage = SteeringPage(this)
                steeringPage = newPage
                newPage.buildRoot()
            }
            else -> homePanel()
        }
        root.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val ball = FrameLayout(this).apply {
            background = Ui.pillSolid(this@MainActivity, 0x66FFFFFF).apply { cornerRadius = dip(23).toFloat() }

            runCatching {
                FrameLayout::class.java
                    .getMethod("setClipToOutline", Boolean::class.javaPrimitiveType)
                    .invoke(this, true)
            }
        }
        val ballIcon = ImageView(this).apply {
            setImageDrawable(IconPainter.arrows(this@MainActivity, 20, Ui.TEXT))
        }
        ball.addView(
            ballIcon,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )

        ball.setOnClickListener {
            when (page) {
                "home" -> setPanelVisible(!panelVisible)
                "settings" -> goHome()
                else -> setPage("settings")
            }
        }

        val ballSize = dip(46)
        val ballParams = FrameLayout.LayoutParams(ballSize, ballSize, Gravity.TOP or Gravity.END)
        val dmH = resources.displayMetrics.heightPixels
        ballParams.topMargin = ballTopMargin ?: if (isLandscapeUi()) {
            dmH - ballSize - dip(28)
        } else {
            ((dmH - ballSize) / 2).coerceAtLeast(0)
        }
        ballParams.rightMargin = ballRightMargin ?: dip(12)
        ball.layoutParams = ballParams
        attachBallDrag(ball, ballParams)
        ballRoot = ball
        root.addView(ball, ballParams)

        if (ballTopMargin == null) {
            ball.post {
                val rh = root.height
                if (rh > 0 && rh < dmH) {
                    ballParams.topMargin = if (isLandscapeUi()) {
                        rh - ballSize - dip(28)
                    } else {
                        ((rh - ballSize) / 2).coerceAtLeast(0)
                    }
                    ballTopMargin = ballParams.topMargin
                    ball.layoutParams = ballParams
                }
            }
        }

        val errorCardView = FrameLayout(this).apply {
            background = rounded(Ui.CARD, Ui.BORDER)
            setPadding(dip(18), dip(14), dip(18), dip(16))
        }
        val errorColumn = column()
        errorTitleView = label("连接失败", 14, Ui.WARNING, true)
        errorColumn.addView(errorTitleView)
        errorTextView = label("", 13, Ui.TEXT).apply {
            maxWidth = dip(264)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dip(2).toFloat(), 1f)
        }
        errorColumn.addView(
            errorTextView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dip(6) },
        )

        hotspotJumpButton = button("去打开热点", true, height = 40) {

            if (hotspotJumpShowsInfo) {
                SystemSettingsJumps.showHotspotInfo(this@MainActivity)
            } else {
                SystemSettingsJumps.openHotspotSettings(this@MainActivity)
            }
        }.apply { visibility = View.GONE }
        errorColumn.addView(hotspotJumpButton, matchButton(top = 12, height = 40))

        errorActionButton = button("重试", true, height = 40) {
            errorCard.visibility = View.GONE
            when (LiteState.failureClass) {
                LiteLog.FailureClass.CredTimeout -> SystemSettingsJumps.openHotspotSettings(this@MainActivity)
                LiteLog.FailureClass.BtNoResponse, LiteLog.FailureClass.Iap2Timeout ->
                    if (LiteConfig.usbBtDongleOf(this@MainActivity)) {
                        ExternalBtPairingDialog.show(this@MainActivity)
                    } else {
                        retryFromFailedCard()
                    }
                else -> retryFromFailedCard()
            }
        }.apply { visibility = View.GONE }
        errorColumn.addView(errorActionButton, matchButton(top = 8, height = 40))
        errorColumn.addView(
            button("结束", false, height = 40) {
                errorCardView.visibility = View.GONE
                disconnect()
            },
            matchButton(top = 8, height = 40),
        )
        errorCardView.addView(errorColumn, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        errorCard = errorCardView
        errorCardView.setOnClickListener { errorCardView.visibility = View.GONE }
        errorCardView.visibility = View.GONE

        if (page == "home") {
            root.addView(
                errorCardView,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                    leftMargin = dip(24); rightMargin = dip(24)
                },
            )
        }
        setPanelVisible(panelVisible)

        logOrientation(this, page)

        shownPhase = null
        shownRunning = null
        shownStatus = null
        shownDisplayText = null
        shownActiveChannel = null
        shownExtBtState = null
        renderState()
    }

    private fun homePanel(): View {

        val wide = isLandscapeUi()
        val config = LiteConfig.load(this)
        shownActiveChannel = config.activeChannel

        val content = column().apply { setPadding(dip(16), dip(10), dip(16), dip(20)) }
        content.addView(buildHeader())
        content.addView(space(12))

        val statusCard = buildStatusCard(config)

        if (wide) {

            val right = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
            right.addView(
                button("USB 直连", false) { connect("usb") },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dip(52)),
            )
            right.addView(
                label("将 iPhone 插入车机 USB 数据接口，\n当 iPhone 提示时允许 CarPlay。", 12, Ui.MUTED).apply {
                    gravity = Gravity.CENTER
                    setPadding(dip(8), dip(10), dip(8), dip(12))
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )

            right.addView(
                quickSettingsRow(),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dip(12) },
            )
            right.addView(
                button("设置", false) { setPage("settings") },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dip(52)).apply { topMargin = dip(12) },
            )

            val topRow = row().apply { gravity = Gravity.TOP }
            topRow.addView(
                statusCard,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.6f),
            )
            topRow.addView(space(16), LinearLayout.LayoutParams(dip(16), 1))

            topRow.addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            content.addView(topRow)
        } else {
            content.addView(statusCard)

            content.addView(
                button("USB 直连", false) { connect("usb") },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dip(50)).apply { topMargin = dip(12) },
            )
            content.addView(
                label("将 iPhone 插入车机 USB 数据接口，当 iPhone 提示时允许 CarPlay。", 12, Ui.MUTED).apply {
                    setPadding(dip(4), dip(8), dip(4), 0)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )

            content.addView(
                quickSettingsRow(),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dip(12) },
            )
            content.addView(
                button("设置", false) { setPage("settings") },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dip(50)).apply { topMargin = dip(8) },
            )
        }
        return ScrollView(this).apply {

            setBackgroundColor(Ui.BG)
            isFillViewport = true
            addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun buildHeader(): View {
        val left = column()
        left.addView(label("DiPlay Lite", 18, Ui.TEXT, true))
        left.addView(
            label("LITE · ${readVersionName()}", 10, Ui.MUTED).apply { setPadding(0, dip(2), 0, 0); applyLetterSpacing(0.08f) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        return left
    }

    private fun buildStatusCard(config: LiteConfig): View {
        val card = card()
        val eyebrowRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        eyebrowRow.addView(
            label("CARPLAY 状态", 12, Ui.ACCENT, true).apply { applyLetterSpacing(0.12f) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        statusDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.GRAY)
            }
        }
        eyebrowRow.addView(statusDot, LinearLayout.LayoutParams(dip(10), dip(10)))
        card.addView(eyebrowRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        statusLine = label(LiteState.statusText, 20, Ui.TEXT, true).apply {
            setPadding(0, dip(10), 0, dip(12))
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(statusLine, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        primaryActionButton = button("立即连接", primary = true, height = 50) {
            if (externalBtGateBlocked()) {
                showExternalBtPairGateDialog()
            } else {
                connect(LiteConfig.load(this@MainActivity).activeChannel)
            }
        }
        card.addView(primaryActionButton, matchButton())

        pairGateLabel = label("", 12, Ui.WARNING).apply {
            setPadding(0, dip(8), 0, 0)
            visibility = View.GONE
        }
        card.addView(
            pairGateLabel,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        pickIphoneButton = button("选择 iPhone", primary = false, height = 46) {

            if (LiteConfig.usbBtDongleOf(this@MainActivity)) {
                ExternalBtPairingDialog.show(this@MainActivity)
            } else {
                SystemSettingsJumps.showIphonePickerDialog(this@MainActivity) { address, name ->
                    LiteConfig.saveBluetoothPick(this@MainActivity, address, name)
                    toast(
                        if (address.isBlank()) "已清除选择：连接时自动匹配已配对 iPhone"
                        else "已选择 $name $address",
                    )
                    LiteLog.log("ui", "主页选择 iPhone：address=$address name=$name")
                }
            }
        }
        card.addView(pickIphoneButton, matchButton(top = 8, height = 46))

        disconnectButton = button("断开连接", primary = false, height = 46) { disconnect() }
        disconnectButton.visibility = View.GONE
        card.addView(disconnectButton, matchButton(top = 8, height = 46))

        hintLabel = label(defaultChannelHint(config.activeChannel), 12, Ui.MUTED).apply { setPadding(0, dip(12), 0, 0) }
        card.addView(
            hintLabel,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        btModeLabel = label(btModeText(config), 12, Ui.MUTED).apply { setPadding(0, dip(2), 0, 0) }
        card.addView(
            btModeLabel,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        return card
    }

    private fun defaultChannelHint(channel: String): String = when (channel) {
        "relay" -> "默认通道：中继热点。车机与手机同连随身WIFI后自动建立 CarPlay。"

        "p2p" -> "默认通道：Wi-Fi Direct。车机自建点对点组，iPhone 加入后自动建立 CarPlay。"
        "usb" -> "默认通道：USB 连接。数据线直连，当 iPhone 提示时允许 CarPlay。"
        else -> "默认通道：车机热点。手机连上车机热点后自动建立 CarPlay。"
    }

    private fun btModeText(config: LiteConfig): String = if (config.usbBtDongle) {
        "当前蓝牙：外置蓝牙　蓝牙名称：${config.usbBtDongleName}"
    } else {
        "当前蓝牙：车机蓝牙"
    }

    private enum class ExtBtState { NONE, DONGLE_ABSENT, NOT_READY, UNPAIRED, USER_STOPPED, READY }

    private fun extBtState(): ExtBtState {

        if (!LiteConfig.usbBtDongleOf(this)) return ExtBtState.NONE
        if (!UsbDongleGuard.isPresent(this)) return ExtBtState.DONGLE_ABSENT

        if (usbBtUserStopped) return ExtBtState.USER_STOPPED
        if (UsbBtStandby.failStreak > 0) return ExtBtState.NOT_READY
        if (!UsbBtStandby.isUsable) return ExtBtState.UNPAIRED
        return ExtBtState.READY
    }

    private fun externalBtGateBlocked(): Boolean {
        if (LiteConfig.activeChannelOf(this) == "usb") return false
        val state = extBtState()
        return state != ExtBtState.NONE && state != ExtBtState.READY
    }

    private fun retryFromFailedCard() {
        if (externalBtGateBlocked()) {
            showExternalBtPairGateDialog()
            return
        }
        connect(LiteConfig.load(this).activeChannel)
    }

    private fun showExternalBtPairGateDialog() {
        when (extBtState()) {
            ExtBtState.DONGLE_ABSENT -> AppDialog.Builder(this)
                .setTitle("未检测到外置蓝牙")
                .setMessage("请把 USB 蓝牙 dongle 插到车机 USB 口。插入后会自动重连，无需手动操作。")
                .setPositiveButton("知道了", null)
                .show()

            ExtBtState.NOT_READY -> AppDialog.Builder(this)
                .setTitle("外置蓝牙连接失败")
                .setMessage("${UsbBtStandby.describe()}。可尝试拔插 dongle，或重启车机后再连。")
                .setNegativeButton("取消", null)
                .setPositiveButton("重试") { _, _ -> reconnectDongle() }
                .show()

            ExtBtState.USER_STOPPED -> AppDialog.Builder(this)
                .setTitle("外置蓝牙已停止")
                .setMessage("你手动停止了外置蓝牙。车机热点连接不受影响，只是外置蓝牙的配对与常驻广播暂停了。点「去开启」会重新启动广播并打开配对窗口。")
                .setNegativeButton("取消", null)
                .setPositiveButton("去开启") { _, _ ->

                    LiteConfig.setUsbBtPowerMode(this, LiteConfig.USB_BT_MODE_DISCOVERABLE)
                    ExternalBtPairingDialog.show(this)
                }
                .show()

            else -> AppDialog.Builder(this)
                .setTitle("先完成配对")

                .setMessage("外置蓝牙还没和 iPhone 配对。同一时间只服务一台设备，配对新手机会顶替旧设备。点「去配对」打开配对窗口，完成后再回来连接。")
                .setNegativeButton("取消", null)
                .setPositiveButton("去配对") { _, _ -> ExternalBtPairingDialog.show(this) }
                .show()
        }
    }

    private fun quickSettingsRow(): View {
        val rowView = row()
        val entries = listOf(
            "WiFi" to { SystemSettingsJumps.openWifiSettings(this) },
            "蓝牙" to { SystemSettingsJumps.openBluetoothSettings(this) },
            "热点" to { SystemSettingsJumps.openHotspotSettings(this) },

        )
        entries.forEachIndexed { index, (title, onClick) ->
            val entry = button(title, primary = false, height = 48, click = onClick)
            entry.layoutParams = LinearLayout.LayoutParams(0, dip(48), 1f).apply {
                if (index > 0) leftMargin = dip(8)
            }
            rowView.addView(entry)
        }
        return rowView
    }

    private fun startDongleSelfCheck() {
        LiteLog.log("usbdongle", "启动自检：已挂载（usbBtDongle=true）")
        Thread {
            val report = UsbDongleGuard.check(this, "启动自检", expectStandby = true)
            usbSixFields("usb", "self-check", "gate", report.status.toString())

            if (report.alert) {
                val dstate = if (UsbBinderGate.suspect) "；D 态疑似（${UsbBinderGate.reason}），请重启车机" else ""
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "外置蓝牙自检异常：${report.status}$dstate（详见日志 usbdongle）",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }.start()
    }

    private fun reconnectDongle() {
        if (UsbBinderGate.suspect) {

            LiteLog.log("usbdongle", "重连被 D 态门禁拒绝：${UsbBinderGate.describe()}")
            usbSixFields("usb", "reconnect-blocked", "gate", "reboot-required")
            Toast.makeText(this, "D 态疑似（${UsbBinderGate.reason}），已禁止重开，请重启车机", Toast.LENGTH_LONG).show()
            return
        }
        if (dongleRetryRunning) {
            Toast.makeText(this, "重连已在进行中…", Toast.LENGTH_SHORT).show()
            return
        }
        dongleRetryRunning = true
        dongleRetryAttempt = 0
        usbSixFields("usb", "reconnect-begin", "none", "release-then-check")
        Toast.makeText(this, "正在释放旧句柄并检测外置蓝牙…", Toast.LENGTH_SHORT).show()
        Thread {

            LiteLog.log("usbdongle", "手动重连：先释放旧句柄 UsbBtStandby.stop()")
            runCatching { UsbBtStandby.stop() }
            runCatching { Thread.sleep(1_000) }
            dongleRetryStep()
        }.start()
    }

    private fun dongleRetryStep() {
        dongleRetryAttempt += 1
        val attempt = dongleRetryAttempt
        Thread {
            val report = UsbDongleGuard.check(this, "手动重连#$attempt")
            usbSixFields("usb", "retry-step-$attempt", "none", report.status.toString())
            runOnUiThread {
                when {
                    report.status == UsbDongleGuard.Status.OK -> {
                        dongleRetryRunning = false
                        Toast.makeText(
                            this, "外置蓝牙已恢复：${report.detail}", Toast.LENGTH_SHORT,
                        ).show()
                        autoConnectTried = false

                        syncUsbBtStandby(force = true)
                    }
                    attempt >= DONGLE_RETRY_MAX -> {
                        dongleRetryRunning = false
                        usbSixFields("usb", "retry-exhausted", "none", "stopped")
                        LiteLog.log(
                            "usbdongle",
                            "手动重连：连续 $attempt 次失败（${report.status}），停止自动重试" +
                                if (UsbBinderGate.suspect) "；D 态疑似（${UsbBinderGate.reason}）" else "",
                        )
                        Toast.makeText(
                            this,
                            "外置蓝牙连续 $attempt 次重连失败（${report.status}）：" +
                                (if (UsbBinderGate.suspect) "D 态疑似，请重启车机" else "已停止自动重试，可插拔 dongle 或重启车机"),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    else -> {

                        val delay = UsbBtRetryPolicy.delayAfterFailure(attempt)
                        LiteLog.log(
                            "usbdongle",
                            "手动重连：第 $attempt 次 ${report.status}（${report.detail}），" +
                                "${delay}ms 后重试",
                        )
                        handler.postDelayed({ dongleRetryStep() }, delay)
                    }
                }
            }
        }.start()
    }

    private fun setPanelVisible(visible: Boolean) {
        panelVisible = visible

        if (page != "home") {

            ballRoot.alpha = 1f
            return
        }
        panel.visibility = if (visible) View.VISIBLE else View.GONE

        ballRoot.alpha = if (visible) 0.5f else 1f
    }

    private fun attachBallDrag(ball: View, params: FrameLayout.LayoutParams) {
        val slop = dip(6)
        var downRawX = 0f
        var downRawY = 0f
        var downRight = 0
        var downTop = 0
        var dragging = false
        ball.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downRight = params.rightMargin
                    downTop = params.topMargin
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        val parent = view.parent as? View
                        val maxRight = ((parent?.width ?: 0) - view.width).coerceAtLeast(0)
                        val maxTop = ((parent?.height ?: 0) - view.height).coerceAtLeast(0)
                        params.rightMargin = (downRight - dx).coerceIn(0, maxRight)
                        params.topMargin = (downTop + dy).coerceIn(0, maxTop)

                        ballRightMargin = params.rightMargin
                        ballTopMargin = params.topMargin
                        view.layoutParams = params
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {

                        val parent = view.parent as? View
                        val parentWidth = parent?.width ?: 0
                        if (parentWidth > 0) {
                            val centerX = parentWidth - params.rightMargin - view.width / 2
                            params.rightMargin = if (centerX > parentWidth / 2) {
                                dip(12)
                            } else {
                                (parentWidth - view.width - dip(12)).coerceAtLeast(0)
                            }

                            ballRightMargin = params.rightMargin
                            ballTopMargin = params.topMargin
                            view.layoutParams = params
                        }
                    } else {
                        view.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
    }

    private var lastMoveForwardMs = 0L

    private fun forwardTouch(event: MotionEvent): Boolean {
        val service = LiteSessionService.current ?: return false
        val view = activeVideoView()
        val width = view.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val height = view.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        if (width <= 0 || height <= 0) return false

        val sticky = event.actionMasked != MotionEvent.ACTION_MOVE

        if (!sticky) {
            val now = System.currentTimeMillis()
            if (now - lastMoveForwardMs < 8) return true
            lastMoveForwardMs = now
        }
        return service.sendTouch(CarPlayTouchMapper.contacts(event, width, height), sticky)
    }

    private fun connect(channel: String, auto: Boolean = false) {

        userDisconnected = false

        logUsbDonglePresence()
        val config = LiteConfig.load(this)
        when (channel) {
            "car" -> {
                if (config.ssid.isBlank()) {
                    toast("请先在「设置 → 车机热点网络配置」里填写热点名称")
                    return
                }
                val key = LiteConfig.videoKeyOf(config.videoScalePercent, config.videoFps)

                if (config.appliedVideoKey.isNotEmpty() && config.appliedVideoKey != key) {
                    confirmVideoChange()
                    return
                }
                startSession(config, key)
            }

            "p2p" -> {
                val key = LiteConfig.videoKeyOf(config.videoScalePercent, config.videoFps)
                if (config.appliedVideoKey.isNotEmpty() && config.appliedVideoKey != key) {
                    confirmVideoChange()
                    return
                }
                startSession(config, key, "p2p")
            }
            "relay" -> {
                if (config.relaySsid.isBlank()) {
                    toast("请先在「设置 → 中继热点网络配置」里填写随身WIFI信息")
                    return
                }
                val key = LiteConfig.videoKeyOf(config.videoScalePercent, config.videoFps)

                if (config.appliedVideoKey.isNotEmpty() && config.appliedVideoKey != key) {
                    confirmVideoChange()
                    return
                }
                startSession(config, key, "relay")
            }
            "usb" -> {

                if (!LiteState.running) ensureCleanVpnState("连接入口")

                if (LiteSessionService.current?.isWirelessSessionAlive() == true) {
                    LiteLog.log("ui", "USB 通道：无线会话活跃，先拆无线栈，拆栈完成回调驱动有线连接（8s 兜底）")
                    val entered = java.util.concurrent.atomic.AtomicBoolean(false)
                    val handler = Handler(mainLooper)

                    LiteSessionService.armTeardownCallback {
                        handler.post {
                            if (entered.compareAndSet(false, true)) {
                                LiteLog.log("ui", "USB 通道：无线栈拆除完成（回调驱动），进入有线连接")
                                connect(channel, auto)
                            }
                        }
                    }
                    stopService(Intent(this, LiteSessionService::class.java))
                    handler.postDelayed({
                        if (entered.compareAndSet(false, true)) {
                            LiteLog.log("ui", "USB 通道：拆栈完成回调 8s 未到（兜底触发），直接进入有线连接")
                            connect(channel, auto)
                        }
                    }, WIRED_SWITCH_FALLBACK_MS)
                    return
                }

                val key = LiteConfig.videoKeyOf(config.videoScalePercent, config.videoFps)
                if (config.appliedVideoKey.isNotEmpty() && config.appliedVideoKey != key) {
                    confirmVideoChange()
                    return
                }
                if (!hasAppleUsbDevice()) {
                    toast("未检测到 iPhone：请用数据线把 iPhone 连到车机 USB 口")
                    LiteLog.log("ui", "USB 通道连接请求：未发现 Apple VID(0x05ac) USB 设备")
                    return
                }

                var consent: Intent? = null
                var prepareBroken = false
                try {
                    consent = VpnService.prepare(this)
                } catch (error: Exception) {
                    prepareBroken = true
                    LiteLog.log("ui", "USB 通道：VpnService.prepare 异常 ${error.message}")
                }
                if (!prepareBroken && consent != null) {

                    if (auto && grantVpnConsentViaRoot()) {
                        val after = try {
                            VpnService.prepare(this)
                        } catch (error: Exception) {
                            null
                        }
                        if (after == null) {
                            LiteLog.log("ui", "USB 通道：自动连接 root appops 静默授权成功，跳过系统对话框")
                            startSession(config, key, "usb")
                            return
                        }
                    }
                    var launched = false
                    try {
                        startActivityForResult(consent, REQUEST_VPN_PERMISSION)
                        LiteLog.log("ui", "USB 通道：请求 VPN 授权")
                        launched = true
                    } catch (error: Exception) {
                        LiteLog.log("ui", "USB 通道：VPN 授权对话框无法启动（ROM 疑似裁剪 vpndialogs）：${error.message}")
                    }
                    if (launched) return

                    if (grantVpnConsentViaRoot()) {
                        val after = try {
                            VpnService.prepare(this)
                        } catch (error: Exception) {
                            null
                        }
                        if (after == null) {
                            LiteLog.log("ui", "USB 通道：root appops 免对话框授权成功")
                            startSession(config, key, "usb")
                            return
                        }
                    }

                    LiteLog.log("ui", "USB 通道：VPN 授权链路全失败（无 root 或 appops 未生效），弹引导页")
                    showVpnConsentGuideDialog(prepareBroken = false)
                    return
                }
                if (!prepareBroken && consent == null) {

                    val mode = if (auto) "自动连接" else "手动连接"
                    LiteLog.log("ui", "USB 通道：$mode prepare 放行（系统 VPN 授权已存在），直接建链")
                    startSession(config, key, "usb")
                    return
                }

                if (grantVpnConsentViaRoot()) {
                    val after = try {
                        VpnService.prepare(this)
                    } catch (error: Exception) {
                        null
                    }
                    if (after == null) {
                        LiteLog.log("ui", "USB 通道：root appops 授权成功（prepare 异常路径）")
                        startSession(config, key, "usb")
                        return
                    }
                }

                LiteLog.log("ui", "USB 通道：VpnService.prepare 异常且 root 兜底未生效，弹引导页")
                showVpnConsentGuideDialog(prepareBroken = true)
            }
            else -> {
                toast("未知连接通道")
                LiteLog.log("ui", "未知通道连接请求：$channel")
            }
        }
    }

    private fun showVpnConsentGuideDialog(prepareBroken: Boolean) {
        val reason = if (prepareBroken) {
            "车机 VPN 授权组件异常（VpnService.prepare 抛异常）"
        } else {
            "车机系统缺失 VPN 授权组件（vpndialogs 被裁剪）"
        }
        LiteLog.log("ui", "USB 通道：VPN 授权失败引导页展示（$reason）")
        AppDialog.Builder(this)
            .setTitle("USB 有线模式需要 VPN 授权")
            .setMessage(
                "$reason，且当前未获取 root，无法完成一次性授权。\n\n" +
                    "USB 有线模式需建立 VPN 网络通道（数据面必需），此类车机可选：\n\n" +
                    "① 若车机已 root：请先给本 app 授权 root，再点「重试授权」自动放行并连接；\n" +
                    "② 改用无线连接（车机热点/中继模式），不依赖 VPN 授权组件。",
            )
            .setPositiveButton("重试授权（已 root）") { _, _ ->
                LiteLog.log("ui", "VPN 授权引导页：点重试授权")
                Thread {
                    val granted = grantVpnConsentViaRoot() && runCatching {
                        VpnService.prepare(this) == null
                    }.getOrDefault(false)
                    runOnUiThread {
                        if (granted) {
                            LiteLog.log("ui", "VPN 授权引导页：重试成功，进入有线连接")
                            val config = LiteConfig.load(this)
                            startSession(
                                config,
                                LiteConfig.videoKeyOf(config.videoScalePercent, config.videoFps),
                                "usb",
                            )
                        } else {
                            toast("授权仍未生效：root 未授予或未生效，请改用无线连接")
                            LiteLog.log("ui", "VPN 授权引导页：重试仍失败")
                        }
                    }
                }.start()
            }
            .setNegativeButton("改用无线连接") { _, _ -> switchToWirelessFromGuide() }
            .setNeutralButton("取消", null)
            .show()
    }

    private fun switchToWirelessFromGuide() {
        val saved = getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).getString(SESSION_CHANNEL_KEY, null)

        val channel = when (saved) {
            "relay" -> "relay"
            "p2p" -> "p2p"
            else -> "car"
        }
        LiteLog.log("ui", "VPN 授权引导页：用户选择改用无线连接（channel=$channel）")
        connect(channel)
    }

    private fun ensureCleanVpnState(origin: String = "启动") {
        if (!WiredVpnService.hasResidual()) {
            LiteLog.log("ui", "VPN 状态检测[$origin]：无残留（无存量 TUN fd、服务未在世），跳过清理")
            return
        }
        try {
            WiredVpnService.shutdownTun()
        } catch (error: Throwable) {
            LiteLog.log("ui", "VPN 状态检测[$origin]：TUN 残留清理异常（忽略）${error.message}")
        }
        try {
            stopService(Intent(this, WiredVpnService::class.java))
            LiteLog.log("ui", "VPN 状态检测[$origin]：检测到残留，已强制清理（TUN fd + 服务）")
        } catch (error: Throwable) {
            LiteLog.log("ui", "VPN 状态检测[$origin]：服务残留清理异常（忽略）${error.message}")
        }
    }

    private fun logUsbAttach(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
        val role = when (device.vendorId) {
            APPLE_USB_VENDOR_ID -> "iphone"
            UsbDongleGuard.VENDOR_ID -> "dongle"
            else -> return
        }
        LiteLog.stage(
            LiteLog.Stage.UsbEnum,
            "attach-intent vid=0x%04x pid=0x%04x role=$role".format(
                device.vendorId, device.productId,
            ),
        )
    }

    private fun logUsbDonglePresence() {
        val manager = getSystemService(USB_SERVICE) as? UsbManager ?: return
        val dongle = UsbDongleGuard.findDongle(manager) ?: return
        LiteLog.stage(
            LiteLog.Stage.UsbEnum,
            "bus-check vid=0x%04x pid=0x%04x role=dongle".format(
                dongle.vendorId, dongle.productId,
            ),
        )
    }

    private fun hasAppleUsbDevice(): Boolean {
        val apple = (getSystemService(USB_SERVICE) as? UsbManager)?.deviceList?.values
            ?.firstOrNull { it.vendorId == APPLE_USB_VENDOR_ID }

        LiteLog.stage(
            LiteLog.Stage.UsbEnum,
            if (apple != null) {
                "bus-check appleUsbPresent=true vid=0x%04x pid=0x%04x role=iphone".format(
                    apple.vendorId, apple.productId,
                )
            } else {
                "bus-check appleUsbPresent=false role=iphone"
            },
        )
        return apple != null
    }

    private fun grantVpnConsentViaRoot(): Boolean = try {
        val su = Runtime.getRuntime().exec(arrayOf("su", "-c",
            "appops set $packageName ACTIVATE_VPN allow"))
        var exit: Int? = null
        var waited = 0
        while (exit == null && waited < 4_000) {
            Thread.sleep(100)
            waited += 100
            try {
                exit = su.exitValue()
            } catch (_: IllegalThreadStateException) {
            }
        }
        if (exit == null) {
            su.destroy()
            LiteLog.log("ui", "USB 通道：root 免对话框授权超时（4s）")
            false
        } else {
            true
        }
    } catch (error: Exception) {
        LiteLog.log("ui", "USB 通道：root 免对话框授权失败：${error.message}")
        false
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == REQUEST_GALLERY_PICK) {
            carIconPage?.onGalleryResult(resultCode, data)
            return
        }
        if (requestCode != REQUEST_VPN_PERMISSION) return
        if (resultCode == RESULT_OK) {
            startSession(LiteConfig.load(this), LiteConfig.videoKeyOf(LiteConfig.load(this).videoScalePercent, LiteConfig.load(this).videoFps), "usb")
        } else {
            toast("未授予 VPN 权限，USB 连接无法建立")
            LiteLog.log("ui", "USB 通道：VPN 授权被拒绝")
        }
    }

    private fun startSession(config: LiteConfig, videoKey: String, channel: String = "car") {

        AnchorLog.beginConnect()?.let { LiteLog.log("anchor", it) }
        LiteConfig.saveAppliedVideoKey(this, videoKey)

        getSharedPreferences(SESSION_PREFS, MODE_PRIVATE)
            .edit()
            .putString(SESSION_CHANNEL_KEY, channel)
            .apply()
        if (channel == "relay") {
            LiteLog.log(
                "ui",
                "发起连接（relay）：ssid=${config.relaySsid} videoKey=$videoKey duck=${config.navDuckPercent}%",
            )
        } else if (channel == "p2p") {

            LiteLog.log(
                "ui",
                "发起连接（p2p/Wi-Fi Direct）：凭据随机生成 videoKey=$videoKey duck=${config.navDuckPercent}%",
            )
        } else {
            LiteLog.log(
                "ui",
                "发起连接（car）：ssid=${config.ssid} channel=${config.carIpv4Channel} security=${config.security} " +
                    "videoKey=$videoKey duck=${config.navDuckPercent}%",
            )
        }
        startService(
            Intent(this, LiteSessionService::class.java).putExtra(LiteSessionService.EXTRA_CHANNEL, channel),
        )
        toast("已启动会话服务")
    }

    private fun confirmVideoChange() {
        AppDialog.Builder(this)
            .setTitle("已修改分辨率/帧率")
            .setMessage(
                "视频参数将在下次连接时生效。\n\n" +
                    "当前连接继续使用旧参数，断开后重新连接即按新参数运行。",
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("知道了") { _, _ ->
                val config = LiteConfig.load(this)
                LiteConfig.saveAppliedVideoKey(this, LiteConfig.videoKeyOf(config.videoScalePercent, config.videoFps))
                LiteLog.log("ui", "视频参数已保存，下次连接生效")
            }
            .show()
    }

    private fun disconnect() {
        stopService(Intent(this, LiteSessionService::class.java))

        autoConnectTried = true
        userDisconnected = true
        LiteLog.log("ui", "用户断开：仅停会话，常驻广播保持")
    }

    internal fun stopExternalBt() {

        LiteConfig.setUsbBtPowerMode(this, LiteConfig.USB_BT_MODE_OFF)
        stopService(Intent(this, LiteSessionService::class.java))

        UsbBtStandby.exitPairingMode()
        UsbBtStandby.stop()
        autoConnectTried = true
        userDisconnected = true
        usbBtUserStopped = true
        LiteLog.log("ui", "用户停止外置蓝牙：会话已停，常驻广播已释放，配对窗已关闭")
    }

    private fun syncUsbBtStandby(force: Boolean = false) {
        val config = LiteConfig.load(this)
        if (!config.usbBtDongle) {
            UsbBtStandby.stop()
            return
        }

        val powerMode = LiteConfig.usbBtPowerModeOf(this)
        if (powerMode == LiteConfig.USB_BT_MODE_OFF) {
            UsbBtStandby.stop()
            LiteLog.log("usbdongle", "外置蓝牙档位=关闭，跳过拉起")
            return
        }

        if (!force && usbBtUserStopped) {
            LiteLog.log("usbdongle", "用户已停止外置蓝牙，跳过自动拉起")
            return
        }

        val autoBringUp = !force && !LiteConfig.usbBtAutoInitOf(this) && !config.autoConnect && !UsbBtStandby.isRunning
        if (autoBringUp) {
            if (usbBtAutoBroughtUp || !UsbDongleGuard.isPresent(this) || !UsbBtStandby.hasSavedPairing(this)) {
                return
            }
        }

        val discoverable = powerMode == LiteConfig.USB_BT_MODE_DISCOVERABLE
        UsbBtStandby.restoreDiscoverable(discoverable)
        UsbBtStandby.start(
            this,
            config.usbBtDongleName,
            onDiagnostic = { msg -> LiteLog.log("usbbt", msg) },
            onLinkReady = { onUsbBtLinkReady() },
            keepAlive = discoverable || autoBringUp,
        )
        if (autoBringUp) {
            usbBtAutoBroughtUp = true
            LiteLog.log("usbdongle", "自动拉起：dongle 在场且已有配对记忆（autoInit 未开，按 BT-318-01 方案B 拉起一次）")
        }
    }

    internal fun ensureUsbBtStandby() {

        if (LiteConfig.usbBtPowerModeOf(this) == LiteConfig.USB_BT_MODE_OFF) {
            LiteLog.log("ui", "外置蓝牙档位=关闭，配对页不自动拉起")
            return
        }

        usbBtUserStopped = false
        userDisconnected = false

        if (!UsbBtStandby.isRunning) {
            syncUsbBtStandby(force = true)
            return
        }
        if (UsbBtStandby.isHostReady) return
        Thread {
            val deadline = System.currentTimeMillis() + STANDBY_ENSURE_WAIT_MILLIS
            while (System.currentTimeMillis() < deadline && UsbBtStandby.isRunning && !UsbBtStandby.isHostReady) {
                try {
                    Thread.sleep(200)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
            }
            if (!UsbBtStandby.isHostReady) {
                LiteLog.log("usbdongle", "配对入口：常驻广播 5s 内未就绪，跳过本次拉起")
                runOnUiThread {
                    Toast.makeText(this, "后台正在重开，已跳过本次", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun usbSixFields(layer: String, trigger: String, holder: String, next: String) {
        LiteLog.log(
            "usb",
            "layer=$layer trigger=$trigger holder=$holder gen=${UsbBtStandby.generationSnapshot}" +
                " present=${UsbDongleGuard.sysfsId() ?: "absent"} next=$next",
        )
    }

    private fun installUsbBtPairConfirmHook() {
        UsbBtStandby.pairConfirmHandler = { addr, digits, answer ->
            handler.post { showUsbBtPairConfirmDialog(addr, digits, answer) }
        }
    }

    private fun showUsbBtPairConfirmDialog(addr: String, digits: String, answer: (Boolean) -> Unit) {
        if (isFinishing || (Build.VERSION.SDK_INT >= 17 && isDestroyed)) {
            answer(false)
            return
        }
        var answered = false
        fun answerOnce(ok: Boolean) {
            if (!answered) {
                answered = true
                answer(ok)
            }
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("请在 iPhone 与车机屏幕上核对同一组数字：", 14, Ui.TEXT))
            addView(label(digits, 34, Ui.TEXT, true).apply {
                gravity = Gravity.CENTER
                setPadding(0, 48, 0, 48)
            })
            addView(label("对端设备：$addr\n仅当 iPhone 上显示的数字与上方完全一致时才点「确认配对」。", 12, Ui.SUB))
        }
        AppDialog.Builder(this)
            .setTitle("蓝牙配对确认")
            .setView(body)
            .setNegativeButton("取消") { _, _ -> answerOnce(false) }
            .setPositiveButton("确认配对") { _, _ -> answerOnce(true) }
            .setOnDismissListener { answerOnce(false) }
            .show()
        LiteLog.log("ui", "外置蓝牙：弹码确认 digits=$digits addr=$addr")
    }

    internal fun applyUsbBtDongleName(name: String) {
        LiteConfig.setUsbBtDongleName(this, name)
        UsbBtStandby.stop()
        syncUsbBtStandby(force = true)
        LiteLog.log("ui", "外置蓝牙：广播名已改为「$name」，常驻广播重启生效")
    }

    private fun onUsbBtLinkReady() {

        LiteLog.log("ui", "外置蓝牙：已固定为外置广播（iPhone 回连后自动发起连接）")
        handler.post {

            if (userDisconnected) {
                LiteLog.log("ui", "外置蓝牙：用户已断开，忽略 iPhone 回连自动连接")
                return@post
            }

            val p = LiteState.phase
            if (p == LiteState.Phase.CONNECTING || p == LiteState.Phase.ACTIVE) return@post
            if (LiteSessionService.current != null) return@post
            val config = LiteConfig.load(this)
            val channel = when (config.activeChannel) {
                "car", "relay", "p2p" -> config.activeChannel
                else -> "car"
            }

            val ready = when (channel) {
                "car" -> config.ssid.isNotBlank()
                "relay" -> config.relaySsid.isNotBlank()
                else -> true
            }
            if (!ready) {
                LiteLog.log("ui", "外置蓝牙：iPhone 已回连，但通道 $channel 凭据未配置，先不自动连接")
                return@post
            }
            LiteLog.log("ui", "外置蓝牙：iPhone 已回连，自动发起无线连接（通道 $channel）")
            connect(channel, auto = true)
        }
    }

    private fun maybeAutoConnect() {
        if (autoConnectTried) return

        if (autostartWaitActive) return
        if (LiteState.phase != LiteState.Phase.IDLE) return
        if (LiteSessionService.current != null) return
        val config = LiteConfig.load(this)
        if (!config.autoConnect) return

        if (externalBtGateBlocked()) {
            LiteLog.log("ui", "自动连接跳过：外置蓝牙未就绪（${extBtState()}）")
            autoConnectTried = true
            return
        }
        val channel = config.activeChannel

        if (channel != "car" && channel != "relay" && channel != "usb" && channel != "p2p") return
        val ssidBlank = when (channel) {
            "car" -> config.ssid.isBlank()
            "relay" -> config.relaySsid.isBlank()
            else -> false
        }
        if (ssidBlank) return
        autoConnectTried = true
        val key = LiteConfig.videoKeyOf(config.videoScalePercent, config.videoFps)
        if (config.appliedVideoKey.isNotEmpty() && config.appliedVideoKey != key) {
            LiteLog.log("ui", "自动连接跳过：视频参数已改，请手动连接以应用")
            return
        }
        LiteLog.log("ui", "自动连接：按默认通道（$channel）自动发起")
        connect(channel, auto = true)
    }

    private fun beginAutostartWait() {
        val config = LiteConfig.load(this)
        val hasWaitItems = config.bootAutoBluetooth || config.bootAutoHotspot
        if (!config.autoConnect || !hasWaitItems || autostartWaitActive) {
            LiteLog.log(
                "ui",
                "自启等待跳过：autoConnect=${config.autoConnect} bt=${config.bootAutoBluetooth} " +
                    "ap=${config.bootAutoHotspot}",
            )
            return
        }
        autostartWaitActive = true
        autostartStableSecs = 0
        autostartDeadline = System.currentTimeMillis() + AUTOSTART_WAIT_TIMEOUT_MILLIS
        autostartDialog = AppDialog.Builder(this)
            .setTitle("开机自启动")
            .setMessage("等待勾选的蓝牙或WIFI热点启动…")
            .setCancelable(false)
            .setNegativeButton("断开") { d, _ ->
                LiteLog.log("ui", "自启等待：用户点击断开，结束自动流程")
                autostartWaitActive = false
                handler.removeCallbacks(autostartPoll)
                d.dismiss()
            }
            .create()
        autostartDialog?.show()
        LiteLog.log(
            "ui",
            "自启等待：开始等待勾选项就绪（超时 ${AUTOSTART_WAIT_TIMEOUT_MILLIS / 1000}s，稳定 ${AUTOSTART_STABLE_SECS}s）",
        )
        handler.postDelayed(autostartPoll, 1_000)
    }

    private fun finishAutostartWait() {
        autostartWaitActive = false
        handler.removeCallbacks(autostartPoll)
        autostartDialog?.dismiss()
        autostartDialog = null
    }

    private fun hotspotApRawCached(now: Long): Int? {
        if (now - hotspotApProbeAt < hotspotApProbeMs) return hotspotApRaw
        hotspotApProbeAt = now
        hotspotApRaw = CarHotspotStatus.rawState(this)
        return hotspotApRaw
    }

    private fun renderState() {
        val phase = LiteState.phase
        val running = LiteState.running
        val statusText = LiteState.statusText
        val statusCode = LiteState.statusCode
        val coarse = LiteState.coarse

        when (statusCode) {
            LiteState.UiStateCode.S01,
            LiteState.UiStateCode.S02,
            LiteState.UiStateCode.S12,
            LiteState.UiStateCode.S14,
            LiteState.UiStateCode.S15,
            LiteState.UiStateCode.S16,
            LiteState.UiStateCode.S27,
            -> coarseLocked = false
            else -> Unit
        }
        if (coarse == LiteState.CoarseState.C3) coarseLocked = true
        val coarseSuppressed = coarseLocked && coarse == LiteState.CoarseState.C2

        val nowElapsed = SystemClock.elapsedRealtime()
        if (coarse == LiteState.CoarseState.C2) {
            if (c2SinceElapsed == 0L) c2SinceElapsed = nowElapsed
        } else {
            c2SinceElapsed = 0L
        }

        if (statusCode != shownStatusCode) {
            if (statusCode == LiteState.UiStateCode.S26 || shownStatusCode == LiteState.UiStateCode.S26) {
                c2SinceElapsed = if (coarse == LiteState.CoarseState.C2) nowElapsed else 0L
            }
            shownStatusCode = statusCode
        }
        val waitedSeconds =
            if (c2SinceElapsed == 0L) 0L else (nowElapsed - c2SinceElapsed) / 1_000L
        val waitingSuffix = if (coarse == LiteState.CoarseState.C2 && waitedSeconds >= 20L) {
            " · 已等待 $waitedSeconds 秒"
        } else {
            ""
        }
        val displayText = statusText + waitingSuffix

        val failed = phase == LiteState.Phase.FAILED
        val hotspotWaiting = phase == LiteState.Phase.CONNECTING &&
            statusCode == LiteState.UiStateCode.S26

        val apRaw = if (hotspotWaiting) hotspotApRawCached(nowElapsed) else null

        val waitPhone = hotspotWaiting && apRaw == hotspotApEnabledState

        val wirelessWait = statusCode == LiteState.UiStateCode.S08 ||
            statusCode == LiteState.UiStateCode.S09 ||
            statusCode == LiteState.UiStateCode.S10
        val waitHint = !failed && !hotspotWaiting &&
            phase == LiteState.Phase.CONNECTING &&
            coarse == LiteState.CoarseState.C2 &&
            wirelessWait &&
            waitedSeconds >= WAIT_HINT_SECONDS
        val cardBranch = when {
            failed -> "failed"
            waitPhone -> "wait-phone"
            hotspotWaiting -> "hotspot-off"
            waitHint -> "wait-hint"
            else -> "none"
        }

        if (phase != shownPhase || running != shownRunning || statusText != shownStatus ||
            displayText != shownDisplayText || cardBranch != shownCardBranch
        ) {
            val prevCardBranch = shownCardBranch
            shownPhase = phase
            shownCardBranch = cardBranch
            shownRunning = running
            shownStatus = statusText
            shownDisplayText = displayText

            (statusDot.background as? GradientDrawable)?.setColor(
                when (phase) {
                    LiteState.Phase.ACTIVE -> Ui.GREEN
                    LiteState.Phase.CONNECTING -> DOT_CONNECTING
                    LiteState.Phase.FAILED -> DOT_FAILED
                    LiteState.Phase.IDLE -> Color.GRAY
                },
            )

            if (!coarseSuppressed) statusLine.text = displayText

            primaryActionButton.isEnabled = !running
            primaryActionButton.alpha = if (running) 0.5f else 1f
            disconnectButton.visibility = if (running) View.VISIBLE else View.GONE

            if (cardBranch != "none") {
                errorTitleView.text = when (cardBranch) {
                    "failed" -> "连接失败"
                    "wait-phone", "wait-hint" -> "检查iPhone是否连上车机热点"
                    else -> "热点未开启"
                }

                errorTextView.text = when (cardBranch) {

                    "wait-phone" ->
                        "本机热点已开启，iPhone 还没连上…（不要为此改系统 WLAN）$waitingSuffix"
                    "wait-hint" -> "已等待 $waitedSeconds 秒仍无画面：请检查 iPhone 是否连上车机热点。"
                    else -> displayText
                }
                errorTextView.maxLines = if (cardBranch == "wait-phone" || cardBranch == "wait-hint") 4 else 3
                hotspotJumpButton.visibility = if (hotspotWaiting) View.VISIBLE else View.GONE
                hotspotJumpButton.text = if (waitPhone) "查看热点信息" else "去打开热点"
                hotspotJumpShowsInfo = waitPhone
                if (cardBranch == "wait-phone" || cardBranch == "wait-hint") {

                    errorActionButton.visibility =
                        if (waitedSeconds >= WAIT_HINT_SECONDS) View.VISIBLE else View.GONE
                    errorActionButton.text = "重试"
                } else if (hotspotWaiting) {
                    errorActionButton.visibility = View.GONE
                } else {
                    errorActionButton.visibility = View.VISIBLE
                    errorActionButton.text = when (LiteState.failureClass) {
                        LiteLog.FailureClass.CredTimeout -> "去打开热点"
                        LiteLog.FailureClass.BtNoResponse,
                        LiteLog.FailureClass.Iap2Timeout,
                        -> if (LiteConfig.usbBtDongleOf(this)) "去配对" else "重试"
                        else -> "重试"
                    }
                }

                if (cardBranch != prevCardBranch &&
                    (cardBranch == "wait-phone" || cardBranch == "hotspot-off")
                ) {
                    LiteLog.log(
                        "ui",
                        "热点提示分支=$cardBranch ap=${apRaw ?: "unknown"} waited=${waitedSeconds}s",
                    )
                }
                errorCard.visibility = View.VISIBLE
            } else if (errorCard.visibility == View.VISIBLE) {
                errorCard.visibility = View.GONE
            }

            val active = phase == LiteState.Phase.ACTIVE
            if (active != lastActive) {
                lastActive = active
                setPanelVisible(!active)
            }
        }

        val activeChannel = LiteConfig.activeChannelOf(this)
        if (activeChannel != shownActiveChannel) {
            shownActiveChannel = activeChannel
            hintLabel.text = defaultChannelHint(activeChannel)
        }

        val extState = extBtState()
        if (extState != shownExtBtState) {
            shownExtBtState = extState
            pairGateLabel.text = when (extState) {
                ExtBtState.DONGLE_ABSENT -> "未检测到外置蓝牙"
                ExtBtState.NOT_READY -> "外置蓝牙连接失败"
                ExtBtState.UNPAIRED -> "未配对，请进入配对窗口进行配对"
                ExtBtState.USER_STOPPED -> "外置蓝牙已停止"
                else -> ""
            }

            pairGateLabel.visibility =
                if (extState == ExtBtState.DONGLE_ABSENT || extState == ExtBtState.NOT_READY ||
                    extState == ExtBtState.UNPAIRED || extState == ExtBtState.USER_STOPPED
                ) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            btModeLabel.text = btModeText(LiteConfig.load(this))
        }
    }

    private fun currentSessionChannel(): String? =
        if (LiteState.running) {
            getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).getString(SESSION_CHANNEL_KEY, null)
        } else {
            null
        }

    internal fun readVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {

        private const val VIDEO_REHANG_MIN_PAUSE_MS = 1_000L

        private const val WAIT_HINT_SECONDS = 50L

        private const val SESSION_PREFS = "diplay_lite_ui"
        private const val SESSION_CHANNEL_KEY = "session_channel"

        const val AUTOSTART_HEALTH_GAP_MS = 8L * 60 * 60 * 1000

        private const val REQUEST_VPN_PERMISSION = 7001

        private const val REQUEST_GALLERY_PICK = 1001
        private const val APPLE_USB_VENDOR_ID = 0x05ac

        private const val WIRED_SWITCH_FALLBACK_MS = 8_000L
        private val DOT_CONNECTING = Color.rgb(240, 200, 60)
        private val DOT_FAILED = Color.rgb(240, 80, 80)

        const val EXTRA_AUTOSTART = "autostart_wait"

        const val AUTOSTART_STABLE_SECS = 10

        const val AUTOSTART_WAIT_TIMEOUT_MILLIS = 60_000L

        const val DONGLE_RETRY_MAX = UsbBtRetryPolicy.MAX_ATTEMPTS

        const val STANDBY_ENSURE_WAIT_MILLIS = 5_000L
    }
}
