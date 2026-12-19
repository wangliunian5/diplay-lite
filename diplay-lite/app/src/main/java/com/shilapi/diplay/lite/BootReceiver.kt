package com.shilapi.diplay.lite

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.SystemClock
import com.shilapi.xcertplay.diag.boundedTrace
import java.util.concurrent.atomic.AtomicBoolean

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val config = LiteConfig.load(context)

        val anyAuto = config.bootAutostart || config.bootAutoBluetooth ||
            config.bootAutoHotspot || config.bootAutoWifi
        LiteLog.log(
            "boot",
            "BOOT_COMPLETED 收到 autostart=${config.bootAutostart} autoBt=${config.bootAutoBluetooth} " +
                "autoAp=${config.bootAutoHotspot} autoWifi=${config.bootAutoWifi} " +
                "autoConnect=${config.autoConnect} 执行=${if (anyAuto) "是" else "否（四项均未勾选）"}",
        )
        if (!anyAuto) return

        val pending = goAsync()
        Thread {
            try {
                if (config.bootAutostart || config.autoConnect) {
                    context.startActivity(
                        Intent(context, MainActivity::class.java)
                            .putExtra(MainActivity.EXTRA_AUTOSTART, true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    LiteLog.log("boot", "开机自启：拉起主页（自启等待弹窗由主页接管）")
                }

                LiteLog.log("boot", "热点自启先于蓝牙补缺执行（BOOT-334-01）")

                if (config.bootAutoWifi && !config.bootAutoHotspot) ensureWifiOn(context)
                if (config.bootAutoHotspot) ensureHotspotOn(context)

                if (config.bootAutoBluetooth) ensureBluetoothReady(config.bootAutoBluetooth)
                LiteLog.log("boot", "开机自启流程完成")
            } catch (error: Throwable) {
                LiteLog.log("boot", "开机自启流程失败: ${error.boundedTrace()}")
            } finally {
                pending.finish()
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    internal fun ensureBluetoothReady(alsoEnable: Boolean) {
        val adapter = try {
            BluetoothAdapter.getDefaultAdapter()
        } catch (error: Throwable) {
            LiteLog.log("boot", "蓝牙适配器获取失败: ${error.message}")
            return
        }
        if (adapter == null) {
            LiteLog.log("boot", "蓝牙适配器不可用")
            return
        }
        if (adapter.isEnabled) {
            LiteLog.log("boot", "蓝牙已开启，跳过补缺（vc334 撤销复位）")
            return
        }
        val requested = try {
            adapter.enable()
        } catch (error: Throwable) {
            LiteLog.log("boot", "蓝牙 enable() 调用失败（${error.javaClass.name}）: ${error.message}")
            false
        }
        if (!requested) {
            LiteLog.log("boot", "蓝牙 enable() 被拒绝（ROM 策略），跳过等待")
            return
        }
        var waited = 0
        while (waited < 20_000 && !adapter.isEnabled) {
            try {
                Thread.sleep(1_000)
            } catch (_: InterruptedException) {
                break
            }
            waited += 1_000
        }
        LiteLog.log("boot", "蓝牙开启${if (adapter.isEnabled) "就绪" else "超时"} waited=${waited}ms")
    }

    internal fun ensureWifiOn(context: Context) {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi == null) {
            LiteLog.log("boot", "WifiManager 不可用，跳过 Wi-Fi 自启")
            return
        }
        if (wifi.isWifiEnabled) {
            LiteLog.log("boot", "Wi-Fi 已开启")
            return
        }
        val started = try {
            wifi.setWifiEnabled(true)
        } catch (error: Throwable) {

            LiteLog.log("boot", "Wi-Fi setWifiEnabled(true) 异常（${error.javaClass.name}）: ${error.message}")
            false
        }
        if (!started) {
            LiteLog.log("boot", "Wi-Fi setWifiEnabled(true) 被拒绝（ROM 策略），跳过等待")
            return
        }
        var waited = 0
        while (waited < 15_000 && !wifi.isWifiEnabled) {
            try {
                Thread.sleep(1_000)
            } catch (_: InterruptedException) {
                break
            }
            waited += 1_000
        }
        LiteLog.log("boot", "Wi-Fi 开启${if (wifi.isWifiEnabled) "就绪" else "超时"} waited=${waited}ms")
    }

    internal fun ensureHotspotOn(context: Context) {
        if (!HotspotRecovery.tryAcquireExec("ensureHotspotOn")) return
        try {
            ensureHotspotOnImpl(context, recheckAs = null)
        } finally {
            HotspotRecovery.releaseExec()
        }
    }

    internal fun ensureHotspotOnImpl(context: Context, recheckAs: String?) {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi == null) {
            LiteLog.log("boot", "WifiManager 不可用，跳过热点自启")
            return
        }
        val beforeState = wifiApState(wifi)
        LiteLog.log("boot", "热点自启前 AP state=$beforeState（13=已开启）")
        if (beforeState == 13) {
            LiteLog.log("boot", "热点已开启")
            return
        }
        if (recheckAs != null && HotspotRecovery.recheck(context, recheckAs, wifi, 1)) return

        val started = tryStartAp(wifi, 1)
        if (started) return
        LiteLog.log("boot", "热点第1次未成功，重试一次")
        if (recheckAs != null && HotspotRecovery.recheck(context, recheckAs, wifi, 2)) return
        val started2 = tryStartAp(wifi, 2)
        if (!started2) {
            LiteLog.log("boot", "热点自启结果=timeout(第2次) AP state=${wifiApState(wifi)}")
        }
    }

    internal fun tryStartAp(wifi: WifiManager, attempt: Int): Boolean {

        try {
            var staWaited = 0
            if (wifi.isWifiEnabled) {
                WifiManager::class.java
                    .getMethod("setWifiEnabled", Boolean::class.javaPrimitiveType)
                    .invoke(wifi, false)
            }
            while (staWaited < 3_000 && wifi.isWifiEnabled) {
                Thread.sleep(100)
                staWaited += 100
            }
            LiteLog.log("boot", "STA 停稳轮询(第${attempt}次) waited=${staWaited}ms stillOn=${wifi.isWifiEnabled}")
        } catch (error: Throwable) {
            LiteLog.log("boot", "STA 停稳轮询异常(第${attempt}次)（${error.javaClass.name}）: ${error.message}")
        }
        return try {
            val accepted = WifiManager::class.java
                .getMethod("setWifiApEnabled", WifiConfiguration::class.java, Boolean::class.javaPrimitiveType)
                .invoke(wifi, null, true) as? Boolean ?: false
            if (accepted) {
                LiteLog.log("boot", "热点自启 setWifiApEnabled=true(第${attempt}次)")

                waitApReady(wifi, attempt)
            } else {

                LiteLog.log("boot", "归因=返回false(第${attempt}次) AP state=${wifiApState(wifi)}")
                false
            }
        } catch (error: Throwable) {
            when {
                error is NoSuchMethodException ->
                    LiteLog.log("boot", "归因=方法不存在(第${attempt}次) ${error.javaClass.name}: ${error.message}")
                error is java.lang.reflect.InvocationTargetException && error.cause is SecurityException ->
                    LiteLog.log("boot", "归因=被拒(第${attempt}次) ${error.javaClass.name} cause=SecurityException: ${error.cause?.message}")
                else ->
                    LiteLog.log(
                        "boot",
                        "归因=其他(第${attempt}次) ${error.javaClass.name} cause=${error.cause?.javaClass?.name ?: "无"}: ${error.message}",
                    )
            }
            false
        }
    }

    internal fun waitApReady(wifi: WifiManager, attempt: Int): Boolean {
        val apReadyWaitMs = 10_000
        var waited = 0
        var state = wifiApState(wifi)
        while (waited < apReadyWaitMs && state != 13) {
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                break
            }
            waited += 500
            state = wifiApState(wifi)
        }
        LiteLog.log(
            "boot",
            "热点自启结果=${if (state == 13) "ready" else "timeout"}(第${attempt}次) AP state=$state waited=${waited}ms",
        )
        return state == 13
    }

    internal fun wifiApState(wifi: WifiManager): Int = try {
        WifiManager::class.java.getMethod("getWifiApState").invoke(wifi) as? Int ?: -1
    } catch (error: Throwable) {
        LiteLog.log("boot", "getWifiApState 调用失败（${error.javaClass.name}）: ${error.message}")
        -1
    }
}

