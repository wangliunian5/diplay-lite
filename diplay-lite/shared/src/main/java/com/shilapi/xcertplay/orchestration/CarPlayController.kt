package com.shilapi.xcertplay.orchestration

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.shilapi.xcertplay.CarPlayClassifiedException
import com.shilapi.xcertplay.CarPlayFailureClass
import com.shilapi.xcertplay.diag.CarPlayStageLog
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayDeviceInfo
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AIRPLAY_HANDSHAKE_ZERO_BYTE_TIMEOUT_MILLIS
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.hud.BydNavigationOutputs
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.network.AirPlayTcpServer
import com.shilapi.xcertplay.network.CarHotspotStatus
import com.shilapi.xcertplay.network.HotspotInterfaceBssid
import com.shilapi.xcertplay.network.CarPlayBonjour
import com.shilapi.xcertplay.network.CarPlayBonjourProtocol
import com.shilapi.xcertplay.network.WirelessMdnsAnnouncer
import com.shilapi.xcertplay.network.ConfirmedChannelMemory
import com.shilapi.xcertplay.network.Ipv6NcmBridge
import com.shilapi.xcertplay.network.LwipMdnsResponder
import com.shilapi.xcertplay.network.LwipNcmBridge
import com.shilapi.xcertplay.network.ManualHotspotManager
import com.shilapi.xcertplay.network.NetworkFamilyClass
import com.shilapi.xcertplay.network.NetworkFamilyGuard
import com.shilapi.xcertplay.network.RelayClientManager
import com.shilapi.xcertplay.network.WifiP2pGroupManager
import com.shilapi.xcertplay.network.WiredBonjourAdvertiser
import com.shilapi.xcertplay.network.WiredMdnsResponder
import com.shilapi.xcertplay.network.WiredNcmGuard
import com.shilapi.xcertplay.network.WiredVpnService
import com.shilapi.xcertplay.network.WirelessHotspotBackend
import com.shilapi.xcertplay.network.WirelessHotspotInfo
import com.shilapi.xcertplay.network.WirelessHotspotManager
import com.shilapi.xcertplay.network.diagnosticSummary
import com.shilapi.xcertplay.network.wifiInfoFrequencyMhz
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.BluetoothRfcommDuplexStream
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2LocationProvider
import com.shilapi.xcertplay.transport.Iap2UsbMuxHost
import com.shilapi.xcertplay.transport.Iap2UsbSession
import com.shilapi.xcertplay.transport.LegacyUsbHostNative
import com.shilapi.xcertplay.transport.NcmClaimTrace
import com.shilapi.xcertplay.transport.RootNcmReclaimer
import com.shilapi.xcertplay.transport.Iap2WirelessCarPlayEndpoint
import com.shilapi.xcertplay.transport.Iap2WirelessControlClient
import com.shilapi.xcertplay.transport.Iap2WirelessControlTerminal
import com.shilapi.xcertplay.transport.Iap2WirelessIdentification
import com.shilapi.xcertplay.transport.Iap2WiredCarPlayEndpoint
import com.shilapi.xcertplay.transport.Iap2WiredControlClient
import com.shilapi.xcertplay.transport.Iap2WiredControlStage
import com.shilapi.xcertplay.transport.IphoneCarPlayConfiguration
import com.shilapi.xcertplay.transport.IphoneUsbException
import com.shilapi.xcertplay.transport.IphoneUsbHost
import com.shilapi.xcertplay.transport.IphoneUsbMatcher
import com.shilapi.xcertplay.transport.KernelNcmException
import com.shilapi.xcertplay.transport.KernelNcmInterface
import com.shilapi.xcertplay.transport.KernelNcmProbe
import com.shilapi.xcertplay.transport.LockdownCarKitClient
import com.shilapi.xcertplay.transport.LockdownPairingClient
import com.shilapi.xcertplay.transport.LockdownPairRecord
import com.shilapi.xcertplay.carPlayFailureClass
import com.shilapi.xcertplay.usbbt.UsbBtBootstrapStream
import com.shilapi.xcertplay.transport.NcmFunctionDiscovery
import com.shilapi.xcertplay.transport.NcmUsbBridge
import com.shilapi.xcertplay.vehicle.BluetoothAudioHandoff
import com.shilapi.xcertplay.vehicle.BondedDevicesResolver
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.ArrayDeque
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

sealed class CarPlayStatus {
    object DiscoveringMfi : CarPlayStatus() { override fun toString() = "DiscoveringMfi" }
    object MfiReady : CarPlayStatus() { override fun toString() = "MfiReady" }
    object StartingHotspot : CarPlayStatus() { override fun toString() = "StartingHotspot" }
    data class HotspotReady(
        val ssid: String,
        val band: String,
        val channel: Int,
        val bssid: String,
        val address: String,
        val backend: String,
    ) : CarPlayStatus()
    object WaitingForPairedIphone : CarPlayStatus() { override fun toString() = "WaitingForPairedIphone" }
    object ConnectingBluetooth : CarPlayStatus() { override fun toString() = "ConnectingBluetooth" }
    object RunningWireless : CarPlayStatus() { override fun toString() = "RunningWireless" }
    object WirelessActive : CarPlayStatus() { override fun toString() = "WirelessActive" }
    object AttachingNetwork : CarPlayStatus() { override fun toString() = "AttachingNetwork" }
    object ControlEnded : CarPlayStatus() { override fun toString() = "ControlEnded" }

    object DiscoveringIphone : CarPlayStatus() { override fun toString() = "DiscoveringIphone" }
    object WaitingForIphone : CarPlayStatus() { override fun toString() = "WaitingForIphone" }
    object RequestingIphonePermission : CarPlayStatus() { override fun toString() = "RequestingIphonePermission" }
    object WaitingForReenumeration : CarPlayStatus() { override fun toString() = "WaitingForReenumeration" }
    object SelectingConfiguration : CarPlayStatus() { override fun toString() = "SelectingConfiguration" }
    object OpeningDataPaths : CarPlayStatus() { override fun toString() = "OpeningDataPaths" }
    object Pairing : CarPlayStatus() { override fun toString() = "Pairing" }
    object ConnectingControl : CarPlayStatus() { override fun toString() = "ConnectingControl" }
    object RunningControl : CarPlayStatus() { override fun toString() = "RunningControl" }
    data class Failed(
        val message: String,
        val failureClass: CarPlayFailureClass = CarPlayFailureClass.Unknown,
    ) : CarPlayStatus() {

        override fun toString() = "Failed(message=$message)"
    }

    data class RecoveryHint(
        val message: String,

        val reason: RecoveryReason = RecoveryReason.Other,
    ) : CarPlayStatus()

    enum class RecoveryReason { Other, HotspotOff }
}

internal fun isWirelessHandoffInProgress(
    handoffRequested: Boolean,
    tunnelActive: Boolean,
    sessionActive: Boolean,
): Boolean = handoffRequested || tunnelActive || sessionActive

private class CarHotspotOffException(message: String) : IOException(message)

private enum class WirelessDecision {
    CLOSE_STACK,
    FAIL,
}

