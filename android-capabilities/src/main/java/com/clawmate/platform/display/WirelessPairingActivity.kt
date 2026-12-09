package com.clawmate.platform.display

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.clawmate.platform.R
import com.clawmate.platform.gui.GuiControlService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class WirelessPairingActivity : Activity() {
    companion object {
        const val EXTRA_AUTO_SETUP = "wireless_auto_setup"
        const val EXTRA_TICKET = "wireless_chat_ticket"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var content: LinearLayout
    private lateinit var stateText: TextView
    private lateinit var feedback: TextView
    private lateinit var autoButton: Button
    private lateinit var pairAgainButton: Button
    private lateinit var forgetButton: Button
    private lateinit var guideSection: View
    private lateinit var pairingHelp: TextView
    private var autoDialog: AlertDialog? = null
    private var dialogPairAgain = false
    private var showSetupOnResume = false
    private var busy = false
    private var resumed = false
    private var waitingForCode = false
    private var reconnectOnReturn = false
    private var operation: Job? = null
    private var visibleState: WirelessDisplayPairing.State? = null
    private var statusWatch: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.ClawMateSetup)
        super.onCreate(savedInstanceState)
        title = "无线连接助手"
        actionBar?.hide()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.clawmate_wireless_page))
        }
        root.addView(header(), LinearLayout.LayoutParams(-1, -2))
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, dp(28))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            val width = (resources.configuration.screenWidthDp * 0.92f).roundToInt().coerceIn(1, 720)
            addView(content, FrameLayout.LayoutParams(dp(width), -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        applySystemBars(root)

        val overview = group("连接状态")
        val summary = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        overview.addView(summary)
        stateText = label(summary, "", 17, R.color.clawmate_dialog_text, heading = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        label(summary, "连接本机后台屏后，ClawMate 可在后台运行采集任务。", 13,
            R.color.clawmate_dialog_secondary, marginTop = 5)
        feedback = label(summary, "", 13, R.color.clawmate_dialog_secondary, marginTop = 8).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        autoButton = actionRow(overview, "自动连接") { confirmAutoSetup() }
        pairAgainButton = actionRow(overview, "重新自动配对") { confirmAutoSetup(pairAgain = true) }
        forgetButton = actionRow(overview, "忘记配对", R.color.clawmate_wireless_red) { confirmForget() }

        val guide = group("连接设置教程")
        guideSection = guide.parent as View
        step(guide, "1. 开启开发者选项",
            "在系统设置中打开「关于手机」或「关于本机」。如果看不到「版本号」，可先打开「软件信息」或「版本信息」。连续轻点版本号，通常需要 7 次，直到系统提示已开启开发者选项。如有提示，请输入锁屏密码。")
        actionRow(guide, "打开关于手机") { openAboutPhone() }
        divider(guide)
        step(guide, "2. 打开无线调试",
            "先连接 Wi-Fi，再回到系统设置搜索「开发者选项」，也可以在「系统」或「更多设置」中查找。进入后开启「无线调试」。")
        actionRow(guide, "打开开发者选项") { openDeveloperOptions() }
        divider(guide)
        pairingHelp = step(guide, "3. 在系统中完成配对",
            "在本页点「自动连接」，再进系统「无线调试」，点「使用配对码配对设备」。配对窗口关闭后返回本页查看连接状态。")

        showSetupOnResume = savedInstanceState?.getBoolean("autoDialogOpen")
            ?: intent.getBooleanExtra(EXTRA_AUTO_SETUP, false)
        dialogPairAgain = savedInstanceState?.getBoolean("dialogPairAgain") == true
        reconnectOnReturn = savedInstanceState?.getBoolean("reconnectOnReturn") == true
        if (savedInstanceState?.getBoolean("waitingForCode") == true) {
            showFeedback("配对已中断。请返回助手，重新点「自动连接」。")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("autoDialogOpen", autoDialog?.isShowing == true)
        outState.putBoolean("dialogPairAgain", dialogPairAgain)
        outState.putBoolean("reconnectOnReturn", reconnectOnReturn)
        outState.putBoolean("waitingForCode", waitingForCode)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (waitingForCode) {
            operation?.cancel()
            showFeedback("尚未完成配对。请重新点「自动连接」，并等待系统配对窗口关闭。")
        }
        if (reconnectOnReturn) {
            reconnectOnReturn = false
            if (WirelessDisplayPairing.wirelessDebuggingEnabled(this) != false) connectSavedPairing()
            else showFeedback("请开启无线调试，再返回这里重连。")
        }
        refresh()
        if (returnToTaskIfReady()) return
        if (showSetupOnResume) {
            showSetupOnResume = false
            confirmAutoSetup(dialogPairAgain)
        }
        statusWatch = scope.launch {
            while (isActive) {
                delay(2000)
                val state = withContext(Dispatchers.IO) { WirelessDisplayPairing.status(applicationContext) }
                if (state != visibleState) refresh(state)
                if (returnToTaskIfReady()) break
            }
        }
    }

    override fun onPause() {
        resumed = false
        statusWatch?.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        autoDialog?.dismiss()
        scope.cancel()
        super.onDestroy()
    }

    private fun confirmAutoSetup(pairAgain: Boolean = false) {
        if (busy || autoDialog?.isShowing == true) return
        val state = WirelessDisplayPairing.status(applicationContext)
        refresh(state)
        if (!state.supported) return
        val needsPairing = pairAgain || !state.paired
        if (state.helperAvailable && !needsPairing) {
            returnToTaskIfReady()
            return
        }
        val debuggingOff = WirelessDisplayPairing.wirelessDebuggingEnabled(this) == false
        val developerOptionsOff = debuggingOff &&
            Settings.Global.getInt(contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, -1) == 0
        val needsPairingPermission = needsPairing && GuiControlService.connected == null
        when {
            developerOptionsOff -> confirmSetup(pairAgain, "先开启开发者选项",
                "在「关于手机」或「关于本机」找到「版本号」，连续轻点直到系统提示已开启开发者选项。部分手机需先打开「软件信息」或「版本信息」。完成后返回这里继续。", "打开关于手机") {
                openAboutPhone()
            }
            needsPairingPermission -> confirmSetup(pairAgain, "允许读取本机配对信息",
                "首次配对或重新配对时，请开启「ClawMate 界面控制」，让助手读取你打开的系统配对窗口。配对完成后可关闭此权限，采集和重连仍可使用。",
                "打开无障碍设置") {
                if (openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))) {
                    showFeedback("开启「ClawMate 界面控制」后返回，再点「自动连接」或「重新自动配对」。")
                }
            }
            needsPairing -> confirmSetup(pairAgain, "自动配对",
                "在系统中开启无线调试，点「使用配对码配对设备」。等配对窗口关闭后返回助手。",
                "打开设置并等待配对") { startAutomaticPairing() }
            debuggingOff -> confirmSetup(pairAgain, "开启无线调试",
                "已保存本机配对。开启无线调试后返回，助手会自动重连。", "打开开发者选项") {
                reconnectOnReturn = openDeveloperOptions()
            }
            else -> connectSavedPairing()
        }
    }

    private fun confirmSetup(pairAgain: Boolean, heading: String, message: String, actionLabel: String,
        action: () -> Unit) {
        val dialog = AlertDialog.Builder(this, R.style.ClawMateDialog)
            .setTitle(heading)
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton(actionLabel) { _, _ -> action() }
            .create()
        autoDialog = dialog
        dialogPairAgain = pairAgain
        dialog.setOnDismissListener { autoDialog = null }
        dialog.show()
    }

    private fun startAutomaticPairing() {
        val settings = SystemWirelessPairing.developerSettings(this) ?: run {
            showFeedback("请在系统设置确认已开启「开发者选项」，再返回这里重新配对。")
            return
        }
        val settingsPackage = settings.component?.packageName ?: return
        if (!openSettings(settings)) return
        waitingForCode = true
        perform("正在等待系统配对窗口…", "本机配对已保存。") {
            val credentials = SystemWirelessPairing.awaitCredentials(settingsPackage)
            waitingForCode = false
            WirelessDisplayPairing.autoSetup(applicationContext, credentials.code, ::showFeedback, credentials.port)
            returnToTaskIfReady()
        }
    }

    private fun connectSavedPairing() = perform("正在查找本机无线调试服务…", "无线调试已连接。") {
        WirelessDisplayPairing.autoSetup(applicationContext, null, ::showFeedback)
        returnToTaskIfReady()
    }

    private fun confirmForget() {
        AlertDialog.Builder(this, R.style.ClawMateDialog)
            .setTitle("忘记本机无线配对？")
            .setMessage("忘记后需要重新配对。系统无线调试页面中的设备授权可在系统设置中移除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("忘记") { _, _ ->
                perform("正在移除配对…", "已忘记本机配对。") {
                    WirelessDisplayPairing.forget(applicationContext)
                }
            }.show()
    }

    private fun returnToTaskIfReady(): Boolean {
        if (!resumed || !intent.getBooleanExtra(EXTRA_AUTO_SETUP, false) || callingActivity == null ||
            !BackgroundDisplay.available) return false
        setResult(RESULT_OK, Intent().putExtra(EXTRA_TICKET, intent.getStringExtra(EXTRA_TICKET)))
        finish()
        return true
    }

    private fun refresh(state: WirelessDisplayPairing.State = WirelessDisplayPairing.status(applicationContext)) {
        if (visibleState?.connected == true && !state.connected && !busy) {
            showFeedback("无线连接已断开，可以自动重连。")
        }
        visibleState = state
        stateText.text = when {
            !state.supported -> "无线连接需要 Android 14 或更高版本"
            state.connected -> "无线调试已连接"
            state.helperAvailable -> "后台屏已通过其他方式连接"
            WirelessDisplayPairing.wirelessDebuggingEnabled(this) == false -> "无线调试未开启"
            state.paired -> "已配对，等待连接"
            else -> "等待首次配对"
        }
        stateText.setTextColor(getColor(if (state.helperAvailable) R.color.clawmate_wireless_green
            else R.color.clawmate_dialog_text))
        autoButton.text = if (state.paired) "自动重连" else "自动连接"
        autoButton.visibility = if (state.supported && !(state.helperAvailable && state.paired)) View.VISIBLE else View.GONE
        pairAgainButton.visibility = if (state.supported && state.paired) View.VISIBLE else View.GONE
        forgetButton.visibility = if (state.supported && state.paired) View.VISIBLE else View.GONE
        autoButton.isEnabled = !busy
        pairAgainButton.isEnabled = !busy
        forgetButton.isEnabled = !busy
        guideSection.visibility = if (state.supported) View.VISIBLE else View.GONE
        pairingHelp.text = if (state.paired) {
            "已配对后，开启无线调试并点「自动重连」即可。重新配对时，在系统中选择「使用配对码配对设备」，配对窗口关闭后返回。"
        } else {
            "在本页点「自动连接」，按提示授权读取配对窗口。在系统「无线调试」点「使用配对码配对设备」，配对窗口关闭后返回。"
        }
    }

    private fun perform(progress: String, success: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        refresh()
        showFeedback(progress)
        operation = scope.launch {
            try {
                action()
                showFeedback(success)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showFeedback(e.localizedMessage ?: "操作失败，请检查无线调试后重试。")
            } finally {
                waitingForCode = false
                busy = false
                if (!isDestroyed && !isFinishing) refresh()
            }
        }
    }

    private fun showFeedback(message: String) {
        feedback.text = message
        feedback.visibility = View.VISIBLE
    }

    private fun openAboutPhone() {
        if (!openSettings(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))) {
            openSettings(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun openDeveloperOptions(): Boolean {
        val settings = SystemWirelessPairing.developerSettings(this)
        if (settings != null && openSettings(settings)) return true
        showFeedback("请在系统设置搜索「开发者选项」，确认无线调试入口后再返回。")
        return openSettings(Intent(Settings.ACTION_SETTINGS))
    }

    private fun openSettings(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        showFeedback("无法直接打开。请从系统设置查找相应选项。")
        false
    } catch (_: SecurityException) {
        showFeedback("系统限制了此操作，请检查设备或工作资料的管理设置。")
        false
    }

    private fun header() = FrameLayout(this).apply {
        val heading = TextView(this@WirelessPairingActivity).apply {
            text = "无线连接助手"
            gravity = Gravity.CENTER
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(getColor(R.color.clawmate_dialog_text))
            minimumHeight = dp(56)
            setPadding(dp(76), dp(12), dp(76), dp(12))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            isAccessibilityHeading = true
        }
        addView(heading, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        val back = Button(this@WirelessPairingActivity).apply {
            text = "‹"
            contentDescription = "返回"
            textSize = 28f
            setTextColor(getColor(R.color.clawmate_dialog_text))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            stateListAnimator = null
            background = ripple(roundedSurface(14))
            setOnClickListener { finish() }
        }
        addView(back, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL)
            .apply { marginStart = dp(18) })
    }

    @Suppress("DEPRECATION")
    private fun applySystemBars(root: View) {
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            window.isNavigationBarContrastEnforced = false
            val appearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else appearance, appearance)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            root.requestApplyInsets()
        } else {
            val page = getColor(R.color.clawmate_wireless_page)
            window.statusBarColor = page
            window.navigationBarColor = page
            window.decorView.systemUiVisibility = if (dark) 0 else
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun roundedSurface(radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(getColor(R.color.clawmate_dialog_surface))
    }

    private fun ripple(mask: GradientDrawable, fill: Boolean = true) =
        RippleDrawable(ColorStateList.valueOf(getColor(R.color.clawmate_wireless_blue) and 0x00FFFFFF or 0x20000000),
            if (fill) mask else null, if (fill) null else mask)

    private fun group(title: String): LinearLayout {
        val section = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(section, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(24) })
        label(section, title, 13, R.color.clawmate_dialog_secondary, heading = true).apply {
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedSurface(22)
            clipToOutline = true
            section.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun step(parent: LinearLayout, title: String, detail: String): TextView {
        val step = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }
        parent.addView(step)
        label(step, title, 16, R.color.clawmate_dialog_text, heading = true)
        return label(step, detail, 13, R.color.clawmate_dialog_secondary, marginTop = 6)
    }

    private fun label(parent: LinearLayout, value: String, size: Int, color: Int,
        heading: Boolean = false, marginTop: Int = 0) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(getColor(color))
        setLineSpacing(dp(3).toFloat(), 1f)
        if (heading) {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isAccessibilityHeading = true
        }
        parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(marginTop) })
    }

    private fun divider(parent: LinearLayout) {
        val line = View(this).apply { setBackgroundColor(getColor(R.color.clawmate_dialog_outline)) }
        parent.addView(line, LinearLayout.LayoutParams(-1, 1).apply { marginStart = dp(16) })
    }

    private fun actionRow(parent: LinearLayout, title: String, color: Int = R.color.clawmate_wireless_blue,
        action: () -> Unit) = Button(this).apply {
        text = title
        textSize = 16f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        stateListAnimator = null
        background = ripple(roundedSurface(0), fill = false)
        setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(getColor(color), getColor(R.color.clawmate_dialog_secondary))))
        setOnClickListener { action() }
        parent.addView(this, LinearLayout.LayoutParams(-1, -2))
    }
}