internal object HotspotRecovery {

    private val lock = Any()

    private val execGate = AtomicBoolean(false)

    private var faultEpoch = 0

    private var handledEpoch = -1

    private var seenHotspotOff = false

    private var lastAttemptAtMs = 0L
    private const val COOLDOWN_MS = 30_000L

    private var wlanTripSeq = 0

    @Volatile
    private var lastWlanTrip = 0

    @Volatile
    private var pendingWlanReturn = false

    fun tryAcquireExec(who: String): Boolean {
        val ok = execGate.compareAndSet(false, true)
        if (!ok) LiteLog.log("boot", "hotspot exec skip who=$who reason=busy")
        return ok
    }

    fun releaseExec() {
        execGate.set(false)
    }

    fun onWlanJump(context: Context) {
        val trip = synchronized(lock) { ++wlanTripSeq }
        lastWlanTrip = trip
        pendingWlanReturn = true
        snapshot(context, "before-wifi-settings", trip)
    }

    fun consumeWlanReturn(context: Context) {
        if (!pendingWlanReturn) return
        val trip = lastWlanTrip
        pendingWlanReturn = false
        snapshot(context, "after-wifi-settings", trip)
    }

    fun requestAsync(context: Context, source: String) {
        val app = context.applicationContext
        val cfg = LiteConfig.load(app)
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val apState = if (wifi == null) -2 else BootReceiver().wifiApState(wifi)
        val phase = LiteState.phase
        val code = LiteState.statusCode
        val inHotspotOff = code == LiteState.UiStateCode.S26

        val activeButApOff = phase == LiteState.Phase.ACTIVE && wifi != null && apState == 11
        val deny = when {

            !cfg.bootAutoHotspot -> "not-opted-in"

            cfg.activeChannel != "car" -> "channel=${cfg.activeChannel}"

            phase == LiteState.Phase.ACTIVE && !activeButApOff -> "session-active"

            !inHotspotOff && !activeButApOff -> "not-hotspot-off"
            wifi == null -> "no-wifi-manager"

            apState != 11 -> "ap-state=$apState"
            else -> null
        }
        if (deny != null) {
            synchronized(lock) { if (!inHotspotOff) seenHotspotOff = false }
            LiteLog.log(
                "boot",
                "hotspot recovery skip source=$source reason=$deny phase=${phase.name} " +
                    "code=${code.code} ap=$apState",
            )
            return
        }
        if (activeButApOff) {

            LiteLog.log(
                "boot",
                "hotspot recovery allow source=$source reason=session-active-but-ap-off " +
                    "phase=${phase.name} code=${code.code} ap=$apState",
            )
        }
        val now = SystemClock.elapsedRealtime()
        var epoch = 0
        val verdict = synchronized(lock) {
            if (!seenHotspotOff) {
                seenHotspotOff = true
                faultEpoch++
            }
            epoch = faultEpoch
            when {
                handledEpoch == faultEpoch -> "fault-cycle-done"
                lastAttemptAtMs != 0L && now - lastAttemptAtMs < COOLDOWN_MS ->
                    "cooldown remainMs=${COOLDOWN_MS - (now - lastAttemptAtMs)}"
                else -> {
                    handledEpoch = faultEpoch
                    lastAttemptAtMs = now
                    null
                }
            }
        }
        if (verdict != null) {
            LiteLog.log(
                "boot",
                "hotspot recovery skip source=$source reason=$verdict epoch=$epoch",
            )
            return
        }
        Thread {
            var holding = false
            try {
                LiteLog.log(
                    "boot",
                    "hotspot recovery start source=$source epoch=$epoch ap=$apState(disabled) " +
                        "phase=${phase.name} channel=car",
                )
                holding = tryAcquireExec("recovery")
                if (!holding) {

                    synchronized(lock) { if (handledEpoch == epoch) handledEpoch = epoch - 1 }
                    return@Thread
                }

                BootReceiver().ensureHotspotOnImpl(app, recheckAs = source)
                val after = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val afterState = if (after == null) -2 else BootReceiver().wifiApState(after)
                LiteLog.log(
                    "boot",
                    "hotspot recovery done source=$source epoch=$epoch " +
                        "ap=$afterState(${apLabel(afterState)})",
                )
            } catch (error: Throwable) {
                LiteLog.log(
                    "boot",
                    "hotspot recovery failed source=$source epoch=$epoch " +
                        "${error.javaClass.simpleName}: ${error.message}",
                )
            } finally {
                if (holding) releaseExec()
            }
        }.start()
    }

