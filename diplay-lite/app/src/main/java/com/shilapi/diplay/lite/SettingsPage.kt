package com.shilapi.diplay.lite

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.widget.Button
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import com.shilapi.xcertplay.transport.PcapTap
import com.shilapi.xcertplay.usbbt.UsbBtBootstrapStream
import com.shilapi.xcertplay.usbbt.UsbBtStandby
import com.shilapi.diplay.lite.update.UpdateDownloader
import com.shilapi.diplay.lite.update.UpdateUi

fun applyOrientationMode(activity: Activity, mode: String) {
    activity.requestedOrientation = when (mode) {
        "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        else -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    }
}

fun logOrientation(activity: Activity, tag: String) {
    val display = activity.windowManager.defaultDisplay
    val req = when (activity.requestedOrientation) {
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE -> "LANDSCAPE"
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT -> "PORTRAIT"
        else -> activity.requestedOrientation.toString()
    }
    val cfg = if (activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) "PORTRAIT" else "LANDSCAPE"
    LiteLog.log(
        "ui",
        "方向诊断[$tag] req=$req cfg=$cfg display=${display.width}x${display.height} mode=${LiteConfig.load(activity).orientationMode}",
    )
}

class SettingsPage(private val activity: MainActivity) {

    private lateinit var inputScale: EditText
    private lateinit var inputDuck: EditText

    private lateinit var inputBuffer: EditText

    private lateinit var rgAutoChannel: WrapRadioGroup
    private lateinit var rbAutoCar: RadioButton
    private lateinit var rbAutoRelay: RadioButton

    private lateinit var rbAutoP2p: RadioButton
    private lateinit var rbAutoUsb: RadioButton
    private lateinit var rgOrientation: RadioGroup
    private lateinit var rbOrientLand: RadioButton
    private lateinit var rbOrientPortrait: RadioButton
    private lateinit var rbAvFull: RadioButton
    private lateinit var rbAvBt: RadioButton

    private lateinit var rgResolution: RadioGroup
    private lateinit var rbResFit: RadioButton
    private lateinit var rbResStretch: RadioButton
    private lateinit var rbResManual: RadioButton
    private lateinit var applyResModeButton: android.widget.Button
    private lateinit var inputResW: EditText
    private lateinit var inputResH: EditText

    private var mediaAudioStreamValue = 0
    private var navAudioStreamValue = 0
    private lateinit var mediaStreamValueText: TextView
    private lateinit var navStreamValueText: TextView
    private lateinit var cbBoot: CheckBox
    private lateinit var cbBootBluetooth: CheckBox
    private lateinit var cbBootHotspot: CheckBox
    private lateinit var cbBootWifi: CheckBox

    private var bootConflictDialogVisible = false
    private var bootConflictDialog: AppDialog? = null
    private lateinit var cbAutoConnect: CheckBox
    private lateinit var cbSoftDecode: CheckBox

    private var cbFe6Voice: CheckBox? = null

    private var tvRootAuthStatus: TextView? = null
    private var rootSelfTestRunning = false

    private lateinit var rgFps: WrapRadioGroup
    private lateinit var rbFps25: RadioButton
    private lateinit var rbFps30: RadioButton
    private lateinit var rbFps40: RadioButton
    private lateinit var rbFps60: RadioButton
    private lateinit var cbSpeaker: CheckBox
    private lateinit var cbVoiceMedia: CheckBox

    private lateinit var cbPrebuffer: CheckBox

    private lateinit var cbNoCoalesce: CheckBox

    private lateinit var cbVideoRehang: CheckBox

    private lateinit var cbWiredKernelNcm: CheckBox

    private lateinit var cbWiredUserspaceNcm: CheckBox

    private lateinit var cbLocationReport: CheckBox

    private lateinit var rgStatusBarEdge: RadioGroup
    private lateinit var rbEdgeLeft: RadioButton
    private lateinit var rbEdgeRight: RadioButton
    private lateinit var rbEdgeBottom: RadioButton

    private lateinit var cbAecOff: CheckBox

    private var versionTapCount = 0
    private var lastVersionTapMs = 0L

    internal var builtWithFe6Unlock = false

    private lateinit var micGainValueText: TextView
    private var micGainValue = LiteConfig.DEFAULT_MIC_GAIN_DB

    private lateinit var rgBtSelect: WrapRadioGroup
    private lateinit var rbBtCar: RadioButton
    private lateinit var rbBtUsb: RadioButton

    private lateinit var tvVoiceProbeStatus: TextView
    private lateinit var cbVoiceProbeWrite: CheckBox
    private lateinit var tvVersion: TextView

    private lateinit var updateButton: Button

    private var isLoading = false

    fun cleanup() {
        runCatching { persistFromForm() }
        AudioChannelPreview.close()
        AudioChannelPreview.currentActivity = null

        UpdateDownloader.cancel()
    }

    private var c0RootSetupNs = 0L
    private var c0ContentNs = 0L
    private var c0MountNs = 0L
    private var c0PreDeviceNs = 0L
    private var c0DeviceNs = 0L

    private var c0HeaderNs = 0L
    private var c0ConnectionNs = 0L
    private var c0PictureNs = 0L
    private var c0AudioNs = 0L
    private var c0ExperienceNs = 0L

    fun buildRoot(): FrameLayout {
        val c0Start = System.nanoTime()
        val root = FrameLayout(activity).apply { setBackgroundColor(Ui.BG) }
        val c0ContentStart = System.nanoTime()
        c0RootSetupNs = c0ContentStart - c0Start
        val content = buildContent()
        val c0MountStart = System.nanoTime()
        c0ContentNs = c0MountStart - c0ContentStart
        root.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        c0MountNs = System.nanoTime() - c0MountStart
        attach(AttachMode.FIRST)
        return root
    }

    enum class AttachMode {

        FIRST,

        REENTER,

        CONFIG_CHANGE,
    }

    fun attach(mode: AttachMode) {
        val c0AttachStart = System.nanoTime()
        applyOrientationMode(activity, LiteConfig.load(activity).orientationMode)

        activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        val c0FormStart = System.nanoTime()
        if (mode != AttachMode.CONFIG_CHANGE) {

            loadIntoForm()

            updateButton.text = "检查更新"
        }
        val c0DrawablesStart = System.nanoTime()

        refreshAllDrawables()
        val c0VersionStart = System.nanoTime()
        tvVersion.text = "版本 ${activity.readVersionName()}"
        val c0End = System.nanoTime()
        LiteLog.log(
            "ui",
            when (mode) {
                AttachMode.FIRST -> "设置页打开"
                AttachMode.REENTER -> "设置页打开（复用缓存）"
                AttachMode.CONFIG_CHANGE -> "设置页配置变化（保留输入，不重建）"
            },
        )

        val first = mode == AttachMode.FIRST
        val setupNs = if (first) c0RootSetupNs else 0L
        val contentNs = if (first) c0ContentNs else 0L
        val mountNs = if (first) c0MountNs else 0L
        val preNs = if (first) c0PreDeviceNs else 0L
        val deviceNs = if (first) c0DeviceNs else 0L
        val postNs = if (first) contentNs - preNs - deviceNs else 0L
        LiteLog.log(
            "ui",
            "C0-settings mode=$mode syncUs=${(setupNs + contentNs + mountNs + c0End - c0AttachStart) / 1000} " +
                "rootSetupUs=${setupNs / 1000} contentUs=${contentNs / 1000} mountUs=${mountNs / 1000} " +
                "preDeviceUs=${preNs / 1000} deviceUs=${deviceNs / 1000} postDeviceUs=${postNs / 1000} " +
                "attachUs=${(c0End - c0AttachStart) / 1000} orientationUs=${(c0FormStart - c0AttachStart) / 1000} " +
                "formUs=${(c0DrawablesStart - c0FormStart) / 1000} drawablesUs=${(c0VersionStart - c0DrawablesStart) / 1000} " +
                "versionUs=${(c0End - c0VersionStart) / 1000} " +
                "headerUs=${if (first) c0HeaderNs / 1000 else 0} " +
                "connectionUs=${if (first) c0ConnectionNs / 1000 else 0} " +
                "pictureUs=${if (first) c0PictureNs / 1000 else 0} " +
                "audioUs=${if (first) c0AudioNs / 1000 else 0} " +
                "experienceUs=${if (first) c0ExperienceNs / 1000 else 0}",
        )
    }

    private fun dip(value: Int): Int = Ui.dip(activity, value)

    private fun buildContent(): View {
        val c0ContentStart = System.nanoTime()
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dip(16), dip(8), dip(16), dip(32))
        }
        column.addView(buildHeader(), block())
        val c0ConnectionStart = System.nanoTime()
        c0HeaderNs = c0ConnectionStart - c0ContentStart

        column.addView(sectionLabel("连接设置"), block(top = dip(8), bottom = dip(4)))
        column.addView(entryRow("车机热点配置") { activity.openHotspotPage("car") }, block(top = dip(4)))
        column.addView(entryRow("中继热点配置") { activity.openHotspotPage("relay") }, block(top = dip(8)))

        column.addView(subSectionLabel("自动连接方式"), block(top = dip(8), bottom = dip(2)))

        rgAutoChannel = WrapRadioGroup(activity)
        rbAutoCar = radio("车机热点")
        rbAutoRelay = radio("中继热点")
        rbAutoP2p = radio("Wi-Fi Direct")
        rbAutoUsb = radio("USB连接")
        rgAutoChannel.addButtons(rbAutoCar, rbAutoRelay, rbAutoP2p, rbAutoUsb)

        rgAutoChannel.onRelayout = { refreshRadioDrawables(rgAutoChannel) }
        rgAutoChannel.setOnCheckedChangeListener {
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgAutoChannel)
            persistFromForm()
        }
        column.addView(rgAutoChannel, block(top = dip(6)))

        column.addView(subSectionLabel("蓝牙选择"), block(top = dip(8), bottom = dip(2)))
        rgBtSelect = WrapRadioGroup(activity)
        rbBtCar = radio("车机蓝牙")
        rbBtUsb = radio("外置蓝牙")
        rgBtSelect.addButtons(rbBtCar, rbBtUsb)
        rgBtSelect.onRelayout = { refreshRadioDrawables(rgBtSelect) }
        rgBtSelect.setOnCheckedChangeListener {
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgBtSelect)
            persistFromForm()
        }
        column.addView(rgBtSelect, block(top = dip(6)))

        val c0PictureStart = System.nanoTime()
        c0ConnectionNs = c0PictureStart - c0ConnectionStart

        column.addView(sectionLabel("画面设置"), block(top = dip(16), bottom = dip(4)))
        inputScale = buildValueRow(column, "分辨率自定义", "${LiteConfig.MIN_SCALE_PERCENT}% - ${LiteConfig.MAX_SCALE_PERCENT}%") { applyScale(it) }

        column.addView(subSectionLabel("状态栏位置"), block(top = dip(8), bottom = dip(2)))
        rgStatusBarEdge = RadioGroup(activity).apply { orientation = LinearLayout.HORIZONTAL }
        rbEdgeLeft = radio("靠左")
        rbEdgeRight = radio("靠右")
        rbEdgeBottom = radio("底部")
        rgStatusBarEdge.addView(rbEdgeLeft)
        rgStatusBarEdge.addView(rbEdgeRight)
        rgStatusBarEdge.addView(rbEdgeBottom)
        rgStatusBarEdge.setOnCheckedChangeListener { _, checkedId ->
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgStatusBarEdge)
            val target = when (checkedId) {
                rbEdgeRight.id -> "right"
                rbEdgeBottom.id -> "bottom"
                else -> "left"
            }
            val previous = LiteConfig.load(activity).statusBarEdge
            if (target == previous) return@setOnCheckedChangeListener
            AppDialog.Builder(activity)
                .setTitle("应用状态栏位置")
                .setMessage(
                    "状态栏位置将改为「${statusBarEdgeLabel(target)}」。\n\n" +
                        "点击「应用」后保存，下次连接生效。",
                )
                .setNegativeButton("取消") { _, _ ->
                    isLoading = true
                    selectStatusBarEdge(previous)
                    isLoading = false
                }
                .setPositiveButton("应用") { _, _ ->
                    LiteConfig.save(activity, LiteConfig.load(activity).copy(statusBarEdge = target))
                    Toast.makeText(activity, "已应用，下次连接生效", Toast.LENGTH_SHORT).show()
                }

                .setOnCancelListener {
                    isLoading = true
                    selectStatusBarEdge(previous)
                    isLoading = false
                }
                .show()
        }
        column.addView(rgStatusBarEdge, block(top = dip(6)))

        column.addView(subSectionLabel("纵横比设定"), block(top = dip(8), bottom = dip(2)))
        rgResolution = RadioGroup(activity).apply { orientation = LinearLayout.VERTICAL }
        rbResFit = radio("保持纵横比")
        rbResStretch = radio("拉伸")
        rbResManual = radio("手动设定分辨率")
        rgResolution.addView(rbResFit)
        rgResolution.addView(rbResStretch)
        rgResolution.addView(rbResManual)

        rgResolution.setOnCheckedChangeListener { _, _ ->
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgResolution)
            updateApplyResButton()
        }
        val resModeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(
                rgResolution,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            applyResModeButton = Button(activity).apply {
                text = "应用"
                textSize = 12f
                minHeight = dip(34)
                setAllCaps(false)
                background = Ui.pillSolid(activity, Ui.PRIMARY)
                setTextColor(Ui.PRIMARY_ON)
                setPadding(dip(14), dip(5), dip(14), dip(5))
                visibility = View.GONE
                setOnClickListener {
                    persistFromForm()

                    toast("分辨率设定已保存，下次连接生效")
                }
            }
            val btnParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            btnParams.setMargins(dip(8), 0, 0, 0)
            addView(applyResModeButton, btnParams)
        }
        column.addView(resModeRow, block(top = dip(6)))

        val resRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dip(4), 0, 0)
        }
        fun manualLabel(text: String): TextView = TextView(activity).apply {
            this.text = text
            setTextColor(Ui.SUB)
            textSize = 13f
        }
        fun manualField(hint: String): EditText = EditText(activity).apply {
            background = Ui.fillInput(activity)
            setHintTextColor(Ui.SUB)
            setTextColor(Ui.TEXT)
            this.hint = hint
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            textSize = 13f
            setSingleLine(true)
            gravity = Gravity.CENTER
            setPadding(dip(10), dip(7), dip(10), dip(7))
        }
        inputResW = manualField("宽 320-4096")
        inputResH = manualField("高 320-4096")
        resRow.addView(manualLabel("横"), rowStretch(0))
        resRow.addView(
            inputResW,
            LinearLayout.LayoutParams(dip(78), ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        resRow.addView(manualLabel("×"), rowStretch(0))
        resRow.addView(
            inputResH,
            LinearLayout.LayoutParams(dip(78), ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        inputResW.addTextChangedListener(simpleTextWatcher { updateApplyResButton() })
        inputResH.addTextChangedListener(simpleTextWatcher { updateApplyResButton() })
        column.addView(resRow, block())

        column.addView(
            TextView(activity).apply {
                text = "回报给 iPhone 的实际分辨率 = 手动值 ×「分辨率自定义」百分比。重新连接后生效。"
                setTextColor(Ui.SUB)
                textSize = 12f
            },
            block(top = dip(2), bottom = dip(4)),
        )

        column.addView(subSectionLabel("画面方向"), block(top = dip(8), bottom = dip(2)))
        rgOrientation = RadioGroup(activity).apply { orientation = LinearLayout.VERTICAL }
        rbOrientLand = radio("强制横屏")
        rbOrientPortrait = radio("强制竖屏")
        rgOrientation.addView(rbOrientLand)
        rgOrientation.addView(rbOrientPortrait)
        rgOrientation.setOnCheckedChangeListener { _, _ ->
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgOrientation)
            val previous = LiteConfig.load(activity).orientationMode
            val target = currentOrientationMode()
            if (target == previous) return@setOnCheckedChangeListener

            AppDialog.Builder(activity)
                .setTitle("应用横竖屏设置")
                .setMessage(
                    "原方向：${if (previous == "portrait") "强制竖屏" else "强制横屏"}，" +
                        "确认修改为${if (target == "portrait") "强制竖屏" else "强制横屏"}吗？\n\n" +
                        "点击「应用」后软件将自动重启，重启后按新方向全局生效。",
                )
                .setNegativeButton("取消") { _, _ ->
                    isLoading = true
                    if (previous == "portrait") rbOrientPortrait.isChecked = true else rbOrientLand.isChecked = true
                    refreshRadioDrawables(rgOrientation)
                    isLoading = false
                }
                .setPositiveButton("应用并重启") { _, _ ->
                    persistFromForm()

                    restartAppForOrientation()
                }
                .show()
        }
        column.addView(rgOrientation, block(top = dip(6)))

        column.addView(subSectionLabel("画面帧率"), block(top = dip(8), bottom = dip(2)))

        rgFps = WrapRadioGroup(activity)
        rbFps25 = radio("25帧")
        rbFps30 = radio("30帧")
        rbFps40 = radio("40帧")
        rbFps60 = radio("60帧")
        rgFps.addButtons(rbFps25, rbFps30, rbFps40, rbFps60)
        rgFps.onRelayout = { refreshRadioDrawables(rgFps) }
        rgFps.setOnCheckedChangeListener {
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgFps)
            runCatching { persistFromForm() }
            toast("已应用，下次连接生效")
        }
        column.addView(rgFps, block(top = dip(6)))

        val c0AudioStart = System.nanoTime()
        c0PictureNs = c0AudioStart - c0PictureStart

        column.addView(sectionLabel("音频设置"), block(top = dip(16), bottom = dip(4)))
        inputDuck = buildValueRow(column, "导航音频触发音量降低", "${LiteConfig.MIN_DUCK_PERCENT}% - ${LiteConfig.MAX_DUCK_PERCENT}%") { applyDuck(it) }

        inputBuffer = buildValueRow(column, "音频缓存", "${LiteConfig.MIN_MEDIA_BUFFER_MILLIS} - ${LiteConfig.MAX_MEDIA_BUFFER_MILLIS} (ms)") { applyBuffer(it) }

        column.addView(
            TextView(activity).apply {
                text = "影响音乐起播速度。更改在重新连接后生效。缓冲池固定不低于 1500ms 防网络卡顿，设置高于 1300 才会加深缓冲池。"
                setTextColor(Ui.SUB)
                textSize = 12f
            },
            block(top = dip(2), bottom = dip(4)),
        )

        cbPrebuffer = checkbox("音乐预缓冲（抗Wi-Fi卡顿，起播稍慢）")
        column.addView(cbPrebuffer, block(bottom = dip(4)))

        column.addView(subSectionLabel("音视频传输方式"), block(top = dip(8), bottom = dip(2)))
        val avGroup = RadioGroup(activity).apply { orientation = LinearLayout.HORIZONTAL }
        rbAvFull = radio("全CarPlay")
        rbAvBt = radio("蓝牙音频+CarPlay")
        avGroup.addView(rbAvFull)
        avGroup.addView(rbAvBt)
        avGroup.setOnCheckedChangeListener { _, _ ->
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(avGroup)
            val previous = LiteConfig.load(activity).avPathMode
            val target = if (rbAvBt.isChecked) "bt_audio" else "full"
            if (target == previous) return@setOnCheckedChangeListener
            AppDialog.Builder(activity)
                .setTitle("应用音视频传输方式")
                .setMessage(
                    if (target == "bt_audio") {

                        "蓝牙音频+CarPlay 的音频切换需在 iPhone 上手动完成（iOS 16 及以上）：\n\n" +
                            "1. 连接成功后打开 iPhone 控制中心；\n" +
                            "2. 长按音乐卡片，点击右上角 AirPlay 图标；\n" +
                            "3. 在输出列表中选择车机蓝牙名称。\n\n" +
                            "画面始终由 CarPlay 推流，音乐改走车机蓝牙出声。" +
                            "每次重连后如输出被系统改回，需重新选择一次（部分 iPhone 会记住该选择）。\n\n" +
                            "点击「应用」后保存，下次连接生效。"
                    } else {
                        "原方式：${if (previous == "bt_audio") "蓝牙音频+CarPlay" else "全CarPlay"}，" +
                            "确认修改为全CarPlay吗？\n\n" +
                            "点击「应用」后保存，下次连接生效。"
                    },
                )
                .setNegativeButton("取消") { _, _ ->
                    isLoading = true
                    if (previous == "bt_audio") rbAvBt.isChecked = true else rbAvFull.isChecked = true
                    refreshRadioDrawables(avGroup)
                    isLoading = false
                }
                .setPositiveButton("应用") { _, _ ->
                    persistFromForm()

                    toast("已应用，下次连接生效")
                }
                .show()
        }
        column.addView(avGroup, block(top = dip(6)))

        column.addView(subSectionLabel("音道选择"), block(top = dip(8), bottom = dip(2)))
        val channelRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        channelRow.addView(audioStreamRow("媒体音频流", isMedia = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        channelRow.addView(audioStreamRow("导航音频流", isMedia = false), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        column.addView(channelRow, block(top = dip(6)))
        column.addView(
            TextView(activity).apply {
                text = "0 表示自动路由。1~20 用于选择传统音频流编号，包括车机支持的厂商扩展输出。点选数值可试听。更改在重新连接后生效。"
                setTextColor(Ui.SUB)
                textSize = 12f
            },
            block(top = dip(2), bottom = dip(4)),
        )

        val c0ExperienceStart = System.nanoTime()
        c0AudioNs = c0ExperienceStart - c0AudioStart

        column.addView(sectionLabel("体验优化"), block(top = dip(12), bottom = dip(4)))

        cbNoCoalesce = checkbox("视频帧不合并（实验，重连生效）")
        column.addView(cbNoCoalesce, block(bottom = dip(4)))

        cbVideoRehang = checkbox("倒车黑屏修复：回前台重挂画面（实验，即时生效）")
        column.addView(cbVideoRehang, block(bottom = dip(4)))

        cbLocationReport = checkbox("向 iPhone 上报位置（下次连接生效）")
        column.addView(cbLocationReport, block(bottom = dip(4)))

        cbAecOff = checkbox("关闭回声消除（实验项）")
        cbAecOff.setOnCheckedChangeListener { buttonView, checked ->
            buttonView.setButtonDrawable(Ui.checkbox(activity, buttonView.isChecked))
            if (isLoading) return@setOnCheckedChangeListener
            val previous = LiteConfig.load(activity).aecEnabled
            val target = !checked
            if (target == previous) return@setOnCheckedChangeListener
            AppDialog.Builder(activity)
                .setTitle("应用回声消除设置")
                .setMessage(
                    "默认不勾选＝回声消除工作中；若车机出现无声（麦克风被系统占用）才勾选关闭。" +
                        "仅关闭当前机型的回声消除，不影响其他设置。\n\n" +
                        "点击「应用」后保存，下次连接生效。",
                )
                .setNegativeButton("取消") { _, _ ->
                    isLoading = true
                    buttonView.isChecked = !checked
                    isLoading = false
                }
                .setPositiveButton("应用") { _, _ ->
                    LiteConfig.save(activity, LiteConfig.load(activity).copy(aecEnabled = target))
                    Toast.makeText(activity, "已应用，下次连接生效", Toast.LENGTH_SHORT).show()
                }

                .setOnCancelListener {
                    isLoading = true
                    buttonView.isChecked = !checked
                    isLoading = false
                }
                .show()
        }
        column.addView(cbAecOff, block(bottom = dip(4)))

        cbWiredKernelNcm = checkbox("有线实验：内核 NCM（老车机专用，失败直接报错，重连生效）")
        column.addView(cbWiredKernelNcm, block(bottom = dip(4)))

        cbWiredUserspaceNcm = checkbox("有线实验：用户态 NCM（lwIP，老车机专用，重连生效）")
        cbWiredUserspaceNcm.setOnCheckedChangeListener { buttonView, checked ->
            buttonView.setButtonDrawable(Ui.checkbox(activity, buttonView.isChecked))
            if (checked) {
                val wasLoading = isLoading
                isLoading = true
                cbWiredKernelNcm.isChecked = false
                isLoading = wasLoading
            }
            if (!isLoading) persistFromForm()
        }
        cbWiredKernelNcm.setOnCheckedChangeListener { buttonView, checked ->
            buttonView.setButtonDrawable(Ui.checkbox(activity, buttonView.isChecked))
            if (checked) {
                val wasLoading = isLoading
                isLoading = true
                cbWiredUserspaceNcm.isChecked = false
                isLoading = wasLoading
            }
            if (!isLoading) persistFromForm()
        }
        column.addView(cbWiredUserspaceNcm, block(bottom = dip(4)))
        cbBoot = checkbox("开机自启Diplay Lite")

        cbBootBluetooth = checkbox("开机自启蓝牙")
        cbBootHotspot = checkbox("开机自启热点")
        cbBootWifi = checkbox("开机自启WIFI")
        cbAutoConnect = checkbox("启动后自动连接")
        cbSoftDecode = checkbox("强制软解")

        cbFe6Voice = if (Fe6Device.isFe6()) {
            checkbox("实验性：FE6 语音兜底（需 root，改后需重新连接）")
        } else {
            null
        }
        cbSpeaker = checkbox("通话声音走媒体音量")

        cbVoiceMedia = checkbox("Siri/语音提示走媒体音量")

        column.addView(cbBoot, block(bottom = dip(2)))
        column.addView(cbBootBluetooth, block(bottom = dip(2)))
        column.addView(cbBootHotspot, block(bottom = dip(2)))
        column.addView(cbBootWifi, block(bottom = dip(2)))
        column.addView(cbAutoConnect, block(bottom = dip(2)))
        column.addView(cbSoftDecode, block(bottom = dip(2)))
        column.addView(cbSpeaker, block(bottom = dip(2)))
        column.addView(cbVoiceMedia, block(bottom = dip(2)))

        column.addView(micGainRow(), block(top = dip(6), bottom = dip(2)))

        column.addView(entryRow("自定义返回图标") { activity.setPage("caricon") }, block(top = dip(14)))

        column.addView(entryRow("方向盘按键学习") { activity.setPage("steering") }, block(top = dip(8)))

        column.addView(entryRow("系统诊断（蓝牙/WiFi/热点/USB）") {
            Diagnostics.run(activity) { uploadLogToGitee() }
        }, block(top = dip(8), bottom = dip(8)))

        builtWithFe6Unlock = fe6MenuUnlocked
        if (Fe6Device.isFe6() || fe6MenuUnlocked) {
            column.addView(sectionLabel("FE6 车型测试"), block(top = dip(14), bottom = dip(4)))
            column.addView(
                TextView(activity).apply {
                    text = "这台车机的语音上行被 AudioFlinger 灌静音（车机自带语音助手正常收音），" +
                        "下面是针对性实验项。\n" +
                        "①【授权并自检 root】先点这个：会请求 root 权限并当场试采 1 秒，" +
                        "直接告诉你能不能拿到真音。**必须在连 CarPlay 之前点**——投屏全屏时" +
                        "授权框可能弹不出来；\n" +
                        "②【语音兜底】改发送架构 + root 直采，勾选后需重新连接才生效；\n" +
                        "③【一键体检】先断开 CarPlay 再点，4~6 分钟，过程中【请对着车机连续说话】；\n" +
                        "④ 结果都写入运行日志。"
                    setTextColor(Ui.SUB)
                    textSize = 11f
                    setLineSpacing(dip(2).toFloat(), 1f)
                },
                block(bottom = dip(6)),
            )

            column.addView(
                Button(activity).apply {
                    text = "① 授权并自检 root"
                    textSize = 12f
                    minHeight = dip(34)
                    setAllCaps(false)
                    background = Ui.pillSolid(activity, Ui.PRIMARY)
                    setTextColor(Ui.PRIMARY_ON)
                    setPadding(dip(14), dip(5), dip(14), dip(5))
                    setOnClickListener { startRootSelfTest() }
                },
                block(top = dip(2), bottom = dip(4)),
            )
            tvRootAuthStatus = TextView(activity).apply {
                setTextColor(Ui.SUB)
                textSize = 12f
                setLineSpacing(dip(2).toFloat(), 1f)
                text = "root：尚未自检"
            }
            tvRootAuthStatus?.let { column.addView(it, block(bottom = dip(8))) }

            cbFe6Voice?.let { box ->
                column.addView(box, block(top = dip(2), bottom = dip(8)))
            }

            tvVoiceProbeStatus = TextView(activity).apply {
                setTextColor(Ui.SUB)
                textSize = 12f
                setLineSpacing(dip(2).toFloat(), 1f)
                text = "尚未体检"
            }
            column.addView(tvVoiceProbeStatus, block(top = dip(2), bottom = dip(6)))
            cbVoiceProbeWrite = checkbox("允许修改车机音频设置（停占用进程 / 解 mic 静音，测完自动还原）")
            column.addView(cbVoiceProbeWrite, block(bottom = dip(4)))
            val voiceProbeRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    Button(activity).apply {
                        text = "一键体检"
                        textSize = 12f
                        minHeight = dip(34)
                        setAllCaps(false)
                        background = Ui.pillSolid(activity, Ui.PRIMARY)
                        setTextColor(Ui.PRIMARY_ON)
                        setPadding(dip(14), dip(5), dip(14), dip(5))
                        setOnClickListener { startVoiceProbe(full = true) }
                    },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { rightMargin = dip(10) },
                )
                addView(
                    Button(activity).apply {
                        text = "只做拓扑侦察"
                        textSize = 12f
                        minHeight = dip(34)
                        setAllCaps(false)
                        setOnClickListener { startVoiceProbe(full = false) }
                    },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            column.addView(voiceProbeRow, block(top = dip(2), bottom = dip(8)))
        }

        val logRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(activity).apply {
                    text = "运行日志"
                    setTextColor(Ui.TEXT)

                    textSize = 13f
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(smallOutlineButton("预览") { showLogPreview() }, sideMargin())
            addView(smallOutlineButton("导出") { exportLog() }, sideMargin())
            addView(smallOutlineButton("上传") { uploadLogToGitee() }.also { giteeUploadButton = it }, sideMargin())
        }
        column.addView(logRow, block(top = dip(14)))

        val pcapStatus = TextView(activity).apply {
            text = if (PcapTap.isActive()) "抓包中：${PcapTap.currentFile()}" else "未抓包"
            setTextColor(Ui.SUB)
            textSize = 11f
        }
        val pcapRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(activity).apply {
                    text = "数据流抓包（试验）"
                    setTextColor(Ui.TEXT)
                    textSize = 13f
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(smallOutlineButton("开始") {
                val dir = File(activity.getExternalFilesDir(null), "pcap")
                val path = PcapTap.start(dir)
                pcapStatus.text = "抓包中：$path"
                LiteLog.log("service", "pcap capture started: $path")
                Toast.makeText(activity, "开始抓包（NCM 入/出站），文件在 files/pcap/", Toast.LENGTH_SHORT).show()
            }, sideMargin())
            addView(smallOutlineButton("停止") {
                val s = PcapTap.stats()
                PcapTap.stop()
                pcapStatus.text = "已停止（$s）"
                LiteLog.log("service", "pcap capture stopped: $s")
                Toast.makeText(activity, "已停止抓包", Toast.LENGTH_SHORT).show()
            }, sideMargin())
        }
        column.addView(pcapRow, block(top = dip(14)))
        column.addView(pcapStatus, block(top = dip(2)))

        column.addView(divider(), block(top = dip(14)))
        column.addView(
            TextView(activity).apply {
                text = "关于"
                setTextColor(Ui.TEXT)

                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
            },
            block(top = dip(12), bottom = dip(2)),
        )
        tvVersion = TextView(activity).apply {
            setTextColor(Ui.SUB)
            textSize = 13f
        }

        tvVersion.setOnClickListener {
            val now = android.os.SystemClock.elapsedRealtime()
            versionTapCount = if (now - lastVersionTapMs > VERSION_TAP_WINDOW_MS) 1 else versionTapCount + 1
            lastVersionTapMs = now
            if (versionTapCount >= VERSION_TAP_COUNT) {
                versionTapCount = 0
                fe6MenuUnlocked = true
                Toast.makeText(
                    activity,
                    "FE6专属选项已显示，请回主页重入设置页可见",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        updateButton = smallOutlineButton("检查更新") { }
        updateButton.setOnClickListener { UpdateUi.check(activity, updateButton) }
        column.addView(
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    tvVersion,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                addView(updateButton, sideMargin())
            },
            block(),
        )

        val c0DeviceStart = System.nanoTime()
        c0ExperienceNs = c0DeviceStart - c0ExperienceStart
        c0PreDeviceNs = c0DeviceStart - c0ContentStart
        val deviceCode = DeviceCode.of()
        c0DeviceNs = System.nanoTime() - c0DeviceStart
        column.addView(
            TextView(activity).apply {
                text = "设备码：$deviceCode（点按复制）"
                setTextColor(Ui.SUB)
                textSize = 13f
                setOnClickListener { copyDeviceCode(deviceCode) }
                setOnLongClickListener {
                    copyDeviceCode(deviceCode)
                    true
                }
            },
            block(top = dip(4)),
        )

        column.addView(
            TextView(activity).apply {
                text = "本软件基于开源项目 DiPlay（GPL-3.0）修改"
                setTextColor(Ui.SUB)
                textSize = 11f
            },
            block(top = dip(4)),
        )
        column.addView(
            TextView(activity).apply {
                text = "查看开源许可与声明 ▸"
                setTextColor(Ui.PRIMARY)
                textSize = 13f
                setOnClickListener { showLicenseNotice() }
            },
            block(top = dip(2)),
        )
        return ScrollView(activity).apply {
            addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun buildHeader(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            ImageView(activity).apply {
                setImageDrawable(IconPainter.back(activity, 22, Ui.TEXT))
                setPadding(0, dip(8), dip(12), dip(8))
                setOnClickListener { activity.goHome() }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        addView(
            TextView(activity).apply {
                text = "设置"
                setTextColor(Ui.TEXT)
                textSize = 20f
                setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
    }

    private fun copyDeviceCode(code: String) {
        try {
            val clipboard =
                activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("设备码", code))
                Toast.makeText(activity, "设备码已复制：$code", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(activity, "当前系统不支持复制：$code", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
            Toast.makeText(activity, "复制失败：$code", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showLicenseNotice() {
        val body = TextView(activity).apply {
            setTextColor(Ui.TEXT)
            textSize = 12f
            setPadding(dip(20), dip(12), dip(20), dip(8))
            text = buildString {
                appendLine("【许可】")
                appendLine("本软件是自由软件，基于 GNU GPL-3.0 授权分发，不提供任何担保。")
                appendLine("你可以在 GPL-3.0 条款下自由使用、学习、修改和再分发本软件；再分发（含修改版）须同样以 GPL-3.0 提供完整对应源码。")
                appendLine()
                appendLine("【上游致谢】")
                appendLine("本软件基于开源项目 DiPlay（© shihabal3amri）修改：")
                appendLine("https://github.com/shihabal3amri/DiPlay")
                appendLine("本分支（DiPlay Lite）为社区维护的非官方版本，修改内容包括：老车机兼容适配（API16+）、设置界面重构、系统诊断取证增强、低配设备性能优化。")
                appendLine("本分支源码：")
                appendLine("https://github.com/wangliunian5/diplay-lite")
                appendLine()
                appendLine("【商标声明】")
                appendLine("应用内可选择的各汽车品牌标志（BEIJING、BMW、BYD、Ford、Honda、Hyundai、Nissan、Stellantis、Toyota、Volkswagen）版权归各自权利人，仅供车主个性化识别使用；本应用与上述各汽车厂家无关联，未获其授权或背书。")
                appendLine("CarPlay 为 Apple Inc. 的商标；本应用与 Apple Inc. 无关联，未经 MFi 认证。")
                appendLine()
                appendLine("【数据说明】")
                appendLine("运行日志仅在你主动点击「上传」时发送至维护者的日志仓库，用于问题排查；应用不会在后台收集或上传任何数据。")
            }
        }
        val scroll = ScrollView(activity).apply { addView(body) }
        AppDialog.Builder(activity)
            .setTitle("开源许可与声明")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun applyBuffer(input: EditText) {
        if (isLoading) return
        val value = input.text.toString().trim().toIntOrNull() ?: return
        if (value in LiteConfig.MIN_MEDIA_BUFFER_MILLIS..LiteConfig.MAX_MEDIA_BUFFER_MILLIS) {
            persistFromForm()
            LiteLog.log("ui", "设置：音乐缓存 ${value}ms")
            Toast.makeText(activity, "已保存：音乐缓存 ${value}ms，重新连接后生效", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildValueRow(parent: LinearLayout, title: String, hint: String, onApply: (EditText) -> Unit): EditText {
        val input = EditText(activity).apply {
            background = Ui.fillInput(activity)
            setHintTextColor(Ui.SUB)
            setTextColor(Ui.TEXT)
            textSize = 13f
            setSingleLine()
            gravity = Gravity.CENTER
            this.hint = hint
            setPadding(dip(10), dip(7), dip(10), dip(7))
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(activity).apply {
                    text = title
                    setTextColor(Ui.TEXT)

                    textSize = 13f
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                input,
                LinearLayout.LayoutParams(dip(110), LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dip(10) },
            )
            addView(
                Button(activity).apply {
                    text = "应用"

                    textSize = 12f
                    minHeight = dip(34)
                    setAllCaps(false)
                    background = Ui.pillSolid(activity, Ui.PRIMARY)
                    setTextColor(Ui.PRIMARY_ON)
                    setPadding(dip(14), dip(5), dip(14), dip(5))
                    setOnClickListener { onApply(input) }
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        }
        parent.addView(row, block(top = dip(4), bottom = dip(4)))
        return input
    }

    private fun radio(text: String): RadioButton = RadioButton(activity).apply {
        this.text = text
        setTextColor(Ui.TEXT)

        textSize = 13f
        setButtonDrawable(Ui.radio(activity, false))
        setPadding(dip(8), dip(4), dip(8), dip(4))

        gravity = Gravity.CENTER_VERTICAL
    }

    private fun audioStreamRow(label: String, isMedia: Boolean): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            TextView(activity).apply {
                text = label
                setTextColor(Ui.TEXT)

                textSize = 13f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val value = TextView(activity).apply {
            setTextColor(Ui.SUB)
            textSize = 12f
        }
        if (isMedia) mediaStreamValueText = value else navStreamValueText = value
        addView(
            value,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dip(8) },
        )
        addView(
            Button(activity).apply {
                text = "进入"

                textSize = 12f
                minHeight = dip(34)
                setAllCaps(false)
                background = Ui.pillOutline(activity, Ui.OUTLINE)
                setTextColor(Ui.OUTLINE)
                setPadding(dip(12), dip(4), dip(12), dip(4))
                setOnClickListener { showAudioStreamDialog(label, isMedia) }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
    }

    private fun showAudioStreamDialog(label: String, isMedia: Boolean) {
        val current = if (isMedia) mediaAudioStreamValue else navAudioStreamValue
        val names = (0..20).map { if (it == 0) "0 · 自动路由" else it.toString() }.toTypedArray()
        val dialog = AppDialog.Builder(activity)
            .setTitle(label)
            .setSingleChoiceItems(names, current) { _, which ->

                AudioChannelPreview.play(activity, which, isMedia)
            }
            .setPositiveButton("保存") { d, _ ->
                val selected = d.getCheckedItemPosition()
                if (isMedia) mediaAudioStreamValue = selected else navAudioStreamValue = selected
                updateStreamValueTexts()
                persistFromForm()
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnDismissListener {
            AudioChannelPreview.close()
            AudioChannelPreview.currentActivity = null
        }
        dialog.show()
    }

    private fun updateStreamValueTexts() {
        mediaStreamValueText.text = "· $mediaAudioStreamValue"
        navStreamValueText.text = "· $navAudioStreamValue"
    }

    private fun micGainRow(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setOnClickListener { showMicGainDialog() }
        addView(
            TextView(activity).apply {
                text = "麦克风收音增益"
                setTextColor(Ui.TEXT)
                textSize = 13f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        micGainValueText = TextView(activity).apply {
            setTextColor(Ui.SUB)
            textSize = 12f
            text = micGainLabel(micGainValue)
        }
        addView(
            micGainValueText,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dip(8) },
        )
        addView(
            Button(activity).apply {
                text = "进入"
                textSize = 12f
                minHeight = dip(34)
                setAllCaps(false)
                background = Ui.pillOutline(activity, Ui.OUTLINE)
                setTextColor(Ui.OUTLINE)
                setPadding(dip(12), dip(4), dip(12), dip(4))
                setOnClickListener { showMicGainDialog() }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
    }

    private fun micGainLabel(db: Int): String = "· $db dB"

    private fun showMicGainDialog() {
        var draft = micGainValue
        val valueText = TextView(activity).apply {
            text = micGainLabelText(draft)
            setTextColor(Ui.TEXT)
            textSize = 16f
        }
        val slider = SeekBar(activity).apply {
            max = LiteConfig.MAX_MIC_GAIN_DB - LiteConfig.MIN_MIC_GAIN_DB
            progress = draft - LiteConfig.MIN_MIC_GAIN_DB
            thumbOffset = dip(8)
            progressDrawable = micGainTrack()
            thumb = micGainThumb()
            setPadding(dip(8), dip(8), dip(8), dip(8))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    draft = LiteConfig.MIN_MIC_GAIN_DB + progress
                    valueText.text = micGainLabelText(draft)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}

                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        val hint = TextView(activity).apply {
            text = "0 = 关闭（默认，行为与未开启完全一致）。逐样点 10^(dB/20) 放大并做峰值软限幅防削波。" +
                "采集回调内一次完成，不增加延迟。保存即时生效，无需重连。"
            setTextColor(Ui.SUB)
            textSize = 12f
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(valueText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(
                slider,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dip(6) },
            )
            addView(
                hint,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dip(6) },
            )
        }
        AppDialog.Builder(activity)
            .setTitle("麦克风收音增益（0~${LiteConfig.MAX_MIC_GAIN_DB} dB）")
            .setView(content)
            .setPositiveButton("保存") { _, _ ->
                micGainValue = draft
                micGainValueText.text = micGainLabel(micGainValue)
                persistFromForm()
            }
            .setNegativeButton("取消", null)
            .create()
            .show()
    }

    private fun micGainLabelText(db: Int): String = if (db <= 0) "0 dB（关闭）" else "$db dB"

    private fun micGainTrack(): Drawable {
        val background = GradientDrawable().apply {
            setColor(Ui.BORDER)
            cornerRadius = dip(2).toFloat()
            setSize(dip(200), dip(4))
        }
        val progress = GradientDrawable().apply {
            setColor(Ui.ACCENT)
            cornerRadius = dip(2).toFloat()
            setSize(dip(200), dip(4))
        }
        val layer = LayerDrawable(
            arrayOf<Drawable>(background, ClipDrawable(progress, Gravity.LEFT, ClipDrawable.HORIZONTAL)),
        )
        layer.setId(1, android.R.id.progress)
        return layer
    }

    private fun micGainThumb(): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Ui.ACCENT)
        setSize(dip(16), dip(16))
    }

    private fun checkbox(text: String): CheckBox = CheckBox(activity).apply {
        this.text = text
        setTextColor(Ui.TEXT)

        textSize = 13f
        setButtonDrawable(Ui.checkbox(activity, false))
        setPadding(dip(8), dip(4), dip(8), dip(4))
        setOnCheckedChangeListener { buttonView, _ ->
            buttonView.setButtonDrawable(Ui.checkbox(activity, buttonView.isChecked))
            if (!isLoading) persistFromForm()
        }
    }

    private fun entryRow(title: String, onClick: () -> Unit): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            TextView(activity).apply {
                text = title
                setTextColor(Ui.TEXT)

                textSize = 13f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(
            Button(activity).apply {
                text = "进入"

                textSize = 12f
                minHeight = dip(34)
                setAllCaps(false)
                background = Ui.pillOutline(activity, Ui.OUTLINE)
                setTextColor(Ui.OUTLINE)
                setPadding(dip(18), dip(5), dip(18), dip(5))
                setOnClickListener { onClick() }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
    }

    private fun smallOutlineButton(text: String, onClick: () -> Unit): Button = Button(activity).apply {
        setText(text)

        textSize = 12f
        minHeight = dip(34)
        setAllCaps(false)
        background = Ui.pillOutline(activity, Ui.OUTLINE)
        setTextColor(Ui.OUTLINE)
        setPadding(dip(16), dip(5), dip(16), dip(5))
        setOnClickListener { onClick() }
    }

    private fun sideMargin(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dip(8) }

    private fun sectionLabel(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(Ui.TEXT)

        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun subSectionLabel(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(Ui.SUB)
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun divider(): View = View(activity).apply { setBackgroundColor(Ui.LINE) }

    private fun block(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = top
            bottomMargin = bottom
        }

    private fun rowStretch(left: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = left
        }

    private fun refreshRadioDrawables(group: ViewGroup) {
        for (i in 0 until group.childCount) {
            when (val child = group.getChildAt(i)) {
                is RadioButton -> child.setButtonDrawable(Ui.radio(activity, child.isChecked))
                is ViewGroup -> refreshRadioDrawables(child)
            }
        }
    }

    private fun refreshAllDrawables() {
        refreshRadioDrawables(rgOrientation)
        refreshRadioDrawables(rgAutoChannel)
        refreshRadioDrawables(rgBtSelect)

        (rbAvFull.parent as? ViewGroup)?.let { refreshRadioDrawables(it) }

        refreshRadioDrawables(rgResolution)

        refreshRadioDrawables(rgFps)
    }

    private fun loadIntoForm() {
        isLoading = true
        val config = LiteConfig.load(activity)
        inputScale.setText(config.videoScalePercent.toString())
        inputDuck.setText(config.navDuckPercent.toString())
        inputBuffer.setText(config.mediaBufferMillis.toString())
        when (config.activeChannel) {
            "relay" -> rbAutoRelay.isChecked = true
            "p2p" -> rbAutoP2p.isChecked = true
            "usb" -> rbAutoUsb.isChecked = true
            else -> rbAutoCar.isChecked = true
        }
        when (config.orientationMode) {

            "portrait" -> rbOrientPortrait.isChecked = true
            else -> rbOrientLand.isChecked = true
        }
        rbAvFull.isChecked = config.avPathMode != "bt_audio"
        rbAvBt.isChecked = config.avPathMode == "bt_audio"

        rbAvBt.setOnLongClickListener {
            val next = if (LiteConfig.load(activity).btAudioInfoVariant == "keep_formats") "no_audio" else "keep_formats"
            LiteConfig.setBtAudioInfoVariant(activity, next)
            Toast.makeText(activity, "bt_audio /info 变体：$next（重开会话生效）", Toast.LENGTH_LONG).show()
            true
        }

        when (config.resolutionMode) {
            "stretch" -> rbResStretch.isChecked = true
            "manual" -> rbResManual.isChecked = true
            else -> rbResFit.isChecked = true
        }
        inputResW.setText(config.manualWidth.toString())
        inputResH.setText(config.manualHeight.toString())
        mediaAudioStreamValue = config.mediaAudioStream
        navAudioStreamValue = config.navAudioStream
        updateStreamValueTexts()
        cbBoot.isChecked = config.bootAutostart
        cbBootBluetooth.isChecked = config.bootAutoBluetooth
        cbBootHotspot.isChecked = config.bootAutoHotspot
        cbBootWifi.isChecked = config.bootAutoWifi
        cbAutoConnect.isChecked = config.autoConnect
        cbSoftDecode.isChecked = config.softwareVideoDecoder
        cbFe6Voice?.isChecked = config.rootMicFallback

        when (config.videoFps) {
            25 -> rbFps25.isChecked = true
            40 -> rbFps40.isChecked = true
            60 -> rbFps60.isChecked = true
            else -> rbFps30.isChecked = true
        }
        cbSpeaker.isChecked = config.speakerForCalls
        cbVoiceMedia.isChecked = config.voiceRoutedToMedia
        cbPrebuffer.isChecked = config.audioPrebuffer

        cbNoCoalesce.isChecked = config.videoNoCoalesce

        cbVideoRehang.isChecked = config.videoRehangPlaceholder

        cbWiredKernelNcm.isChecked = config.wiredKernelNcmExperiment
        cbWiredUserspaceNcm.isChecked = config.wiredUserspaceNcmExperiment

        cbLocationReport.isChecked = config.locationReportingEnabled
        cbAecOff.isChecked = !config.aecEnabled
        selectStatusBarEdge(config.statusBarEdge)

        micGainValue = config.micGainDb
        micGainValueText.text = micGainLabel(micGainValue)

        rbBtCar.isChecked = !config.usbBtDongle
        rbBtUsb.isChecked = config.usbBtDongle
        isLoading = false

        updateApplyResButton()
    }

    private fun restartAppForOrientation() {
        activity.recreate()
    }

    private fun persistFromForm() {
        val current = LiteConfig.load(activity)
        val scale = inputScale.text.toString().trim().toIntOrNull()
            ?.coerceIn(LiteConfig.MIN_SCALE_PERCENT, LiteConfig.MAX_SCALE_PERCENT)
            ?: current.videoScalePercent
        val duck = inputDuck.text.toString().trim().toIntOrNull()
            ?.coerceIn(LiteConfig.MIN_DUCK_PERCENT, LiteConfig.MAX_DUCK_PERCENT)
            ?: current.navDuckPercent
        val buffer = inputBuffer.text.toString().trim().toIntOrNull()
            ?.coerceIn(LiteConfig.MIN_MEDIA_BUFFER_MILLIS, LiteConfig.MAX_MEDIA_BUFFER_MILLIS)
            ?: current.mediaBufferMillis

        val finalScale = if (cbSoftDecode.isChecked && scale > 80) 80 else scale

        val manualW = inputResW.text.toString().trim().toIntOrNull()
            ?.coerceIn(LiteConfig.MIN_MANUAL_RESOLUTION, LiteConfig.MAX_MANUAL_RESOLUTION)
            ?: current.manualWidth
        val manualH = inputResH.text.toString().trim().toIntOrNull()
            ?.coerceIn(LiteConfig.MIN_MANUAL_RESOLUTION, LiteConfig.MAX_MANUAL_RESOLUTION)
            ?: current.manualHeight

        if (cbBootHotspot.isChecked && cbBootWifi.isChecked) {
            if (bootConflictDialogVisible) return
            bootConflictDialogVisible = true
            val cancelSelection = {
                setBootNetworkChecks(current.bootAutoHotspot, current.bootAutoWifi && !current.bootAutoHotspot)
                LiteLog.log("ui", "互斥强制：取消返回")
            }
            bootConflictDialog = AppDialog.Builder(activity)
                .setTitle("自启选项互斥")
                .setMessage("「开机自启热点」与「开机自启WIFI」会互相干扰，请只保留一项。")
                .setPositiveButton("保留热点自启") { _, _ ->
                    setBootNetworkChecks(true, false)
                    LiteLog.log("ui", "互斥强制：保留热点自启")
                    persistFromForm()
                }
                .setNegativeButton("保留WiFi自启") { _, _ ->
                    setBootNetworkChecks(false, true)
                    LiteLog.log("ui", "互斥强制：保留WiFi自启")
                    persistFromForm()
                }
                .setNeutralButton("取消返回") { _, _ -> cancelSelection() }
                .setOnCancelListener { cancelSelection() }
                .setOnDismissListener {
                    bootConflictDialogVisible = false
                    bootConflictDialog = null
                }
                .show()
            return
        }
        LiteConfig.save(
            activity,
            current.copy(
                videoScalePercent = finalScale,
                navDuckPercent = duck,
                mediaBufferMillis = buffer,
                resolutionMode = currentResolutionMode(),
                manualWidth = manualW,
                manualHeight = manualH,

                activeChannel = when {
                    rbAutoRelay.isChecked -> "relay"
                    rbAutoP2p.isChecked -> "p2p"
                    rbAutoUsb.isChecked -> "usb"
                    else -> "car"
                },

                videoFps = when {
                    rbFps25.isChecked -> 25
                    rbFps40.isChecked -> 40
                    rbFps60.isChecked -> 60
                    else -> 30
                },
                speakerForCalls = cbSpeaker.isChecked,
                voiceRoutedToMedia = cbVoiceMedia.isChecked,
                audioPrebuffer = cbPrebuffer.isChecked,

                videoNoCoalesce = cbNoCoalesce.isChecked,

                videoRehangPlaceholder = cbVideoRehang.isChecked,

                wiredKernelNcmExperiment = cbWiredKernelNcm.isChecked,

                wiredUserspaceNcmExperiment = cbWiredUserspaceNcm.isChecked,

                micGainDb = micGainValue,
                usbBtDongle = rbBtUsb.isChecked,
                softwareVideoDecoder = cbSoftDecode.isChecked,

                locationReportingEnabled = cbLocationReport.isChecked,

                rootMicFallback = cbFe6Voice?.isChecked ?: false,
                orientationMode = currentOrientationMode(),
                avPathMode = if (rbAvBt.isChecked) "bt_audio" else "full",
                mediaAudioStream = mediaAudioStreamValue,
                navAudioStream = navAudioStreamValue,
                bootAutostart = cbBoot.isChecked,
                bootAutoBluetooth = cbBootBluetooth.isChecked,
                bootAutoHotspot = cbBootHotspot.isChecked,
                bootAutoWifi = cbBootWifi.isChecked,
                autoConnect = cbAutoConnect.isChecked,
            ),
        )

        inputScale.setText(finalScale.toString())

        if (cbWiredKernelNcm.isChecked != current.wiredKernelNcmExperiment) {
            Toast.makeText(
                activity,
                "内核 NCM 实验已${if (cbWiredKernelNcm.isChecked) "开启" else "关闭"}，断开重连后生效",
                Toast.LENGTH_SHORT,
            ).show()
        }
        if (cbWiredUserspaceNcm.isChecked != current.wiredUserspaceNcmExperiment) {
            Toast.makeText(
                activity,
                "用户态 NCM（lwIP）已${if (cbWiredUserspaceNcm.isChecked) "开启" else "关闭"}，断开重连后生效",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    internal fun cancelBootConflict(): Boolean {
        val dialog = bootConflictDialog ?: return false
        dialog.cancel()
        return true
    }

    private fun setBootNetworkChecks(hotspot: Boolean, wifi: Boolean) {
        val wasLoading = isLoading
        isLoading = true
        try {
            cbBootHotspot.isChecked = hotspot
            cbBootWifi.isChecked = wifi
        } finally {
            isLoading = wasLoading
        }
    }

    private fun currentOrientationMode(): String = when {
        rbOrientPortrait.isChecked -> "portrait"
        else -> "land"
    }

    private fun currentResolutionMode(): String = when {
        rbResStretch.isChecked -> "stretch"
        rbResManual.isChecked -> "manual"
        else -> "fit"
    }

    private fun resolutionPendingChanged(): Boolean {
        val saved = LiteConfig.load(activity)
        if (currentResolutionMode() != saved.resolutionMode) return true
        val w = inputResW.text.toString().trim().toIntOrNull() ?: saved.manualWidth
        val h = inputResH.text.toString().trim().toIntOrNull() ?: saved.manualHeight
        return w != saved.manualWidth || h != saved.manualHeight
    }

    private fun startRootSelfTest() {
        if (rootSelfTestRunning) {
            toast("自检进行中，请稍候")
            return
        }
        rootSelfTestRunning = true
        tvRootAuthStatus?.text = "自检中…若弹出 root 授权框请点「允许」" +
            "（没有任何弹框 = 已授权过，或系统根本没有 su）"
        Thread({
            val report = try {
                Fe6RootMicSource(activity) { LiteLog.log("media", it) }.selfTest()
            } catch (error: Throwable) {
                "自检异常：${error.javaClass.simpleName}: ${error.message}"
            }
            LiteLog.log("media", "FE6 root 自检结果：\n$report")
            activity.runOnUiThread {
                rootSelfTestRunning = false
                tvRootAuthStatus?.text = report
            }
        }, "fe6-root-selftest").apply { isDaemon = true }.start()
    }

    private fun startVoiceProbe(full: Boolean) {
        if (Fe6VoiceProbe.running) {
            toast("体检进行中，请稍候")
            return
        }
        val allowWrite = ::cbVoiceProbeWrite.isInitialized && cbVoiceProbeWrite.isChecked
        val update: (String) -> Unit = {
            activity.runOnUiThread { renderVoiceProbe() }
        }
        renderVoiceProbe()
        Thread({
            if (full) {
                Fe6VoiceProbe.runFullScan(activity, allowWrite, update)
            } else {
                Fe6VoiceProbe.runTopologyOnly(activity, update)
            }
        }, "micprobe-ui").apply { isDaemon = true }.start()
    }

    private fun renderVoiceProbe() {
        if (!::tvVoiceProbeStatus.isInitialized) return
        tvVoiceProbeStatus.text = buildString {
            if (Fe6VoiceProbe.running) {
                append("进行中：").append(Fe6VoiceProbe.progress.ifBlank { "准备中…" })
            } else {
                append("结论：").append(Fe6VoiceProbe.lastConclusion)
            }
            append("\nroot：").append(Fe6VoiceProbe.lastSuState)
            val body = Fe6VoiceProbe.summary
            if (body.isNotBlank() && body != "尚未体检") append('\n').append(body)
        }
    }

    private fun updateApplyResButton() {
        if (isLoading) return
        applyResModeButton.visibility =
            if (resolutionPendingChanged()) View.VISIBLE else View.GONE
    }

    private fun simpleTextWatcher(onChange: () -> Unit): android.text.TextWatcher =
        object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = onChange()
        }

    private fun applyScale(input: EditText) {
        val raw = input.text.toString().trim().toIntOrNull()
        if (raw == null) {
            toast("请先输入数字")
            return
        }
        val clamped = raw.coerceIn(LiteConfig.MIN_SCALE_PERCENT, LiteConfig.MAX_SCALE_PERCENT)
        val current = LiteConfig.load(activity).videoScalePercent
        input.setText(clamped.toString())
        if (clamped == current) {
            toast("分辨率未变化：$clamped%")
            return
        }
        val message = buildString {
            append("原分辨率 $current%，确认修改为 $clamped% 吗？\n\n")
            if (clamped > 100) {
                append("注意：高于 100% 会放大视频画面（超采样），弱硬件可能卡顿发热。\n\n")
            }
            append("点击「应用」后保存，下次连接生效。")
        }
        AppDialog.Builder(activity)
            .setTitle(if (clamped > 100) "放大超采样确认" else "确认修改分辨率")
            .setMessage(message)
            .setNegativeButton("取消") { _, _ -> input.setText(current.toString()) }
            .setPositiveButton("应用") { _, _ ->
                persistFromForm()

                toast("分辨率已保存：$clamped%，下次连接生效")
            }
            .show()
    }

    private fun applyDuck(input: EditText) {
        val raw = input.text.toString().trim().toIntOrNull()
        if (raw == null) {
            toast("请先输入数字")
            return
        }
        val clamped = raw.coerceIn(LiteConfig.MIN_DUCK_PERCENT, LiteConfig.MAX_DUCK_PERCENT)
        input.setText(clamped.toString())
        persistFromForm()
        toast(if (clamped == raw) "音量降低已应用：$clamped%" else "已钳到 $clamped%")
    }

    private fun showLogPreview() {
        val sb = StringBuilder()
        LiteLog.currentFile()?.let { sb.append("日志文件: ").append(it.absolutePath).append("\n\n") }
        for (line in LiteLog.snapshot()) sb.append(line).append('\n')
        val body = TextView(activity).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(Ui.TEXT)
            text = sb.toString()
            setPadding(dip(12), dip(8), dip(12), dip(8))
        }
        val scroll = ScrollView(activity).apply { addView(body) }
        AppDialog.Builder(activity)
            .setTitle("运行日志")
            .setView(scroll)
            .setNeutralButton("清空") { _, _ -> LiteLog.clear() }
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun exportLog() {
        if (LiteLog.directory() == null) {
            toast("导出失败：日志未挂载")
            return
        }
        val exported = LiteLog.exportSnapshot()
        if (exported == null) {
            toast("导出失败：日志为空")
            return
        }
        LiteLog.log("ui", "日志已导出：${exported.name}")
        toast("已导出：${exported.name}")
    }

    private var giteeUploadButton: Button? = null
    @Volatile private var giteeUploading = false

    private fun uploadLogToGitee() {
        if (giteeUploading) return
        giteeUploading = true
        giteeUploadButton?.isEnabled = false
        Thread({

            val prepared = RuntimeLogUploader.prepare(activity)
            if (prepared == null) {

                LiteLog.flushNow()
                activity.runOnUiThread {
                    giteeUploading = false
                    giteeUploadButton?.isEnabled = true
                    toast("上传失败：日志为空")
                }
                return@Thread
            }
            val result = RuntimeLogUploader.upload(prepared)
            activity.runOnUiThread {
                giteeUploading = false
                giteeUploadButton?.isEnabled = true
                if (result.ok) {

                    val batch = if (prepared.sessions > 1) "（含 ${prepared.sessions} 份会话）" else ""
                    val warn = when (prepared.verdict) {
                        "crash", "abnormal" ->
                            "；上次${LiteLog.verdictLabel(prepared.verdict)}，已一并上传"
                        else -> ""
                    }
                    toast("上传成功：${result.remoteName ?: prepared.fileName}$batch$warn")
                } else {

                    toast(
                        "仓库无法连接，可能版本过旧或凭证过期；" +
                            "日志已导出到 ${prepared.file.absolutePath}，请自行提取分析",
                    )
                }
            }
        }, "diplay-gitee-upload").start()
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun selectStatusBarEdge(value: String) {
        val wasLoading = isLoading
        isLoading = true
        when (value) {
            "right" -> rbEdgeRight.isChecked = true
            "bottom" -> rbEdgeBottom.isChecked = true
            else -> rbEdgeLeft.isChecked = true
        }
        refreshRadioDrawables(rgStatusBarEdge)
        isLoading = wasLoading
    }

    private fun statusBarEdgeLabel(value: String): String = when (value) {
        "right" -> "靠右（右舵）"
        "bottom" -> "底部"
        else -> "靠左"
    }

    companion object {

        @Volatile
        internal var fe6MenuUnlocked: Boolean = false

        private const val VERSION_TAP_COUNT = 5
        private const val VERSION_TAP_WINDOW_MS = 2000L
    }
}
