package com.clawmate.platform.display

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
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

class WirelessPairingActivity : Activity() {
    companion object {
        const val EXTRA_AUTO_SETUP = "wireless_auto_setup"
        const val EXTRA_MANUAL_SETUP = "wireless_manual_setup"
        const val EXTRA_TICKET = "wireless_chat_ticket"
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val taskSetup get() = intent.getBooleanExtra(EXTRA_MANUAL_SETUP, false)
    private lateinit var content: LinearLayout
    private lateinit var automatic: LinearLayout
    private lateinit var stateText: TextView
    private lateinit var feedback: TextView
    private lateinit var pairPort: EditText
    private lateinit var code: EditText
    private lateinit var connectPort: EditText
    private lateinit var pairButton: Button
    private lateinit var connectButton: Button
    private lateinit var forgetButton: Button
    private lateinit var autoButton: Button
    private lateinit var pairAgainButton: Button
    private lateinit var manualButton: Button
    private var autoDialog: AlertDialog? = null
    private var dialogPairAgain = false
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
        actionBar?.setDisplayHomeAsUpEnabled(true)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(28))
            isFocusableInTouchMode = true
        }
        setContentView(ScrollView(this).apply { addView(content) })
        val overview = card()
        label(overview, "本机后台屏", heading = true)
        stateText = label(overview, "", accent = true)
        label(overview, "使用无线调试，让任务在这台手机的后台屏运行。")
        feedback = label(overview, "").apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        automatic = card()
        label(automatic, if (taskSetup) "使用已保存的配对" else "自动配置", heading = true)
        if (!taskSetup) {
            label(automatic, "在系统「无线调试」点「使用配对码配对设备」。ClawMate 会自动读取配对码和端口。")
        }
        autoButton = button(automatic, if (taskSetup) "自动重连后台屏" else "自动读取并连接", ActionStyle.Primary) {
            confirmAutoSetup(pairAgain = !taskSetup && visibleState?.helperAvailable == true)
        }
        pairAgainButton = button(automatic, "重新自动配对", ActionStyle.Secondary) { confirmAutoSetup(pairAgain = true) }

        val options = card()
        manualButton = button(options, if (taskSetup) "收起手动连接" else "手动连接", ActionStyle.Secondary) {}
        val manual = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (taskSetup) View.VISIBLE else View.GONE
        }
        options.addView(manual)
        manualButton.setOnClickListener {
            val open = manual.visibility != View.VISIBLE
            manual.visibility = if (open) View.VISIBLE else View.GONE
            manualButton.text = if (open) "收起手动连接" else "手动连接"
        }
        label(manual, "手动配对", heading = true)
        label(manual, "分屏打开系统「使用配对码配对设备」，填入弹窗显示的配对端口和配对码。")
        button(manual, "分屏打开无线调试设置") { openDeveloperSettings(adjacent = true) }
        pairPort = numberField(manual, "配对端口")
        code = numberField(manual, "六位配对码", secret = true)
        pairButton = button(manual, "配对") {
            val port = portNumber(pairPort) ?: return@button
            val entered = code.text.toString()
            if (!entered.matches(Regex("[0-9]{6}"))) {
                code.error = "请输入六位数字"
                code.requestFocus()
                return@button
            }
            code.text.clear()
            perform("正在配对…", "后台屏助手已连接。") {
                WirelessDisplayPairing.pair(applicationContext, port, entered)
                WirelessDisplayPairing.autoSetup(applicationContext, null, ::showFeedback)
                returnToChatIfReady()
            }
        }
        label(manual, "手动重连", heading = true)
        label(manual, "使用无线调试首页「IP 地址和端口」中的连接端口。")
        connectPort = numberField(manual, "连接端口")
        connectButton = button(manual, "连接助手") {
            val port = portNumber(connectPort) ?: return@button
            perform("正在连接后台屏助手…", "后台屏助手已连接。") {
                WirelessDisplayPairing.connect(applicationContext, port)
                returnToChatIfReady()
            }
        }
        forgetButton = button(options, "忘记配对", ActionStyle.Quiet) {
            AlertDialog.Builder(this, R.style.ClawMateDialog).setTitle("忘记本机无线配对？")
                .setMessage("这会移除应用保存的配对身份。还可在系统「无线调试」的已配对设备中撤销授权。")
                .setNegativeButton("取消", null).setPositiveButton("忘记") { _, _ ->
                    perform("正在移除配对…", "已忘记本机配对。") {
                        WirelessDisplayPairing.forget(applicationContext)
                        pairPort.text.clear()
                        connectPort.text.clear()
                        code.text.clear()
                    }
                }.show()
        }
        if (savedInstanceState?.getBoolean("autoDialogOpen") ?: intent.getBooleanExtra(EXTRA_AUTO_SETUP, false)) {
            confirmAutoSetup(pairAgain = !taskSetup && savedInstanceState?.getBoolean("dialogPairAgain") == true)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("autoDialogOpen", autoDialog?.isShowing == true)
        outState.putBoolean("dialogPairAgain", dialogPairAgain)
    }

    private fun confirmAutoSetup(pairAgain: Boolean = false) {
        if (busy || autoDialog?.isShowing == true) return
        val state = WirelessDisplayPairing.status(applicationContext)
        if (!state.supported || (state.helperAvailable && !pairAgain)) {
            refresh(state)
            if (state.helperAvailable) returnToChatIfReady()
            return
        }
        val needsPairing = pairAgain || !state.paired
        if (taskSetup && needsPairing) {
            refresh(state)
            return
        }
        val accessibilityRequired = needsPairing && GuiControlService.connected == null
        val debuggingOff = !needsPairing && WirelessDisplayPairing.wirelessDebuggingEnabled(this) == false
        val explanation = when {
            accessibilityRequired -> "自动读取配对码和端口前，请在系统无障碍中开启「ClawMate 界面控制」，然后回到这个页面。"
            debuggingOff -> "配对已保存。请开启系统无线调试，返回后 ClawMate 会自动连接本机后台屏。"
            !needsPairing -> "ClawMate 会使用本机已保存的配对，自动查找端口并连接后台屏。"
            else -> "开启无线调试并点「使用配对码配对设备」。允许 ClawMate 本次自动读取配对码和端口。请等系统配对窗口关闭，再返回这里。"
        }
        val action = when {
            accessibilityRequired -> "开启无障碍"
            !needsPairing && !debuggingOff -> "连接助手"
            debuggingOff -> "去开启无线调试"
            else -> "打开设置并等待配对"
        }
        val dialog = AlertDialog.Builder(this, R.style.ClawMateDialog)
            .setTitle(if (needsPairing) "自动读取配对信息" else "连接本机后台屏")
            .setMessage(explanation)
            .setNegativeButton("取消") { _, _ -> if (callingActivity != null) finish() }
            .setPositiveButton(action) { _, _ ->
                when {
                    accessibilityRequired -> openAccessibilitySettings()
                    debuggingOff -> reconnectOnReturn = openDeveloperSettings() != null
                    !needsPairing -> connectSavedPairing()
                    else -> startAutomaticPairing()
                }
            }.create()
        autoDialog = dialog
        dialogPairAgain = pairAgain
        dialog.setOnDismissListener { autoDialog = null }
        dialog.setOnCancelListener { if (callingActivity != null) finish() }
        dialog.show()
    }

    private fun startAutomaticPairing() {
        val settingsPackage = openDeveloperSettings() ?: return
        waitingForCode = true
        perform("等待系统显示配对码和端口…", "已自动读取配对码和端口，本机配对已保存。") {
            val credentials = SystemWirelessPairing.awaitCredentials(settingsPackage)
            waitingForCode = false
            WirelessDisplayPairing.autoSetup(applicationContext, credentials.code, ::showFeedback, credentials.port)
            returnToChatIfReady()
        }
    }

    private fun connectSavedPairing() = perform("正在查找本机无线调试服务…", "后台屏助手已连接。") {
        WirelessDisplayPairing.autoSetup(applicationContext, null, ::showFeedback)
        returnToChatIfReady()
    }

    private fun returnToChatIfReady() {
        if (resumed && intent.getBooleanExtra(EXTRA_AUTO_SETUP, false) && callingActivity != null &&
            BackgroundDisplay.available) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_TICKET, intent.getStringExtra(EXTRA_TICKET)))
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (waitingForCode) {
            operation?.cancel()
            showFeedback("已返回助手。可以重新开始自动配对。")
        }
        if (reconnectOnReturn) {
            reconnectOnReturn = false
            if (WirelessDisplayPairing.wirelessDebuggingEnabled(this) != false) connectSavedPairing()
            else showFeedback("请开启系统无线调试后再连接。")
        }
        refresh()
        returnToChatIfReady()
        statusWatch = scope.launch {
            while (isActive) {
                delay(2000)
                val state = withContext(Dispatchers.IO) { WirelessDisplayPairing.status(applicationContext) }
                if (state != visibleState) refresh(state)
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

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        if (item.itemId == android.R.id.home) { finish(); true } else super.onOptionsItemSelected(item)

    private fun refresh(state: WirelessDisplayPairing.State = WirelessDisplayPairing.status(applicationContext)) {
        if (visibleState == null) state.lastConnectPort?.let { connectPort.setText(it.toString()) }
        if (visibleState?.connected == true && !state.connected && !busy) {
            showFeedback("无线助手已断开，可以自动重连。")
        }
        visibleState = state
        automatic.visibility = if (taskSetup && !state.paired) View.GONE else View.VISIBLE
        autoButton.text = when {
            taskSetup -> "自动重连后台屏"
            state.helperAvailable && state.paired -> "重新自动配对"
            state.helperAvailable || !state.paired -> "自动读取并连接"
            else -> "自动重连后台屏"
        }
        autoButton.isEnabled = !busy && state.supported
        pairAgainButton.visibility = if (!taskSetup && state.paired && !state.helperAvailable) View.VISIBLE else View.GONE
        pairAgainButton.isEnabled = !busy && state.supported
        stateText.text = when {
            !state.supported -> "后台屏助手需要 Android 14 或更高版本"
            state.connected -> "无线助手已连接"
            state.helperAvailable -> "后台屏已通过其他方式连接"
            state.paired -> "已配对，等待连接"
            else -> "等待首次配对"
        }
        manualButton.isEnabled = !busy && state.supported
        pairButton.text = if (state.paired) "重新配对" else "配对"
        pairButton.isEnabled = !busy && state.supported && !state.connected
        connectButton.isEnabled = !busy && state.supported && state.paired && !state.helperAvailable
        forgetButton.isEnabled = !busy && state.paired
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
                showFeedback(e.localizedMessage ?: "操作失败，请检查系统无线调试状态后重试。")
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

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            showFeedback("请从系统设置打开无障碍，开启「ClawMate 界面控制」。")
        }
    }

    private fun openDeveloperSettings(adjacent: Boolean = false): String? {
        val settings = SystemWirelessPairing.developerSettings(this) ?: run {
            showFeedback("无法打开开发者选项。请在系统设置中确认开发者选项可用。")
            return null
        }
        try {
            if (adjacent) settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
            startActivity(settings)
            return settings.component?.packageName
        } catch (e: ActivityNotFoundException) {
            showFeedback("请从系统设置打开开发者选项。")
        } catch (e: SecurityException) {
            showFeedback("系统限制了开发者选项，请检查设备或工作资料的管理设置。")
        }
        return null
    }

    private fun portNumber(field: EditText): Int? {
        val value = field.text.toString().toIntOrNull()
        if (value != null && value in 1..65535) return value
        field.error = "端口范围为 1 至 65535"
        field.requestFocus()
        return null
    }

    private fun numberField(parent: LinearLayout, label: String, secret: Boolean = false) = EditText(this).apply {
        hint = label
        textSize = 15f
        inputType = InputType.TYPE_CLASS_NUMBER or (if (secret) InputType.TYPE_NUMBER_VARIATION_PASSWORD else 0)
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_DONE
        filters = arrayOf(InputFilter.LengthFilter(if (secret) 6 else 5))
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        parent.addView(this, LinearLayout.LayoutParams(-1, -2))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(getColor(R.color.clawmate_dialog_surface))
            setStroke(dp(1), getColor(R.color.clawmate_dialog_outline))
        }
        setPadding(dp(16), dp(10), dp(16), dp(16))
        content.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    private fun label(parent: LinearLayout, value: String, heading: Boolean = false, accent: Boolean = false) = TextView(this).apply {
        text = value
        textSize = if (heading) 18f else 14f
        setTextColor(getColor(when {
            heading -> R.color.clawmate_dialog_text
            accent -> R.color.clawmate_dialog_accent
            else -> R.color.clawmate_dialog_secondary
        }))
        if (heading) {
            setTypeface(typeface, Typeface.BOLD)
            isAccessibilityHeading = true
        }
        setLineSpacing(dp(3).toFloat(), 1f)
        parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
    }

    private enum class ActionStyle { Primary, Secondary, Quiet }

    private fun button(parent: LinearLayout, label: String, style: ActionStyle = ActionStyle.Secondary,
        action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        minHeight = dp(48)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        stateListAnimator = null
        val accent = getColor(R.color.clawmate_dialog_accent)
        val surface = getColor(R.color.clawmate_dialog_surface)
        val outline = getColor(R.color.clawmate_dialog_outline)
        val primary = style == ActionStyle.Primary
        val enabled = arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf())
        val fill = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(ColorStateList(enabled, intArrayOf(if (primary) accent else surface, if (primary) outline else surface)))
            if (style == ActionStyle.Secondary) setStroke(dp(1), outline)
        }
        val ripple = (if (primary) surface else accent) and 0x00FFFFFF or 0x33000000
        background = RippleDrawable(ColorStateList.valueOf(ripple), fill, null)
        setTextColor(ColorStateList(enabled, intArrayOf(if (primary) surface else accent, getColor(R.color.clawmate_dialog_secondary))))
        setOnClickListener { action() }
        parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }
}
