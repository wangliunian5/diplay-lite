package com.shilapi.xcertplay.network

import android.Manifest
import android.annotation.TargetApi
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.ScanResult
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class WifiP2pGroupManager(
    context: Context,
    private val diagnostic: (String) -> Unit = {},
    private val preferredChannel: Int = WifiP2pChannels.AUTO,
) : WirelessHotspotManager {
    init {
        require(WifiP2pChannels.isValid(preferredChannel)) { "Unsupported Wi-Fi Direct channel: $preferredChannel" }
    }
    private val appContext = context.applicationContext

    private val p2pManager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        ?: throw IllegalStateException("WifiP2pManager is unavailable")
    private val stateLock = Object()

    private val legacyChannelLock = Any()
    private var legacyRestrictionOwned = false
    private val random = SecureRandom()
    private val configurationMemory = P2pConfigurationMemory(appContext)
    private var rememberedAttempt: P2pConfigurationMemory.Record? = null
    private var pendingSuccess: (() -> Boolean)? = null
    private var carPlayConfirmed = false
    private val ownership = appContext.getSharedPreferences("carplay_wifi_p2p", Context.MODE_PRIVATE)
    private val ssidPrefix by lazy {

        val id = runCatching { Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID) }
            .getOrNull()?.takeIf { it.isNotBlank() }
            ?: ownership.getString("fallback_id", null)
            ?: java.util.UUID.randomUUID().toString().also {
                check(ownership.edit().putString("fallback_id", it).commit())
            }
        P2pOwnership.prefix(appContext.packageName, id)
    }

    private var channel: WifiP2pManager.Channel? = null
    private var callbackThread: HandlerThread? = null
    private var created = false
    private var closed = false
    private var startAttempt: StartAttempt? = null
    @Volatile private var observedCreatedName: String? = null
    @Volatile private var requestedName: String? = null

    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
        val legacyChannels = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        if (legacyChannels) {
            diagnostic("Wi-Fi P2P legacy channel API sdk=${Build.VERSION.SDK_INT}")
        }
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "WifiP2pGroupManager.start must not run on the main thread"
        }
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }

        val attempt = StartAttempt()
        synchronized(stateLock) {
            check(!closed) { "WifiP2pGroupManager is closed" }
            check(startAttempt == null && !created) {
                "A Wi-Fi P2P group is already starting or active"
            }
            startAttempt = attempt
        }

        val thread = HandlerThread("xcertplay-wifi-p2p").apply { start() }
        attempt.thread = thread
        val deadlineNanos = deadlineAfter(timeoutMillis)
        val credentials = randomCredentials()

        try {
            val station = readStation()
            val stationFrequency = station.alignmentFrequency

            val fiveGhz = checkPrerequisites(station) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
            if (!fiveGhz && preferredChannel == WifiP2pChannels.AUTO) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                    diagnostic("Wi-Fi P2P 5 GHz skipped: API<21 cannot report band support; 2.4 GHz first")
                } else {
                    diagnostic("Wi-Fi P2P 5 GHz skipped: the Wi-Fi chip reports no 5 GHz band")
                }
            }
            val remembered = configurationMemory.read()
            val preferred = remembered?.takeIf {
                preferredChannel == WifiP2pChannels.AUTO && it.stationMHz == stationFrequency
            }
            diagnostic("Wi-Fi P2P channel preference=${WifiP2pChannels.describe(preferredChannel)} " +
                "frequencyMHz=${WifiP2pChannels.frequencyMhz(preferredChannel) ?: "auto"}")
            diagnostic(when {
                WifiP2pChannels.band(preferredChannel) != null -> "Wi-Fi P2P remembered skipped=band_preference"
                preferredChannel != WifiP2pChannels.AUTO -> "Wi-Fi P2P remembered skipped=manual_channel"
                preferred != null -> {
                    val position = if (P2pStartupRecovery.plan(stationFrequency, preferred.request).first() == preferred.request)
                        "first" else "deferred"
                    "Wi-Fi P2P remembered $position mode=${preferred.request.mode} frequencyMHz=${preferred.request.frequencyMHz ?: "auto"}"
                }
                remembered != null -> "Wi-Fi P2P remembered skipped=station_channel_changed"
                else -> "Wi-Fi P2P remembered unavailable"
            })
            val p2pChannel = p2pManager.initialize(
                appContext,
                thread.looper,
                createChannelListener(attempt),
            )
            attempt.channel = p2pChannel
            synchronized(stateLock) {
                ensureStartActiveLocked(attempt)
                channel = p2pChannel
                callbackThread = thread
            }

            val existing = requestGroupInfo(attempt, p2pChannel, REQUEST_POLL_NANOS, requireResponse = true)
            diagnostic("Wi-Fi P2P existingGroup=${existing != null}" +
                if (existing != null) " name=${existing.networkName ?: "unknown"} owner=${existing.isGroupOwner}" else "")
            if (existing != null) {
                if (!P2pOwnership.canReclaim(existing.isGroupOwner, existing.networkName,
                        ownership.getString("owned_ssid", null), ssidPrefix)) {

                    resetForeignGroup(attempt, p2pChannel, existing, deadlineNanos)
                } else {
                    diagnostic("Wi-Fi P2P reclaiming retained owned group")
                    removeGroupBlocking(p2pChannel, existing.networkName)
                    val removalDeadline = minOf(deadlineNanos, deadlineAfter(REMOVE_GROUP_TIMEOUT_MILLIS))
                    while (requestGroupInfo(attempt, p2pChannel, REQUEST_POLL_NANOS, requireResponse = true) != null) {
                        if (remainingNanos(removalDeadline) == 0L) throw IOException("Wi-Fi Direct reset did not finish")
                        synchronized(stateLock) { waitNanos(TimeUnit.MILLISECONDS.toNanos(100)) }
                    }
                }
            }

            val creation = P2pStartupRecovery.create(
                stationFrequency = stationFrequency,
                preferred = preferred?.request,
                preferredChannel = preferredChannel,

                bandRequests = !legacyChannels,
                fiveGhz = fiveGhz,
                beforeRetry = {
                    ensureStartActive(attempt)

                    synchronized(stateLock) { waitNanos(TimeUnit.MILLISECONDS.toNanos(500)) }
                    ensureStartActive(attempt)
                    checkPrerequisites(readStation())
                    if (requestGroupInfo(attempt, p2pChannel, REQUEST_POLL_NANOS, requireResponse = true) != null) {
                        throw P2pResetRequiredException()
                    }
                },
                request = { selection ->
                    ensureStartActive(attempt)
                    if (remainingNanos(deadlineNanos) == 0L) throw IOException("Wi-Fi Direct startup timed out")
                    if (legacyChannels) requestLegacyOperatingChannel(attempt, p2pChannel, selection)

                    val config = if (
                        legacyChannels || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                        selection.mode == P2pCreationMode.SYSTEM_DEFAULT
                    ) null else {
                        P2pConfigBuildDiagnostics.build(Build.VERSION.SDK_INT, selection, diagnostic) {
                            val builder = WifiP2pConfig.Builder()
                                .setNetworkName(credentials.ssid)
                                .setPassphrase(credentials.passphrase)
                            when (selection.mode) {
                                P2pCreationMode.BAND_5_GHZ -> builder.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                                P2pCreationMode.BAND_2_GHZ -> builder.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                                else -> builder.setGroupOperatingFrequency(requireNotNull(selection.frequencyMHz))
                            }
                            builder.build()
                        }
                    }
                    if (config != null && !ownership.edit().putString("owned_ssid", credentials.ssid).commit()) {
                        throw IOException("Could not record Wi-Fi P2P group ownership")
                    }
                    val request = CreateRequest()

                    requestedName = if (config == null) null else credentials.ssid
                    synchronized(stateLock) {
                        ensureStartActiveLocked(attempt)
                        attempt.request = request
                    }
                    diagnostic("Wi-Fi P2P create mode=${selection.mode} frequencyMHz=${selection.frequencyMHz ?: "auto"}")

                    val usingRemembered = preferred?.request == selection
                    if (usingRemembered) synchronized(stateLock) { rememberedAttempt = preferred }
                    try {
                        if (legacyChannels) {

                            p2pManager.createGroup(p2pChannel, createActionListener(attempt, request))
                        } else {

                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                p2pManager.createGroup(p2pChannel, config, createActionListener(attempt, request))
                            } else {
                                p2pManager.createGroup(p2pChannel, createActionListener(attempt, request))
                            }
                        }
                        awaitGroupCreated(attempt, request, deadlineNanos, timeoutMillis)
                    } catch (failure: P2pCreateRejected) {
                        if (usingRemembered && failure.reason == WifiP2pManager.ERROR && preferred != null) {
                            if (configurationMemory.forget(preferred)) diagnostic("Wi-Fi P2P remembered cleared=create_rejected")
                        }
                        throw failure
                    }
                },
            )
            val group = if (legacyChannels) {
                awaitUsableGroupLegacy(attempt, p2pChannel, creation, deadlineNanos, timeoutMillis)
            } else {
                awaitUsableGroup(
                    attempt = attempt,
                    channel = p2pChannel,
                    credentials = if (creation.mode == P2pCreationMode.SYSTEM_DEFAULT) null else credentials,
                    deadlineNanos = deadlineNanos,
                    timeoutMillis = timeoutMillis,
                )
            }
            if (!ownership.edit().putString("owned_ssid", group.ssid).commit()) {
                throw IOException("Could not record Wi-Fi P2P group ownership")
            }
            diagnostic("Wi-Fi P2P ready mode=${creation.mode} band=${group.bandLabel} channel=${group.channel} " +
                "frequencyMHz=${group.frequencyMHz} verified=${!legacyChannels}")
            if (legacyChannels) {
                diagnostic("Wi-Fi P2P channel requestedMHz=${creation.frequencyMHz ?: "auto"} " +
                    "actualMHz=unavailable matched=unverified")
            } else {
                diagnostic("Wi-Fi P2P channel requestedMHz=${creation.frequencyMHz ?: "auto"} actualMHz=${group.frequencyMHz} matched=${creation.frequencyMHz?.let { it == group.frequencyMHz } ?: "system_selected"}")
                val band = WifiP2pChannels.band(preferredChannel)
                if (band != null) {

                    if (!band.contains(group.frequencyMHz)) {
                        throw P2pChannelUnavailableException(preferredChannel,
                            "The car selected channel ${group.channel} (${group.bandLabel}) instead.")
                    }
                } else if (preferredChannel != WifiP2pChannels.AUTO && group.frequencyMHz != creation.frequencyMHz) {
                    throw P2pChannelUnavailableException(preferredChannel,
                        "The car selected channel ${group.channel} instead.")
                }
            }
            synchronized(stateLock) {
                ensureStartActiveLocked(attempt)
                created = true
                startAttempt = null

                pendingSuccess = if (!legacyChannels && preferredChannel == WifiP2pChannels.AUTO) {
                    {
                        configurationMemory.remember(creation, requireNotNull(group.frequencyMHz), stationFrequency)
                    }
                } else null
            }
            return group
        } catch (failure: Exception) {
            diagnostic("Wi-Fi P2P startup stopped type=${failure.javaClass.simpleName}")
            cleanupFailedStart(attempt)
            throw failure
        }
    }

    override fun onCarPlayConfirmed() = synchronized(stateLock) {
        if (closed || !created || carPlayConfirmed) return@synchronized
        val save = pendingSuccess ?: return@synchronized

        carPlayConfirmed = true
        val saved = runCatching { save() }.getOrDefault(false)
        diagnostic("Wi-Fi P2P remembered saved=$saved proof=authenticated_first_frame")
    }

    override fun close() {
        val attempt: StartAttempt?
        val activeChannel: WifiP2pManager.Channel?
        val activeThread: HandlerThread?
        val removeGroup: Boolean
        synchronized(stateLock) {
            if (closed) return
            closed = true
            if (!carPlayConfirmed) rememberedAttempt?.let {
                if (configurationMemory.forget(it)) diagnostic("Wi-Fi P2P remembered cleared=session_unconfirmed")
            }
            pendingSuccess = null
            attempt = startAttempt
            attempt?.stopped = true
            stateLock.notifyAll()
            activeChannel = channel ?: attempt?.channel
            activeThread = callbackThread ?: attempt?.thread
            removeGroup = created || attempt?.createSucceeded == true
            channel = null
            callbackThread = null
            startAttempt = null
        }

        if (removeGroup && activeChannel != null) {
            removeGroupBlocking(activeChannel)
        }
        synchronized(legacyChannelLock) {
            if (activeChannel != null) releaseLegacyChannelRestriction(activeChannel)
            activeChannel?.closeCompat()
        }
        activeThread?.quitCompat()
    }

    private fun createChannelListener(
        attempt: StartAttempt,
    ): WifiP2pManager.ChannelListener = object : WifiP2pManager.ChannelListener {
        override fun onChannelDisconnected() {
            failAttempt(attempt, IOException("Wi-Fi P2P channel disconnected"))
        }
    }

    private fun createActionListener(
        attempt: StartAttempt,
        request: CreateRequest,
    ): WifiP2pManager.ActionListener = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {
            val activeChannel = attempt.channel
            val removeDetachedGroup = synchronized(stateLock) {
                if (request.completed) return
                request.completed = true
                attempt.createSucceeded = true
                if (startAttempt === attempt && attempt.request === request && !attempt.stopped && !closed) {
                    created = true
                    stateLock.notifyAll()
                    false
                } else true
            }
            if (removeDetachedGroup && activeChannel != null) {
                removeGroup(activeChannel, waitForCallback = false)
            }
        }

        override fun onFailure(reason: Int) {
            val replyMillis = (System.nanoTime() - request.createdNanos) / NANOS_PER_MILLISECOND
            synchronized(stateLock) {
                if (request.completed || attempt.request !== request) return
                request.completed = true
                request.failure = P2pCreateRejected(reason,
                    "Wi-Fi P2P createGroup failed: ${failureReason(reason)} (code=$reason)", replyMillis)
                stateLock.notifyAll()
            }
            diagnostic("Wi-Fi P2P create rejected code=$reason reason=${failureReason(reason)} replyMs=$replyMillis")
        }
    }

    private fun failAttempt(attempt: StartAttempt, failure: IOException) {
        synchronized(stateLock) {
            if (startAttempt === attempt && !attempt.stopped && !closed) {
                if (attempt.failure == null) attempt.failure = failure
                stateLock.notifyAll()
            }
        }
    }

    private fun requestLegacyOperatingChannel(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        selection: P2pCreationRequest,
    ) {
        synchronized(legacyChannelLock) {
            ensureStartActive(attempt)
            val requested = selection.frequencyMHz
            if (requested == null) {

                if (legacyRestrictionOwned && !clearLegacyChannelRestriction(channel)) {
                    throw IOException("Wi-Fi Direct could not clear its previous channel restriction")
                }
                return
            }
            val operatingChannel = WifiP2pLegacyChannels.operatingChannelFor(requested)
                ?: throw P2pCreateRejected(
                    WifiP2pManager.ERROR,
                    "Wi-Fi Direct cannot request ${requested}MHz on this Android release",
                )
            val accepted = try {
                WifiP2pLegacyChannels.apply(p2pManager, channel, operatingChannel, diagnostic)
            } catch (unknown: LegacyChannelOutcomeUnknown) {
                legacyRestrictionOwned = true
                throw unknown
            }
            if (!accepted) {
                throw P2pCreateRejected(
                    WifiP2pManager.ERROR,
                    "Wi-Fi Direct could not pin channel $operatingChannel on this Android release",
                )
            }
            legacyRestrictionOwned = true
            ensureStartActive(attempt)
            diagnostic("Wi-Fi P2P legacy channel applied channel=$operatingChannel frequencyMHz=$requested")
        }
    }

    private fun releaseLegacyChannelRestriction(channel: WifiP2pManager.Channel) {
        if (!legacyRestrictionOwned) return

        val wasInterrupted = Thread.interrupted()
        val result = AtomicReference<WifiP2pGroup?>()
        val reply = CountDownLatch(1)
        try {
            p2pManager.requestGroupInfo(channel) { result.set(it); reply.countDown() }
            if (!await(reply, REQUEST_POLL_NANOS)) {
                diagnostic("Wi-Fi P2P legacy channel cleanup skipped=group_unknown")
                return
            }
            val current = result.get()
            val expectedName = observedCreatedName ?: requestedName
            if (current != null && (!current.isGroupOwner || expectedName.isNullOrBlank() ||
                    current.networkName != expectedName)) {
                diagnostic("Wi-Fi P2P legacy channel cleanup skipped=another_app_owns_group")
                return
            }
            clearLegacyChannelRestriction(channel)
        } catch (failure: Exception) {
            diagnostic("Wi-Fi P2P legacy channel cleanup failed failureClass=${failure.javaClass.simpleName}")
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    private fun clearLegacyChannelRestriction(channel: WifiP2pManager.Channel): Boolean {
        val cleared = WifiP2pLegacyChannels.apply(p2pManager, channel, 0, diagnostic)
        if (cleared) legacyRestrictionOwned = false
        diagnostic("Wi-Fi P2P legacy channel restriction cleared=$cleared")
        return cleared
    }

    private fun awaitGroupCreated(
        attempt: StartAttempt,
        request: CreateRequest,
        deadlineNanos: Long,
        timeoutMillis: Long,
    ) {
        synchronized(stateLock) {
            while (true) {
                ensureStartActiveLocked(attempt)
                attempt.failure?.let { throw it }
                request.failure?.let { throw it }
                if (attempt.createSucceeded) return

                val remainingNanos = remainingNanos(deadlineNanos)
                if (remainingNanos <= 0) {
                    throw IOException(
                        "Timed out after ${timeoutMillis}ms waiting for Wi-Fi P2P group creation",
                    )
                }
                waitNanos(remainingNanos)
            }
        }
    }

    @TargetApi(29)
    private fun awaitUsableGroup(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        credentials: Credentials?,
        deadlineNanos: Long,
        timeoutMillis: Long,
    ): WirelessHotspotInfo {
        var lastReason = "group information was not available"
        while (true) {
            ensureStartActive(attempt)
            val remainingNanos = remainingNanos(deadlineNanos)
            if (remainingNanos <= 0) {
                throw IOException(
                    "Timed out after ${timeoutMillis}ms waiting for a usable Wi-Fi P2P group: " +
                        lastReason,
                )
            }

            val group = requestGroupInfo(
                attempt = attempt,
                channel = channel,
                timeoutNanos = minOf(remainingNanos, REQUEST_POLL_NANOS),
            )
            if (group == null) continue
            if (!group.isGroupOwner) {
                throw IOException("Wi-Fi P2P device became a group client instead of owner")
            }

            val networkName = group.networkName?.takeIf { it.isNotBlank() }
            if (credentials != null && networkName != null && networkName != credentials.ssid) {
                throw IOException("Wi-Fi Direct returned an unexpected group")
            }
            val passphrase = group.passphrase?.takeIf { it.isNotBlank() }
                ?: credentials?.passphrase
            val interfaceName = group.getInterface()?.takeIf { it.isNotBlank() }
            val frequencyMHz = group.frequency
            val channelNumber = wifiFrequencyMhzToChannel(frequencyMHz)
            if (
                networkName == null || passphrase == null ||
                interfaceName == null ||
                frequencyMHz <= 0 ||
                channelNumber == null
            ) {
                lastReason = "incomplete group details frequencyMHz=$frequencyMHz"
                continue
            }
            val band = when {
                is5Ghz(frequencyMHz) -> "5 GHz"
                frequencyMHz in 2412..2484 -> "2.4 GHz"
                else -> throw IOException("Wi-Fi P2P returned an unsupported band at ${frequencyMHz}MHz")
            }

            val hostAddress = awaitInterfaceAddress(attempt, interfaceName, deadlineNanos)
                ?: requestConnectionAddress(
                    attempt = attempt,
                    channel = channel,
                    timeoutNanos = minOf(remainingNanos(deadlineNanos), REQUEST_POLL_NANOS),
                )
            if (hostAddress == null) {
                lastReason = "interface $interfaceName has no usable IPv6 or IPv4 address"
                continue
            }

            val (bssid, bssidSource) = resolveGroupBssid(interfaceName, group)
            diagnostic("Wi-Fi P2P bssid source=$bssidSource iface=$interfaceName")
            return WirelessHotspotInfo(
                ssid = networkName,
                passphrase = passphrase,
                security = groupSecurity(group),
                channel = channelNumber,
                frequencyMHz = frequencyMHz,
                bssid = bssid,
                interfaceName = interfaceName,
                hostAddress = hostAddress,
                bandLabel = band,
                backend = WirelessHotspotBackend.WIFI_P2P,
                channelSource = "p2p-group",
                frequencySource = "p2p-group",
            )
        }
    }

    private fun awaitUsableGroupLegacy(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        creation: P2pCreationRequest,
        deadlineNanos: Long,
        timeoutMillis: Long,
    ): WirelessHotspotInfo {
        var lastReason = "group information was not available"
        while (true) {
            ensureStartActive(attempt)
            val remainingNanos = remainingNanos(deadlineNanos)
            if (remainingNanos <= 0) {
                throw IOException(
                    "Timed out after ${timeoutMillis}ms waiting for a usable Wi-Fi P2P group: " +
                        lastReason,
                )
            }

            val group = requestGroupInfo(
                attempt = attempt,
                channel = channel,
                timeoutNanos = minOf(remainingNanos, REQUEST_POLL_NANOS),
            )
            if (group == null) continue
            if (!group.isGroupOwner) {
                throw IOException("Wi-Fi P2P device became a group client instead of owner")
            }

            val networkName = group.networkName?.takeIf { it.isNotBlank() }

            val passphrase = groupPassphraseCompat(group)
            val interfaceName = legacyGroupInterface(group)
            if (networkName == null || passphrase == null || interfaceName == null) {
                lastReason = "incomplete group details ssid=${networkName != null} " +
                    "passphrase=${passphrase != null} interface=${interfaceName != null}"
                continue
            }

            val hostAddress = awaitInterfaceAddress(attempt, interfaceName, deadlineNanos)
                ?: requestConnectionAddress(
                    attempt = attempt,
                    channel = channel,
                    timeoutNanos = minOf(remainingNanos(deadlineNanos), REQUEST_POLL_NANOS),
                )
            if (hostAddress == null) {
                lastReason = "interface $interfaceName has no usable IPv6 or IPv4 address"
                continue
            }

            val (bssid, bssidSource) = resolveGroupBssid(interfaceName, group)
            diagnostic("Wi-Fi P2P bssid source=$bssidSource iface=$interfaceName")
            val requestedChannel = creation.frequencyMHz
                ?.let(WifiP2pLegacyChannels::operatingChannelFor) ?: UNKNOWN_CHANNEL

            val observedFrequencyMHz = if (requestedChannel == UNKNOWN_CHANNEL) {

                val scanBudgetMillis = (remainingNanos(deadlineNanos) / NANOS_PER_MILLISECOND)
                    .coerceAtMost(2_000L)
                observeLegacyGroupFrequency(interfaceName, networkName, bssid, scanBudgetMillis)
            } else {
                null
            }
            val observedChannel = observedFrequencyMHz?.let(::wifiFrequencyMhzToChannel)
            val channel = observedChannel ?: requestedChannel
            return WirelessHotspotInfo(
                ssid = networkName,
                passphrase = passphrase,
                security = groupSecurity(group),
                channel = channel,
                frequencyMHz = observedFrequencyMHz ?: creation.frequencyMHz,
                bssid = bssid,
                interfaceName = interfaceName,
                hostAddress = hostAddress,
                bandLabel = when {
                    observedChannel != null -> if (observedChannel in 1..14) "2.4 GHz" else "5 GHz"
                    requestedChannel == UNKNOWN_CHANNEL -> "Auto"
                    else -> WifiP2pLegacyChannels.bandLabelFor(requestedChannel)
                },
                backend = WirelessHotspotBackend.WIFI_P2P,
                channelSource = if (observedChannel != null) "scan" else "unknown",
                frequencySource = if (observedFrequencyMHz != null) "scan" else "unlabeled",
            )
        }
    }

    private fun observeLegacyGroupFrequency(
        interfaceName: String,
        networkName: String,
        bssid: String?,
        budgetMillis: Long,
    ): Int? {
        val wifi = wifiManager() ?: run {
            diagnostic("Wi-Fi P2P legacy channel unknown: WifiManager unavailable")
            return null
        }
        val mac = bssid?.takeIf { it.isNotBlank() } ?: interfaceHardwareAddress(interfaceName)
        fun scanResults(): List<ScanResult>? = try {
            wifi.scanResults
        } catch (failure: Throwable) {
            diagnostic("Wi-Fi P2P legacy channel scan results failed failureClass=${failure.javaClass.simpleName}")
            null
        }
        fun matches(result: ScanResult): Boolean =
            (mac != null && result.BSSID.equals(mac, ignoreCase = true)) ||
                result.SSID == networkName
        var results = scanResults()
        if (results?.none(::matches) != false && budgetMillis >= 300L) {
            val started = try {
                wifi.startScan()
            } catch (failure: Throwable) {
                diagnostic("Wi-Fi P2P legacy channel startScan failed failureClass=${failure.javaClass.simpleName}")
                false
            }
            if (!started) diagnostic("Wi-Fi P2P legacy channel startScan rejected")
            if (started) {
                val deadline = System.nanoTime() + budgetMillis * NANOS_PER_MILLISECOND
                while (System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(250)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    results = scanResults() ?: break
                    if (results.any(::matches)) break
                }
            }
        }
        val hit = results?.firstOrNull(::matches)
        if (hit == null) {
            diagnostic(
                "Wi-Fi P2P legacy channel unknown: no scan hit for bssid=${mac ?: "unknown"} " +
                    "ssidLen=${networkName.length} budgetMs=$budgetMillis"
            )
            return null
        }
        val frequencyMHz = scanResultFrequencyMhz(hit)
        if (frequencyMHz == null) {
            diagnostic("Wi-Fi P2P legacy channel unknown: scan hit without frequency")
            return null
        }
        diagnostic("Wi-Fi P2P legacy channel observed by scan: frequencyMHz=$frequencyMHz")
        return frequencyMHz
    }

    private fun scanResultFrequencyMhz(result: ScanResult): Int? {
        val frequency = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching { result.frequency }.getOrDefault(0)
        } else {
            runCatching {
                ScanResult::class.java.getField("frequency").getInt(result)
            }.getOrDefault(0)
        }
        return frequency.takeIf { it > 0 }
    }

    private fun legacyGroupInterface(group: WifiP2pGroup): String? =
        runCatching { group.getInterface()?.takeIf { it.isNotBlank() } }.getOrNull()
            ?: runCatching {
                NetworkInterface.getNetworkInterfaces().asSequence()
                    .mapNotNull { iface ->
                        runCatching { if (iface.isUp) iface.name else null }.getOrNull()
                    }
                    .firstOrNull { it.startsWith("p2p-") }
            }.getOrNull()

    private fun groupPassphraseCompat(group: WifiP2pGroup): String? = runCatching {
        group.passphrase
    }.recoverCatching {
        WifiP2pGroup::class.java.getMethod("getPassphrase").invoke(group) as? String
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun requestGroupInfo(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        timeoutNanos: Long,
        requireResponse: Boolean = false,
    ): WifiP2pGroup? {
        val result = AtomicReference<WifiP2pGroup?>()
        val latch = CountDownLatch(1)
        p2pManager.requestGroupInfo(channel) {

            if (attempt.createSucceeded && observedCreatedName == null && it?.isGroupOwner == true &&
                (requestedName == null || it.networkName == requestedName)) {
                observedCreatedName = it.networkName
            }
            result.set(it)
            latch.countDown()
        }
        if (!await(latch, timeoutNanos)) {
            if (requireResponse) throw IOException("Wi-Fi Direct did not respond")
            return null
        }
        ensureStartActive(attempt)
        return result.get()
    }

    private fun requestConnectionAddress(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        timeoutNanos: Long,
    ): InetAddress? {
        val result = AtomicReference<WifiP2pInfo?>()
        val latch = CountDownLatch(1)
        p2pManager.requestConnectionInfo(channel) {
            result.set(it)
            latch.countDown()
        }
        if (!await(latch, timeoutNanos)) return null
        ensureStartActive(attempt)
        val info = result.get() ?: return null
        if (!info.groupFormed) return null
        return info.groupOwnerAddress?.takeUnless(InetAddress::isAnyLocalAddress)
    }

    private fun await(latch: CountDownLatch, timeoutNanos: Long): Boolean = try {
        val waitNanos = timeoutNanos.coerceAtLeast(1L)
        latch.await(waitNanos, TimeUnit.NANOSECONDS)
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("Interrupted while waiting for Wi-Fi P2P", interrupted)
    }

    private fun interfaceAddress(interfaceName: String): InetAddress? {
        val networkInterface = networkInterface(interfaceName) ?: return null
        val address = HotspotAddressPolicy.select(Collections.list(networkInterface.inetAddresses))
            ?: return null

        if (address !is Inet6Address) return address
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT) return address
        if (address.scopeId == networkInterface.index) return address
        return runCatching { Inet6Address.getByAddress(null, address.address, networkInterface) }
            .getOrDefault(address)
    }

    private fun awaitInterfaceAddress(
        attempt: StartAttempt,
        interfaceName: String,
        startupDeadlineNanos: Long,
    ): InetAddress? {
        val addressDeadline = minOf(startupDeadlineNanos, deadlineAfter(2_000))
        while (true) {
            ensureStartActive(attempt)
            val address = interfaceAddress(interfaceName)
            if (address is Inet4Address) return address

            if (remainingNanos(addressDeadline) <= 0) return address
            Thread.sleep(100)
        }
    }

    private data class Station(val state: SupplicantState?, val reportedFrequency: Int?) {

        val alignmentFrequency: Int?
            get() = reportedFrequency?.takeIf { state == SupplicantState.COMPLETED && it > 0 }
    }

    @Suppress("DEPRECATION")
    private fun readStation(): Station = runCatching {
        val info = wifiManager()?.connectionInfo

        val reportedFrequency = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            info?.frequency?.takeIf { it > 0 }
        } else {
            null
        }
        Station(info?.supplicantState, reportedFrequency)
    }.getOrDefault(Station(null, null))

    private fun checkPrerequisites(station: Station): Boolean {
        val wifi = wifiManager()

        val fiveGhzSupported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching { wifi?.is5GHzBandSupported }.getOrNull()
        } else {
            null
        }
        val wifiEnabled = runCatching { wifi?.isWifiEnabled }.getOrNull()
        val locationEnabled = runCatching {
            appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        }.getOrNull()?.let { runCatching { it.isLocationEnabledCompat() }.getOrNull() }
        val required = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION

        val granted = if (Build.VERSION.SDK_INT >= 23) {
            appContext.checkSelfPermission(required) == PackageManager.PERMISSION_GRANTED
        } else {
            appContext.checkPermission(
                required, android.os.Process.myPid(), android.os.Process.myUid(),
            ) == PackageManager.PERMISSION_GRANTED
        }

        diagnostic("Wi-Fi P2P preflight wifiEnabled=$wifiEnabled locationEnabled=$locationEnabled permissionGranted=$granted stationMHz=${station.alignmentFrequency ?: "unknown"} stationState=${station.state ?: "unknown"} reportedStationMHz=${station.reportedFrequency ?: "unknown"} fiveGhzSupported=${fiveGhzSupported ?: "unknown"}")
        if (!granted) throw IOException(if (Build.VERSION.SDK_INT >= 33)
            "Allow Nearby devices for DiPlay in the head unit's app permissions"
            else "Allow precise Location for DiPlay in the head unit's app permissions")
        if (wifiEnabled == false) throw IOException("Turn on Wi-Fi in the head unit's settings, then reconnect")

        return !(wifiEnabled == true && fiveGhzSupported == false)
    }

    private fun isPlaceholderHardwareAddress(address: String): Boolean =
        address.equals("02:00:00:00:00:00", ignoreCase = true) ||
            address.equals("00:00:00:00:00:00", ignoreCase = true)

    private fun resolveGroupBssid(interfaceName: String, group: WifiP2pGroup): Pair<String?, String> {
        interfaceHardwareAddress(interfaceName)?.let { return it to "interface" }
        HotspotInterfaceBssid.read(interfaceName)?.let { return it to "eui64" }
        val owner = group.owner?.deviceAddress
            ?.takeIf { it.isNotBlank() && !isPlaceholderHardwareAddress(it) }
        return if (owner != null) owner to "owner" else null to "none"
    }

    private fun interfaceHardwareAddress(interfaceName: String): String? =
        networkInterface(interfaceName)
            ?.hardwareAddress
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }
            ?.takeUnless(::isPlaceholderHardwareAddress)

    private fun networkInterface(interfaceName: String): NetworkInterface? = try {
        NetworkInterface.getByName(interfaceName)
    } catch (_: SocketException) {
        null
    }

    @Suppress("UNUSED_PARAMETER")
    private fun groupSecurity(group: WifiP2pGroup): Iap2WirelessSecurity = Iap2WirelessSecurity.WPA_WPA2

    private fun randomCredentials(): Credentials = Credentials(
        ssid = "$ssidPrefix${randomToken(4)}",
        passphrase = randomToken(16),
    )

    private fun randomToken(length: Int): String =
        buildString(length) {
            repeat(length) {
                append(TOKEN_ALPHABET[random.nextInt(TOKEN_ALPHABET.length)])
            }
        }

    private fun ensureStartActive(attempt: StartAttempt) {
        synchronized(stateLock) {
            ensureStartActiveLocked(attempt)
        }
    }

    private fun ensureStartActiveLocked(attempt: StartAttempt) {
        if (closed) throw IOException("WifiP2pGroupManager closed while starting")
        if (startAttempt !== attempt) throw IOException("Wi-Fi P2P startup was cancelled")
        if (attempt.stopped) throw IOException("Wi-Fi P2P group stopped before startup completed")
        attempt.failure?.let { throw it }
    }

    private fun cleanupFailedStart(attempt: StartAttempt) {
        val failedChannel: WifiP2pManager.Channel?
        val failedThread: HandlerThread?
        val removeGroup: Boolean
        synchronized(stateLock) {
            if (startAttempt === attempt) startAttempt = null
            attempt.stopped = true
            stateLock.notifyAll()
            failedChannel = attempt.channel
            failedThread = attempt.thread
            removeGroup = attempt.createSucceeded
            created = false
            if (channel === failedChannel) channel = null
            if (callbackThread === failedThread) callbackThread = null
        }
        if (removeGroup && failedChannel != null) {
            removeGroupBlocking(failedChannel)
        }
        synchronized(legacyChannelLock) {
            if (failedChannel != null) releaseLegacyChannelRestriction(failedChannel)
            failedChannel?.closeCompat()
        }
        failedThread?.quitCompat()
    }

    private fun resetForeignGroup(
        attempt: StartAttempt,
        channel: WifiP2pManager.Channel,
        existing: WifiP2pGroup,
        deadlineNanos: Long,
    ) {
        diagnostic("Wi-Fi P2P foreign group reset begin name=${existing.networkName ?: "unknown"} owner=${existing.isGroupOwner}")
        val latch = CountDownLatch(1)
        var rejectedReason: Int? = null
        try {
            p2pManager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    latch.countDown()
                }

                override fun onFailure(reason: Int) {
                    rejectedReason = reason
                    latch.countDown()
                }
            })
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Wi-Fi P2P foreign reset removeGroup could not be issued", failure)
            throw IOException("Wi-Fi Direct reset could not be issued: ${failure.javaClass.simpleName}", failure)
        }
        await(latch, TimeUnit.MILLISECONDS.toNanos(REMOVE_GROUP_TIMEOUT_MILLIS))
        rejectedReason?.let { reason ->
            diagnostic("Wi-Fi P2P foreign group reset rejected code=$reason reason=${failureReason(reason)}")
            throw IOException("Wi-Fi Direct reset rejected: ${failureReason(reason)} (code=$reason)")
        }
        val removalDeadline = minOf(deadlineNanos, deadlineAfter(REMOVE_GROUP_TIMEOUT_MILLIS))
        while (requestGroupInfo(attempt, channel, REQUEST_POLL_NANOS, requireResponse = true) != null) {
            if (remainingNanos(removalDeadline) == 0L) {
                diagnostic("Wi-Fi P2P foreign group reset failed: existing group still present")
                throw IOException("Wi-Fi Direct reset did not finish: existing group still present")
            }
            synchronized(stateLock) { waitNanos(TimeUnit.MILLISECONDS.toNanos(100)) }
        }
        diagnostic("Wi-Fi P2P foreign group reset done; continuing to create group")
    }

    private fun removeGroupBlocking(channel: WifiP2pManager.Channel, expectedName: String? = observedCreatedName ?: requestedName) {
        removeGroup(channel, waitForCallback = true, expectedName = expectedName)
    }

    private fun removeGroup(channel: WifiP2pManager.Channel, waitForCallback: Boolean,
        expectedName: String? = observedCreatedName ?: requestedName) {
        val latch = CountDownLatch(1)
        try {
            p2pManager.requestGroupInfo(channel) { current ->
                if (current == null) {
                    latch.countDown()
                    return@requestGroupInfo
                }

                val ours = current.isGroupOwner && !expectedName.isNullOrBlank() &&
                    current.networkName == expectedName
                if (!ours) {
                    diagnostic("Wi-Fi P2P cleanup skipped=another_app_owns_group")
                    latch.countDown()
                    return@requestGroupInfo
                }
                p2pManager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        latch.countDown()
                    }

                    override fun onFailure(reason: Int) {
                        diagnostic("Wi-Fi P2P remove rejected code=$reason reason=${failureReason(reason)}")
                        latch.countDown()
                    }
                })
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Wi-Fi P2P removeGroup could not be issued", failure)
            latch.countDown()
        }
        if (!waitForCallback) return
        try {
            latch.await(REMOVE_GROUP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun waitNanos(nanos: Long) {
        val millis = nanos / NANOS_PER_MILLISECOND
        val remainder = (nanos % NANOS_PER_MILLISECOND).toInt()
        try {
            stateLock.wait(millis, remainder)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while waiting for Wi-Fi P2P", interrupted)
        }
    }

    private fun deadlineAfter(timeoutMillis: Long): Long {
        val now = System.nanoTime()
        val delta = timeoutMillis * NANOS_PER_MILLISECOND
        return if (Long.MAX_VALUE - now < delta) Long.MAX_VALUE else now + delta
    }

    private fun remainingNanos(deadlineNanos: Long): Long =
        (deadlineNanos - System.nanoTime()).coerceAtLeast(0L)

    private fun failureReason(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi P2P is unsupported"
        WifiP2pManager.BUSY -> "Wi-Fi P2P is busy"
        WifiP2pManager.ERROR -> "generic error"
        WIFIP2P_REASON_NO_PERMISSION -> "permission denied"
        else -> "reason $reason"
    }

    private fun is5Ghz(frequencyMHz: Int): Boolean = frequencyMHz in 5150..5895

    private fun wifiManager(): WifiManager? =
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private fun WifiP2pManager.Channel.closeCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) close()
    }

    private fun HandlerThread.quitCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) quitSafely() else quit()
    }

    private fun LocationManager.isLocationEnabledCompat(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isLocationEnabled
        else isProviderEnabled(LocationManager.GPS_PROVIDER) || isProviderEnabled(LocationManager.NETWORK_PROVIDER)

    private object HotspotAddressPolicy {
        fun select(addresses: List<InetAddress>): InetAddress? {
            var linkLocal: InetAddress? = null
            for (address in addresses) {
                if (address is Inet4Address && usable(address)) {
                    return address
                }
                if (address is Inet6Address && address.isLinkLocalAddress && linkLocal == null) {
                    linkLocal = address
                }
            }
            return linkLocal
        }

        private fun usable(address: Inet4Address): Boolean =
            !address.isLoopbackAddress && !address.isAnyLocalAddress
    }

    private class StartAttempt {
        var channel: WifiP2pManager.Channel? = null
        var thread: HandlerThread? = null
        var createSucceeded = false
        var request: CreateRequest? = null
        var failure: IOException? = null
        var stopped = false
    }

    private class CreateRequest {
        val createdNanos = System.nanoTime()
        var completed = false
        var failure: P2pCreateRejected? = null
    }

    private class Credentials(
        val ssid: String,
        val passphrase: String,
    )

    private companion object {
        const val TAG = "xcertplay-usb"
        const val NANOS_PER_MILLISECOND = 1_000_000L
        const val REMOVE_GROUP_TIMEOUT_MILLIS = 2_000L
        const val UNKNOWN_CHANNEL = 0
        val REQUEST_POLL_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(500)
        const val TOKEN_ALPHABET =
            "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    }
}