    fun recheck(context: Context, source: String, wifi: WifiManager, attempt: Int): Boolean {
        val app = context.applicationContext
        val cfg = LiteConfig.load(app)
        val ap = BootReceiver().wifiApState(wifi)
        val phase = LiteState.phase
        val code = LiteState.statusCode
        val abort = when {
            cfg.activeChannel != "car" -> "channel=${cfg.activeChannel}"

            phase == LiteState.Phase.ACTIVE && ap == 11 -> null
            phase == LiteState.Phase.ACTIVE -> "session-active"
            code != LiteState.UiStateCode.S26 -> "recovery-state-left(${code.code})"
            ap == 13 -> "already-enabled"
            ap != 11 -> "ap-state=$ap"
            else -> null
        }
        if (abort == null) return false
        LiteLog.log(
            "boot",
            "hotspot recovery abort source=$source attempt=$attempt reason=$abort " +
                "ap=$ap code=${code.code} phase=${phase.name}",
        )
        return true
    }

    fun snapshot(context: Context, tag: String, trip: Int = 0) {
        val app = context.applicationContext
        val cfg = LiteConfig.load(app)
        val effectiveTrip = when {
            trip > 0 -> trip
            pendingWlanReturn -> lastWlanTrip
            else -> 0
        }
        val tripText = if (effectiveTrip > 0) "t$effectiveTrip" else "none"
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi == null) {
            LiteLog.log("boot", "hotspot snapshot tag=$tag trip=$tripText ap=-2(no-wifi-manager)")
            return
        }
        val ap = BootReceiver().wifiApState(wifi)
        val sta = wifi.isWifiEnabled
        val staLinked = try {
            val info = wifi.connectionInfo
            info != null && info.networkId != -1
        } catch (error: Throwable) {
            false
        }
        LiteLog.log(
            "boot",
            "hotspot snapshot tag=$tag trip=$tripText ap=$ap(${apLabel(ap)}) " +
                "sta=${if (sta) "on" else "off"} staLinked=${if (staLinked) "yes" else "no"} " +
                "code=${LiteState.statusCode.code} phase=${LiteState.phase.name} " +
                "channel=${cfg.activeChannel}",
        )
    }

    private fun apLabel(state: Int): String = when (state) {
        11 -> "disabled"
        12 -> "enabling"
        13 -> "enabled"
        14 -> "failing"
        else -> "unknown"
    }
}