class CarPlayController(
    private val context: Context,
    private val config: CarPlayRuntimeConfig,
    private val airPlayConfig: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
    listener: AirPlaySessionListener,
    private val media: AirPlayMediaHandler,
    reportStatus: (CarPlayStatus) -> Unit,
    private val locationProvider: Iap2LocationProvider? = null,
    private val loadPairRecord: () -> LockdownPairRecord? = { null },
    private val savePairRecord: (LockdownPairRecord) -> Unit = {},
    private val clearPairRecord: () -> Unit = {},

    private val rememberWirelessBluetoothAddress: (String) -> Unit = {},
) : Closeable {
    init {
        require(!config.locationReportingEnabled || locationProvider != null) {
            "A location provider is required when location reporting is enabled"
        }
        BydNavigationOutputs.start(context.applicationContext)

        RootNcmReclaimer.initialize(context.applicationContext)
    }

    private enum class Phase { IDLE, MFI, WIRELESS, IPHONE, REENUMERATION, DATAPATHS, CONTROL }

    private val appContext = context.applicationContext

    private val bluetoothAdapter: BluetoothAdapter? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
            (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } else {
            null
        } ?: BluetoothAdapter.getDefaultAdapter()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    private val usbHostExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val touchExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val tunnelExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val touchLock = Any()
    private val pendingTouch = ArrayDeque<PendingTouch>()
    private var touchPumpRunning = false
    private var touchSentCount = 0
    private var touchCoalescedCount = 0
    private var touchDroppedCount = 0
    private var lastTouchStatsNs = System.nanoTime()
    private val lifecycleLock = Any()
    @Volatile private var uiListener: AirPlaySessionListener? = listener
    @Volatile private var uiStatusReporter: ((CarPlayStatus) -> Unit)? = reportStatus

    @Volatile private var closed = false
    @Volatile private var phase = Phase.IDLE
    @Volatile private var mfiSession: MfiSession? = null
    @Volatile private var activeSession: AirPlaySession? = null
    @Volatile private var hotspot: WirelessHotspotManager? = null

    @Volatile private var retainedHotspot: Pair<WirelessHotspotManager, WirelessHotspotInfo>? = null

    @Volatile private var livenessSamplerGeneration = 0
    @Volatile private var lastHotspotInfo: WirelessHotspotInfo? = null
    @Volatile private var bonjour: CarPlayBonjour? = null

    @Volatile private var wirelessMdnsAnnouncer: WirelessMdnsAnnouncer? = null

    @Volatile private var hotspotStaArpListener: ((InetAddress) -> Unit)? = null
    @Volatile private var bluetoothSocket: BluetoothSocket? = null
    @Volatile private var bluetoothStream: BlockingDuplexByteStream? = null

    @Volatile private var bluetoothLinkReadyGeneration = 0
    @Volatile private var wirelessTunnelChannel: Iap2Session? = null
    @Volatile private var wirelessIdentification: Iap2IdentificationConfig? = null
    @Volatile private var wirelessAirPlayEndpoint: Iap2WirelessCarPlayEndpoint? = null
    @Volatile private var airPlayServer: AirPlayTcpServer? = null

    @Volatile private var probeSockets: List<ServerSocket> = emptyList()

    private fun recentlyConnectedOverAirPlay(): Boolean =
        lastAirPlayTcpAtElapsedMillisShared > 0L &&
            SystemClock.elapsedRealtime() - lastAirPlayTcpAtElapsedMillisShared < 10 * 60_000L
    private val wirelessHandoffRequested = AtomicBoolean(false)
    private val wirelessTunnelReady = AtomicBoolean(false)
    private val wirelessActiveReported = AtomicBoolean(false)

    private val mediaStallRecoveryInFlight = AtomicBoolean(false)

    private val wirelessEverActive = AtomicBoolean(false)

    private val wirelessDegradedActive = AtomicBoolean(false)

    private val staWatchGeneration = AtomicInteger(-1)

    private val wirelessRetryCount = AtomicInteger(0)

    private val wirelessSlowRetryRound = AtomicInteger(0)

    private val wiredRetryCount = AtomicInteger(0)

    @Volatile private var lastAdvertisedHotspotChannel = 0

    @Volatile private var lastAdvertisedChannelObserved = false
    private val wirelessGeneration = AtomicInteger(0)

    private val wirelessControlProof = ControlProof<AirPlaySession>()
    private val wirelessMediaProof = MediaProof<AirPlaySession>()

    @Volatile private var wirelessControlClient: Iap2WirelessControlClient? = null
    private val peerEndInvitationArmed = AtomicBoolean(false)
    private val peerEndInvitationsSent = AtomicInteger(0)

    private val wirelessAuthenticated = AtomicBoolean(false)

    @Volatile private var hotspotStaSubnetPrefix: String = DEFAULT_HOTSPOT_STA_SUBNET_PREFIX
    @Volatile private var wirelessBringUpStartedAtMs = 0L

    @Volatile private var wirelessDegradedAtMs = 0L

    @Volatile private var wirelessHandoffRequestedAtMs = 0L
    @Volatile private var wirelessRestartEpisodeStartedAtMs = 0L

    @Volatile private var wirelessRenderedThisEpisode = false

    @Volatile private var wirelessCredentialIssuedGeneration = -1

    @Volatile private var wirelessLinkOpenedAtMs = 0L

    @Volatile private var wirelessZombieMode = false

    @Volatile private var wirelessStaleSessionBounce = false

    @Volatile private var lastWirelessFailureClass: String? = null

    @Volatile private var sdpFailureConsecutiveCount = 0

    @Volatile private var wiredEstablishWatchdogFired = false
    @Volatile private var wiredControlReturned = true

    @Volatile private var wiredStreamSeen = false

    @Volatile private var wiredEverStreamed = false

    @Volatile private var wiredFullResetPending = false

    private val wiredStartWatchdogRetries = AtomicInteger(0)

    private val wiredStartWatchdogGeneration = AtomicInteger(0)

    @Volatile private var wiredControlLastRxAtNanos = 0L
    @Volatile private var wiredOpenDeviceId = Int.MIN_VALUE
    @Volatile private var wiredStreamedDeviceId = Int.MIN_VALUE

    @Volatile private var preStreamEofCount = 0
    @Volatile private var wirelessSamplerThread: Thread? = null
    private var lastReportedStatus: CarPlayStatus? = null

    private val teardownComplete = CountDownLatch(1)

    private val usbManager: UsbManager? =
        runCatching { appContext.getSystemService(Context.USB_SERVICE) as? UsbManager }.getOrNull()
    private val iphoneHost: IphoneUsbHost? = usbManager?.let {
        IphoneUsbHost(appContext, it, IphoneUsbMatcher.appleVendor())
    }

    init {

        iphoneHost?.debugSink = { message -> debugLog(message) }
    }

    private val hostId = UUID.randomUUID().toString().uppercase(Locale.US)
    private val systemBuid = UUID.randomUUID().toString().uppercase(Locale.US)
    private val permissionGrant = AtomicBoolean(false)
    private val availabilityPollGeneration = AtomicInteger(0)
    private var permissionPollGeneration = 0
    private var reenumerationAttempts = 0

    @Volatile private var reenumerationPerformed = false
    @Volatile private var reenumerationSourceDeviceName: String? = null

    @Volatile private var ncmLastControlId: Int? = null
    @Volatile private var ncmAvoidControlId: Int? = null

    private val reenumerationPollGeneration = AtomicInteger(0)
    @Volatile private var permissionCloseable: Closeable? = null
    @Volatile private var attachCloseable: Closeable? = null
    @Volatile private var wiredMux: Iap2UsbMuxHost? = null

    @Volatile private var wiredUsbSession: Iap2UsbSession? = null
    @Volatile private var wiredCsm: Iap2Session? = null

    @Volatile private var wiredBridge: Closeable? = null

    @Volatile private var wiredKernelNcm: KernelNcmInterface? = null

    @Volatile private var lastWiredAttachFailure: String? = null

    @Volatile private var wiredBonjour: WiredBonjourAdvertiser? = null

    @Volatile private var wiredMdns: WiredMdnsResponder? = null
    @Volatile private var wiredNcmGuard: WiredNcmGuard? = null

    @Volatile private var btAudioHandoff: BluetoothAudioHandoff? = null

    private var waitingSnapshotCount = 0
    private var waitingSinceNanos = 0L
    private var waitingPromptShown = false

    private fun ensureBtAudioHandoff(session: AirPlaySession) {
        if (closed || !airPlayConfig.disableAudioOutput) return
        val address = session.deviceBtMac
        if (address.isBlank()) return
        if (btAudioHandoff != null) return
        synchronized(this) {
            if (btAudioHandoff != null || closed) return
            val handoff = BluetoothAudioHandoff(
                appContext, address,
                report = { debugLog(it) },
                onPlaying = { playing -> debugLog("Bluetooth A2DP playing=$playing") },
            )
            btAudioHandoff = handoff
            debugLog("bt_audio handoff attached peer=$address")
            handoff.start()
        }
    }

    private fun closeBtAudioHandoff() {
        val handoff = btAudioHandoff ?: return
        btAudioHandoff = null
        runCatching { handoff.close() }
        debugLog("bt_audio handoff closed")
    }

    private val sessionListener = object : AirPlaySessionListener {
        override fun onSessionActive(session: AirPlaySession) {
            if (activeSession !== session) BydNavigationOutputs.start(appContext)
            activeSession = session
            ensureBtAudioHandoff(session)

            wiredRetryCount.set(0)

            wiredStartWatchdogRetries.set(0)
            debugLog(
                "AirPlay session active controller=${session.controllerId ?: "unknown"} " +
                    "peer=${session.host}",
            )
            uiListener?.onSessionActive(session)
        }

        override fun onSessionEnded(session: AirPlaySession) {
            if (activeSession === session) {
                activeSession = null
                BydNavigationOutputs.endNow()
                closeBtAudioHandoff()
            }
            debugLog("AirPlay session ended peer=${session.host}")
            uiListener?.onSessionEnded(session)
        }

        override fun onTransportError(message: String) {
            debugLog("AirPlay transport error: $message")
            uiListener?.onTransportError(message)
        }

        override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
            debugLog(
                "AirPlay device info name=${info.name} deviceId=${info.deviceId} " +
                    "wifiMac=${info.wifiMac} model=${info.model}",
            )

            ensureBtAudioHandoff(session)
            uiListener?.onDeviceInfo(session, info)
        }

        override fun onHostUiRequested(session: AirPlaySession) {
            debugLog("CarPlay requested the car UI; opening the head-unit home screen")
            runCatching {
                appContext.startActivity(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure { debugLog("Car home screen could not open: ${it.javaClass.simpleName}") }
            uiListener?.onHostUiRequested(session)
        }

        override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {
            debugLog(
                "AirPlay command type=$type params=${params.keys.sorted().joinToString(",")}",
            )
            if (
                !closed &&
                activeSession === session &&
                isBluetoothHandoffCommand(type) &&
                wirelessHandoffRequested.compareAndSet(false, true)
            ) {
                wirelessHandoffRequestedAtMs = SystemClock.elapsedRealtime()
                debugLog(
                    "wireless CarPlay Bluetooth handoff requested; " +
                        "waiting for tunnel iAP2 readiness",
                )
                armWirelessHandoffWatchdog(wirelessGeneration.get())
                maybeCompleteWirelessHandoff()
            }
            uiListener?.onCommand(session, type, params)
        }

        override fun onDebugLog(message: String) {
            debugLog(message)
        }
    }

    fun attachUi(
        listener: AirPlaySessionListener,
        reportStatus: (CarPlayStatus) -> Unit,
    ) {
        uiListener = listener
        uiStatusReporter = reportStatus
        mainHandler.post {
            if (uiListener === listener) lastReportedStatus?.let(reportStatus)
        }
    }

    fun detachUi() {
        uiListener = null
        uiStatusReporter = null
    }

    fun isClosed(): Boolean = closed

    fun hasActiveAirPlayAttachment(): Boolean = airPlayServer?.isAttached() == true

    fun isWirelessSessionAlive(): Boolean =
        wirelessActiveReported.get() || wirelessDegradedActive.get() || wirelessEverActive.get()

    fun wirelessAutoRetryAttempt(): Int = wirelessRetryCount.get()

    private fun resetRenderedEpisode(reason: String) {
        val was = wirelessRenderedThisEpisode
        wirelessRenderedThisEpisode = false
        debugLog("wireless rendered flag reset reason=$reason was=$was")
    }

    fun start() {
        synchronized(this) {
            if (closed) return
        }
        wirelessRetryCount.set(0)

        resetRenderedEpisode("service-recreate")

        wirelessCredentialIssuedGeneration = -1

        wiredRetryCount.set(0)

        wiredStartWatchdogRetries.set(0)
        if (config.transport == CarPlayTransport.WIRED) {
            startWiredReceivers()
        }
        startMfi()
    }

    fun reconnectMfi() = synchronized(lifecycleLock) {
        if (closed) return
        closeMfiSession()
        startMfi()
    }

    fun reconnectIphone() = synchronized(lifecycleLock) {
        if (closed) return

        wirelessRetryCount.set(0)

        resetRenderedEpisode("user-reconnect")

        wiredRetryCount.set(0)

        wiredStartWatchdogRetries.set(0)
        if (mfiSession == null) {
            startMfi()
        } else if (config.transport == CarPlayTransport.WIRED) {
            startIphone()
        } else {
            restartWireless()
        }
    }

    fun sendTouch(contacts: List<AirPlayContact>, sticky: Boolean): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        val shouldStart = synchronized(touchLock) {
            enqueueTouchLocked(contacts, sticky)
            if (touchPumpRunning) {
                false
            } else {
                touchPumpRunning = true
                true
            }
        }
        if (!shouldStart) return true
        return try {
            touchExecutor.execute { pumpTouch(session) }
            true
        } catch (_: Exception) {
            synchronized(touchLock) { touchPumpRunning = false }
            false
        }
    }

    fun sendMediaButton(index: Int): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        return try {
            touchExecutor.execute { session.sendMedia(index) }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun requestSiri(): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        return try {
            touchExecutor.execute { session.invokeSiri() }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun enqueueTouchLocked(contacts: List<AirPlayContact>, sticky: Boolean) {
        if (sticky) {
            if (pendingTouch.size >= MAX_PENDING_TOUCH) {

                val head = pendingTouch.peekFirst()
                if (head != null && !head.sticky) {
                    pendingTouch.removeFirst()
                    touchDroppedCount++
                }
            }
            pendingTouch.addLast(PendingTouch(contacts, true))
            return
        }
        val tail = pendingTouch.peekLast()
        if (tail != null && !tail.sticky) {
            pendingTouch.removeLast()
            pendingTouch.addLast(PendingTouch(contacts, false))
            touchCoalescedCount++
        } else {
            pendingTouch.addLast(PendingTouch(contacts, false))
        }
    }

    private fun pumpTouch(session: AirPlaySession) {
        while (true) {
            val next = synchronized(touchLock) {
                if (closed || pendingTouch.isEmpty()) {
                    touchPumpRunning = false
                    null
                } else {
                    pendingTouch.removeFirst()
                }
            } ?: return
            try {

                val queueWaitNs = System.nanoTime() - next.enqueuedNs
                session.sendTouch(next.contacts, next.sticky, queueWaitNs)
                synchronized(touchLock) { touchSentCount++ }
            } catch (error: Exception) {
                debugLog("touch send failed", error)
            }
            logTouchStatsIfDue()
        }
    }

    private fun logTouchStatsIfDue() {
        val now = System.nanoTime()
        val line = synchronized(touchLock) {
            if (now - lastTouchStatsNs < TOUCH_STATS_INTERVAL_NS) return
            if (touchSentCount == 0 && touchCoalescedCount == 0 && touchDroppedCount == 0) {
                lastTouchStatsNs = now
                return
            }
            val message = "touch stats sent=$touchSentCount coalesced=$touchCoalescedCount " +
                "dropped=$touchDroppedCount pending=${pendingTouch.size}"
            touchSentCount = 0
            touchCoalescedCount = 0
            touchDroppedCount = 0
            lastTouchStatsNs = now
            message
        }
        debugLog(line)
    }

    @Volatile
    var onTeardownComplete: Runnable? = null

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }

        detachUi()
        BydNavigationOutputs.endNow()
        closeBtAudioHandoff()
        closeWiredReceivers()

        cancelReenumerationTimers()
        availabilityPollGeneration.incrementAndGet()
        wirelessGeneration.incrementAndGet()
        permissionPollGeneration += 1
        touchExecutor.shutdownNow()
        tunnelExecutor.shutdownNow()
        Thread(
            {
                try {
                    if (config.transport == CarPlayTransport.WIRED) {
                        closeBestEffort("wired stack") { closeWiredStack(reason = "controller-close") }

                        val activeSession = wiredUsbSession
                        wiredUsbSession = null
                        closeBestEffort("wired usb session") { activeSession?.close() }
                    } else {

                        val retained = retainedHotspot
                        if (retained != null) {
                            closeBestEffort("RetainedHotspot") { retained.first.close() }
                            retainedHotspot = null
                        }
                        closeBestEffort("wireless stack") { decide(WirelessDecision.CLOSE_STACK, WirelessSource.Close) }
                    }
                    closeBestEffort("MFi") { mfiSession?.close() }
                    mfiSession = null
                    closeBestEffort("location provider") { locationProvider?.close() }
                } finally {

                    usbHostExecutor.shutdownNow()
                    executor.shutdownNow()
                    try {
                        executor.awaitTermination(EXECUTOR_CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                        usbHostExecutor.awaitTermination(EXECUTOR_CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    teardownComplete.countDown()

                    onTeardownComplete?.let { callback ->
                        try {
                            callback.run()
                        } catch (_: Throwable) {
                        }
                    }
                }
            },
            "xcertplay-controller-teardown",
        ).apply {
            isDaemon = true
            start()
        }
    }

    fun awaitClosed(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        return try {
            teardownComplete.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun onRouteFrame(frame: com.shilapi.xcertplay.iap2.wire.Iap2Frame) {

        wiredControlLastRxAtNanos = System.nanoTime()
        BydNavigationOutputs.onFrame(frame)
    }

    private fun startMfi() {
        phase = Phase.MFI
        onStatus(CarPlayStatus.DiscoveringMfi)

        val offlineDirectory = java.io.File(appContext.filesDir, LocalMfiAuthenticationClient.DIRECTORY)
        openLocalMfi(offlineDirectory)
    }

    private fun openLocalMfi(directory: java.io.File) {
        debugLog("mfi discovery backend=LocalOffline remoteFallback=disabled")
        executor.execute {
            try {
                val signatures = AtomicInteger(0)
                val client = LocalMfiAuthenticationClient.load(directory) { size ->
                    debugLog("mfi local signature count=${signatures.incrementAndGet()} digestBytes=$size")
                }
                if (closed || phase != Phase.MFI) return@execute
                mfiSession = MfiSession(client, null)
                debugLog("mfi local offline ready protocolMajor=${client.protocolMajor()} certificateBytes=${client.readCertificate().size}")
                onStatus(CarPlayStatus.MfiReady)
                if (config.transport == CarPlayTransport.WIRED) startIphone() else startWireless()
            } catch (error: Throwable) {

                decide(WirelessDecision.FAIL, WirelessSource.Mfi, error = error)
            }
        }
    }

    private fun startWireless() {
        phase = Phase.WIRELESS
        wirelessHandoffRequested.set(false)
        wirelessTunnelReady.set(false)
        wirelessActiveReported.set(false)
        wirelessDegradedActive.set(false)
        wirelessDegradedAtMs = 0L
        wirelessHandoffRequestedAtMs = 0L
        wirelessEverActive.set(false)
        onStatus(CarPlayStatus.StartingHotspot)
        val generation = wirelessGeneration.incrementAndGet()
        executor.execute {
            runWireless(generation)
        }
    }

    private fun restartWireless() {

        wirelessStaleSessionBounce = false

        Thread(
            {

                decide(WirelessDecision.CLOSE_STACK, WirelessSource.Restart, keepHotspot = true)

                if (!config.usbBtDongle && !closed && wirelessZombieMode && wirelessRetryCount.get() >= 3) {
                    try {
                        val adapter = bluetoothAdapter
                        if (adapter?.isEnabled == true) {
                            debugLog("wireless local BT adapter reset begin (zombie recovery)")
                            adapter.disable()
                            SystemClock.sleep(1200)
                            adapter.enable()

                            var waited = 0
                            while (!adapter.isEnabled && waited < 8_000) {
                                SystemClock.sleep(250)
                                waited += 250
                            }
                            debugLog("wireless local BT adapter reset done waitedMs=$waited")
                        }
                    } catch (error: Throwable) {
                        debugLog("wireless local BT adapter reset failed: ${error.message}")
                    }
                }
                if (!closed) startWireless()
            },
            "xcertplay-wireless-restart",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun scheduleSlowAutoRetry(
        tag: String,
        canRun: () -> Boolean = { true },

        delayMs: Long = AUTO_RETRY_SLOW_INTERVAL_MILLIS,
        action: () -> Unit,
    ) {
        mainHandler.postDelayed({
            if (closed || !canRun()) return@postDelayed
            debugLog("$tag slow auto-retry tick after ${delayMs}ms")
            action()
        }, delayMs)
    }

    private fun runWireless(generation: Int) {
        try {
            debugLog("wireless bring-up generation=$generation starting")
            wirelessBringUpStartedAtMs = SystemClock.elapsedRealtime()
            decide(WirelessDecision.CLOSE_STACK, WirelessSource.BringupStart)
            if (closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get()) {
                return
            }

            val mfi = mfiSession?.client
                ?: throw IOException("MFi coprocessor client is unavailable")
            val hotspotInfo = startWirelessHotspot(generation)

            lastAdvertisedHotspotChannel = hotspotInfo.channel
            lastAdvertisedChannelObserved = !hotspotInfo.channelSource.startsWith("assumed")
            if (isStaleWirelessRun(generation)) {
                decide(WirelessDecision.CLOSE_STACK, WirelessSource.StaleHotspot)
                return
            }
            val startedHotspot = hotspot

            wirelessControlProof.begin(generation)
            wirelessMediaProof.begin(generation) {
                if (!isStaleWirelessRun(generation)) startedHotspot?.onCarPlayConfirmed()
            }
            val hostAddress = hotspotInfo.hostAddress
                ?: throw IOException(
                    "Wireless hotspot did not provide a usable host address",
                )
            if (
                hostAddress is Inet6Address &&
                (!hostAddress.isLinkLocalAddress || hostAddress.scopeId == 0)
            ) {
                throw IOException(
                    "Wireless hotspot link-local IPv6 address is not scoped",
                )
            }
            val hostAddressText = hostAddressText(hostAddress)

            hotspotStaSubnetPrefix = hotspotStaSubnetPrefixOf(hostAddress)
            val deviceIdentifier = hotspotInfo.bssid
                ?.takeUnless { it.equals(ADAPTER_ADDRESS_PLACEHOLDER, ignoreCase = true) }
                ?: airPlayConfig.deviceId

            val channelText = hotspotInfo.channel.takeIf { it > 0 }?.toString() ?: "auto"
            debugLog(
                "wireless hotspot backend=${hotspotInfo.backend.label} " +
                    "iface=${hotspotInfo.interfaceName ?: "unknown"} " +
                    "family=${if (hostAddress is Inet6Address) "IPv6" else "IPv4"} " +
                    "identitySource=${if (deviceIdentifier == hotspotInfo.bssid) "interface" else "saved"} " +
                    "host=$hostAddressText " +
                    "band=${hotspotInfo.bandLabel} " +
                    "channel=$channelText channelSource=${hotspotInfo.channelSource} " +
                    "frequency=${hotspotInfo.frequencyMHz?.toString() ?: "unknown"}MHz " +
                    "frequencySource=${hotspotInfo.frequencySource}",
            )
            onStatus(
                CarPlayStatus.HotspotReady(
                    ssid = hotspotInfo.ssid,
                    band = hotspotInfo.bandLabel,
                    channel = hotspotInfo.channel,
                    bssid = deviceIdentifier,
                    address = hostAddressText,
                    backend = hotspotInfo.backend.label,
                ),
            )
            onStatus(CarPlayStatus.WaitingForPairedIphone)

            val device = if (config.usbBtDongle) {
                null
            } else {
                val adapter = bluetoothAdapter
                    ?: throw IOException("Bluetooth adapter is unavailable")

                if (!isBluetoothEffectivelyEnabled(adapter)) {

                    if (!ensureBluetoothEnabled(adapter)) {
                        throw IOException("Bluetooth is not enabled")
                    }
                }
                selectWirelessBluetoothDevice(adapter)
            }
            val hostBluetoothMac = if (config.usbBtDongle) {
                UsbBtBootstrapStream.lastBdAddr
                    ?: com.shilapi.xcertplay.usbbt.UsbBtHost.localAddressSnapshot
                    ?: bluetoothAdapter?.let { accessoryBluetoothMac(it) }
                    ?: "unknown"
            } else {
                bluetoothAdapter?.let { accessoryBluetoothMac(it) } ?: "unknown"
            }
            debugLog(
                "wireless selected Bluetooth target name=${device?.name ?: "usb-dongle"} " +
                    "address=${device?.address ?: "dongle"} localBt=$hostBluetoothMac",
            )

            device?.address?.let(rememberWirelessBluetoothAddress)
            val wirelessAirPlayConfig = airPlayConfig.copy(
                deviceId = deviceIdentifier,
                btMac = hostBluetoothMac,
            )

            var effectiveWirelessAirPlayConfig = wirelessAirPlayConfig

            onStatus(CarPlayStatus.AttachingNetwork)
            startWirelessSampler(generation)
            val server = AirPlayTcpServer()
            when (
                val result = server.attach(
                    bindAddress = hostAddress,
                    config = wirelessAirPlayConfig,
                    identity = identity,
                    pairings = pairings,
                    mfi = mfi,
                    listener = wirelessSessionListener(generation),
                    media = media,

                    handshakeIdleTimeoutMillis = AIRPLAY_HANDSHAKE_ZERO_BYTE_TIMEOUT_MILLIS,
                )
            ) {
                is AirPlayTcpServer.AttachResult.Started -> {
                    airPlayServer = server

                    effectiveWirelessAirPlayConfig = wirelessAirPlayConfig.copy(port = result.port)
                }
                AirPlayTcpServer.AttachResult.AlreadyStarted ->
                    throw IOException("Wireless AirPlay transport is already attached")
                is AirPlayTcpServer.AttachResult.Failed ->
                    throw IOException(result.message)
            }
            if (effectiveWirelessAirPlayConfig.port != airPlayConfig.port) {
                debugLog(
                    "wireless AirPlay port fallback: ${airPlayConfig.port} occupied, " +
                        "using ${effectiveWirelessAirPlayConfig.port} (injected into 0x5703 + Bonjour)",
                )
            }
            debugLog(
                "wireless AirPlay listener attached bind=$hostAddressText " +
                    "port=${effectiveWirelessAirPlayConfig.port} (Bonjour advertisement uses the same port)",
            )

            if (isStaleWirelessRun(generation)) {
                decide(WirelessDecision.CLOSE_STACK, WirelessSource.StaleAttach)
                return
            }

            val bonjourClient = CarPlayBonjour(
                context = appContext,
                config = effectiveWirelessAirPlayConfig,
                identity = identity,
                advertisedHost = hostAddress.hostAddress,

                useInterfaceMdns = true,

                onDiagnostic = { line -> debugLog("wireless $line") },
                onEvent = { event -> debugLog("wireless bonjour: ${event.diagnosticSummary()}") },
            )
            bonjour = bonjourClient

            Thread(
                {
                    try {
                        bonjourClient.start()
                        if (isStaleWirelessRun(generation)) {
                            runCatching { bonjourClient.close() }
                            debugLog(
                                "wireless Bonjour async start done but generation stale; " +
                                    "closed gen=$generation",
                            )
                            return@Thread
                        }

                        if (hotspotInfo != null) {
                            val announcer = WirelessMdnsAnnouncer(
                                onDiagnostic = { line -> debugLog("wireless $line") },
                            ).also { wirelessMdnsAnnouncer = it }
                            announcer.attach(
                                WirelessMdnsAnnouncer.Params(
                                    bindAddress = hostAddress,
                                    instanceName = effectiveWirelessAirPlayConfig.deviceName,
                                    port = effectiveWirelessAirPlayConfig.port,
                                    txtRecords = CarPlayBonjourProtocol.airPlayTxtRecords(
                                        effectiveWirelessAirPlayConfig,
                                        identity,
                                    ),
                                ),
                            )
                            hotspotStaArpListener = { address -> announcer.addTarget(address) }
                            announcer.start()

                            logHotspotStaArp("mdns-announcer-start")
                            debugLog(
                                "wireless mdns unicast announcer started gen=$generation " +
                                    "bind=$hostAddressText instance=${effectiveWirelessAirPlayConfig.deviceName}",
                            )
                        }
                        debugLog(
                            "wireless Bonjour services started mode=interface (async) " +
                                "iface=${hotspotInfo.interfaceName ?: "unknown"} gen=$generation",
                        )
                    } catch (error: Throwable) {

                        if (bonjour === bonjourClient) bonjour = null
                        runCatching { bonjourClient.close() }
                        debugLog(
                            "wireless Bonjour 广播失败（非致命，继续蓝牙段）: " +
                                "${error.message} gen=$generation",
                        )
                    }
                },
                "xcertplay-bonjour-start",
            ).apply {
                isDaemon = true
                start()
            }
            if (isStaleWirelessRun(generation)) {
                decide(WirelessDecision.CLOSE_STACK, WirelessSource.StaleBonjour)
                return
            }

            onStatus(CarPlayStatus.ConnectingBluetooth)

            val socket = if (config.usbBtDongle) {
                null
            } else {
                openWirelessRfcommSocket(device!!)
            }
            wirelessLinkOpenedAtMs = SystemClock.elapsedRealtime()

            sdpFailureConsecutiveCount = 0
            debugLog("wireless RFCOMM connected address=${device?.address ?: "unknown"}")
            if (isStaleWirelessRun(generation)) {
                decide(WirelessDecision.CLOSE_STACK, WirelessSource.StaleRfcomm)
                return
            }

            val stream = if (config.usbBtDongle) {

                UsbBtBootstrapStream.open(context, config.usbBtDongleName) { msg -> debugLog(msg) }
            } else {
                BluetoothRfcommDuplexStream(socket!!)
            }.also {
                bluetoothStream = it

                bluetoothSocket = null
            }

            bluetoothLinkReadyGeneration = generation
            armFirstTcpWatchdog(
                generation,
                timeoutMillis = if (
                    Iap2WirelessControlClient.RELAY_TEST_ENABLED &&
                    config.wirelessHotspotMode == WirelessHotspotMode.RELAY
                ) {
                    RELAY_TEST_FIRST_TCP_TIMEOUT_MILLIS
                } else if (wirelessRenderedThisEpisode) {

                    FIRST_TCP_TIMEOUT_WARM_MILLIS
                } else {
                    FIRST_TCP_TIMEOUT_MILLIS
                },
                graceMillis = if (
                    !Iap2WirelessControlClient.RELAY_TEST_ENABLED &&
                    wirelessRenderedThisEpisode
                ) {
                    FIRST_TCP_GRACE_WARM_MILLIS
                } else {
                    FIRST_TCP_GRACE_MILLIS
                },
            )

            val btProbeMode = (generation - 1) % 3
            debugLog(
                "[BT-PROBE] mode=$btProbeMode " +
                    "(0=marker+wait 1=silent-wait 2=marker+initiate) gen=$generation",
            )
            val channel = Iap2Session.openWirelessProbe(
                stream,
                probeMode = btProbeMode,
                traceContext = "wireless-rfcomm",
                onTrace = ::debugLog,
            )
            debugLog("wireless iAP2 CSM channel opened over RFCOMM")
            if (isStaleWirelessRun(generation)) {
                decide(WirelessDecision.CLOSE_STACK, WirelessSource.StaleTunnel)
                return
            }
            val identification = config.identification.copy(
                wireless = Iap2WirelessIdentification(hostBluetoothMac, hotspotInfo.ssid),
            )
            val endpoint = Iap2WirelessCarPlayEndpoint(
                ssid = hotspotInfo.ssid,
                passphrase = hotspotInfo.passphrase,
                channel = hotspotInfo.channel,
                security = hotspotInfo.security,
                ipAddresses = listOf(hostAddressText),
                airPlayPort = effectiveWirelessAirPlayConfig.port,
                deviceIdentifier = deviceIdentifier,
                publicKey = identity.publicKeyHex,
                sourceVersion = airPlayConfig.sourceVersion,
                bssid = hotspotInfo.bssid,
            )
            wirelessIdentification = identification
            wirelessAirPlayEndpoint = endpoint
            media.setIapTunnelHandler(::startWirelessTunnelControl)

            val relayTestFakeCredential = if (
                config.wirelessHotspotMode == WirelessHotspotMode.RELAY
            ) {
                selectRelayTestFakeCredential(hotspotInfo.ssid)
            } else {
                null
            }

            if (wirelessActiveReported.get() || wirelessDegradedActive.get()) {
                debugLog("wireless Bluetooth iAP2 control starting (already active; keeping ACTIVE status)")
            } else {
                onStatus(CarPlayStatus.RunningWireless)
                debugLog("wireless Bluetooth iAP2 control starting")
            }

            val controlClient = Iap2WirelessControlClient(
                session = channel,
                mfi = Iap2MfiAuthenticationClient(mfi),
            )
            wirelessControlClient = controlClient

            val earlyRecovery = wirelessRetryCount.get() <= 1

            val credentialAnchorMillis = if (earlyRecovery) {
                if (config.wirelessHotspotMode.isManualHotspot) {
                    CREDENTIAL_JOIN_TIMEOUT_HOTSPOT_MILLIS
                } else {
                    CREDENTIAL_JOIN_TIMEOUT_FIRST_ATTEMPT_MILLIS
                }
            } else {
                CREDENTIAL_JOIN_TIMEOUT_MILLIS
            }

            val authSilenceMillis = if (earlyRecovery) {
                CREDENTIAL_AUTH_SILENCE_RECOVERY_MILLIS
            } else {
                Iap2WirelessControlClient.IAP2_AUTH_SILENCE_TIMEOUT_MILLIS
            }
            val result = controlClient.run(
                identification = identification,
                endpoint = endpoint,
                timeoutMillis = controlLoopTimeoutMillis(),
                locationProvider = locationProvider,
                onIncoming = ::onRouteFrame,
                onProgress = ::debugLog,

                phoneOnAirPlay = { (airPlayServer?.acceptedConnectionCount() ?: 0) > 0 },

                credentialJoinTimeoutMillis = credentialAnchorMillis,

                authSilenceTimeoutMillis = authSilenceMillis,
                phoneAuthenticated = { wirelessAuthenticated.get() },

                onCredentialSent = { beforeAirPlayTcp ->
                    CarPlayStageLog.credentialIssued(beforeAirPlayTcp)

                    logHotspotStaArp("credential-issued")

                    wirelessCredentialIssuedGeneration = generation
                },
                relayTestFakeCredential = relayTestFakeCredential,

                relayKickAfterResends = if (relayTestFakeCredential != null) 2 else -1,

                staAssociated = { hotspotStaAssociationState() },

                staAbsentWaitNanos = if (config.wirelessHotspotMode == WirelessHotspotMode.RELAY) {
                    RELAY_STA_ABSENT_WAIT_NANOS
                } else {
                    START_SESSION_STA_ABSENT_WAIT_NANOS
                },
            )

            wirelessControlClient = null
            if (isStaleWirelessRun(generation)) {
                decide(WirelessDecision.CLOSE_STACK, WirelessSource.StaleControl)
                return
            }
            when (result.terminal) {
                Iap2WirelessControlTerminal.CHANNEL_CLOSED -> {
                    debugLog(
                        "wireless RFCOMM EOF: iap2State=${result.stage} " +
                            "wirelessCarPlayAvailable=${result.wirelessCarPlayAvailableSeen} " +
                            "transportIdentifier=${result.transportNotificationSeen} " +
                            "carPlayStartSessions=${result.carPlayStartSessionsSent} " +
                            "postTransportConfigs=${result.postTransportWiFiConfigurationsSent} " +
                            "handoffRequested=${wirelessHandoffRequested.get()} " +
                            "tunnelReady=${wirelessTunnelReady.get()} " +
                            "wirelessActive=${wirelessActiveReported.get()}",
                    )
                    if (!wirelessActiveReported.get()) {

                        if (wirelessMediaProof.hasRenderedFrame(generation)) {
                            debugLog(
                                "wireless control plane closed but media is live; " +
                                    "degrading instead of tearing down " +
                                    "(handoffRequested=${wirelessHandoffRequested.get()} " +
                                    "tunnelReady=${wirelessTunnelReady.get()})",
                            )
                            completeWirelessHandoffDegraded(
                                generation,
                                handoffReason = "control-closed-media-alive",
                            )
                            return
                        }
                        val handoffInProgress = isWirelessHandoffInProgress(
                            handoffRequested = wirelessHandoffRequested.get(),
                            tunnelActive = wirelessTunnelChannel != null,
                            sessionActive = activeSession != null,
                        )
                        if (!handoffInProgress) {
                            throw CarPlayClassifiedException(
                                "Wireless CarPlay control channel closed before tunnel iAP2 ready",
                                CarPlayFailureClass.TunnelTimeout,
                            )
                        }
                        debugLog(
                            "wireless Bluetooth bootstrap closed during handoff; " +
                                "keeping the Wi-Fi AirPlay tunnel alive",
                        )
                    }
                }
                Iap2WirelessControlTerminal.TIMED_OUT ->

                    if (!wirelessActiveReported.get() && !wirelessDegradedActive.get()) {
                        onStatus(CarPlayStatus.ControlEnded)
                    }

                Iap2WirelessControlTerminal.AIRPLAY_STALLED ->
                    if (wirelessActiveReported.get()) {
                        throw IOException("wireless AirPlay stalled: no TCP after active session")
                    }

                Iap2WirelessControlTerminal.CREDENTIAL_NO_JOIN -> {
                    logHotspotStaArp("credential-no-join")
                    throw IOException(
                        "wireless credential anchor: iap2 first tcp timeout " +
                            "${credentialAnchorMillis}ms after 0x5703 " +
                            "(wifiConfigs=${result.wifiConfigurationsSent}, " +
                            "carPlayStarts=${result.carPlayStartSessionsSent}); " +
                            "restarting generation reason=credential-no-join",
                    )
                }

                Iap2WirelessControlTerminal.CREDENTIAL_NO_AUTH -> {
                    logHotspotStaArp("credential-no-auth")
                    CarPlayStageLog.credentialNoAuth()
                    throw IOException(
                        "wireless credential anchor: iap2 first tcp timeout " +
                            "(no 0x5702, no iAP2 tunnel auth, no first TCP) " +
                            "${authSilenceMillis}ms " +
                            "after control-plane ready " +
                            "(wifiConfigs=${result.wifiConfigurationsSent}, " +
                            "carPlayStarts=${result.carPlayStartSessionsSent}); " +
                            "restarting generation reason=credential-no-auth",
                    )
                }
            }
        } catch (error: Throwable) {
            if (closed || generation != wirelessGeneration.get()) {
                return
            }

            if (error !is Error && wirelessMediaProof.hasRenderedFrame(generation)) {
                debugLog(
                    "wireless control plane failed while media is live: " +
                        "${error.message}; degrading instead of tearing down",
                )
                if (!wirelessActiveReported.get()) {

                    val alreadyDegraded = wirelessDegradedActive.get()
                    completeWirelessHandoffDegraded(
                        generation,
                        handoffReason = "control-failed-media-alive",
                    )
                    if (alreadyDegraded) onStatus(CarPlayStatus.WirelessActive)
                }
            } else if (wirelessActiveReported.get() && error !is Error) {
                debugLog("wireless RFCOMM control ended after tunnel handoff: ${error.message}")
            } else {
                debugLog("wireless bring-up failed", error)

                val hotspotAddressPending = isHotspotAddressNotReady(error)
                lastWirelessFailureClass = when {
                    error is CarHotspotOffException -> "HOTSPOT_OFF"
                    hotspotAddressPending -> "HOTSPOT_ADDR_NOT_READY"
                    else -> wirelessFailureClass(error)
                }

                val retryable = isRetryableWirelessFailure(error)
                val keepHotspot = (retryable || hotspotAddressPending) &&
                    lastWirelessFailureClass != "IPHONE_ZOMBIE" &&
                    !wirelessStaleSessionBounce
                decide(WirelessDecision.CLOSE_STACK, WirelessSource.RunCatch, keepHotspot = keepHotspot)
                if (error is Error) throw error

                if (error is CarHotspotOffException || hotspotAddressPending) {

                    scheduleCarHotspotWait(generation)
                } else if (retryable) {
                    scheduleWirelessRetry(generation, error)
                } else {
                    decide(WirelessDecision.FAIL, WirelessSource.RunCatch, error = error)
                }
            }
        }
    }

    private fun isRetryableWirelessFailure(error: Throwable): Boolean {
        val message = error.message.orEmpty().lowercase()
        return RETRYABLE_WIRELESS_FAILURES.any { message.contains(it) }
    }

    private fun wirelessFailureClass(error: Throwable): String {
        val message = error.message.orEmpty().lowercase()

        if (message.contains("relay_unreachable") || message.contains("relay network") ||
            message.contains("relay client") || message.contains("wi-fi is off")
        ) {
            return "RELAY_CONFIG"
        }
        if (isRetryableWirelessFailure(error) &&
            (message.contains("iap2") || message.contains("eof") || message.contains("tunnel")) &&
            wirelessLinkOpenedAtMs != 0L
        ) {
            val sinceOpen = SystemClock.elapsedRealtime() - wirelessLinkOpenedAtMs
            if (sinceOpen < ZOMBIE_WINDOW_MILLIS) {
                return "IPHONE_ZOMBIE"
            }
        }
        val message2 = message
        return when {
            !isRetryableWirelessFailure(error) -> "OTHER"
            message2.contains("handoff") -> "HANDOFF_TIMEOUT"
            message2.contains("abort") -> "CONNECTION_ABORT"
            message2.contains("service discovery") || message2.contains("refused") -> "SERVICE_DISCOVERY_FAILED"
            message2.contains("iap2") || message2.contains("tunnel") -> "IAP2_LINK_ENDED"
            message2.contains("eof") -> "EOF"
            else -> "SOCKET_EXCEPTION"
        }
    }

    private fun scheduleCarHotspotWait(generation: Int, round: Int = 1) {

        if (round == 1) {
            onStatus(
                CarPlayStatus.RecoveryHint(CAR_HOTSPOT_WAIT_HINT, CarPlayStatus.RecoveryReason.HotspotOff),
            )
        }

        if (round <= 3 || round % 12 == 0) {
            debugLog(
                "car hotspot wait: round=$round not ready; " +
                    "poll in ${CAR_HOTSPOT_WAIT_POLL_MILLIS}ms (kind=hotspot-wait)",
            )
        }
        mainHandler.postDelayed({
            if (closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get()) {
                return@postDelayed
            }

            val apReady = CarHotspotStatus.isEnabled(appContext) != false ||
                CarHotspotStatus.hasDedicatedApInterface()
            if (!apReady) {
                scheduleCarHotspotWait(generation, round + 1)
                return@postDelayed
            }

            if (hotspotHostAddressReady() == false) {
                if (round <= 3 || round % 12 == 0) {
                    debugLog(
                        "car hotspot wait: round=$round AP ready but host address not on " +
                            "interface yet; keep waiting",
                    )
                }
                scheduleCarHotspotWait(generation, round + 1)
                return@postDelayed
            }
            val rawApState = CarHotspotStatus.rawState(appContext)
            debugLog(
                "car hotspot wait: ready after round=$round " +
                    "state=${rawApState ?: "unknown"}(${CarHotspotStatus.rawStateLabel(rawApState)}); " +
                    "resuming wireless bring-up",
            )
            restartWireless()
        }, CAR_HOTSPOT_WAIT_POLL_MILLIS)
    }

    private fun isHotspotAddressNotReady(error: Throwable): Boolean {
        if (!config.wirelessHotspotMode.isManualHotspot) return false
        val message = error.message.orEmpty().lowercase()
        return message.contains("eaddrnotavail") ||
            message.contains("cannot assign requested address")
    }

    private fun hotspotHostAddressReady(): Boolean? {
        if (!config.wirelessHotspotMode.isManualHotspot) return null
        val expected = lastHotspotInfo?.hostAddress?.hostAddress?.substringBefore('%')
            ?: return null
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var found = false
            while (interfaces.hasMoreElements() && !found) {
                val addresses = interfaces.nextElement().inetAddresses
                while (addresses.hasMoreElements()) {
                    val candidate = addresses.nextElement().hostAddress?.substringBefore('%')
                    if (candidate != null && candidate == expected) {
                        found = true
                        break
                    }
                }
            }
            found
        } catch (_: Throwable) {
            null
        }
    }

    private fun scheduleWirelessRetry(generation: Int, error: Throwable) {
        val attempt = wirelessRetryCount.incrementAndGet()
        if (wirelessRestartEpisodeStartedAtMs == 0L) {

            wirelessRestartEpisodeStartedAtMs = SystemClock.elapsedRealtime()
        }
        if (attempt > MAX_WIRELESS_RETRIES) {
            debugLog("wireless auto-retry exhausted after $MAX_WIRELESS_RETRIES attempts")
            decide(WirelessDecision.FAIL, WirelessSource.RetryExhausted, error = error)

            val renderedThisEpisode = wirelessRenderedThisEpisode

            val slowRound = if (renderedThisEpisode) wirelessSlowRetryRound.incrementAndGet() else 0
            val slowDelayMs = if (renderedThisEpisode) {
                WIRELESS_RETRY_DELAY_MAX_MILLIS * minOf(slowRound, 4)
            } else {
                AUTO_RETRY_SLOW_INTERVAL_MILLIS
            }
            debugLog(
                "wireless slow-retry cadence: " +
                    "kind=${if (renderedThisEpisode) "long-outage" else "slow-first-display"} " +
                    "round=$slowRound intervalMs=$slowDelayMs",
            )
            scheduleSlowAutoRetry(
                "wireless",
                { phase == Phase.WIRELESS && generation == wirelessGeneration.get() },
                slowDelayMs,
            ) { restartWireless() }
            return
        }
        val failureClass = lastWirelessFailureClass ?: wirelessFailureClass(error)
        lastWirelessFailureClass = null

        if (failureClass == "SERVICE_DISCOVERY_FAILED") {
            sdpFailureConsecutiveCount++
            if (sdpFailureConsecutiveCount == SDP_FAILURE_HINT_AFTER) {
                onStatus(
                    CarPlayStatus.RecoveryHint(
                        "蓝牙连接不稳定（车机侧服务发现失败，iPhone 侧服务仍在广播）；" +
                            "请稍候重试，或关闭再打开 iPhone 蓝牙",
                    ),
                )
            }
        }

        if (failureClass == "IPHONE_ZOMBIE") {
            wirelessZombieMode = true
        }
        val delayMs = if (wirelessStaleSessionBounce) {

            maxOf(STALE_SESSION_BOUNCE_DELAY_MILLIS, minOf(WIRELESS_RETRY_DELAY_BASE_MILLIS * attempt, WIRELESS_RETRY_DELAY_MAX_MILLIS))
        } else if (wirelessZombieMode) {
            when (attempt) {
                1, 2 -> ZOMBIE_FAST_RETRY_MILLIS
                else -> {
                    if (attempt == 3) {
                        onStatus(
                            CarPlayStatus.RecoveryHint(
                                "连接被 iPhone 立即断开，正在长间隔重试；若持续失败，请关开 iPhone 蓝牙后重试",
                            ),
                        )
                    }
                    if (attempt == 3) ZOMBIE_LONG_RETRY_1_MILLIS else ZOMBIE_LONG_RETRY_2_MILLIS
                }
            }
        } else {
            minOf(
                WIRELESS_RETRY_DELAY_BASE_MILLIS * attempt,
                WIRELESS_RETRY_DELAY_MAX_MILLIS,
            )
        }
        debugLog(
            "wireless link dropped (${error.message ?: error.javaClass.simpleName}) " +
                "class=$failureClass; " +
                "auto-retry $attempt/$MAX_WIRELESS_RETRIES " +
                "RESTART gen=$generation backoff=${delayMs}ms" +
                if (wirelessStaleSessionBounce) " stale-session-bounce" else "",
        )
        mainHandler.postDelayed(
            {
                if (
                    closed ||
                    phase != Phase.WIRELESS ||
                    generation != wirelessGeneration.get()
                ) {
                    return@postDelayed
                }
                restartWireless()
            },
            delayMs,
        )
    }

    private fun startWirelessTunnelControl(stream: BlockingDuplexByteStream): Boolean {
        if (closed) return false
        val generation = wirelessGeneration.get()
        val identification = wirelessIdentification ?: return false
        val endpoint = wirelessAirPlayEndpoint ?: return false
        val mfi = mfiSession?.client ?: return false
        debugLog("wireless type-130 tunnel data stream accepted")
        val channel = try {
            Iap2Session.openTunnel(
                stream,
                traceContext = "wireless-tunnel",
                onTrace = ::debugLog,
            )
        } catch (error: Throwable) {
            debugLog("Could not open the tunneled iAP2 link", error)
            return false
        }

        if (closed || generation != wirelessGeneration.get()) {
            closeBestEffort("stale tunneled iAP2 link") { channel.close() }
            return false
        }
        wirelessTunnelChannel = channel
        debugLog("wireless iAP2 tunnel control starting")
        return try {
            tunnelExecutor.execute {
                try {
                    val result = Iap2WirelessControlClient(
                        session = channel,
                        mfi = Iap2MfiAuthenticationClient(mfi),
                    ).run(
                        identification = identification,
                        endpoint = endpoint,
                        timeoutMillis = Iap2WirelessControlClient.NO_TIMEOUT_MILLIS,
                        locationProvider = locationProvider,
                        onReady = {
                            onWirelessTunnelReady(generation)
                        },
                        onIncoming = ::onRouteFrame,
                        onProgress = { message -> debugLog("iAP tunnel $message") },
                    )
                    if (closed || generation != wirelessGeneration.get()) return@execute
                    when (result.terminal) {
                        Iap2WirelessControlTerminal.TIMED_OUT ->
                            onStatus(CarPlayStatus.ControlEnded)
                        Iap2WirelessControlTerminal.CHANNEL_CLOSED ->

                            if (wirelessMediaProof.hasRenderedFrame(generation)) {
                                debugLog(
                                    "wireless iAP2 tunnel closed while media is live; " +
                                        "degrading instead of tearing down",
                                )
                                if (!wirelessActiveReported.get()) {
                                    completeWirelessHandoffDegraded(
                                        generation,
                                        handoffReason = "tunnel-closed-media-alive",
                                    )
                                }
                            } else {
                                onStatus(
                                    CarPlayStatus.Failed(
                                        "Wireless iAP2 tunnel closed",
                                        CarPlayFailureClass.TunnelTimeout,
                                    ),
                                )
                            }

                        Iap2WirelessControlTerminal.AIRPLAY_STALLED ->
                            onStatus(
                                CarPlayStatus.Failed(
                                    "Wireless iAP2 tunnel stalled",
                                    CarPlayFailureClass.TunnelTimeout,
                                ),
                            )

                        Iap2WirelessControlTerminal.CREDENTIAL_NO_JOIN,
                        Iap2WirelessControlTerminal.CREDENTIAL_NO_AUTH ->
                            onStatus(
                                CarPlayStatus.Failed(
                                    "Wireless iAP2 tunnel credential anchor timed out",
                                    CarPlayFailureClass.TunnelTimeout,
                                ),
                            )
                    }
                } catch (error: Throwable) {
                    if (!closed && generation == wirelessGeneration.get()) {

                        if (error !is Error && wirelessMediaProof.hasRenderedFrame(generation)) {
                            debugLog(
                                "tunneled iAP2 control failed while media is live: " +
                                    "${error.message}; degrading instead of tearing down",
                            )
                            if (!wirelessActiveReported.get()) {
                                completeWirelessHandoffDegraded(
                                    generation,
                                    handoffReason = "tunnel-failed-media-alive",
                                )
                            }
                        } else {
                            debugLog("tunneled iAP2 control failed", error)
                            onStatus(
                                CarPlayStatus.Failed(
                                    error.message ?: error.javaClass.simpleName,
                                    error.carPlayFailureClass(CarPlayFailureClass.TunnelTimeout),
                                ),
                            )
                        }
                    }
                } finally {
                    if (wirelessTunnelChannel === channel) wirelessTunnelChannel = null
                }
            }
            true
        } catch (error: Throwable) {
            if (wirelessTunnelChannel === channel) wirelessTunnelChannel = null
            closeBestEffort("tunneled iAP2 link") { channel.close() }
            debugLog("iAP2 tunnel executor rejected the link", error)
            false
        }
    }

    private fun wirelessSessionListener(generation: Int): AirPlaySessionListener =
        object : AirPlaySessionListener by sessionListener {

            override fun onControlConnectionAccepted(session: AirPlaySession) {
                if (isStaleWirelessRun(generation)) return

                CarPlayStageLog.airPlayTcpAccepted()

                lastAirPlayTcpAtElapsedMillisShared = SystemClock.elapsedRealtime()
                debugLog(
                    "wireless AirPlay TCP accepted; handoff anchor armed " +
                        "timeout=${WIRELESS_TCP_ANCHOR_TIMEOUT_MILLIS}ms gen=$generation",
                )
                armWirelessTcpAnchorWatchdog(generation)
            }

            override fun onSessionActive(session: AirPlaySession) {
                if (isStaleWirelessRun(generation)) return

                peerEndInvitationArmed.set(false)
                wirelessControlProof.activate(generation, session)
                wirelessMediaProof.activate(generation, session)
                sessionListener.onSessionActive(session)
            }

            override fun onSessionEnded(session: AirPlaySession) {
                if (isStaleWirelessRun(generation)) return
                wirelessControlProof.end(generation, session)
                wirelessMediaProof.end(generation, session)
                handlePreStreamEof(generation, session)

                if (wirelessActiveReported.get() || wirelessDegradedActive.get()) {
                    armPeerEndInvitation(generation)
                }
                sessionListener.onSessionEnded(session)
            }

            override fun onVideoFrameRendered(session: AirPlaySession) {
                if (isStaleWirelessRun(generation) || activeSession !== session) return
                wirelessMediaProof.rendered(generation, session)

                wirelessRenderedThisEpisode = true

                if (wirelessControlProof.hasAuthenticatedControl(generation)) {
                    wirelessMediaProof.confirm(generation)
                }

                if (
                    config.wirelessEarlyHandoffOnFrame &&
                    wirelessHandoffRequested.get() &&
                    !wirelessTunnelReady.get() &&
                    !wirelessActiveReported.get() &&
                    !wirelessDegradedActive.get()
                ) {
                    Thread(
                        { completeWirelessHandoffDegraded(generation, handoffReason = "airplay-frame") },
                        "xcertplay-wireless-early-handoff",
                    ).apply { isDaemon = true }.start()
                }
            }
        }

    private fun armPeerEndInvitation(generation: Int) {
        if (!peerEndInvitationArmed.compareAndSet(false, true)) return
        peerEndInvitationsSent.set(0)
        Thread(
            {
                val client = wirelessControlClient ?: run {
                    peerEndInvitationArmed.set(false)
                    return@Thread
                }
                var delayMillis = PEER_END_INVITATION_FIRST_DELAY_MILLIS
                while (true) {
                    try {
                        Thread.sleep(delayMillis)
                    } catch (interrupted: InterruptedException) {
                        return@Thread
                    }
                    if (closed || phase != Phase.WIRELESS) return@Thread
                    if (generation != wirelessGeneration.get()) return@Thread
                    if (activeSession != null) return@Thread
                    if (peerEndInvitationsSent.get() >= PEER_END_INVITATION_MAX_SENDS) {
                        debugLog(
                            "wireless peer-end recovery: $PEER_END_INVITATION_MAX_SENDS invitations unheeded " +
                                "→ restarting generation (vc304)",
                        )
                        restartWireless()
                        return@Thread
                    }
                    if (!client.sendCarPlayInvitation()) {
                        debugLog("wireless peer-end invitation failed (RFCOMM gone) → restarting generation (vc304)")
                        restartWireless()
                        return@Thread
                    }
                    val sent = peerEndInvitationsSent.incrementAndGet()
                    debugLog(
                        "wireless peer-end invitation #$sent sent (0x4301 after session ended)",
                    )
                    delayMillis = PEER_END_INVITATION_RETRY_DELAY_MILLIS
                }
            },
            "xcertplay-peer-end-invite",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun wiredSessionListener(): AirPlaySessionListener =
        object : AirPlaySessionListener by sessionListener {
            override fun onSessionActive(session: AirPlaySession) {
                wiredStreamSeen = true
                wiredEverStreamed = true
                wiredStreamedDeviceId = wiredOpenDeviceId

                ncmAvoidControlId = null
                sessionListener.onSessionActive(session)
            }

            override fun onVideoFrameRendered(session: AirPlaySession) {
                wiredStreamSeen = true
                wiredEverStreamed = true
                wiredStreamedDeviceId = wiredOpenDeviceId
                ncmAvoidControlId = null
                sessionListener.onVideoFrameRendered(session)
            }

            override fun onSiriAudioStall(session: AirPlaySession) {
                if (closed || activeSession !== session) return
                debugLog("siri audio stall recovery: closing session to re-establish media stream")
                onStatus(
                    CarPlayStatus.RecoveryHint("Siri 后音频未恢复，正在自动重建会话（约 5 秒）"),
                )
                session.close()
            }
        }

    private fun handlePreStreamEof(generation: Int, session: AirPlaySession) {
        if (closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get()) return
        if (wirelessActiveReported.get() || wirelessDegradedActive.get()) return
        if (wirelessMediaProof.hasRenderedFrame(generation)) return
        val reason = session.lastCloseReason.lowercase()
        if (!reason.contains("eof") && !reason.contains("decrypt failed")) return
        preStreamEofCount++
        debugLog(
            "wireless pre-stream control EOF #$preStreamEofCount " +
                "(reason=${session.lastCloseReason} activeStreams=${session.activeStreams.size})",
        )
        if (preStreamEofCount < PRE_STREAM_EOF_RESTART_THRESHOLD) return
        preStreamEofCount = 0
        debugLog(
            "wireless pre-stream EOF x$PRE_STREAM_EOF_RESTART_THRESHOLD; " +
                "failing generation=$generation for full restart",
        )
        Thread(
            {
                if (closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get()) return@Thread

                decide(WirelessDecision.CLOSE_STACK, WirelessSource.PreStreamEof, keepHotspot = true)
                scheduleWirelessRetry(generation, IOException("pre-stream control peer EOF (pair-verify loop)"))
            },
            "xcertplay-prestream-eof",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun onWirelessTunnelReady(generation: Int) {
        if (
            closed ||
            phase != Phase.WIRELESS ||
            generation != wirelessGeneration.get()
        ) {
            return
        }
        wirelessTunnelReady.set(true)
        wirelessAuthenticated.set(true)
        wirelessControlProof.authenticated(generation)

        if (wirelessMediaProof.hasRenderedFrame(generation)) {
            wirelessMediaProof.confirm(generation)
        }
        debugLog(
            "wireless iAP2 tunnel ready; " +
                "handoffRequested=${wirelessHandoffRequested.get()}",
        )
        maybeCompleteWirelessHandoff()
    }

    private fun maybeCompleteWirelessHandoff() {
        if (!wirelessHandoffRequested.get() || !wirelessTunnelReady.get()) return
        if (!wirelessActiveReported.compareAndSet(false, true)) return
        wirelessEverActive.set(true)
        val generation = wirelessGeneration.get()
        val attempt = wirelessRetryCount.getAndSet(0)
        wirelessSlowRetryRound.set(0)

        wirelessZombieMode = false

        preStreamEofCount = 0

        if (lastAdvertisedChannelObserved) {
            ConfirmedChannelMemory.remember(
                context,
                if (config.wirelessHotspotMode == WirelessHotspotMode.RELAY) {
                    ConfirmedChannelMemory.ROLE_RELAY
                } else {
                    ConfirmedChannelMemory.ROLE_CAR
                },
                lastAdvertisedHotspotChannel,
            )
        } else {
            debugLog(
                "wireless channel memory skipped: advertised=${lastAdvertisedHotspotChannel} " +
                    "is a default (assumed), not an observed value",
            )
        }
        logWirelessSessionActive(generation, attempt)
        Thread(
            {
                if (
                    closed ||
                    phase != Phase.WIRELESS ||
                    generation != wirelessGeneration.get()
                ) {
                    return@Thread
                }
                debugLog("wireless handoff ready; closing Bluetooth bootstrap transport")
                closeBluetoothBootstrapTransport()
                onStatus(CarPlayStatus.WirelessActive)
            },
            "xcertplay-wireless-handoff",
        ).apply {
            isDaemon = true
            start()
        }
    }

    fun notifyWirelessMediaStall() {
        val generation = wirelessGeneration.get()
        Thread(
            {
                if (closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get()) {
                    return@Thread
                }

                if (
                    !wirelessActiveReported.get() &&
                    !wirelessDegradedActive.get() &&
                    !wirelessMediaProof.hasRenderedFrame(generation)
                ) {
                    return@Thread
                }

                if (!mediaStallRecoveryInFlight.compareAndSet(false, true)) return@Thread
                try {
                    debugLog("wireless media stall watchdog: video silent with session active; recovering")
                    val error = IOException("wireless media stall: no video packets while session active")
                    lastWirelessFailureClass = wirelessFailureClass(error)
                    decide(WirelessDecision.CLOSE_STACK, WirelessSource.MediaStall, keepHotspot = true)
                    if (isRetryableWirelessFailure(error)) {
                        scheduleWirelessRetry(generation, error)
                    } else {
                        decide(WirelessDecision.FAIL, WirelessSource.MediaStall, error = error)
                    }
                } finally {
                    mediaStallRecoveryInFlight.set(false)
                }
            },
            "xcertplay-media-stall",
        ).apply { isDaemon = true; start() }
    }

    private fun startWirelessStaWatch(generation: Int) {
        if (staWatchGeneration.get() == generation) return
        staWatchGeneration.set(generation)
        Thread(
            {
                var absentSinceMs = 0L
                while (true) {
                    try {
                        Thread.sleep(STA_WATCH_INTERVAL_MILLIS)
                    } catch (interrupted: InterruptedException) {
                        return@Thread
                    }
                    if (closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get()) {
                        return@Thread
                    }
                    val associated = hotspotStaArpState() ?: return@Thread
                    if (associated) {
                        absentSinceMs = 0L
                        continue
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (absentSinceMs == 0L) {
                        absentSinceMs = now
                        continue
                    }
                    if (now - absentSinceMs < STA_ABSENT_CONFIRM_MILLIS) continue
                    if (
                        !wirelessActiveReported.get() &&
                        !wirelessDegradedActive.get() &&
                        !wirelessMediaProof.hasRenderedFrame(generation)
                    ) {
                        return@Thread
                    }

                    if (!mediaStallRecoveryInFlight.compareAndSet(false, true)) return@Thread
                    try {
                        debugLog(
                            "wireless sta watch: iPhone gone from hotspot subnet for " +
                                "${now - absentSinceMs}ms; recovering",
                        )
                        val error = IOException("wireless sta gone: iPhone left the car network")
                        lastWirelessFailureClass = wirelessFailureClass(error)
                        decide(WirelessDecision.CLOSE_STACK, WirelessSource.StaWatch, keepHotspot = true)
                        if (isRetryableWirelessFailure(error)) {
                            scheduleWirelessRetry(generation, error)
                        } else {
                            decide(WirelessDecision.FAIL, WirelessSource.StaWatch, error = error)
                        }
                    } finally {
                        mediaStallRecoveryInFlight.set(false)
                    }
                    return@Thread
                }
            },
            "xcertplay-sta-watch",
        ).apply { isDaemon = true; start() }
    }

    private fun armWirelessHandoffWatchdog(generation: Int) {
        mainHandler.postDelayed(
            {
                if (
                    closed ||
                    phase != Phase.WIRELESS ||
                    generation != wirelessGeneration.get() ||
                    !wirelessHandoffRequested.get() ||
                    wirelessActiveReported.get() ||

                    wirelessEverActive.get()
                ) {
                    return@postDelayed
                }
                debugLog("wireless handoff timed out waiting for tunnel iAP2 readiness")
                Thread(
                    {
                        if (
                            closed ||
                            phase != Phase.WIRELESS ||
                            generation != wirelessGeneration.get() ||
                            wirelessActiveReported.get() ||
                            wirelessEverActive.get()
                        ) {
                            return@Thread
                        }

                        if (wirelessMediaProof.hasRenderedFrame(generation)) {
                            completeWirelessHandoffDegraded(
                                generation,
                                handoffReason = "watchdog-timeout",
                            )
                            return@Thread
                        }

                        val error = CarPlayClassifiedException(
                            "Wireless CarPlay handoff timed out",
                            CarPlayFailureClass.TunnelTimeout,
                        )
                        lastWirelessFailureClass = wirelessFailureClass(error)
                        decide(WirelessDecision.CLOSE_STACK, WirelessSource.HandoffWatchdog)
                        if (isRetryableWirelessFailure(error)) {
                            scheduleWirelessRetry(generation, error)
                        } else {
                            decide(WirelessDecision.FAIL, WirelessSource.HandoffWatchdog, error = error)
                        }
                    },
                    "xcertplay-wireless-handoff-timeout",
                ).apply {
                    isDaemon = true
                    start()
                }
            },
            WIRELESS_HANDOFF_TIMEOUT_MILLIS,
        )
    }

    private fun armWirelessTcpAnchorWatchdog(generation: Int) {

        if (wirelessHandoffRequested.get()) return
        mainHandler.postDelayed(
            {
                if (
                    closed ||
                    phase != Phase.WIRELESS ||
                    generation != wirelessGeneration.get() ||
                    wirelessHandoffRequested.get() ||
                    wirelessActiveReported.get() ||
                    wirelessDegradedActive.get() ||
                    wirelessEverActive.get()
                ) {
                    return@postDelayed
                }
                Thread(
                    {
                        if (
                            closed ||
                            phase != Phase.WIRELESS ||
                            generation != wirelessGeneration.get() ||
                            wirelessHandoffRequested.get() ||
                            wirelessActiveReported.get() ||
                            wirelessDegradedActive.get() ||
                            wirelessEverActive.get()
                        ) {
                            return@Thread
                        }
                        if (!wirelessMediaProof.hasRenderedFrame(generation)) {
                            debugLog(
                                "wireless handoff anchor: TCP up ${WIRELESS_TCP_ANCHOR_TIMEOUT_MILLIS}ms " +
                                    "without disableBluetooth or rendered frame; " +
                                    "leaving recovery to existing chains gen=$generation",
                            )
                            return@Thread
                        }
                        debugLog(
                            "wireless handoff anchor: frames rendered but no disableBluetooth " +
                                "within ${WIRELESS_TCP_ANCHOR_TIMEOUT_MILLIS}ms; " +
                                "completing degraded reason=tcp-anchor gen=$generation",
                        )
                        completeWirelessHandoffDegraded(generation, handoffReason = "tcp-anchor")
                    },
                    "xcertplay-wireless-tcp-anchor",
                ).apply {
                    isDaemon = true
                    start()
                }
            },
            WIRELESS_TCP_ANCHOR_TIMEOUT_MILLIS,
        )
    }

    private fun completeWirelessHandoffDegraded(generation: Int, handoffReason: String) {

        if (!wirelessDegradedActive.compareAndSet(false, true)) return
        wirelessEverActive.set(true)

        val attempt = wirelessRetryCount.getAndSet(0)
        wirelessSlowRetryRound.set(0)
        wirelessZombieMode = false
        preStreamEofCount = 0
        wirelessDegradedAtMs = SystemClock.elapsedRealtime()
        logWirelessSessionActive(generation, attempt, degraded = true, handoffReason = handoffReason)
        debugLog(
            "handoff degraded: keeping Bluetooth iAP2 + Wi-Fi A/V " +
                "(hasRenderedFrame, no type-130 iAP2 tunnel, reason=$handoffReason) " +

                "note=expected(experimental-MFi-identity; control-on-BT, media-on-WiFi)",
        )
        onStatus(CarPlayStatus.WirelessActive)
    }

    private fun armFirstTcpWatchdog(
        generation: Int,
        timeoutMillis: Long = FIRST_TCP_TIMEOUT_MILLIS,

        graceMillis: Long = FIRST_TCP_GRACE_MILLIS,
    ) {
        mainHandler.postDelayed(
            {
                if (
                    closed ||
                    phase != Phase.WIRELESS ||
                    generation != wirelessGeneration.get() ||

                    bluetoothLinkReadyGeneration != generation ||
                    wirelessActiveReported.get() ||
                    wirelessDegradedActive.get() ||

                    wirelessHandoffRequested.get()
                ) {
                    return@postDelayed
                }
                val accepted = airPlayServer?.acceptedConnectionCount() ?: 0
                if (accepted > 0) return@postDelayed
                debugLog(
                    "first TCP watchdog: no iPhone connection within " +
                        "${timeoutMillis}ms; failing generation=$generation",
                )

                val relaySuspect =
                    config.transport == CarPlayTransport.WIRELESS &&
                        config.wirelessHotspotMode == WirelessHotspotMode.RELAY

                onStatus(
                    CarPlayStatus.RecoveryHint(
                        if (relaySuspect) {
                            "连接停滞：请打开 iPhone 的 WLAN 开关（若已开请关闭再打开）；中继热点无互联网，iPhone 入网会等确认——请在「无线局域网」页点进该热点并选「仍要加入」，正在自动重试"
                        } else {
                            "连接停滞：车机热点无互联网，iPhone 入网较慢——请在 iPhone「无线局域网」页点进车机热点，看到「无互联网连接」时选「仍要加入」，正在自动重试"
                        },
                    ),
                )
                if (relaySuspect) {
                    debugLog(
                        "backend=relay join-stagnation: credential sent but 0 TCP within window " +
                            "(top suspect: iPhone WLAN off / join not happened)",
                    )
                }

                val effectiveGraceMillis = if (
                    !relaySuspect &&
                    wirelessCredentialIssuedGeneration == generation &&
                    config.wirelessHotspotMode.isManualHotspot
                ) {
                    FIRST_TCP_GRACE_CREDENTIAL_MILLIS
                } else {
                    graceMillis
                }
                mainHandler.postDelayed(
                    {
                        if (
                            closed ||
                            phase != Phase.WIRELESS ||
                            generation != wirelessGeneration.get() ||
                            wirelessActiveReported.get() ||
                            wirelessDegradedActive.get() ||
                            wirelessHandoffRequested.get()
                        ) {
                            return@postDelayed
                        }
                        val graceAccepted = airPlayServer?.acceptedConnectionCount() ?: 0
                        if (graceAccepted > 0) {
                            debugLog(
                                "first TCP watchdog: connection arrived during grace window; " +
                                    "continuing generation=$generation",
                            )
                            return@postDelayed
                        }
                        debugLog(
                            "first TCP watchdog: still 0 TCP after ${timeoutMillis}ms+" +
                                "${effectiveGraceMillis}ms grace; failing generation=$generation " +
                                "credentialIssued=${wirelessCredentialIssuedGeneration == generation} " +
                                "manualHotspot=${config.wirelessHotspotMode.isManualHotspot}",
                        )
                        Thread(
                            {
                                if (closed || generation != wirelessGeneration.get()) return@Thread
                                if (!relaySuspect) {

                                    debugLog(
                                        "first TCP timeout: bouncing Bluetooth bootstrap to clear " +
                                            "stale iPhone CarPlay session",
                                    )
                                    wirelessStaleSessionBounce = true
                                    closeBluetoothBootstrapTransport()
                                }

                                decide(WirelessDecision.CLOSE_STACK, WirelessSource.FirstTcp, keepHotspot = true)

                                logHotspotStaArp("first-tcp-timeout")
                                decide(WirelessDecision.FAIL, WirelessSource.FirstTcp, error =
                                    IOException(
                                        (if (relaySuspect) {
                                            "First TCP timeout (relay): iPhone never connected over the relay Wi-Fi " +
                                                "(iPhone WLAN off / join not happened; AP isolation secondary)"
                                        } else {
                                            "First TCP timeout: iPhone never connected to the car network " +
                                                "(stale mDNS cache / Wi-Fi not joined / AP isolation)"
                                        }),
                                    ),
                                    failureClass = CarPlayFailureClass.CredTimeout,
                                )
                            },
                            "xcertplay-first-tcp-timeout",
                        ).apply {
                            isDaemon = true
                            start()
                        }
                    },
                    effectiveGraceMillis,
                )
            },
            timeoutMillis,
        )
    }

    @Synchronized
    private fun closeBluetoothBootstrapTransport() {
        val activeStream = bluetoothStream
        bluetoothStream = null

        if (activeStream != null) {
            closeBestEffort("wireless RFCOMM stream") { activeStream.close() }
            bluetoothSocket = null
            return
        }
        val activeSocket = bluetoothSocket
        bluetoothSocket = null
        if (activeSocket != null) closeBestEffort("wireless Bluetooth socket") { activeSocket.close() }
    }

    private fun startWirelessHotspot(generation: Int): WirelessHotspotInfo {

        retainedHotspot?.let { (manager, info) ->
            val addrValid = if (info.backend == WirelessHotspotBackend.MANUAL_HOTSPOT ||
                info.backend == WirelessHotspotBackend.WIFI_P2P) {
                hotspotAddressValidity(info)
            } else {
                "unknown"
            }
            if (addrValid == "stale") {
                retainedHotspot = null

                debugLog(
                    "wireless hotspot reuse dropped: stale address gen=$generation " +
                        "iface=${info.interfaceName ?: "unknown"} addrValid=stale",
                )
                closeBestEffort("stale wireless hotspot") { manager.close() }
            } else if (addrValid == "unknown" && !hotspotInterfacePresent(info)) {

                retainedHotspot = null
                debugLog(
                    "wireless hotspot reuse dropped: unknown+iface-down gen=$generation " +
                        "iface=${info.interfaceName ?: "unknown"} addrValid=unknown",
                )
                closeBestEffort("unknown wireless hotspot with iface down") { manager.close() }
            } else {
                retainedHotspot = null
                hotspot = manager
                lastHotspotInfo = info
                debugLog(
                    "wireless hotspot reused from previous generation ssid=${info.ssid} " +
                        "host=${info.hostAddress?.let(::hostAddressText) ?: "unknown"}",
                )
                observeHotspotIdentity("reuse", generation, info, addrValid)
                return info
            }
        }
        val hotspotMode = config.wirelessHotspotMode

        if (hotspotMode == WirelessHotspotMode.WIFI_P2P) {
            return startP2pHotspot(generation, "mode selected")
        }
        if (
            hotspotMode.isManualHotspot &&
            CarHotspotStatus.isEnabled(appContext) == false
        ) {

            val rawApState = CarHotspotStatus.rawState(appContext)
            debugLog("car hotspot AP state=${rawApState ?: "unknown"}(${CarHotspotStatus.rawStateLabel(rawApState)})")

            if (!CarHotspotStatus.hasDedicatedApInterface()) {

                throw CarHotspotOffException(
                    "The car hotspot is off. Turn it on in the car settings and connect again.",
                )
            }
            debugLog("car hotspot state check overridden by live AP interface (OEM state semantics)")
        }
        val manager: WirelessHotspotManager = if (hotspotMode == WirelessHotspotMode.RELAY) {
            RelayClientManager(
                context = appContext,
                ssid = config.manualHotspotSsid
                    ?: throw IOException("Relay SSID is not configured"),
                passphrase = config.manualHotspotPassphrase.orEmpty(),
                onDiagnostic = ::debugLog,
            )
        } else {

            maybeKickTwoPointFourStation()

            val familyVerdict = NetworkFamilyGuard.effectiveVerdict()
            val ipv6Forbidden = familyVerdict.familyClass == NetworkFamilyClass.IPV4_ONLY
            debugLog("wireless family guard ${familyVerdict.describe()}")
            ManualHotspotManager(
                context = appContext,
                ssid = config.manualHotspotSsid
                    ?: throw IOException("Manual hotspot SSID is not configured"),
                passphrase = config.manualHotspotPassphrase.orEmpty(),
                band = config.manualHotspotBand,
                channel = config.manualHotspotChannel,
                security = config.manualHotspotSecurity,
                preferIpv4 = ipv6Forbidden || hotspotMode == WirelessHotspotMode.MANUAL_IPV4,
                onDiagnostic = ::debugLog,
            )
        }
        hotspot = manager
        return try {
            val info = manager.start(HOTSPOT_START_TIMEOUT_MILLIS)

            debugLog(
                "wireless family guard iface " +
                    NetworkFamilyGuard.classifyInterface(info.interfaceName).describe(),
            )

            val rememberedChannel = ConfirmedChannelMemory.recall(
                appContext,
                if (hotspotMode == WirelessHotspotMode.RELAY) {
                    ConfirmedChannelMemory.ROLE_RELAY
                } else {
                    ConfirmedChannelMemory.ROLE_CAR
                },
            )
            debugLog(
                "credential channel=${info.channel} mem=$rememberedChannel " +
                    "backend=${info.backend}",
            )
            lastHotspotInfo = info

            observeHotspotIdentity("fresh", generation, info, "unknown")
            info
        } catch (failure: Exception) {
            if (hotspot === manager) hotspot = null
            closeBestEffort(hotspotMode.name) { manager.close() }
            if (isStaleWirelessRun(generation)) throw failure
            throw IOException(
                "Could not establish ${hotspotMode.name} hotspot: " +
                    (failure.message ?: failure.javaClass.simpleName),
                failure,
            )
        }
    }

    private fun startP2pHotspot(generation: Int, cause: String): WirelessHotspotInfo {
        val manager = try {
            WifiP2pGroupManager(appContext, ::debugLog)
        } catch (unavailable: Exception) {

            throw IOException("Wi-Fi P2P is unavailable on this ROM: " +
                (unavailable.message ?: unavailable.javaClass.simpleName), unavailable)
        }
        hotspot = manager
        return try {
            val info = manager.start(P2P_FALLBACK_START_TIMEOUT_MILLIS)
            debugLog(
                "wifi-p2p fallback ready ($cause) ssid=${info.ssid} channel=${info.channel} " +
                    "host=${info.hostAddress?.let(::hostAddressText) ?: "unknown"} " +
                    "iface=${info.interfaceName ?: "unknown"}",
            )
            lastHotspotInfo = info
            info
        } catch (failure: Exception) {
            if (hotspot === manager) hotspot = null
            closeBestEffort("wifi-p2p-fallback") { manager.close() }
            if (isStaleWirelessRun(generation)) throw failure
            throw IOException(
                "Wi-Fi P2P fallback failed: ${failure.message ?: failure.javaClass.simpleName}",
                failure,
            )
        }
    }

    private fun isStaleWirelessRun(generation: Int): Boolean =
        closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get()

    private fun selectRelayTestFakeCredential(currentSsid: String): Pair<String, String> {
        val fakePassphrase = randomTestPassphrase()
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val candidates = wifiManager?.scanResults
            .orEmpty()
            .mapNotNull { it.SSID?.takeIf(String::isNotBlank) }
            .filter { it != currentSsid }
            .distinct()
        return if (candidates.isNotEmpty()) {
            debugLog(
                "[RELAY-TEST] fake ssid from scan cache: $candidates -> ${candidates.first()}",
            )
            candidates.first() to fakePassphrase
        } else {

            val fallback = "DiPlayTest-" + (1000 + java.util.Random().nextInt(9000))
            debugLog(
                "[RELAY-TEST] scan cache empty -> nonexistent fake ssid=$fallback " +
                    "(branch: scan-miss)",
            )
            fallback to fakePassphrase
        }
    }

    private fun randomTestPassphrase(): String {
        val chars = "abcdefghjkmnpqrstuvwxyz23456789"
        val random = java.util.Random()
        val builder = StringBuilder(10)
        repeat(10) { builder.append(chars[random.nextInt(chars.length)]) }
        return builder.toString()
    }

    private fun selectWirelessBluetoothDevice(adapter: BluetoothAdapter): BluetoothDevice {

        var bonded: Collection<BluetoothDevice> = adapter.bondedDevices.orEmpty()
        if (bonded.isEmpty()) {
            val fallback = BondedDevicesResolver.resolveDevices(adapter) { debugLog(it) }
            debugLog("wireless Bluetooth adapter bonded empty; root-config fallback=${fallback.size} devices")
            bonded = fallback
        }
        config.wirelessBluetoothDeviceAddress?.let { selected ->
            return bonded.firstOrNull { it.address.equals(selected, ignoreCase = true) }
                ?: throw IOException("The selected iPhone is no longer paired. Choose it again in DiPlay.")
        }
        val nameMatchedIPhones = bonded.filter { device ->
            device.name?.contains("iPhone", ignoreCase = true) == true
        }

        val iPhones = bonded.filter { device ->
            device.name?.contains("iPhone", ignoreCase = true) == true ||
                hasCachedIap2Uuid(device)
        }
        if (iPhones.size != nameMatchedIPhones.size) {
            debugLog(
                "wireless Bluetooth iPhone filter widened by iap2-uuid: " +
                    "byName=${nameMatchedIPhones.size} withUuid=${iPhones.size}",
            )
        }

        if (iPhones.size == 1) return iPhones.single()
        val directlyConnectedIPhones = iPhones.filter(::isBluetoothDeviceConnected)
        Log.i(
            IphoneCarPlayConfiguration.TAG,
            "wireless Bluetooth bondedIPhones=${iPhones.size} " +
                "directlyConnected=${directlyConnectedIPhones.size}",
        )
        val connectedIPhones = if (directlyConnectedIPhones.isNotEmpty()) {
            directlyConnectedIPhones
        } else {
            val connectedAddresses = connectedBluetoothDevices(adapter).mapTo(mutableSetOf()) {
                it.address
            }
            iPhones.filter { it.address in connectedAddresses }
        }
        if (connectedIPhones.size == 1) return connectedIPhones.single()

        if (connectedIPhones.isEmpty()) {
            val remembered = config.wirelessBluetoothLastGoodAddress?.let { address ->
                iPhones.firstOrNull { it.address.equals(address, ignoreCase = true) }
            }
            if (remembered != null) {
                debugLog(
                    "wireless Bluetooth ambiguous (none connected); falling back to " +
                        "last-good address=${remembered.address} name=${remembered.name ?: "unknown"}",
                )
                return remembered
            }
        }
        if (connectedIPhones.size > 1) {
            throw IOException(
                "Multiple connected iPhones found: " +
                    connectedIPhones.joinToString { "${it.name ?: "iPhone"} (${it.address})" },
            )
        }
        if (iPhones.size == 1) return iPhones.single()
        if (iPhones.size > 1) {
            throw IOException(
                "Multiple bonded iPhones found and none is currently connected; " +
                    "connect one iPhone and retry",
            )
        }
        if (bonded.size == 1) return bonded.single()
        throw IOException(
            "No unambiguous bonded iPhone found; pair one iPhone and retry",
        )
    }

    private fun openWirelessRfcommSocket(device: BluetoothDevice): BluetoothSocket {

        val adapter = bluetoothAdapter
        val stateResult = runCatching { adapter?.state }
        val addressResult = runCatching { adapter?.address }
        val state = stateResult.getOrNull()
        val localAddress = addressResult.getOrNull()
        debugLog(
            "wireless RFCOMM precheck adapterState=$state" +
                " localAddress=${if (addressResult.isSuccess) localAddress else "<unreadable>"}",
        )
        if (adapter != null && state != null && state != BluetoothAdapter.STATE_ON) {
            throw IOException(
                "bluetooth adapter not on: state=$state; " +
                    "本机蓝牙未开启，请打开车机蓝牙后重试",
            )
        }
        if (adapter != null && addressResult.isSuccess &&
            (localAddress.isNullOrBlank() || localAddress == "00:00:00:00:00:00")
        ) {
            throw IOException(
                "bluetooth adapter half-dead: getAddress()=$localAddress while state=$state; " +
                    "本机蓝牙适配器未真正初始化（MAC 为空/全零）——系统蓝牙栈异常，" +
                    "请检查系统蓝牙或重启车机后重试",
            )
        }

        if (RFCOMM_PROBE_BEFORE_CONNECT) sdpProbeAsync(device)

        if (bluetoothAdapter?.isDiscovering == true) {
            debugLog("wireless RFCOMM canceling discovery before connect")
            runCatching { bluetoothAdapter?.cancelDiscovery() }
            runCatching { Thread.sleep(DISCOVERY_CANCEL_SETTLE_MILLIS) }
            debugLog(
                "wireless RFCOMM discovery settle ${DISCOVERY_CANCEL_SETTLE_MILLIS}ms, " +
                    "discovering=${bluetoothAdapter?.isDiscovering}",
            )
        }

        var lastFailure: Throwable? = null

        val attempts = ArrayList<String>()
        var fastFailures = 0
        var timeouts = 0

        var sdpVisible = false

        for (round in 0 until RFCOMM_ROUNDS) {
            for (mode in listOf("secure", "insecure")) {
                val startedAt = System.currentTimeMillis()
                try {
                    val uuid = UUID.fromString(IAP2_IPHONE_UUID)
                    val socket = if (mode == "secure") {
                        device.createRfcommSocketToServiceRecord(uuid)
                    } else {
                        device.createInsecureRfcommSocketToServiceRecord(uuid)
                    }.also { bluetoothSocket = it }
                    debugLog(
                        "wireless RFCOMM connecting address=${device.address} " +
                            "mode=$mode round=$round/${RFCOMM_ROUNDS} uuid=$IAP2_IPHONE_UUID",
                    )
                    connectBluetoothSocket(socket, device.address)
                    debugLog(
                        "wireless RFCOMM connected address=${device.address} " +
                            "mode=$mode round=$round elapsedMs=${System.currentTimeMillis() - startedAt}",
                    )
                    return socket
                } catch (failure: Throwable) {
                    lastFailure = failure
                    val elapsed = System.currentTimeMillis() - startedAt

                    if (elapsed < 1000) fastFailures++ else timeouts++
                    attempts += "$mode/r$round ${failure.javaClass.simpleName}:" +
                        "${failure.message ?: "-"} ${elapsed}ms"
                    debugLog(
                        "wireless RFCOMM connect ($mode) failed round=$round " +
                            "elapsedMs=$elapsed: " +
                            (failure.message ?: failure.javaClass.simpleName),
                    )
                    runCatching { bluetoothSocket?.close() }
                    bluetoothSocket = null
                }
            }
            if (round < RFCOMM_ROUNDS - 1) {

                sdpVisible = sdpProbe(device, "round$round")
                if (bluetoothAdapter?.isDiscovering == true) {
                    debugLog("wireless RFCOMM canceling discovery before next round")
                    runCatching { bluetoothAdapter?.cancelDiscovery() }
                }
                val backoff = RFCOMM_ROUND_BACKOFF_MILLIS[round]
                runCatching { Thread.sleep(backoff) }
            }
        }

        if (sdpVisible) {
            for (channel in RFCOMM_DIRECT_CHANNELS) {
                val startedAt = System.currentTimeMillis()
                val socket = createDirectRfcommSocket(device, channel) ?: continue
                bluetoothSocket = socket
                debugLog(
                    "wireless RFCOMM direct channel=$channel connecting " +
                        "address=${device.address}",
                )
                try {
                    connectBluetoothSocket(socket, device.address, RFCOMM_DIRECT_TIMEOUT_MILLIS)
                    debugLog(
                        "wireless RFCOMM direct channel=$channel connected " +
                            "elapsedMs=${System.currentTimeMillis() - startedAt}",
                    )
                    return socket
                } catch (failure: Throwable) {
                    lastFailure = failure
                    attempts += "direct/ch$channel ${failure.javaClass.simpleName}:" +
                        "${failure.message ?: "-"} ${System.currentTimeMillis() - startedAt}ms"
                    debugLog(
                        "wireless RFCOMM direct channel=$channel failed " +
                            "elapsedMs=${System.currentTimeMillis() - startedAt}: " +
                            (failure.message ?: failure.javaClass.simpleName),
                    )
                    runCatching { socket.close() }
                    bluetoothSocket = null
                }
            }
        }

        val failure = CarPlayClassifiedException(
            "RFCOMM connect failed after $RFCOMM_ROUNDS rounds" +
                " (fastFail=$fastFailures, timeout=$timeouts)" +
                (if (attempts.isNotEmpty()) ": " + attempts.joinToString(" | ") else ""),
            CarPlayFailureClass.BtNoResponse,
            lastFailure,
        )

        sdpProbe(device, "final")
        throw failure
    }

    private fun createDirectRfcommSocket(device: BluetoothDevice, channel: Int): BluetoothSocket? =
        runCatching {
            val method = device.javaClass.getMethod("createRfcommSocket", Integer.TYPE)
            method.invoke(device, channel) as? BluetoothSocket
        }.onFailure {
            debugLog("wireless RFCOMM direct reflection unavailable: ${it.message}")
        }.getOrNull()

    private fun sdpProbeAsync(device: BluetoothDevice) {
        runCatching {
            device.fetchUuidsWithSdp()
            debugLog("wireless RFCOMM SDP probe[async] issued address=${device.address}")
        }.onFailure {
            debugLog("wireless RFCOMM SDP probe[async] failed: ${it.message}")
        }
    }

    private fun sdpProbe(device: BluetoothDevice, tag: String): Boolean {
        return runCatching {
            device.fetchUuidsWithSdp()
            Thread.sleep(SDP_QUERY_SETTLE_MILLIS)
            val advertised = device.uuids?.map { u -> u.uuid.toString() }.orEmpty()
            val visible = advertised.any { u -> u.equals(IAP2_IPHONE_UUID, ignoreCase = true) }
            debugLog(
                "wireless RFCOMM SDP probe[$tag] address=${device.address} " +
                    "services=${advertised.size} iap2Visible=$visible list=$advertised",
            )
            visible
        }.onFailure {
            debugLog("wireless RFCOMM SDP probe[$tag] failed: ${it.message}")
        }.getOrDefault(false)
    }

    private fun connectBluetoothSocket(
        socket: BluetoothSocket,
        address: String,
        timeoutMillis: Long = RFCOMM_CONNECT_TIMEOUT_MILLIS,
    ) {
        val result = AtomicReference<Throwable?>()
        val connected = CountDownLatch(1)
        Thread(
            {
                try {
                    socket.connect()
                } catch (error: Throwable) {
                    result.set(error)
                } finally {
                    connected.countDown()
                }
            },
            "wireless-rfcomm-connect",
        ).apply {
            isDaemon = true
            start()
        }
        val completed = try {
            connected.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { socket.close() }
            throw IOException("Interrupted while connecting RFCOMM to $address", error)
        }
        if (!completed) {
            debugLog(
                "wireless RFCOMM connect timed out after ${timeoutMillis}ms address=$address",
            )
            runCatching { socket.close() }
            throw IOException(
                "Timed out after ${timeoutMillis}ms connecting RFCOMM to $address",
            )
        }
        when (val failure = result.get()) {
            null -> Unit
            is IOException -> throw failure
            else -> throw IOException("Could not connect RFCOMM to $address", failure)
        }
    }

    private fun startWirelessSampler(generation: Int) {
        stopWirelessSampler()
        val sampler = Thread(
            {
                var elapsedSeconds = 0L

                var wifiConfigs = -1
                while (
                    !closed &&
                    phase == Phase.WIRELESS &&
                    generation == wirelessGeneration.get() &&
                    !wirelessActiveReported.get() &&
                    !wirelessDegradedActive.get()
                ) {
                    if (elapsedSeconds % 5L == 0L) wifiConfigs = wifiConfigCount()
                    debugLog(
                        "wireless sample gen=$generation t=+${elapsedSeconds}s " +
                            "tcpAccepted=${airPlayServer?.acceptedConnectionCount() ?: 0} " +
                            "authenticated=${wirelessAuthenticated.get()} " +
                            "handoffRequested=${wirelessHandoffRequested.get()} " +
                            "tunnelReady=${wirelessTunnelReady.get()} " +

                            "wifiConfigs=${if (wifiConfigs < 0) "unknown" else wifiConfigs.toString()}",
                    )
                    try {
                        Thread.sleep(1_000L)
                    } catch (interrupted: InterruptedException) {
                        return@Thread
                    }
                    elapsedSeconds += 1
                }
            },
            "xcertplay-wireless-sampler",
        )
        sampler.isDaemon = true
        wirelessSamplerThread = sampler
        sampler.start()
    }

    private fun stopWirelessSampler() {
        val sampler = wirelessSamplerThread ?: return
        wirelessSamplerThread = null
        sampler.interrupt()
    }

    private fun logWirelessSessionActive(
        generation: Int,
        attempt: Int,
        degraded: Boolean = false,
        handoffReason: String = if (degraded) "unknown" else "tunnel-ready",
    ) {
        val now = SystemClock.elapsedRealtime()

        startWirelessStaWatch(generation)
        val bringUpMs = wirelessBringUpStartedAtMs.takeIf { it > 0 }?.let { now - it } ?: -1L

        val handoffMs = wirelessHandoffRequestedAtMs.takeIf { it > 0 }?.let { now - it } ?: -1L

        val reconnectEpisodeMs =
            wirelessRestartEpisodeStartedAtMs.takeIf { it > 0 }?.let { now - it }
        val reconnectTotalMs = reconnectEpisodeMs ?: bringUpMs.takeIf { it > 0 } ?: 0L
        wirelessRestartEpisodeStartedAtMs = 0L

        val tunnelReadyAfterActiveMs = if (!degraded && wirelessDegradedAtMs > 0L) {
            now - wirelessDegradedAtMs
        } else {
            null
        }

        val wifiBand = when (lastHotspotInfo?.bandLabel) {
            "5 GHz" -> "5g"
            "2.4 GHz" -> "2.4g"
            else -> "unknown"
        }
        debugLog(

            "wireless SESSION_ACTIVE gen=$generation attempt=${attempt + 1}" +
                "${if (degraded) " (degraded)" else ""} " +
                "bringUpMs=$bringUpMs handoffMs=$handoffMs handoffReason=$handoffReason " +
                "wifiBand=$wifiBand " +
                (tunnelReadyAfterActiveMs?.let { "tunnelReadyAfterActiveMs=$it " } ?: "") +
                "reconnectTotalMs=$reconnectTotalMs" +
                (if (reconnectEpisodeMs == null) "(first-run,bringUpMs)" else ""),
        )
    }

    @Suppress("DEPRECATION")
    private fun maybeKickTwoPointFourStation() {
        if (!config.wirelessStaKickFor5g) {
            debugLog("staKickSkipped=disabled")
            return
        }
        try {
            val wifiManager =
                appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val info = wifiManager?.connectionInfo
            if (info == null || info.networkId == -1) {
                debugLog("staKickSkipped=not-associated")
                return
            }
            val freqMHz = wifiInfoFrequencyMhz(info)
            when {
                freqMHz == null -> debugLog("staKickSkipped=freq-unknown ssid=${info.ssid}")
                freqMHz in 5000..6000 ->
                    debugLog("staKickSkipped=already-5g freq=${freqMHz}MHz ssid=${info.ssid}")
                freqMHz in 2400..2500 -> {
                    debugLog(
                        "staKick: STA associated on 2.4G (freq=${freqMHz}MHz ssid=${info.ssid}); " +
                            "disconnecting so the car hotspot can use 5G",
                    )
                    val ok = wifiManager.disconnect()
                    debugLog("staKick disconnect()=$ok")
                }
                else -> debugLog("staKickSkipped=band-other freq=${freqMHz}MHz")
            }
        } catch (error: Exception) {

            debugLog("staKick failed (non-fatal): ${error.message}")
        }
    }

    private fun hotspotAddressValidity(info: WirelessHotspotInfo): String {
        val iface = info.interfaceName
        val target = info.hostAddress ?: return "unknown"
        if (iface == null) {

            var stillOnAnyUp = false
            val nifs = try {
                Collections.list(NetworkInterface.getNetworkInterfaces())
            } catch (t: Throwable) {
                debugLog("hotspot addr check enum-all failed err=${t.javaClass.simpleName}")
                return "unknown"
            }
            for (ni in nifs) {
                val up = try {
                    ni.isUp
                } catch (t: Throwable) {
                    debugLog("hotspot addr check isUp failed err=${t.javaClass.simpleName}")
                    false
                }
                if (!up) continue
                val addrs = try {
                    Collections.list(ni.inetAddresses)
                } catch (t: Throwable) {
                    debugLog("hotspot addr check enum failed err=${t.javaClass.simpleName}")
                    continue
                }
                if (addrs.any { it == target }) {
                    stillOnAnyUp = true
                    break
                }
            }
            return if (stillOnAnyUp) "unknown" else "stale"
        }
        val ni = try {
            NetworkInterface.getByName(iface)
        } catch (t: Throwable) {
            debugLog("hotspot addr check read failed iface=$iface err=${t.javaClass.simpleName}")
            return "unknown"
        } ?: return "stale"
        val addrs = try {
            Collections.list(ni.inetAddresses)
        } catch (t: Throwable) {
            debugLog("hotspot addr check enum failed iface=$iface err=${t.javaClass.simpleName}")
            return "unknown"
        }
        return if (addrs.any { it == target }) "valid" else "stale"
    }

    private fun hotspotInterfacePresent(info: WirelessHotspotInfo): Boolean {
        val iface = info.interfaceName ?: return false
        return try {
            val ni = NetworkInterface.getByName(iface)
            ni != null && ni.isUp
        } catch (t: Throwable) {
            debugLog("hotspot iface present check failed iface=$iface err=${t.javaClass.simpleName}")
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun wifiConfigCount(): Int = try {
        val wifiManager =
            appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifiManager?.configuredNetworks?.size ?: -1
    } catch (error: Exception) {

        -1
    }

    private fun probeListen(generation: Int, address: InetAddress, port: Int): ServerSocket? {
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(address, port), 4)
            }
        } catch (error: Throwable) {
            debugLog("wireless probe: bind failed ${address.hostAddress}:$port ${error.message}")
            return null
        }
        debugLog(
            "wireless probe: listening ${address.hostAddress}:$port " +
                "family=${if (address is Inet6Address) "IPv6" else "IPv4"} gen=$generation (diagnostic)",
        )
        Thread(
            {
                while (!socket.isClosed) {
                    try {
                        val connection = socket.accept()
                        debugLog(
                            "wireless probe: TCP accepted from ${connection.inetAddress.hostAddress} " +
                                "to ${address.hostAddress}:$port gen=$generation",
                        )
                        try {
                            connection.close()
                        } catch (_: Throwable) {
                        }
                    } catch (error: Throwable) {
                        if (!socket.isClosed) {
                            debugLog("wireless probe: accept ended ${address.hostAddress}:$port ${error.message}")
                        }
                        break
                    }
                }
            },
            "xcertplay-connect-probe-$port",
        ).apply {
            isDaemon = true
            start()
        }
        return socket
    }

    private fun alternateFamilyAddress(primary: InetAddress): InetAddress? = try {
        if (primary is Inet6Address) {
            NetworkInterface.getByInetAddress(primary)?.inetAddresses?.let { addresses ->
                java.util.Collections.list(addresses).filterIsInstance<Inet4Address>().firstOrNull()
            }
        } else {
            NetworkInterface.getNetworkInterfaces()?.let { interfaces ->
                java.util.Collections.list(interfaces)
                    .firstOrNull { nif ->
                        java.util.Collections.list(nif.inetAddresses).any { it == primary }
                    }
                    ?.inetAddresses
                    ?.let { addresses ->
                        java.util.Collections.list(addresses)
                            .filterIsInstance<Inet6Address>()
                            .firstOrNull { it.isLinkLocalAddress && it.scopeId != 0 }
                    }
            }
        }
    } catch (error: Throwable) {
        null
    }

    @Synchronized
    private fun stopDualStackProbe() {
        stopDualStackProbeLocked()
    }

    private fun stopDualStackProbeLocked() {
        val sockets = probeSockets
        probeSockets = emptyList()
        for (socket in sockets) {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun codeFor(source: WirelessSource, decision: WirelessDecision): EventCode =
        when (decision) {
            WirelessDecision.CLOSE_STACK -> when (source) {
                WirelessSource.FirstTcp -> EventCode.W201
                WirelessSource.MediaStall -> EventCode.W202
                WirelessSource.StaWatch -> EventCode.W203
                WirelessSource.HandoffWatchdog -> EventCode.W204
                WirelessSource.PreStreamEof -> EventCode.W205
                WirelessSource.RunCatch -> EventCode.W206
                WirelessSource.Restart -> EventCode.W208
                WirelessSource.BringupStart -> EventCode.W209
                WirelessSource.StaleHotspot -> EventCode.W210
                WirelessSource.StaleAttach -> EventCode.W211
                WirelessSource.StaleBonjour -> EventCode.W212
                WirelessSource.StaleRfcomm -> EventCode.W213
                WirelessSource.StaleTunnel -> EventCode.W214
                WirelessSource.StaleControl -> EventCode.W215
                WirelessSource.Close -> EventCode.W216
                WirelessSource.WiredBootstrap -> EventCode.U201
                else -> EventCode.W299
            }
            WirelessDecision.FAIL -> when (source) {
                WirelessSource.FirstTcp -> EventCode.W301
                WirelessSource.MediaStall -> EventCode.W302
                WirelessSource.StaWatch -> EventCode.W303
                WirelessSource.HandoffWatchdog -> EventCode.W304
                WirelessSource.Mfi -> EventCode.W305
                WirelessSource.RunCatch -> EventCode.W306
                WirelessSource.RetryExhausted -> EventCode.W307
                WirelessSource.WiredHost -> EventCode.U301
                WirelessSource.WiredConfig -> EventCode.U302
                WirelessSource.WiredTransition -> EventCode.U303
                WirelessSource.Reenumeration -> EventCode.U304
                WirelessSource.WiredControl -> EventCode.U305
                WirelessSource.WiredIap2 -> EventCode.U306
                WirelessSource.WiredKernelNcm -> EventCode.U307
                WirelessSource.WiredRun -> EventCode.U308
                else -> EventCode.W299
            }
        }

    private fun decide(
        decision: WirelessDecision,
        source: WirelessSource,
        error: Throwable? = null,
        failureClass: CarPlayFailureClass = CarPlayFailureClass.Unknown,
        keepHotspot: Boolean = false,
    ) {
        debugLog(
            "[decide] source=${source.wire} action=$decision stage=$phase gen=${wirelessGeneration.get()} " +
                "class=${failureClass.name} keepHotspot=$keepHotspot " +
                "error=${error?.javaClass?.simpleName ?: "-"}:${error?.message ?: "-"}",
        )

        val ev = codeFor(source, decision)
        debugLog(
            "[verdict] ${ev.id} g=${wirelessGeneration.get()} " +
                "action=${if (decision == WirelessDecision.FAIL) "fail" else "retry"} | ${ev.human}",
        )
        when (decision) {
            WirelessDecision.CLOSE_STACK -> closeWirelessStack(keepHotspot)
            WirelessDecision.FAIL -> {
                val failure = error ?: return
                fail(failure, failureClass)
            }
        }
    }

    private fun closeWirelessStack(keepHotspotForReuse: Boolean = false) {
        stopDualStackProbe()
        wirelessControlProof.clear()
        wirelessMediaProof.clear()
        wirelessLinkOpenedAtMs = 0L

        debugLog("wireless teardown step=1/5 unregistering Bonjour advertisement")

        hotspotStaArpListener = null
        runCatching { wirelessMdnsAnnouncer?.stop() }
        wirelessMdnsAnnouncer = null
        val activeBonjour = bonjour
        bonjour = null
        if (activeBonjour != null) {

            val bonjourGoodbye = CountDownLatch(1)
            Thread(
                {
                    try {
                        activeBonjour.close()
                        debugLog("wireless teardown resource=Bonjour completed (async)")
                    } catch (error: Throwable) {
                        debugLog("wireless Bonjour async close failed: ${error.message}")
                    } finally {
                        bonjourGoodbye.countDown()
                    }
                },
                "xcertplay-bonjour-close",
            ).apply {
                isDaemon = true
                start()
            }

            try {
                bonjourGoodbye.await(300, TimeUnit.MILLISECONDS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                debugLog("wireless teardown resource=Bonjour goodbye wait interrupted")
            }
            debugLog(
                "wireless teardown resource=Bonjour goodbyeFlushed=" +
                    (bonjourGoodbye.count == 0L) + " (async close continues in background)",
            )
        } else {
            debugLog("wireless teardown resource=Bonjour completed=true elapsedMs=0")
        }

        val activeServer = airPlayServer
        airPlayServer = null
        debugLog("wireless teardown step=2/5 closing AirPlay server and sessions")
        timedStep("AirPlayServer") { activeServer?.detach() }

        debugLog("wireless teardown step=3/5 releasing iAP2 tunnel handler")
        media.setIapTunnelHandler(null)
        val activeTunnel = wirelessTunnelChannel
        wirelessTunnelChannel = null
        timedStep("iAP2Tunnel") { activeTunnel?.close() }

        debugLog("wireless teardown step=4/5 closing Bluetooth bootstrap transport")
        timedStep("BtBootstrap") { closeBluetoothBootstrapTransport() }

        debugLog("wireless teardown step=5/5 releasing hotspot handle")
        val activeHotspot = hotspot
        hotspot = null
        if (keepHotspotForReuse && activeHotspot != null && retainedHotspot == null) {

            val info = lastHotspotInfo
            if (info != null) {
                retainedHotspot = activeHotspot to info
                debugLog("wireless teardown hotspot retained for reuse")
            } else {
                timedStep("HotspotHandle") { activeHotspot.close() }
            }
        } else {
            timedStep("HotspotHandle") { activeHotspot?.close() }
        }
        wirelessIdentification = null
        wirelessAirPlayEndpoint = null
        wirelessHandoffRequested.set(false)
        wirelessTunnelReady.set(false)
        wirelessActiveReported.set(false)
        wirelessDegradedActive.set(false)
        wirelessAuthenticated.set(false)
        stopWirelessSampler()
        debugLog("wireless teardown complete")
    }

    private fun startWiredReceivers() {
        val host = iphoneHost
        if (host == null) {
            debugLog("wired USB host service unavailable on this device")
            return
        }
        permissionCloseable = host.registerPermissionReceiver(::onIphonePermission)
        attachCloseable = host.registerAttachReceiver(::onIphoneAttached)
    }

    private fun closeWiredReceivers() {
        val permission = permissionCloseable
        permissionCloseable = null
        runCatching { permission?.close() }
        val attach = attachCloseable
        attachCloseable = null
        runCatching { attach?.close() }
    }

    private fun startIphone() {
        availabilityPollGeneration.incrementAndGet()
        phase = Phase.IPHONE
        reenumerationAttempts = 0
        onStatus(CarPlayStatus.DiscoveringIphone)
        checkIphoneAvailability()
    }

    private fun checkIphoneAvailability() {
        if (closed || phase != Phase.IPHONE) return
        val host = iphoneHost
        if (host == null) {
            decide(WirelessDecision.FAIL, WirelessSource.WiredHost, error = IphoneUsbException.DeviceUnavailable("USB host is unavailable on this device"))
            return
        }
        val device = host.discover().firstOrNull()
        if (device == null) {

            if (waitingSinceNanos == 0L) {
                waitingSinceNanos = System.nanoTime()
                onStatus(CarPlayStatus.WaitingForIphone)
            }

            waitingSnapshotCount += 1
            if (waitingSnapshotCount == 1 || waitingSnapshotCount % 5 == 0) {
                val topology = usbManager?.deviceList?.values
                    ?.joinToString(separator = ", ", prefix = "[", postfix = "]") {
                        "vid=0x%04x pid=0x%04x name=%s".format(
                            it.vendorId, it.productId, it.deviceName.substringAfterLast('/'),
                        )
                    } ?: "usbManager unavailable"
                debugLog("iphone wait snapshot #$waitingSnapshotCount: usbDevices=$topology")
            }

            val waitedMs = (System.nanoTime() - waitingSinceNanos) / 1_000_000L
            if (waitedMs >= IPHONE_WAIT_PROMPT_MILLIS && !waitingPromptShown) {
                waitingPromptShown = true
                debugLog("iphone wait ${waitedMs}ms: no Apple device on bus; ask user to replug the USB cable")
                onStatus(CarPlayStatus.RecoveryHint("iPhone 未响应：请拔插 USB 线重试"))
            }
            scheduleAvailabilityPoll(Phase.IPHONE) { checkIphoneAvailability() }
        } else {
            debugLog(
                "wired iPhone discovered vid=0x${device.vendorId.toString(16)} " +
                    "pid=0x${device.productId.toString(16)}",
            )

            CarPlayStageLog.stage(
                "usb-enum",
                "iphone discovered vid=0x%04x pid=0x%04x role=iphone".format(
                    device.vendorId, device.productId,
                ),
            )
            availabilityPollGeneration.incrementAndGet()

            waitingSnapshotCount = 0
            waitingSinceNanos = 0L
            waitingPromptShown = false
            requestIphonePermission(device)
        }
    }

    private fun requestIphonePermission(device: UsbDevice) {
        mainHandler.post { doRequestIphonePermission(device) }
    }

    private fun doRequestIphonePermission(device: UsbDevice) {
        if (closed) return
        val host = iphoneHost
        if (host == null) {
            decide(WirelessDecision.FAIL, WirelessSource.WiredHost, error = IphoneUsbException.DeviceUnavailable("USB host is unavailable on this device"))
            return
        }
        try {
            when (val request = host.requestPermission(device)) {
                is IphoneUsbHost.PermissionRequest.AlreadyGranted -> {
                    debugLog("wired iPhone USB permission already granted")

                    CarPlayStageLog.stage(
                        "permission",
                        "already-granted vid=0x%04x pid=0x%04x".format(
                            request.device.vendorId, request.device.productId,
                        ),
                    )
                    permissionGrant.set(false)
                    onIphonePermission(IphoneUsbHost.PermissionResult.Granted(request.device))
                }
                is IphoneUsbHost.PermissionRequest.Requested -> {
                    debugLog("wired iPhone USB permission requested")
                    CarPlayStageLog.stage(
                        "permission",
                        "requested vid=0x%04x pid=0x%04x".format(
                            request.device.vendorId, request.device.productId,
                        ),
                    )
                    permissionGrant.set(false)
                    onStatus(CarPlayStatus.RequestingIphonePermission)
                    pollIphonePermission(device)
                }
            }
        } catch (error: Throwable) {
            decide(WirelessDecision.FAIL, WirelessSource.WiredConfig, error = error)
        }
    }

    private fun onIphonePermission(result: IphoneUsbHost.PermissionResult) {
        when (result) {
            is IphoneUsbHost.PermissionResult.Granted -> {

                if (!permissionGrant.compareAndSet(false, true)) return
                debugLog("wired iPhone USB permission granted")
                CarPlayStageLog.stage(
                    "permission",
                    "granted vid=0x%04x pid=0x%04x".format(
                        result.device.vendorId, result.device.productId,
                    ),
                )
                permissionPollGeneration += 1
                when (phase) {
                    Phase.REENUMERATION, Phase.IPHONE -> {

                        val configuration = IphoneCarPlayConfiguration.find(result.device)
                        val legacyCarPlayReady = configuration != null ||
                            (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP &&
                                IphoneCarPlayConfiguration.usbMuxInterfaceLegacy(result.device) != null &&
                                NcmFunctionDiscovery.findLegacy(result.device) != null)
                        val canReenumerate = reenumerationAttempts < MAXIMUM_REENUMERATION_ATTEMPTS

                        val wantCleanReset = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP

                        val fullReset = wiredFullResetPending
                        if (fullReset) {
                            wiredFullResetPending = false

                            reenumerationAttempts = 0
                        }

                        val action = when {
                            fullReset && canReenumerate && legacyCarPlayReady -> "clean-reenumerate"
                            fullReset && canReenumerate -> "force-reenumerate"
                            legacyCarPlayReady && wantCleanReset && !reenumerationPerformed && canReenumerate -> "clean-reenumerate"
                            legacyCarPlayReady -> "open-data-paths"
                            canReenumerate -> "force-reenumerate"
                            else -> "reject-missing-configuration"
                        }
                        debugLog(
                            "wired permission granted: carPlayReady=$legacyCarPlayReady " +
                                "cleanReset=$wantCleanReset attempts=$reenumerationAttempts " +
                                "performed=$reenumerationPerformed fullReset=$fullReset action=$action",
                        )
                        when (action) {
                            "clean-reenumerate" -> beginReenumeration(result.device)
                            "open-data-paths" -> openDataPaths(result.device)
                            "force-reenumerate" -> {

                                debugLog(
                                    "wired re-attached iPhone pid=0x" + result.device.productId.toString(16) +
                                        " topology=" + IphoneCarPlayConfiguration.describeDevice(result.device),
                                )
                                beginReenumeration(result.device)
                            }
                            else -> decide(WirelessDecision.FAIL, WirelessSource.WiredConfig, error =
                                IphoneUsbException.Protocol(
                                    "iPhone did not expose a complete CarPlay USB configuration",
                                ),
                            )
                        }
                    }
                    else -> Unit
                }
            }
            is IphoneUsbHost.PermissionResult.Denied -> {
                permissionGrant.set(true)
                CarPlayStageLog.stage(
                    "permission",
                    "denied vid=0x%04x pid=0x%04x".format(
                        result.device.vendorId, result.device.productId,
                    ),
                )
                onStatus(CarPlayStatus.Failed("iPhone USB permission was denied"))
            }
        }
    }

    private fun pollIphonePermission(device: UsbDevice) {
        permissionPollGeneration += 1
        val generation = permissionPollGeneration
        val deadlineNanos = System.nanoTime() + PERMISSION_POLL_TIMEOUT_MILLIS * 1_000_000L
        val check = object : Runnable {
            override fun run() {
                if (closed || generation != permissionPollGeneration) return
                if (usbManager?.hasPermission(device) == true) {
                    onIphonePermission(IphoneUsbHost.PermissionResult.Granted(device))
                    return
                }
                if (System.nanoTime() >= deadlineNanos) {
                    if (permissionGrant.compareAndSet(false, true)) {
                        CarPlayStageLog.stage(
                            "permission",
                            "timeout vid=0x%04x pid=0x%04x".format(
                                device.vendorId, device.productId,
                            ),
                        )
                        onStatus(
                            CarPlayStatus.Failed(
                                "iPhone USB permission was not granted; tap Reconnect iPhone to retry",
                            ),
                        )
                    }
                    return
                }
                mainHandler.postDelayed(this, PERMISSION_POLL_INTERVAL_MILLIS)
            }
        }
        mainHandler.postDelayed(check, PERMISSION_POLL_INTERVAL_MILLIS)
    }

    private fun beginReenumeration(device: UsbDevice) {
        phase = Phase.REENUMERATION
        reenumerationAttempts += 1

        wiredEverStreamed = false
        wiredStreamedDeviceId = Int.MIN_VALUE

        reenumerationPerformed = true
        reenumerationSourceDeviceName = device.deviceName
        onStatus(CarPlayStatus.SelectingConfiguration)

        iphoneHost?.requestCarPlayReenumerationAsync(device, usbHostExecutor) { transition ->
            when (transition) {
                is IphoneUsbHost.TransitionResult.ReenumerationRequested -> {

                    debugLog("wired CarPlay vendor request 0x52 response=0x${transition.vendorResponseByte.toString(16)}")

                    if (transition.vendorResponseByte == 0x06) {
                        debugLog("wired 0x52 rejected (already configured); opening data paths directly")
                        openDataPaths(device)
                    } else {
                        onStatus(CarPlayStatus.WaitingForReenumeration)
                        startReenumerationWatchdog()
                    }
                }
                is IphoneUsbHost.TransitionResult.Failed -> decide(WirelessDecision.FAIL, WirelessSource.WiredTransition, error = transition.error)
            }
        }
    }

    private fun startReenumerationWatchdog() {
        val generation = reenumerationPollGeneration.incrementAndGet()

        var polls = 0
        fun pollOnce() {
            if (closed || phase != Phase.REENUMERATION || generation != reenumerationPollGeneration.get()) return
            polls += 1
            val appleDevices = usbManager?.deviceList?.values?.filter {
                IphoneUsbMatcher.appleVendor().matches(it.vendorId, it.productId)
            }.orEmpty()

            val sourceName = reenumerationSourceDeviceName
            val freshDevices = if (sourceName == null) appleDevices else {
                appleDevices.filter { it.deviceName != sourceName }
            }
            if (polls % 8 == 1) {
                debugLog(
                    "reenumerate waiting: appleDevices=" +
                        appleDevices.joinToString(separator = ", ", prefix = "[", postfix = "]") { "vid=0x${it.vendorId.toString(16)} pid=0x${it.productId.toString(16)}" } +
                        " fresh=${freshDevices.size}",
                )
            }
            if (freshDevices.isNotEmpty()) {
                val reattached = freshDevices.first()
                debugLog(
                    "reenumerate poll: detected fresh Apple device (name=${reattached.deviceName}); treating as re-attached",
                )

                debugLog(
                    "reenumerate poll: re-attached topology " +
                        IphoneCarPlayConfiguration.describeDevice(reattached),
                )
                onIphoneAttached(reattached)
                return
            }
            mainHandler.postDelayed(::pollOnce, REENUMERATION_POLL_INTERVAL_MILLIS)
        }
        mainHandler.postDelayed(::pollOnce, REENUMERATION_POLL_INTERVAL_MILLIS)

        mainHandler.postDelayed(
            {
                if (closed || phase != Phase.REENUMERATION || generation != reenumerationPollGeneration.get()) {
                    return@postDelayed
                }
                debugLog("reenumerate watchdog: no re-enumeration within ${REENUMERATION_WATCHDOG_MILLIS}ms; failing")
                reenumerationPollGeneration.incrementAndGet()
                decide(WirelessDecision.FAIL, WirelessSource.Reenumeration, error =
                    IOException(
                        "iPhone did not re-enumerate within ${REENUMERATION_WATCHDOG_MILLIS / 1000}s " +
                            "(cable/port/trust prompt); ask the user to replug",
                    ),
                )
            },
            REENUMERATION_WATCHDOG_MILLIS,
        )
    }

    private fun cancelReenumerationTimers() {
        reenumerationPollGeneration.incrementAndGet()
    }

    private fun onIphoneAttached(device: UsbDevice) {
        when (phase) {
            Phase.IPHONE, Phase.REENUMERATION -> {

                cancelReenumerationTimers()
                availabilityPollGeneration.incrementAndGet()
                requestIphonePermission(device)
            }
            else -> Unit
        }
    }

    private fun scheduleAvailabilityPoll(expected: Phase, check: () -> Unit) {
        val generation = availabilityPollGeneration.get()
        mainHandler.postDelayed(
            {
                if (
                    !closed &&
                    phase == expected &&
                    generation == availabilityPollGeneration.get()
                ) {
                    check()
                }
            },
            DEVICE_AVAILABILITY_POLL_INTERVAL_MILLIS,
        )
    }

    private fun openDataPaths(device: UsbDevice) {

        val current = currentAppleDevice()
        val target = current ?: device
        if (current != null && current.deviceId != device.deviceId) {
            debugLog(
                "wired device instance changed before open: old id=" + device.deviceId +
                    " new id=" + current.deviceId,
            )
        }
        if (usbManager?.hasPermission(target) == false) {
            debugLog("wired current instance lacks permission; re-requesting once")
            phase = Phase.IPHONE
            permissionGrant.set(false)
            requestIphonePermission(target)
            return
        }
        phase = Phase.DATAPATHS
        debugLog("wired opening iPhone USB data paths")
        wiredOpenDeviceId = target.deviceId

        val assumeConfigured = wiredEverStreamed && target.deviceId == wiredStreamedDeviceId
        if (assumeConfigured) {
            debugLog("wired self-heal retry: same device instance streamed before; assuming CarPlay configuration")
        }
        onStatus(CarPlayStatus.SelectingConfiguration)

        val retryAttempt = wiredRetryCount.get()
        if (retryAttempt > 0) {
            onStatus(
                CarPlayStatus.RecoveryHint(
                    "正在打开 USB 数据通道…（自动重试第 $retryAttempt/$MAX_WIRED_RETRIES 轮）",
                ),
            )
        } else {
            onStatus(CarPlayStatus.OpeningDataPaths)
        }
        iphoneHost?.openIap2UsbSessionAsync(
            target,
            usbHostExecutor,
            callback = { result ->
                when (result) {
                    is IphoneUsbHost.Iap2SessionResult.Connected -> {
                        try {

                            val ncm = if (config.wiredKernelNcmExperiment) null else openNcm(target, result.session)
                            runWiredStack(result.session, ncm)
                        } catch (error: Throwable) {
                            result.session.close()
                            decide(WirelessDecision.FAIL, WirelessSource.WiredControl, error = error)
                        }
                    }
                    is IphoneUsbHost.Iap2SessionResult.Failed -> decide(WirelessDecision.FAIL, WirelessSource.WiredIap2, error = result.error)
                }
            },
            assumeAlreadyConfigured = assumeConfigured,
        )
    }

    private fun currentAppleDevice(): UsbDevice? {
        val manager = usbManager ?: return null
        return try {
            manager.deviceList.values.firstOrNull { it.vendorId == 0x05ac }
        } catch (error: Throwable) {
            null
        }
    }

    private fun openNcm(device: UsbDevice, usbSession: Iap2UsbSession? = null): NcmUsbBridge {

        var target = device
        var lastError: IphoneUsbException? = null
        repeat(2) { attempt ->
            if (attempt > 0) {

                val current = currentAppleDevice()
                if (current != null && current.deviceId != target.deviceId) {
                    debugLog("ncm retry switching to current device instance id=" + current.deviceId)
                    target = current
                }
                debugLog("ncm open retry #$attempt after claim failure")

                Thread.sleep(200L)
            }
            try {
                return openNcmOnce(target, attempt, usbSession)
            } catch (error: IphoneUsbException) {
                lastError = error

                if (error.message?.contains("KERNEL_RESET_DONE") == true) {
                    debugLog("ncm: kernel reset done; waiting for re-enumeration before retry")
                    val deadline = System.currentTimeMillis() + 10_000L
                    while (System.currentTimeMillis() < deadline) {
                        Thread.sleep(500L)
                        val current = currentAppleDevice()
                        if (current != null) {
                            target = current
                            debugLog(
                                "ncm: device back after reset id=" + current.deviceId +
                                    " (was " + device.deviceId + ")",
                            )
                            break
                        }
                    }
                }
            }
        }
        throw lastError ?: IphoneUsbException.DeviceUnavailable("Could not open the iPhone NCM connection")
    }

    private fun openNcmOnce(device: UsbDevice, attempt: Int, usbSession: Iap2UsbSession? = null): NcmUsbBridge {

        val configuration = IphoneCarPlayConfiguration.find(device)

        val connection = usbSession?.sharedConnection()
            ?: (usbManager?.openDevice(device)
                ?: throw IphoneUsbException.DeviceUnavailable("Could not open the iPhone NCM connection"))

        val function = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            NcmFunctionDiscovery.findKernelAligned(device, connection.rawDescriptors)
                ?: run {

                    forceCarplayConfiguration(connection, usbSession)
                    NcmFunctionDiscovery.findKernelAligned(device, connection.rawDescriptors)
                        ?: NcmFunctionDiscovery.find(device, null, ncmAvoidControlId)
                }
        } else {
            NcmFunctionDiscovery.find(device, configuration, ncmAvoidControlId)
        } ?: throw IphoneUsbException.Protocol("iPhone configuration does not expose an NCM function")
        ncmLastControlId = function.control.id
        debugLog(

            "ncm attempt#$attempt config=${
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) configuration?.id else null
            } kernelAligned=${function.kernelAligned} " +
                "control=${function.control.id}/${if (Build.VERSION.SDK_INT >= 24) function.control.alternateSetting else 0}" +
                " class=${function.control.interfaceClass}" +
                " data=${function.data.id}/${if (Build.VERSION.SDK_INT >= 24) function.data.alternateSetting else 0}" +
                " class=${function.data.interfaceClass}" +
                " status=${function.statusIn?.address?.let { "0x${it.toString(16)}" } ?: "none"}" +
                " in=0x${function.bulkIn.address.toString(16)} out=0x${function.bulkOut.address.toString(16)}" +
                " avoid=${ncmAvoidControlId ?: "-"}",
        )

        return NcmUsbBridge.open(
            connection,
            function,
            reopen = if (usbSession == null) {
                { usbManager?.openDevice(device) }
            } else {
                null
            },
            ownsConnection = usbSession == null,
        )
    }

    private fun forceCarplayConfiguration(connection: UsbDeviceConnection, usbSession: Iap2UsbSession?) {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.KITKAT || !LegacyUsbHostNative.available) return
        val fd = runCatching { connection.fileDescriptor }.getOrDefault(-1)
        if (fd < 0) return
        var errno = runCatching { LegacyUsbHostNative.setConfiguration(fd, 6) }.getOrDefault(-1)
        NcmClaimTrace.trace("vc103q direct setConfiguration(6) fd=$fd errno=$errno")
        debugLog("vc103q direct setConfiguration(6) errno=$errno")
        if (errno == 16 && usbSession != null) {
            val suspended = usbSession.suspendUsbmuxClaim()
            NcmClaimTrace.trace("vc103q EBUSY -> suspend usbmux claim ok=$suspended")
            debugLog("vc103q EBUSY -> suspend usbmux claim ok=$suspended")
            if (suspended) {

                try {
                    errno = runCatching { LegacyUsbHostNative.setConfiguration(fd, 6) }.getOrDefault(-1)
                    NcmClaimTrace.trace("vc103q retry setConfiguration(6) errno=$errno")
                    debugLog("vc103q retry setConfiguration(6) errno=$errno")
                } finally {
                    val resumed = usbSession.resumeUsbmuxClaim()
                    NcmClaimTrace.trace("vc103q resume usbmux claim ok=$resumed")
                    debugLog("vc103q resume usbmux claim ok=$resumed")
                }
            }
        }
    }

    private fun armWiredEstablishWatchdog() {
        wiredControlReturned = false
        wiredEstablishWatchdogFired = false
        wiredStreamSeen = false
        val generation = wiredStartWatchdogGeneration.incrementAndGet()
        mainHandler.postDelayed({
            if (generation != wiredStartWatchdogGeneration.get()) return@postDelayed
            if (closed || wiredControlReturned || wiredStreamSeen) return@postDelayed
            wiredEstablishWatchdogFired = true
            val retries = wiredStartWatchdogRetries.incrementAndGet()
            debugLog(
                "wired start watchdog: no session within " +
                    "${WIRED_ESTABLISH_WATCHDOG_MILLIS}ms after 0x4301; " +
                    "ending attempt (watchdog retry #$retries/$WIRED_START_WATCHDOG_MAX_RETRIES)",
            )

            if (retries >= 2) wiredFullResetPending = true
            runCatching { wiredCsm?.close() }
        }, WIRED_ESTABLISH_WATCHDOG_MILLIS)
    }

    private fun runWiredStack(usbSession: Iap2UsbSession, ncm: NcmUsbBridge?) {
        phase = Phase.CONTROL

        wiredUsbSession = usbSession
        var ncmOwnedLocally = true
        try {
            if (closed) return
            val mux = Iap2UsbMuxHost.open(usbSession)
            wiredMux = mux
            debugLog("wired USBMUX host opened")
            onStatus(CarPlayStatus.Pairing)
            val pairingClient = LockdownPairingClient(mux)
            val savedPairRecord = loadPairRecord()
            var pairRecord = savedPairRecord ?: pairNewRecord(pairingClient)
            debugLog(
                if (savedPairRecord != null) {
                    "wired using saved Lockdown pair record"
                } else {
                    "wired created a new Lockdown pair record"
                },
            )
            onStatus(CarPlayStatus.ConnectingControl)
            val carKitClient = LockdownCarKitClient(mux)
            val carkit = try {
                carKitClient.open(pairRecord, config.label)
            } catch (error: Throwable) {
                val rejection = rejectedPairRecordError(error)
                if (savedPairRecord == null || rejection == null) throw error
                debugLog("saved Lockdown pair record rejected by Lockdown error=$rejection; clearing and pairing again")
                clearPairRecord()
                pairRecord = pairNewRecord(pairingClient)
                carKitClient.open(pairRecord, config.label)
            }
            debugLog("wired com.apple.carkit.service stream opened")
            val csm = Iap2Session.open(
                carkit,
                traceContext = "wired",
                onTrace = ::debugLog,
            )
            wiredCsm = csm
            debugLog("wired iAP2 CSM channel opened")

            if (config.usbWirelessUpgrade) {
                if (runWiredUsbBootstrapUpgrade(csm)) {

                    return
                }
                throw IOException("USB bootstrap control ended before iPhone joined WiFi")
            }

            val ncmHostMac: ByteArray
            val bridge: Closeable?
            if (config.wiredKernelNcmExperiment) {

                val kernelNcm = attachKernelNcmNetwork(usbSession)
                    ?: throw IphoneUsbException.DeviceUnavailable(wiredAttachFailureMessage())
                wiredKernelNcm = kernelNcm
                ncmHostMac = kernelNcm.macBytes
                bridge = null
            } else if (config.userspaceNetworkEnabled) {

                val activeNcm = ncm
                    ?: throw IphoneUsbException.DeviceUnavailable("NCM bridge is required for userspace lwIP")
                ncmHostMac = activeNcm.hostMac ?: config.hostMac
                bridge = attachWiredUserspaceNetwork(activeNcm, ncmHostMac)
                    ?: throw IphoneUsbException.DeviceUnavailable(wiredAttachFailureMessage())
            } else {
                val activeNcm = ncm
                    ?: throw IphoneUsbException.DeviceUnavailable("NCM bridge is required outside the kernel-NCM experiment")
                ncmHostMac = activeNcm.hostMac ?: config.hostMac
                bridge = attachWiredNetwork(activeNcm, ncmHostMac)
                    ?: throw IphoneUsbException.DeviceUnavailable(wiredAttachFailureMessage())
            }
            debugLog("ncm using hostMac=${ncmHostMac.macString()}")
            wiredBridge = bridge
            ncmOwnedLocally = false
            debugLog("wired NCM/AirPlay transport attached")
            if (closed) return

            val mfi = mfiSession?.client
                ?: throw IphoneUsbException.DeviceUnavailable("MFi coprocessor client is unavailable")

            val endpointAddresses = wiredKernelNcm
                ?.let { listOf(it.addressWithoutScope) }
                ?: listOf(
                    if (config.userspaceNetworkEnabled) USERSPACE_LINK_LOCAL else config.linkLocal,
                )
            val endpoint = Iap2WiredCarPlayEndpoint(
                ipv6Addresses = endpointAddresses,
                airPlayPort = airPlayConfig.port,
                publicKey = identity.publicKeyHex,
                sourceVersion = airPlayConfig.sourceVersion,
                deviceIdentifier = ncmHostMac.macString(),
            )
            onStatus(CarPlayStatus.RunningControl)
            debugLog("wired iAP2 control starting")
            val result = Iap2WiredControlClient(csm, Iap2MfiAuthenticationClient(mfi)).run(
                identification = config.identification,
                endpoint = endpoint,
                availableCurrentMilliAmps = config.availableCurrentMilliAmps,
                timeoutMillis = Iap2WiredControlClient.NO_TIMEOUT_MILLIS,
                locationProvider = locationProvider,
                onIncoming = ::onRouteFrame,
                onProgress = { message -> debugLog("wired $message") },
                onStage = { stage ->
                    debugLog("wired stage=$stage")

                    if (stage == Iap2WiredControlStage.CARPLAY_START_SENT) {
                        armWiredEstablishWatchdog()
                    }
                },

                airPlayActive = { wiredStreamSeen },
            )
            debugLog("wired control ended terminal=${result.terminal} stage=${result.stage}")

            closeWiredStack(restoreNetwork = closed, reason = "control-ended terminal=${result.terminal} closed=$closed")

            if (config.wiredKernelNcmExperiment) {
                debugLog("wired kernel-ncm failed reason=control-ended terminal=${result.terminal} stage=${result.stage}")
                decide(WirelessDecision.FAIL, WirelessSource.WiredKernelNcm, error =
                    IphoneUsbException.DeviceUnavailable(
                        kernelNcmFailureMessage(
                            "iAP2 控制环在 stage=${result.stage} 提前结束（terminal=${result.terminal}）",
                        ),
                    ),
                )
                return
            }

            if (closed) {
                onStatus(CarPlayStatus.ControlEnded)
                return
            }

            if (wiredStartWatchdogRetries.get() > WIRED_START_WATCHDOG_MAX_RETRIES) {
                debugLog("wired start watchdog retries exhausted; giving up")
                onStatus(CarPlayStatus.ControlEnded)
                return
            }
            val attempt = wiredRetryCount.incrementAndGet()
            if (attempt > MAX_WIRED_RETRIES) {
                debugLog("wired auto-retry exhausted after $MAX_WIRED_RETRIES attempts")
                onStatus(CarPlayStatus.ControlEnded)

                scheduleSlowAutoRetry("wired", { phase != Phase.WIRELESS }) { startIphone() }
                return
            }

            val wedgeSuspect = result.stage == Iap2WiredControlStage.CARPLAY_START_SENT &&
                result.streamFrames == 0
            val delayMs = if (wedgeSuspect) {
                maxOf(WIRED_RETRY_DELAY_MAX_MILLIS, WIRED_WEDGE_RETRY_DELAY_MILLIS)
            } else {
                minOf(WIRED_RETRY_DELAY_BASE_MILLIS * attempt, WIRED_RETRY_DELAY_MAX_MILLIS)
            }
            if (attempt >= 3) {
                onStatus(
                    CarPlayStatus.RecoveryHint(
                        "iPhone 已断开连接，正在自动重连；若持续失败，请关开 iPhone 蓝牙或重新插拔数据线",
                    ),
                )
            }
            debugLog("wired peer closed; auto-retry $attempt/$MAX_WIRED_RETRIES backoff=${delayMs}ms")

            if (wedgeSuspect) wiredFullResetPending = true
            mainHandler.postDelayed({
                if (closed) return@postDelayed
                startIphone()
            }, delayMs)
        } catch (error: Throwable) {

            if (closed) {
                debugLog("wired bring-up error after close; stale error discarded", error)
                return
            }
            debugLog("wired bring-up failed", error)

            if (config.wiredKernelNcmExperiment) {
                val detail = error.message ?: error.javaClass.simpleName
                debugLog("wired kernel-ncm failed reason=$detail")
                closeWiredStack(reason = "kernel-ncm failed: $detail")
                decide(WirelessDecision.FAIL, WirelessSource.WiredKernelNcm, error =
                    if (detail.contains("有线实验（内核 NCM）")) {
                        error
                    } else {
                        IphoneUsbException.DeviceUnavailable(kernelNcmFailureMessage(detail))
                    },
                )
                return
            }

            if (error is IphoneUsbException.TimedOut &&
                error.message.orEmpty().contains("USBMUX version reply", ignoreCase = true)
            ) {
                closeWiredStack(restoreNetwork = false, reason = "usbmux-version-timeout")
                wiredFullResetPending = true
                val attempt = wiredRetryCount.incrementAndGet()
                if (attempt > MAX_WIRED_RETRIES) {
                    debugLog("wired usbmux-version-timeout auto-retry exhausted")
                    onStatus(CarPlayStatus.ControlEnded)
                    scheduleSlowAutoRetry("wired", { phase != Phase.WIRELESS }) { startIphone() }
                    return
                }
                onStatus(
                    CarPlayStatus.RecoveryHint("iPhone 无响应，正在复位 USB 重连（第 $attempt 次）"),
                )
                debugLog("wired usbmux version timeout; full-reset auto-retry $attempt/$MAX_WIRED_RETRIES")
                mainHandler.postDelayed({
                    if (closed) return@postDelayed
                    startIphone()
                }, WIRED_RETRY_DELAY_BASE_MILLIS * attempt)
                return
            }

            if (wiredEstablishWatchdogFired && !closed) {
                wiredEstablishWatchdogFired = false

                if (wiredStartWatchdogRetries.get() > WIRED_START_WATCHDOG_MAX_RETRIES) {
                    closeWiredStack(reason = "establish-watchdog-retries-exhausted")
                    onStatus(CarPlayStatus.ControlEnded)
                    return
                }
                closeWiredStack(reason = "establish-watchdog-wedge")
                onStatus(
                    CarPlayStatus.RecoveryHint("USB 连接停滞，正在重建（约 30 秒后自动重试）"),
                )
                debugLog("wired wedge fallback; rebuild in ${WIRED_WEDGE_RETRY_DELAY_MILLIS}ms")

                wiredFullResetPending = true
                mainHandler.postDelayed({
                    if (closed) return@postDelayed
                    startIphone()
                }, WIRED_WEDGE_RETRY_DELAY_MILLIS)
                return
            }

            val message = error.message.orEmpty()
            if (!closed && message.contains("reset by the peer", ignoreCase = true)) {
                closeWiredStack(reason = "usbmux-reset")
                val attempt = wiredRetryCount.incrementAndGet()
                if (attempt > MAX_WIRED_RETRIES) {
                    debugLog("wired usbmux-reset auto-retry exhausted")
                    onStatus(CarPlayStatus.ControlEnded)
                    scheduleSlowAutoRetry("wired", { phase != Phase.WIRELESS }) { startIphone() }
                    return
                }
                val delayMs = minOf(WIRED_RETRY_DELAY_BASE_MILLIS * attempt, WIRED_RETRY_DELAY_MAX_MILLIS)
                onStatus(
                    CarPlayStatus.RecoveryHint("USB 连接被 iPhone 重置，正在自动重连（第 $attempt 次）"),
                )
                debugLog("wired usbmux reset; auto-retry $attempt/$MAX_WIRED_RETRIES backoff=${delayMs}ms")

                wiredFullResetPending = true
                mainHandler.postDelayed({
                    if (closed) return@postDelayed
                    startIphone()
                }, delayMs)
                return
            }
            closeWiredStack(reason = "bring-up-failed ${error.javaClass.simpleName}: ${error.message ?: "-"}")
            if (error is Error) throw error
            decide(WirelessDecision.FAIL, WirelessSource.WiredRun, error = error)
        } finally {

            wiredControlReturned = true
            if (ncmOwnedLocally) {
                closeBestEffort("wired NCM") { ncm?.close() }
            }
        }
    }

    private fun runWiredUsbBootstrapUpgrade(csm: Iap2Session): Boolean {
        decide(WirelessDecision.CLOSE_STACK, WirelessSource.WiredBootstrap)
        if (closed) return false
        val mfi = mfiSession?.client
            ?: throw IphoneUsbException.DeviceUnavailable("MFi coprocessor client is unavailable")

        val hotspotInfo = startWirelessHotspot(wirelessGeneration.get())
        val hostAddress = hotspotInfo.hostAddress
            ?: throw IOException("USB bootstrap hotspot did not provide a usable host address")
        val hostAddressText = hostAddressText(hostAddress)

        hotspotStaSubnetPrefix = hotspotStaSubnetPrefixOf(hostAddress)
        val deviceIdentifier = hotspotInfo.bssid
            ?.takeUnless { it.equals(ADAPTER_ADDRESS_PLACEHOLDER, ignoreCase = true) }
            ?: airPlayConfig.deviceId
        debugLog(
            "usb-bootstrap hotspot ssid=${hotspotInfo.ssid} channel=${hotspotInfo.channel} " +
                "backend=${hotspotInfo.backend.label} host=$hostAddressText " +
                "identitySource=${if (deviceIdentifier == hotspotInfo.bssid) "interface" else "saved"}",
        )
        onStatus(
            CarPlayStatus.HotspotReady(
                ssid = hotspotInfo.ssid,
                band = hotspotInfo.bandLabel,
                channel = hotspotInfo.channel,
                bssid = deviceIdentifier,
                address = hostAddressText,
                backend = hotspotInfo.backend.label,
            ),
        )
        onStatus(CarPlayStatus.WaitingForPairedIphone)

        val wirelessAirPlayConfig = airPlayConfig.copy(deviceId = deviceIdentifier)
        var effectiveConfig = wirelessAirPlayConfig
        onStatus(CarPlayStatus.AttachingNetwork)
        val server = AirPlayTcpServer()
        when (
            val result = server.attach(
                bindAddress = hostAddress,
                config = wirelessAirPlayConfig,
                identity = identity,
                pairings = pairings,
                mfi = mfi,
                listener = sessionListener,
                media = media,

                handshakeIdleTimeoutMillis = AIRPLAY_HANDSHAKE_ZERO_BYTE_TIMEOUT_MILLIS,
            )
        ) {
            is AirPlayTcpServer.AttachResult.Started -> {
                airPlayServer = server
                effectiveConfig = wirelessAirPlayConfig.copy(port = result.port)
            }
            AirPlayTcpServer.AttachResult.AlreadyStarted ->
                throw IOException("USB bootstrap AirPlay transport is already attached")
            is AirPlayTcpServer.AttachResult.Failed -> throw IOException(result.message)
        }
        if (effectiveConfig.port != airPlayConfig.port) {
            debugLog(
                "usb-bootstrap AirPlay port fallback: ${airPlayConfig.port} occupied, " +
                    "using ${effectiveConfig.port} (injected into 0x5703 + Bonjour)",
            )
        }
        val bonjourClient = CarPlayBonjour(
            context = appContext,
            config = effectiveConfig,
            identity = identity,
            advertisedHost = hostAddress.hostAddress,
            useInterfaceMdns = true,
            onEvent = { event -> debugLog("usb-bootstrap bonjour: ${event.diagnosticSummary()}") },
        )
        bonjour = bonjourClient

        Thread(
            {
                try {
                    bonjourClient.start()
                    debugLog("usb-bootstrap Bonjour started (async)")
                } catch (error: Throwable) {
                    if (bonjour === bonjourClient) bonjour = null
                    runCatching { bonjourClient.close() }
                    debugLog(
                        "usb-bootstrap Bonjour 广播失败（非致命，继续 USB 引导段）: ${error.message}",
                    )
                }
            },
            "xcertplay-usb-bootstrap-bonjour",
        ).apply {
            isDaemon = true
            start()
        }

        val identification = config.identification.copy(
            usbWirelessUpgradeSsid = hotspotInfo.ssid,
        )
        val endpoint = Iap2WirelessCarPlayEndpoint(
            ssid = hotspotInfo.ssid,
            passphrase = hotspotInfo.passphrase,
            channel = hotspotInfo.channel,
            security = hotspotInfo.security,
            ipAddresses = listOf(hostAddressText),
            airPlayPort = effectiveConfig.port,
            deviceIdentifier = deviceIdentifier,
            publicKey = identity.publicKeyHex,
            sourceVersion = airPlayConfig.sourceVersion,
            bssid = hotspotInfo.bssid,
        )
        wirelessIdentification = identification
        wirelessAirPlayEndpoint = endpoint
        media.setIapTunnelHandler(::startWirelessTunnelControl)

        onStatus(CarPlayStatus.RunningControl)
        debugLog("usb-bootstrap iAP2 control starting over USB CSM")
        val controlResult = Iap2WirelessControlClient(
            session = csm,
            mfi = Iap2MfiAuthenticationClient(mfi),
        ).run(
            identification = identification,
            endpoint = endpoint,
            timeoutMillis = Iap2WirelessControlClient.NO_TIMEOUT_MILLIS,
            locationProvider = locationProvider,
            onIncoming = ::onRouteFrame,
            onProgress = { message -> debugLog("usb-bootstrap $message") },
            phoneOnAirPlay = { (airPlayServer?.acceptedConnectionCount() ?: 0) > 0 },
        )
        val acceptedTcp = airPlayServer?.acceptedConnectionCount() ?: 0
        debugLog(
            "usb-bootstrap control ended terminal=${controlResult.terminal} stage=${controlResult.stage} " +
                "wirelessCarPlayAvailable=${controlResult.wirelessCarPlayAvailableSeen} " +
                "carPlayStartSessions=${controlResult.carPlayStartSessionsSent} " +
                "postTransportConfigs=${controlResult.postTransportWiFiConfigurationsSent} " +
                "acceptedTcp=$acceptedTcp",
        )
        if (acceptedTcp > 0) {

            debugLog("usb-bootstrap line removed after WiFi session established; keeping session")
            return true
        }
        decide(WirelessDecision.CLOSE_STACK, WirelessSource.WiredBootstrap)
        return false
    }

    private fun wiredAttachFailureMessage(): String {
        val detail = lastWiredAttachFailure
        if (detail != null && detail.startsWith("kernel-ncm: ")) {
            return kernelNcmFailureMessage(detail.removePrefix("kernel-ncm: "))
        }
        return when {
            detail == null -> "Could not attach the NCM/AirPlay transport"
            detail.contains("no TUN device node") ||
                detail.contains("Cannot create interface") ||
                detail.contains("CONFIG_TUN missing") ->
                "USB 有线需要车机内核支持 VPN 隧道（TUN），本车机缺少 /dev/tun，" +
                    "有线模式不可用；请改用无线连接（车机热点/中继）"
            else -> "Could not attach the NCM/AirPlay transport ($detail)"
        }
    }

    private fun kernelNcmFailureMessage(detail: String): String {

        val marker = "class="
        val failureClass: String
        val reason: String
        if (detail.startsWith(marker)) {
            val space = detail.indexOf(' ')
            failureClass = if (space > 0) detail.substring(marker.length, space) else detail.removePrefix(marker)
            reason = if (space > 0) detail.substring(space + 1) else "-"
        } else {
            failureClass = "runtime"
            reason = detail
        }
        val head = when (failureClass) {
            "build" -> "构建问题（native 库缺失或符号不匹配，需确认装的是含新库的 APK）"
            "machine" -> "机器限制（本车内核没有可用的 cdc_ncm，换版本也无法启用）"
            else -> "运行期问题"
        }
        return "有线实验（内核 NCM）不可用：$head｜$reason；" +
            "已结束本次有线会话（不回退 TUN、不自动重试）。" +
            "取消勾选「有线实验：内核 NCM」后重连可回到原路径"
    }

    private fun failKernelNcmAttach(detail: String, failureClass: String = "runtime") {
        lastWiredAttachFailure = "kernel-ncm: class=$failureClass $detail"

        debugLog("wired kernel-ncm failed class=$failureClass reason=$detail")
    }

    private fun requestWiredTun(timeoutMillis: Long): ParcelFileDescriptor? {
        WiredVpnService.request(config.linkLocal)
        try {
            appContext.startService(
                Intent(appContext, WiredVpnService::class.java)
                    .putExtra(WiredVpnService.EXTRA_LINK_LOCAL, config.linkLocal),
            )
        } catch (error: Throwable) {

            debugLog("wired VPN service start failed: ${error.message}")
        }
        return WiredVpnService.awaitTun(timeoutMillis)
    }

    private fun attachWiredUserspaceNetwork(ncm: NcmUsbBridge, hostMac: ByteArray): LwipNcmBridge? {
        onStatus(CarPlayStatus.AttachingNetwork)
        debugLog("wired userspace lwIP: no tun/vpn; NCM frames go straight into lwIP")
        debugLog("wired userspace lwIP advertise link-local=$USERSPACE_LINK_LOCAL (ULA fd00::2 not advertised)")
        val lwip = LwipNcmBridge(
            ncm = ncm,
            hostMac = hostMac,
            hostLinkLocal = USERSPACE_LINK_LOCAL,
            onDebugLog = ::debugLog,
            onDiagnostic = ::debugLog,
            onError = { error ->
                debugLog("wired userspace lwIP error: ${error.message ?: error.javaClass.simpleName}")
                ncmAvoidControlId = ncmLastControlId ?: ncmAvoidControlId

                runCatching { wiredCsm?.close() }
            },
        )
        return try {
            lwip.start()
            debugLog("wired userspace lwIP bridge started")
            val server = AirPlayTcpServer()
            val listener = object : AirPlaySessionListener by wiredSessionListener() {
                override fun onPortBound(port: Int, isTcp: Boolean) {
                    lwip.registerPort(port, isTcp)
                    debugLog("wired userspace lwIP registered port=$port tcp=$isTcp")
                }
            }
            when (val result = server.attach(
                bindAddress = InetAddress.getByName("127.0.0.1"),
                config = airPlayConfig,
                identity = identity,
                pairings = pairings,
                mfi = mfiSession?.client,
                listener = listener,
                media = media,
            )) {
                is AirPlayTcpServer.AttachResult.Started -> {
                    airPlayServer = server
                    lwip.registerPort(result.port, isTcp = true)
                    debugLog("wired userspace AirPlay listener attached 127.0.0.1 port=${result.port}")
                    lwip.mdnsResponder = LwipMdnsResponder(
                        deviceName = airPlayConfig.deviceName,
                        hostLinkLocal = USERSPACE_LINK_LOCAL,
                        airPlayPort = result.port,
                        txtRecords = CarPlayBonjourProtocol.airPlayTxtRecords(airPlayConfig, identity),
                    )
                    lwip
                }
                is AirPlayTcpServer.AttachResult.Failed -> {
                    lastWiredAttachFailure = "userspace AirPlay listener: ${result.message}"
                    debugLog("wired userspace AirPlay attach failed: ${result.message}")
                    lwip.close()
                    null
                }
                AirPlayTcpServer.AttachResult.AlreadyStarted -> {
                    debugLog("wired userspace AirPlay transport is already attached")
                    lwip.close()
                    null
                }
            }
        } catch (error: Throwable) {
            lastWiredAttachFailure = error.message ?: error.javaClass.simpleName
            debugLog("wired userspace lwIP attach failed", error)
            runCatching { lwip.close() }
            null
        }
    }

    private fun attachWiredNetwork(ncm: NcmUsbBridge, hostMac: ByteArray): Ipv6NcmBridge? {
        onStatus(CarPlayStatus.AttachingNetwork)

        if (!WiredVpnService.tunDevicePresent()) {
            val reason = "no TUN device node (no /dev/tun, no /dev/net/tun); the kernel has no TUN support"
            lastWiredAttachFailure = reason
            debugLog("wired TUN device node missing: $reason")
            ncm.close()
            return null
        }

        if (config.wiredNcmGuardEnabled) {
            val guard = WiredNcmGuard(onDiagnostic = ::debugLog)
            guard.start()
            wiredNcmGuard = guard
        } else {
            debugLog("wired NCM guard disabled (vc76 no-root A/B build)")
        }
        var tun = requestWiredTun(WIRED_VPN_TUN_TIMEOUT_MILLIS)
        if (tun == null) {

            val firstReason = WiredVpnService.lastFailure()
            debugLog("wired VPN TUN unavailable${firstReason?.let { ": $it" } ?: ""}; reopening once")
            tun = requestWiredTun(WIRED_VPN_TUN_REOPEN_TIMEOUT_MILLIS)
            if (tun == null) {

                val reason = WiredVpnService.lastFailure()
                lastWiredAttachFailure = reason
                debugLog("wired VPN TUN unavailable after reopen${reason?.let { ": $it" } ?: ""}")
                ncm.close()
                return null
            }
            debugLog("wired VPN TUN reopened on retry")
        }
        val server = AirPlayTcpServer()
        when (val result = server.attach(
            bindAddress = InetAddress.getByName(config.linkLocal),
            config = airPlayConfig,
            identity = identity,
            pairings = pairings,
            mfi = mfiSession?.client,
            listener = wiredSessionListener(),
            media = media,
        )) {
            is AirPlayTcpServer.AttachResult.Started -> {
                airPlayServer = server
                debugLog("wired AirPlay listener attached port=${result.port}")

                val linkLocalAddr = InetAddress.getByName(config.linkLocal)
                val responder = WiredMdnsResponder(
                    bindAddress = linkLocalAddr,
                    airPlayConfig = airPlayConfig,
                    identity = identity,
                    onDiagnostic = ::debugLog,
                )
                if (responder.start()) {
                    wiredMdns = responder
                } else {
                    val advertiser = WiredBonjourAdvertiser(
                        bindAddress = linkLocalAddr,
                        config = airPlayConfig,
                        identity = identity,
                        onDiagnostic = ::debugLog,
                    )
                    advertiser.start()
                    wiredBonjour = advertiser
                }
            }
            AirPlayTcpServer.AttachResult.AlreadyStarted -> {
                debugLog("wired AirPlay transport is already attached")
                runCatching { tun.close() }
                ncm.close()
                return null
            }
            is AirPlayTcpServer.AttachResult.Failed -> {
                debugLog("wired AirPlay attach failed: ${result.message}")
                runCatching { tun.close() }
                ncm.close()
                return null
            }
        }
        val bridge = Ipv6NcmBridge(
            ncm = ncm,
            tun = tun,
            hostMac = hostMac,

            stallFatalMillis = if (airPlayConfig.disableAudioOutput) 15_000L else 6_000L,

            usbmuxAlive = {
                wiredControlLastRxAtNanos != 0L &&
                    System.nanoTime() - wiredControlLastRxAtNanos < USBMUX_ALIVE_WINDOW_MILLIS * 1_000_000L
            },
            onDiagnostic = ::debugLog,
            onError = { error ->
                debugLog("wired NCM bridge error: ${error.message ?: error.javaClass.simpleName}")

                ncmAvoidControlId = ncmLastControlId ?: ncmAvoidControlId

                runCatching { wiredCsm?.close() }
            },
        )

        (wiredMdns as? WiredMdnsResponder)?.let { responder ->
            responder.setHostMac(hostMac)
            responder.inlineFrameSender = { frame -> ncm.send(frame, 2000) }
            bridge.inboundFrameTap = responder::acceptFrame
        }
        bridge.start()
        return bridge
    }

    private fun attachKernelNcmNetwork(usbSession: Iap2UsbSession): KernelNcmInterface? {
        onStatus(CarPlayStatus.AttachingNetwork)
        debugLog("wired kernel-ncm: no tun/vpn, no NCM claim, no guard; kernel owns the data interface")
        val device = currentAppleDevice()
        if (device == null) {
            failKernelNcmAttach("iPhone disappeared before the kernel NCM probe")
            return null
        }
        val connection = usbSession.sharedConnection()
        val configuration = IphoneCarPlayConfiguration.find(device)

        val function = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            NcmFunctionDiscovery.findKernelAligned(device, runCatching { connection.rawDescriptors }.getOrNull())
                ?: NcmFunctionDiscovery.find(device, null, ncmAvoidControlId)
        } else {
            NcmFunctionDiscovery.find(device, configuration, ncmAvoidControlId)
        }
        if (function == null) {
            failKernelNcmAttach("iPhone configuration does not expose an NCM function")
            return null
        }
        debugLog("wired kernel-ncm probe control-iface=${function.control.id} data-iface=${function.data.id}")
        val kernel = try {
            KernelNcmProbe.restoreAndAwait(
                connection = connection,
                controlInterfaceId = function.control.id,
                onDiagnostic = ::debugLog,
                isCancelled = { closed },
            )
        } catch (error: KernelNcmException) {

            failKernelNcmAttach(error.reasonText, error.failure.failureClass)
            return null
        } catch (error: Throwable) {
            failKernelNcmAttach("${error.javaClass.simpleName}: ${error.message ?: "-"}")
            return null
        }
        debugLog("wired kernel-ncm probe iface=${kernel.name}")
        debugLog("wired kernel-ncm addr=${kernel.addressWithScope}")

        val server = AirPlayTcpServer()
        var boundPort = 0
        when (val result = server.attach(
            bindAddress = kernel.address,
            config = airPlayConfig,
            identity = identity,
            pairings = pairings,
            mfi = mfiSession?.client,
            listener = wiredSessionListener(),
            media = media,
        )) {
            is AirPlayTcpServer.AttachResult.Started -> {
                airPlayServer = server
                boundPort = result.port
            }
            AirPlayTcpServer.AttachResult.AlreadyStarted -> {
                failKernelNcmAttach("wired AirPlay transport is already attached")
                return null
            }
            is AirPlayTcpServer.AttachResult.Failed -> {
                failKernelNcmAttach("AirPlay bind on ${kernel.name} failed: ${result.message}")
                return null
            }
        }

        val responder = WiredMdnsResponder(
            bindAddress = kernel.address,
            airPlayConfig = airPlayConfig,
            identity = identity,
            onDiagnostic = ::debugLog,
            strictBind = true,
            kernelInterfaceName = kernel.name,
        )
        if (!responder.start()) {
            val reason = responder.lastFailure ?: "wired mDNS responder failed"
            server.detach()
            airPlayServer = null
            failKernelNcmAttach("mDNS on ${kernel.name} failed: $reason")
            return null
        }
        wiredMdns = responder
        debugLog(
            "wired kernel-ncm ready (no tun/vpn) iface=${kernel.name} " +
                "addr=${kernel.addressWithScope} port=$boundPort mac=${kernel.mac}",
        )
        return kernel
    }

    private fun pairNewRecord(client: LockdownPairingClient): LockdownPairRecord =
        client.pair(
            label = config.label,
            hostId = hostId,
            systemBuid = systemBuid,
            totalTimeoutMillis = PAIR_TIMEOUT_MILLIS,
            isCancelled = { closed },
        ).pairRecord.also(savePairRecord)

    private fun rejectedPairRecordError(error: Throwable): String? {
        var cause: Throwable? = error
        while (cause != null) {
            val message = cause.message.orEmpty()
            if (message.contains("InvalidPairRecord", ignoreCase = true)) return "InvalidPairRecord"
            if (message.contains("InvalidHostID", ignoreCase = true)) return "InvalidHostID"
            cause = cause.cause
        }
        return null
    }

    private fun closeWiredStack(restoreNetwork: Boolean = true, reason: String = "unspecified") {

        wiredStartWatchdogGeneration.incrementAndGet()
        debugLog("wired teardown starting reason=$reason")
        val activeServer = airPlayServer
        airPlayServer = null
        timedStep("WiredAirPlayServer") { activeServer?.detach() }

        val activeMdns = wiredMdns
        wiredMdns = null
        timedStep("WiredMdns") { activeMdns?.stop() }
        val activeBonjour = wiredBonjour
        wiredBonjour = null
        timedStep("WiredBonjour") { activeBonjour?.close() }

        val activeGuard = wiredNcmGuard
        wiredNcmGuard = null
        timedStep("WiredNcmGuard") { activeGuard?.close() }

        val activeCsm = wiredCsm
        wiredCsm = null
        timedStep("WiredCsm") { activeCsm?.close() }

        val activeMux = wiredMux
        wiredMux = null
        timedStep("WiredUsbMux") { activeMux?.close() }

        val activeBridge = wiredBridge
        wiredBridge = null
        timedStep("WiredNcmBridge") { activeBridge?.close() }

        wiredKernelNcm = null

        timedStep("WiredVpnTun") { WiredVpnService.shutdownTun() }

        try {
            appContext.stopService(Intent(appContext, WiredVpnService::class.java))
        } catch (error: Throwable) {
            debugLog("wired VPN service stop failed: ${error.message}")
        }

        if (restoreNetwork) {
            val dnsReachable = try {
                java.net.InetAddress.getByName("gitee.com")
                debugLog("wired post-teardown network: dns=gitee.com OK")
                true
            } catch (dnsError: Throwable) {
                debugLog("wired post-teardown network: dns=gitee.com FAIL ${dnsError.javaClass.simpleName}")
                false
            }
            try {
                val cm = appContext.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                    as? android.net.ConnectivityManager
                val active = cm?.activeNetworkInfo
                debugLog(
                    "wired post-teardown network: active=" +
                        (active?.let { "${it.typeName}/${it.detailedState}" } ?: "none"),
                )
            } catch (error: Throwable) {
                debugLog("wired post-teardown network probe failed: ${error.message}")
            }
            if (!dnsReachable) {
                val wifi = appContext.getSystemService(android.content.Context.WIFI_SERVICE)
                    as? android.net.wifi.WifiManager
                if (wifi != null) {

                    val wasEnabled = runCatching { wifi.isWifiEnabled }.getOrDefault(false)
                    if (wasEnabled) {
                        debugLog("wired post-teardown network: dns FAIL → Wi-Fi 重开强制重评")
                        runCatching { wifi.isWifiEnabled = false }
                            .onFailure { debugLog("wired network restore: Wi-Fi off failed ${it.message}") }
                        try {
                            Thread.sleep(1_200)
                        } catch (_: InterruptedException) {
                        }
                    } else {
                        debugLog("wired post-teardown network: dns FAIL + isWifiEnabled=false（疑似 ROM 误报）→ 直接 enable")
                    }
                    runCatching { wifi.isWifiEnabled = true }
                        .onFailure { debugLog("wired network restore: Wi-Fi on failed ${it.message}") }
                    try {
                        java.net.InetAddress.getByName("gitee.com")
                        debugLog("wired post-teardown network: dns after Wi-Fi re-toggle OK")
                    } catch (retryError: Throwable) {
                        debugLog(
                            "wired post-teardown network: dns after Wi-Fi re-toggle FAIL " +
                                retryError.javaClass.simpleName,
                        )
                    }
                }
            }
        }
        debugLog("wired teardown complete")
    }

    private fun ByteArray.macString(): String =
        joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun hasCachedIap2Uuid(device: BluetoothDevice): Boolean = try {
        device.uuids?.any { it.uuid.toString().equals(IAP2_IPHONE_UUID, ignoreCase = true) } == true
    } catch (_: Exception) {
        false
    }

    private fun isBluetoothDeviceConnected(device: BluetoothDevice): Boolean = try {
        val method = BluetoothDevice::class.java.getMethod("isConnected")
        method.invoke(device) as? Boolean == true
    } catch (error: RuntimeException) {
        Log.w(IphoneCarPlayConfiguration.TAG, "Could not read Bluetooth connection state", error)
        false
    } catch (error: Exception) {

        false
    }

    private fun connectedBluetoothDevices(adapter: BluetoothAdapter): Set<BluetoothDevice> {
        val profiles = listOf(
            "HEADSET" to (BluetoothProfile.HEADSET to BluetoothHeadset::class.java),
            "A2DP" to (BluetoothProfile.A2DP to BluetoothA2dp::class.java),
        )
        val devices = java.util.Collections.synchronizedSet(mutableSetOf<BluetoothDevice>())
        val completed = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val latch = CountDownLatch(profiles.size)
        val startedAt = SystemClock.elapsedRealtime()
        for ((name, profileSpec) in profiles) {
            collectConnectedDevices(
                adapter = adapter,
                profile = profileSpec.first,
                profileClass = profileSpec.second,
                devices = devices,
                profileName = name,
                completed = completed,
                latch = latch,
            )
        }
        if (!latch.await(CONNECTED_PROFILE_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
            val missing = profiles.map { it.first }.filter { it !in completed }
            Log.w(
                IphoneCarPlayConfiguration.TAG,
                "Timed out reading Bluetooth profiles=${missing.joinToString(",")} " +
                    "after ${SystemClock.elapsedRealtime() - startedAt}ms",
            )
        }
        return synchronized(devices) { devices.toSet() }
    }

    private fun <T : BluetoothProfile> collectConnectedDevices(
        adapter: BluetoothAdapter,
        profile: Int,
        profileClass: Class<T>,
        devices: MutableSet<BluetoothDevice>,
        profileName: String,
        completed: MutableSet<String>,
        latch: CountDownLatch,
    ) {

        val finished = AtomicBoolean(false)
        fun finish() {
            if (finished.compareAndSet(false, true)) {
                completed.add(profileName)
                latch.countDown()
            }
        }
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profileId: Int, proxy: BluetoothProfile) {
                try {
                    if (profileClass.isInstance(proxy)) {
                        devices.addAll(proxy.connectedDevices.orEmpty())
                    }
                } catch (error: SecurityException) {
                    Log.w(IphoneCarPlayConfiguration.TAG, "Could not read connected Bluetooth devices", error)
                } finally {
                    adapter.closeProfileProxy(profileId, proxy)
                    finish()
                }
            }

            override fun onServiceDisconnected(profileId: Int) {
                finish()
            }
        }
        if (!adapter.getProfileProxy(appContext, listener, profile)) {

            finish()
        }
    }

    private fun isBluetoothEffectivelyEnabled(adapter: BluetoothAdapter): Boolean {
        val adapterOn = runCatching { adapter.isEnabled }.getOrDefault(false)
        if (adapterOn) return true
        val settingsOn = runCatching {
            Settings.Secure.getInt(appContext.contentResolver, "bluetooth_on", 0) == 1
        }.getOrDefault(false)
        if (settingsOn) {
            debugLog("bluetooth adapter reports off but Settings.Secure bluetooth_on=1 (OEM state lag) — treating as on")
        }
        return settingsOn
    }

    @Suppress("DEPRECATION")
    private fun ensureBluetoothEnabled(adapter: BluetoothAdapter): Boolean {
        val requested = runCatching { adapter.enable() }.getOrDefault(false)
        debugLog("bluetooth both sources off — auto enable requested=$requested")
        repeat(16) {
            Thread.sleep(500)
            if (isBluetoothEffectivelyEnabled(adapter)) return true
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun accessoryBluetoothMac(adapter: BluetoothAdapter): String {
        val address = try {
            adapter.address
        } catch (_: SecurityException) {
            null
        }
        val settingsAddress = try {
            Settings.Secure.getString(appContext.contentResolver, "bluetooth_address")
        } catch (_: SecurityException) {
            null
        }
        val live = listOfNotNull(address, settingsAddress).firstOrNull {
            BLUETOOTH_ADDRESS.matches(it) &&
                !it.equals(ADAPTER_ADDRESS_PLACEHOLDER, ignoreCase = true)
        }

        if (live != null) {
            cachedLocalBtMac = live
            return live
        }
        return cachedLocalBtMac ?: airPlayConfig.btMac
    }

    private fun hostAddressText(address: InetAddress): String {
        val text = address.hostAddress?.substringBefore('%')
        if (text.isNullOrBlank()) {
            throw IOException("Wireless hotspot host address is unavailable")
        }
        return text
    }

    private fun observeHotspotIdentity(
        source: String,
        generation: Int,
        info: WirelessHotspotInfo,
        addrValid: String,
    ) {
        val observed = HotspotInterfaceBssid.read(info.interfaceName)
        val issued = info.bssid
        val changed = observed != null && issued != null && !observed.equals(issued, ignoreCase = true)
        debugLog(
            "hotspot identity source=$source gen=$generation " +
                "iface=${info.interfaceName ?: "unknown"} " +
                "issued=${issued ?: "unknown"} observed=${observed ?: "unknown"} changed=$changed" +
                " addrValid=$addrValid",
        )
        startHotspotLivenessSampler(generation, info.interfaceName)
    }

    private fun startHotspotLivenessSampler(generation: Int, interfaceName: String?) {
        val name = interfaceName ?: return
        if (livenessSamplerGeneration == generation) return
        livenessSamplerGeneration = generation
        Thread(
            {
                var last = ""
                while (true) {
                    if (closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get()) {
                        return@Thread
                    }
                    val now = snapshotHotspotInterface(name)
                    if (now != last) {
                        debugLog("hotspot liveness gen=$generation $now")
                        last = now
                    }
                    try {
                        Thread.sleep(HOTSPOT_LIVENESS_SAMPLE_MILLIS)
                    } catch (interrupted: InterruptedException) {
                        return@Thread
                    }
                }
            },
            "xcertplay-hotspot-liveness",
        ).apply { isDaemon = true }.start()
    }

    private fun snapshotHotspotInterface(interfaceName: String): String = try {
        val nif = NetworkInterface.getByName(interfaceName)
        if (nif == null) {
            "iface=$interfaceName present=false"
        } else {
            val ipv4 = nif.inetAddresses.toList()
                .firstOrNull { it is Inet4Address }?.hostAddress ?: "none"
            val mac = HotspotInterfaceBssid.read(interfaceName) ?: "unknown"
            "iface=$interfaceName present=true up=${nif.isUp} ipv4=$ipv4 mac=$mac"
        }
    } catch (failure: Throwable) {
        "iface=$interfaceName read-failed=${failure.javaClass.simpleName}"
    }

    private fun logHotspotStaArp(reason: String) {
        val prefix = hotspotStaSubnetPrefix
        val (entries, excludedCountValue) = try {
            val file = File("/proc/net/arp")
            if (!file.exists()) {
                debugLog("hotspot sta-arp at=$reason subnet=$prefix unreadable=no-file")
                return
            }
            val excluded = localStaExclusionAddresses()
            var excludedCount = 0
            val peers = file.useLines { lines ->
                lines.drop(1).mapNotNull { line ->
                    val columns = line.trim().split(Regex("\\s+"))
                    val ip = columns.firstOrNull()?.takeIf { it.startsWith(prefix) }
                        ?: return@mapNotNull null

                    if (ip in excluded) {
                        excludedCount++
                        return@mapNotNull null
                    }

                    StaArpPeer(
                        ip = ip,
                        flags = columns.getOrNull(2) ?: "?",
                        mac = maskStaMac(columns.getOrNull(3)),
                    )
                }.toList()
            }
            peers to excludedCount
        } catch (error: Throwable) {
            debugLog(
                "hotspot sta-arp at=$reason subnet=$prefix " +
                    "unreadable=${error.javaClass.simpleName}",
            )
            return
        }
        val ipText = if (entries.isEmpty()) "none" else entries.joinToString(",") { it.ip }
        val macText = if (entries.isEmpty()) {
            "none"
        } else {
            entries.joinToString(",") { "${it.mac}(${it.flags})" }
        }

        debugLog(
            "hotspot sta-arp at=$reason subnet=$prefix " +
                "associated=${entries.any { arpFlagsComplete(it.flags) }} " +
                "count=${entries.size} ips=$ipText macs=$macText excluded=$excludedCountValue",
        )

        for (entry in entries) {
            runCatching { hotspotStaArpListener?.invoke(InetAddress.getByName(entry.ip)) }
        }
    }

    private fun maskStaMac(raw: String?): String {
        val value = raw?.trim()?.lowercase(Locale.US) ?: return "unknown"
        val parts = value.split(":")
        if (parts.size != 6 || parts.any { it.length != 2 }) return "unknown"
        var hash = 2166136261u.toInt()
        for (ch in value) {
            hash = hash xor ch.code
            hash *= 16777619
        }
        val tag = String.format(Locale.US, "%04x", hash and 0xFFFF)
        return parts.take(3).joinToString(":") + ":**:**:**#" + tag
    }

    private data class StaArpPeer(val ip: String, val flags: String, val mac: String)

    private fun arpFlagsComplete(flags: String?): Boolean {
        val parsed = flags?.trim()?.removePrefix("0x")?.removePrefix("0X")?.toIntOrNull(16)
            ?: return false
        return parsed and ARP_FLAG_COMPLETE != 0
    }

    private fun hotspotStaArpState(): Boolean? {
        val prefix = hotspotStaSubnetPrefix
        return try {
            val file = File("/proc/net/arp")
            if (!file.exists()) {
                null
            } else {
                val excluded = localStaExclusionAddresses()
                file.useLines { lines ->
                    lines.drop(1).any { line ->
                        val columns = line.trim().split(Regex("\\s+"))
                        val address = columns.firstOrNull()

                        arpFlagsComplete(columns.getOrNull(2)) &&
                            address != null && address.startsWith(prefix) && address !in excluded
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun localStaExclusionAddresses(): Set<String> {
        val excluded = HashSet<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return excluded
            while (interfaces.hasMoreElements()) {
                val inetAddresses = interfaces.nextElement().inetAddresses
                while (inetAddresses.hasMoreElements()) {
                    val address = inetAddresses.nextElement()
                    if (address is Inet4Address) {
                        address.hostAddress?.substringBefore('%')?.let { excluded.add(it) }
                    }
                }
            }
        } catch (_: Throwable) {

        }
        try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val gateway = wifi?.dhcpInfo?.gateway ?: 0
            if (gateway != 0) {

                excluded.add(
                    String.format(
                        Locale.US,
                        "%d.%d.%d.%d",
                        gateway and 0xff,
                        (gateway shr 8) and 0xff,
                        (gateway shr 16) and 0xff,
                        (gateway shr 24) and 0xff,
                    ),
                )
            }
        } catch (_: Throwable) {

        }
        return excluded
    }

    private fun hotspotStaAssociationState(): Boolean? {
        val clients = hotspot?.staClientCount() ?: -1
        val arp = hotspotStaArpState()
        if (clients > 0 || arp == true) return true
        if (arp == false) {

            return if (clients == 0) false else recentlyConnectedOverAirPlay()
        }

        if (recentlyConnectedOverAirPlay()) return true

        return if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.KITKAT_WATCH) false else null
    }

    private fun hotspotStaSubnetPrefixOf(address: InetAddress): String {
        if (address !is Inet4Address) return DEFAULT_HOTSPOT_STA_SUBNET_PREFIX
        val text = address.hostAddress?.substringBefore('%') ?: return DEFAULT_HOTSPOT_STA_SUBNET_PREFIX
        val lastDot = text.lastIndexOf('.')
        if (lastDot <= 0) return DEFAULT_HOTSPOT_STA_SUBNET_PREFIX
        return text.substring(0, lastDot + 1)
    }

    private fun closeBestEffort(name: String, close: () -> Unit) {
        try {
            close()
        } catch (error: Throwable) {
            debugLog("$name teardown failed", error)
        }
    }

    private inline fun timedStep(name: String, close: () -> Unit) {
        val startedNs = System.nanoTime()
        var ok = true
        try {
            close()
        } catch (error: Throwable) {
            ok = false
            debugLog("$name teardown failed", error)
        }
        debugLog(
            "teardown resource=$name completed=$ok " +
                "elapsedMs=${(System.nanoTime() - startedNs) / 1_000_000}",
        )
    }

    private fun controlLoopTimeoutMillis(): Long = when {
        config.locationReportingEnabled -> LOCATION_CONTROL_LOOP_TIMEOUT_MILLIS
        else -> CONTROL_LOOP_TIMEOUT_MILLIS
    }

    private fun closeMfiSession() {
        val session = mfiSession
        mfiSession = null
        if (session != null) {
            executor.execute {
                try {
                    session.close()
                } catch (_: Exception) {

                }
            }
        }
    }

    private fun isBluetoothHandoffCommand(type: String): Boolean =
        type.equals("disableBluetooth", ignoreCase = true) ||
            type.equals("disable-bluetooth", ignoreCase = true)

    private fun fail(error: Throwable, failureClass: CarPlayFailureClass = CarPlayFailureClass.Unknown) {
        if (closed) return

        wirelessZombieMode = false
        lastWirelessFailureClass = null
        val resolved = if (failureClass != CarPlayFailureClass.Unknown) {
            failureClass
        } else {
            error.carPlayFailureClass()
        }
        onStatus(CarPlayStatus.Failed(error.message ?: error.javaClass.simpleName, resolved))
    }

    private fun debugLog(message: String) {
        Log.i(IphoneCarPlayConfiguration.TAG, message)
        try {
            uiListener?.onDebugLog(message)
        } catch (error: Exception) {
            Log.w(IphoneCarPlayConfiguration.TAG, "debug log callback failed", error)
        }
    }

    private fun debugLog(message: String, error: Throwable) {
        Log.w(IphoneCarPlayConfiguration.TAG, message, error)
        try {

            val topFrames = error.stackTrace
                .take(4)
                .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            uiListener?.onDebugLog(
                "$message: ${error.javaClass.simpleName}: ${error.message ?: "-"} [$topFrames]",
            )
        } catch (callbackError: Exception) {
            Log.w(IphoneCarPlayConfiguration.TAG, "debug log callback failed", callbackError)
        }
    }

    private fun onStatus(status: CarPlayStatus) {
        if (closed) return
        mainHandler.post {
            if (!closed && status != lastReportedStatus) {
                lastReportedStatus = status
                uiListener?.onDebugLog(status.debugLogMessage())
                uiStatusReporter?.invoke(status)
            }
        }
    }

    private fun CarPlayStatus.debugLogMessage(): String = when (this) {
        CarPlayStatus.DiscoveringMfi ->
            "STEP mfi/start: loading the local offline MFi identity"
        CarPlayStatus.MfiReady ->
            "STEP mfi/ready: MFi authentication provider is ready"
        CarPlayStatus.StartingHotspot ->
            "STEP wifi/ap: attaching to the car's own hotspot"
        is CarPlayStatus.HotspotReady ->
            "STEP wifi/ap-ready: backend=$backend ssid=$ssid band=$band " +
                "channel=$channel bssid=$bssid address=$address"
        CarPlayStatus.WaitingForPairedIphone ->
            "STEP bt/select: waiting for a paired or connected iPhone"
        CarPlayStatus.ConnectingBluetooth ->
            "STEP bt/rfcomm: connecting to the iPhone iAP2 RFCOMM service"
        CarPlayStatus.RunningWireless ->
            "STEP iap2/wireless: Bluetooth control loop running"
        CarPlayStatus.WirelessActive ->

            "STEP wireless/active: wireless CarPlay session active"
        CarPlayStatus.AttachingNetwork ->
            "STEP network/attach: starting the AirPlay TCP listener"
        CarPlayStatus.DiscoveringIphone ->
            "STEP usb/discover: discovering a connected iPhone"
        CarPlayStatus.WaitingForIphone ->
            "STEP usb/wait: waiting for an iPhone to be plugged in"
        CarPlayStatus.RequestingIphonePermission ->
            "STEP usb/permission: requesting USB permission for the iPhone"
        CarPlayStatus.WaitingForReenumeration ->
            "STEP usb/reenumerate: waiting for the iPhone to re-enumerate"
        CarPlayStatus.SelectingConfiguration ->
            "STEP usb/config: selecting the CarPlay USB configuration"
        CarPlayStatus.OpeningDataPaths ->
            "STEP usb/open: opening the USBMUX and NCM data paths"
        CarPlayStatus.Pairing ->
            "STEP usb/pair: performing Lockdown pairing with the iPhone"
        CarPlayStatus.ConnectingControl ->
            "STEP usb/carkit: opening com.apple.carkit.service over lockdown"
        CarPlayStatus.RunningControl ->
            "STEP iap2/wired: wired control loop running"
        CarPlayStatus.ControlEnded ->
            "STEP control/end: the control window ended"
        is CarPlayStatus.Failed ->
            "ERROR $message"
        is CarPlayStatus.RecoveryHint ->
            "HINT $message"
    }

    private class PendingTouch(
        val contacts: List<AirPlayContact>,
        val sticky: Boolean,

        val enqueuedNs: Long = System.nanoTime(),
    )

    companion object {

        @Volatile
        private var lastAirPlayTcpAtElapsedMillisShared: Long = 0L

        private const val IAP2_IPHONE_UUID = "00000000-deca-fade-deca-deafdecacafe"

        private const val USERSPACE_LINK_LOCAL = "fe80::2"

        @Volatile private var cachedLocalBtMac: String? = null

        private const val PAIR_TIMEOUT_MILLIS = 5 * 60_000L

        private const val PERMISSION_POLL_INTERVAL_MILLIS = 120L
        private const val PERMISSION_POLL_TIMEOUT_MILLIS = 120_000L

        private const val DEVICE_AVAILABILITY_POLL_INTERVAL_MILLIS = 500L

        private const val IPHONE_WAIT_PROMPT_MILLIS = 10_000L
        private const val MAXIMUM_REENUMERATION_ATTEMPTS = 2
        private const val WIRED_VPN_TUN_TIMEOUT_MILLIS = 10_000L

        private const val WIRED_VPN_TUN_REOPEN_TIMEOUT_MILLIS = 4_000L
        private const val HOTSPOT_START_TIMEOUT_MILLIS = 60_000L

        private const val HOTSPOT_LIVENESS_SAMPLE_MILLIS = 5_000L

        private const val P2P_FALLBACK_START_TIMEOUT_MILLIS = 20_000L
        private const val CONTROL_LOOP_TIMEOUT_MILLIS = 5 * 60_000L
        private const val LOCATION_CONTROL_LOOP_TIMEOUT_MILLIS = 24 * 60 * 60 * 1_000L
        private const val WIRELESS_HANDOFF_TIMEOUT_MILLIS = 45_000L

        private const val WIRELESS_TCP_ANCHOR_TIMEOUT_MILLIS = 45_000L

        private const val FIRST_TCP_TIMEOUT_MILLIS = 60_000L

        private const val FIRST_TCP_GRACE_MILLIS = 35_000L

        private const val FIRST_TCP_TIMEOUT_WARM_MILLIS = 25_000L
        private const val FIRST_TCP_GRACE_WARM_MILLIS = 10_000L

        private const val FIRST_TCP_GRACE_CREDENTIAL_MILLIS = 45_000L

        private const val RELAY_TEST_FIRST_TCP_TIMEOUT_MILLIS = 150_000L

        private const val REENUMERATION_WATCHDOG_MILLIS = 15_000L

        private const val REENUMERATION_POLL_INTERVAL_MILLIS = 120L

        private const val PRE_STREAM_EOF_RESTART_THRESHOLD = 2

        private const val PEER_END_INVITATION_MAX_SENDS = 2
        private const val PEER_END_INVITATION_FIRST_DELAY_MILLIS = 1_000L
        private const val PEER_END_INVITATION_RETRY_DELAY_MILLIS = 1_500L

        private const val MAX_WIRELESS_RETRIES = 5
        private const val WIRELESS_RETRY_DELAY_BASE_MILLIS = 4_000L
        private const val WIRELESS_RETRY_DELAY_MAX_MILLIS = 15_000L

        private const val CAR_HOTSPOT_WAIT_POLL_MILLIS = 5_000L
        private const val CAR_HOTSPOT_WAIT_HINT =
            "车机热点未开启：请在车机设置中打开热点，开启后会自动连接"

        private const val CREDENTIAL_JOIN_TIMEOUT_MILLIS = 12_000L

        private const val CREDENTIAL_JOIN_TIMEOUT_FIRST_ATTEMPT_MILLIS = 45_000L

        private const val CREDENTIAL_JOIN_TIMEOUT_HOTSPOT_MILLIS = 70_000L

        private const val CREDENTIAL_AUTH_SILENCE_RECOVERY_MILLIS = 45_000L

        private const val DEFAULT_HOTSPOT_STA_SUBNET_PREFIX = "192.168.250."

        private const val START_SESSION_STA_ABSENT_WAIT_NANOS = 8_000_000_000L

        private const val RELAY_STA_ABSENT_WAIT_NANOS = 3_000_000_000L

        private const val ARP_FLAG_COMPLETE = 0x2

        private const val STA_WATCH_INTERVAL_MILLIS = 5_000L

        private const val STA_ABSENT_CONFIRM_MILLIS = 15_000L

        private const val AUTO_RETRY_SLOW_INTERVAL_MILLIS = 5 * 60 * 1000L

        private const val STALE_SESSION_BOUNCE_DELAY_MILLIS = 8_000L

        private const val MAX_WIRED_RETRIES = 5
        private const val WIRED_RETRY_DELAY_BASE_MILLIS = 4_000L
        private const val WIRED_RETRY_DELAY_MAX_MILLIS = 15_000L

        private const val WIRED_ESTABLISH_WATCHDOG_MILLIS = 25_000L

        private const val WIRED_START_WATCHDOG_MAX_RETRIES = 2
        private const val WIRED_WEDGE_RETRY_DELAY_MILLIS = 30_000L

        private const val USBMUX_ALIVE_WINDOW_MILLIS = 8_000L

        private const val ZOMBIE_WINDOW_MILLIS = 500L
        private const val ZOMBIE_FAST_RETRY_MILLIS = 4_000L
        private const val ZOMBIE_LONG_RETRY_1_MILLIS = 30_000L
        private const val ZOMBIE_LONG_RETRY_2_MILLIS = 60_000L

        private const val MAX_PENDING_TOUCH = 8
        private const val TOUCH_STATS_INTERVAL_NS = 5_000_000_000L
        private val RETRYABLE_WIRELESS_FAILURES = listOf(
            "connection abort",
            "iap2 link ended",
            "connection reset",
            "broken pipe",
            "connection refused",
            "service discovery failed",
            "eof",
            "closed before tunnel iap2 ready",

            "first tcp timeout",

            "handoff timed out",

            "airplay stalled",

            "media stall",

            "sta gone",
        )
        private const val RFCOMM_CONNECT_TIMEOUT_MILLIS = 15_000L
        private const val RFCOMM_FALLBACK_DELAY_MILLIS = 150L

        private const val DISCOVERY_CANCEL_SETTLE_MILLIS = 400L
        private const val RFCOMM_ROUNDS = 3
        private val RFCOMM_ROUND_BACKOFF_MILLIS = longArrayOf(600L, 1_500L)

        private const val CONNECTED_PROFILE_WAIT_MILLIS = 3_000L

        private const val RFCOMM_PROBE_BEFORE_CONNECT = false

        private val RFCOMM_DIRECT_CHANNELS = intArrayOf(1, 2, 3)
        private const val RFCOMM_DIRECT_TIMEOUT_MILLIS = 3_000L

        private const val SDP_QUERY_SETTLE_MILLIS = 1_500L
        private const val SDP_FAILURE_HINT_AFTER = 2
        private const val EXECUTOR_CLOSE_TIMEOUT_MILLIS = 2_000L
        private const val ADAPTER_ADDRESS_PLACEHOLDER = "02:00:00:00:00:00"
        private val BLUETOOTH_ADDRESS = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
    }
}
