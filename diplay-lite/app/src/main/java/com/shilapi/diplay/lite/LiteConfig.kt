package com.shilapi.diplay.lite

import android.content.Context
import android.content.SharedPreferences
import com.shilapi.xcertplay.airplay.AirPlayDisplaySettings

data class LiteConfig(
    val ssid: String,
    val password: String,
    val channel: Int,
    val security: String,
    val bluetoothAddress: String,

    val videoFps: Int = 60,

    val videoScalePercent: Int = 100,

    val speakerForCalls: Boolean = false,

    val navDuckPercent: Int = 50,

    val appliedVideoKey: String = "",

    val softwareVideoDecoder: Boolean = false,

    val locationReportingEnabled: Boolean = false,

    val statusBarEdge: String = "left",

    val aecEnabled: Boolean = true,

    val rootMicFallback: Boolean = false,

    val orientationMode: String = "auto",

    val avPathMode: String = "full",

    val btAudioInfoVariant: String = "no_audio",

    val mediaBufferMillis: Int = 300,

    val audioPrebuffer: Boolean = true,

    val videoNoCoalesce: Boolean = true,

    val videoRehangPlaceholder: Boolean = false,

    val micGainDb: Int = DEFAULT_MIC_GAIN_DB,

    val usbBtDongle: Boolean = false,

    val usbBtDongleName: String = "DiPlay Lite",

    val wiredKernelNcmExperiment: Boolean = false,

    val wiredUserspaceNcmExperiment: Boolean = false,

    val touchTrimBottomPermille: Int = 0,

    val resolutionMode: String = "fit",

    val manualWidth: Int = 1024,
    val manualHeight: Int = 600,

    val mediaAudioStream: Int = 0,
    val navAudioStream: Int = 0,

    val voiceRoutedToMedia: Boolean = false,

    val bootAutostart: Boolean = false,

    val bootAutoBluetooth: Boolean = false,

    val bootAutoHotspot: Boolean = false,

    val bootAutoWifi: Boolean = false,

    val autoConnect: Boolean = false,

    val activeChannel: String = "car",

    val relaySsid: String = "",
    val relayPassword: String = "",

    val carIpv6Channel: Int = 0,
    val carIpv4Channel: Int = 0,
    val relayIpv6Channel: Int = 0,
    val relayIpv4Channel: Int = 0,

    val carIconName: String = "DiPlay Lite",
) {
    companion object {
        private const val PREFS = "diplay_lite"

        fun lastAliveAt(context: Context): Long =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("autostart_last_alive_ms", 0L)

        fun touchLastAliveAt(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong("autostart_last_alive_ms", System.currentTimeMillis()).apply()
        }

        fun autostartHintShown(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("autostart_health_hint_shown", false)

        fun markAutostartHintShown(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("autostart_health_hint_shown", true).apply()
        }

        fun setBtAudioInfoVariant(context: Context, variant: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString("bt_audio_info_variant", variant).apply()
        }

        const val MIN_SCALE_PERCENT = 10
        const val MAX_SCALE_PERCENT = 150

        const val MIN_DUCK_PERCENT = 30
        const val MAX_DUCK_PERCENT = 100

        const val MIN_MIC_GAIN_DB = 0
        const val MAX_MIC_GAIN_DB = 10
        const val DEFAULT_MIC_GAIN_DB = 0

        const val MAX_USB_BT_NAME_BYTES = 248

        const val MIN_MEDIA_BUFFER_MILLIS = 10
        const val MAX_MEDIA_BUFFER_MILLIS = 4000

        const val MIN_MANUAL_RESOLUTION = 320
        const val MAX_MANUAL_RESOLUTION = 4096

        fun videoKeyOf(scalePercent: Int, videoFps: Int): String = "$scalePercent/$videoFps"

        fun saveAppliedVideoKey(context: Context, key: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString("applied_video_key", key)
                .apply()
        }

        fun bluetoothDeviceName(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("bt_name", "")
                .orEmpty()

        fun saveBluetoothPick(context: Context, address: String, name: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString("bt_address", address)
                .putString("bt_name", name)
                .apply()
        }

        fun bluetoothLastGoodAddress(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("bt_last_good_address", "")
                .orEmpty()

        fun saveBluetoothLastGoodAddress(context: Context, address: String) {
            if (address.isBlank()) return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getString("bt_last_good_address", "") == address) return
            prefs.edit().putString("bt_last_good_address", address).apply()
        }

        private fun readActiveChannel(prefs: SharedPreferences): String = if (
            prefs.getString("active_channel", null).let { it == null || it == "car" } &&
            prefs.getBoolean("wifi_p2p_mode", false)
        ) {
            "p2p"
        } else {
            prefs.getString("active_channel", "car") ?: "car"
        }

        fun activeChannelOf(context: Context): String =
            readActiveChannel(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

        fun usbBtDongleOf(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("usb_bt_dongle", false)

        fun videoRehangPlaceholderOf(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("video_rehang_placeholder", false)

        fun micGainDbOf(context: Context): Int =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt("mic_gain_db", DEFAULT_MIC_GAIN_DB)
                .coerceIn(MIN_MIC_GAIN_DB, MAX_MIC_GAIN_DB)

        private fun migrateVideoRenderDefaults(prefs: SharedPreferences) {
            if (prefs.getBoolean("video_render_defaults_migrated", false)) return
            prefs.edit()
                .remove("video_vsync_pacing")
                .remove("video_no_coalesce")
                .putBoolean("video_render_defaults_migrated", true)
                .commit()
        }

        fun usbBtAutoInitOf(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("usb_bt_auto_init", false)

        fun usbBtKeepStandbyOf(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("usb_bt_keep_standby", true)

        fun setUsbBtKeepStandby(context: Context, v: Boolean) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("usb_bt_keep_standby", v).apply()

        const val USB_BT_MODE_OFF = 0
        const val USB_BT_MODE_CONNECTABLE = 2
        const val USB_BT_MODE_DISCOVERABLE = 3

        fun usbBtPowerModeOf(context: Context): Int {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.contains("usb_bt_power_mode")) {
                return prefs.getInt("usb_bt_power_mode", USB_BT_MODE_CONNECTABLE)
            }
            return if (usbBtKeepStandbyOf(context)) USB_BT_MODE_DISCOVERABLE else USB_BT_MODE_CONNECTABLE
        }

        fun setUsbBtPowerMode(context: Context, mode: Int) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("usb_bt_power_mode", mode)
                .putBoolean("usb_bt_keep_standby", mode == USB_BT_MODE_DISCOVERABLE)
                .apply()

        fun setUsbBtDongleName(context: Context, name: String) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("usb_bt_dongle_name", name).apply()

        fun load(context: Context): LiteConfig {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

            migrateVideoRenderDefaults(prefs)
            return LiteConfig(
                ssid = prefs.getString("ssid", "").orEmpty(),
                password = prefs.getString("password", "").orEmpty(),
                channel = prefs.getInt("channel", 0),
                security = prefs.getString("security", "WPA2") ?: "WPA2",
                bluetoothAddress = prefs.getString("bt_address", "").orEmpty(),

                videoFps = AirPlayDisplaySettings.sanitizeFps(
                    if (prefs.contains("video_fps")) prefs.getInt("video_fps", 60)
                    else if (prefs.getBoolean("limit_30fps", false)) 30 else 60,
                ),

                videoScalePercent = prefs.getInt("video_scale_percent", 100)
                    .coerceIn(MIN_SCALE_PERCENT, MAX_SCALE_PERCENT),
                speakerForCalls = prefs.getBoolean("speaker_for_calls", false),
                navDuckPercent = prefs.getInt("nav_duck_percent", 50)
                    .coerceIn(MIN_DUCK_PERCENT, MAX_DUCK_PERCENT),
                appliedVideoKey = prefs.getString("applied_video_key", "").orEmpty(),
                softwareVideoDecoder = prefs.getBoolean("software_video_decoder", false),

                locationReportingEnabled = prefs.getBoolean("location_reporting_enabled", false),

                statusBarEdge = (prefs.getString("status_bar_edge", "left") ?: "left")
                    .let { if (it == "right" || it == "bottom") it else "left" },

                aecEnabled = prefs.getBoolean("aec_enabled", true),
                rootMicFallback = prefs.getBoolean("root_mic_fallback", false),
                orientationMode = prefs.getString("orientation_mode", "auto") ?: "auto",
                avPathMode = prefs.getString("av_path_mode", "full") ?: "full",
                btAudioInfoVariant = prefs.getString("bt_audio_info_variant", "no_audio") ?: "no_audio",
                mediaBufferMillis = prefs.getInt("media_buffer_millis", 300),

                audioPrebuffer = prefs.getBoolean("audio_prebuffer", true),

                videoNoCoalesce = prefs.getBoolean("video_no_coalesce", true),

                videoRehangPlaceholder = prefs.getBoolean("video_rehang_placeholder", false),

                micGainDb = prefs.getInt("mic_gain_db", DEFAULT_MIC_GAIN_DB)
                    .coerceIn(MIN_MIC_GAIN_DB, MAX_MIC_GAIN_DB),

                usbBtDongle = prefs.getBoolean("usb_bt_dongle", false),

                usbBtDongleName = prefs.getString("usb_bt_dongle_name", "DiPlay Lite")
                    .orEmpty().ifBlank { "DiPlay Lite" }
                    .let { if (it.toByteArray(Charsets.UTF_8).size > MAX_USB_BT_NAME_BYTES) "DiPlay Lite" else it },

                wiredKernelNcmExperiment = prefs.getBoolean("wired_kernel_ncm_experiment", false),

                wiredUserspaceNcmExperiment = prefs.getBoolean("wired_userspace_ncm_experiment", false),

                touchTrimBottomPermille = prefs.getInt("touch_trim_bottom_permille", 0),
                resolutionMode = prefs.getString("video_resolution_mode", "fit") ?: "fit",
                manualWidth = prefs.getInt("manual_resolution_w", 1024)
                    .coerceIn(MIN_MANUAL_RESOLUTION, MAX_MANUAL_RESOLUTION),
                manualHeight = prefs.getInt("manual_resolution_h", 600)
                    .coerceIn(MIN_MANUAL_RESOLUTION, MAX_MANUAL_RESOLUTION),
                mediaAudioStream = prefs.getInt("media_audio_stream", 0).let { if (it in 0..20) it else 0 },
                navAudioStream = prefs.getInt("nav_audio_stream", 0).let { if (it in 0..20) it else 0 },
                voiceRoutedToMedia = prefs.getBoolean("voice_routed_to_media", false),
                bootAutostart = prefs.getBoolean("boot_autostart", false),
                bootAutoBluetooth = prefs.getBoolean("boot_auto_bluetooth", false),
                bootAutoHotspot = prefs.getBoolean("boot_auto_hotspot", false),
                bootAutoWifi = prefs.getBoolean("boot_auto_wifi", false),
                autoConnect = prefs.getBoolean("auto_connect", false),

                activeChannel = readActiveChannel(prefs),
                relaySsid = prefs.getString("relay_ssid", "").orEmpty(),
                relayPassword = prefs.getString("relay_password", "").orEmpty(),
                carIpv6Channel = prefs.getInt("car_ipv6_channel", 0),
                carIpv4Channel = prefs.getInt("car_ipv4_channel", 0),
                relayIpv6Channel = prefs.getInt("relay_ipv6_channel", 0),
                relayIpv4Channel = prefs.getInt("relay_ipv4_channel", 0),
                carIconName = prefs.getString("car_icon_name", "DiPlay Lite").orEmpty().ifBlank { "DiPlay Lite" },
            )
        }

        fun save(context: Context, config: LiteConfig) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString("ssid", config.ssid)
                .putString("password", config.password)
                .putInt("channel", config.channel)
                .putString("security", config.security)
                .putString("bt_address", config.bluetoothAddress)

                .putInt("video_fps", config.videoFps)
                .putInt("video_scale_percent", config.videoScalePercent)
                .putBoolean("speaker_for_calls", config.speakerForCalls)
                .putInt("nav_duck_percent", config.navDuckPercent)
                .putBoolean("software_video_decoder", config.softwareVideoDecoder)

                .putBoolean("location_reporting_enabled", config.locationReportingEnabled)

                .putString("status_bar_edge", config.statusBarEdge)

                .putBoolean("aec_enabled", config.aecEnabled)
                .putBoolean("root_mic_fallback", config.rootMicFallback)
                .putString("orientation_mode", config.orientationMode)
                .putString("av_path_mode", config.avPathMode)
                .putString("bt_audio_info_variant", config.btAudioInfoVariant)
                .putInt("media_buffer_millis", config.mediaBufferMillis)
                .putBoolean("audio_prebuffer", config.audioPrebuffer)

                .putBoolean("video_no_coalesce", config.videoNoCoalesce)

                .putBoolean("video_rehang_placeholder", config.videoRehangPlaceholder)

                .putInt("mic_gain_db", config.micGainDb)
                .putBoolean("usb_bt_dongle", config.usbBtDongle)
                .putString("usb_bt_dongle_name", config.usbBtDongleName)

                .putBoolean("wired_kernel_ncm_experiment", config.wiredKernelNcmExperiment)

                .putBoolean("wired_userspace_ncm_experiment", config.wiredUserspaceNcmExperiment)
                .putInt("touch_trim_bottom_permille", config.touchTrimBottomPermille)

                .putString("video_resolution_mode", config.resolutionMode)
                .putInt("manual_resolution_w", config.manualWidth)
                .putInt("manual_resolution_h", config.manualHeight)
                .putInt("media_audio_stream", config.mediaAudioStream)
                .putInt("nav_audio_stream", config.navAudioStream)
                .putBoolean("voice_routed_to_media", config.voiceRoutedToMedia)
                .putBoolean("boot_autostart", config.bootAutostart)
                .putBoolean("boot_auto_bluetooth", config.bootAutoBluetooth)
                .putBoolean("boot_auto_hotspot", config.bootAutoHotspot)
                .putBoolean("boot_auto_wifi", config.bootAutoWifi)
                .putBoolean("auto_connect", config.autoConnect)
                .putString("active_channel", config.activeChannel)
                .putString("relay_ssid", config.relaySsid)
                .putString("relay_password", config.relayPassword)
                .putInt("car_ipv6_channel", config.carIpv6Channel)
                .putInt("car_ipv4_channel", config.carIpv4Channel)
                .putInt("relay_ipv6_channel", config.relayIpv6Channel)
                .putInt("relay_ipv4_channel", config.relayIpv4Channel)
                .putString("car_icon_name", config.carIconName)

                .commit()
        }
    }
}
