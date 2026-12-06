package com.clawmate.platform.gui

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.AlertDialog
import android.app.Dialog
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.assembly.collectPages
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.uistate.ScreenPort
import com.clawmate.platform.display.BackgroundDisplay
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Exact-app sessions keep observations and gesture execution inside the native service. */
class GuiControlService : AccessibilityService() {
    companion object {
        @Volatile var connected: GuiControlService? = null
            private set
        @Volatile var lastStatus: String = "尚未开启控制会话"
            private set
    }
    private val handler=Handler(Looper.getMainLooper())
    private var grant: GuiControlSession?=null
    private var panel: View?=null
    private var dialog: Dialog?=null
    private var preview: Bitmap?=null
    private val overlayOwnership=GuiOverlayOwnership()
    private var busy=false
    private var epoch=0
    private var armedUntil=0L
    private var captureAt=0L
    private var pendingStart: GuiControlRequest? = null
    private var activeRequest: GuiControlRequest? = null
    private val targetLabel: String get() = activeRequest?.label.orEmpty().take(40)
    private val collectOnly: Boolean get() = activeRequest?.task != GuiControlTask.ManualControl && mikaRun == null
    private val collectionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectionJob: Job? = null
    private val mikaRun get() = (activeRequest?.task as? GuiControlTask.Mika)?.run
    private var foregroundCollection: ForegroundCollectionWindow? = null
    private var backgroundDisplay: BackgroundDisplay? = null
    private var mikaWindowMissingSince: Long? = null
    private var mikaUiEventAt = 0L
    private var mikaFrameSinceNanos = 0L
    private var mikaFrameReadLogged = false
    private var lastWindowScreenshotAt = 0L
    private val watchdog=object:Runnable {
        override fun run() {
            if(grant==null)return
            try {
                check(grant!!.available(SystemClock.elapsedRealtime())) { "控制会话已到期或达到动作上限" }
                check(!getSystemService(KeyguardManager::class.java).isKeyguardLocked) { "手机已锁屏，控制已停止" }
                check(backgroundDisplay?.connected != false) { "后台屏助手已断开" }
                if (backgroundDisplay != null) requireTargetOffMainScreen(checkNotNull(grant).target)
                if (panel != null) {
                    try {
                        currentWindow(allowInputMethod = mikaRun != null)
                        mikaWindowMissingSince = null
                    } catch (pending: MikaWindowNotReady) {
                        val now = SystemClock.elapsedRealtime()
                        val missingSince = mikaWindowMissingSince ?: now.also { mikaWindowMissingSince = it }
                        if (now - missingSince >= 1_500) throw pending
                    }
                } else {
                    check(SystemClock.elapsedRealtime() <= armedUntil) {
                        when {
                            backgroundDisplay != null && windows.any {
                                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName?.toString() == grant?.target
                            } -> "目标应用打开到了主屏，后台屏任务已停止"
                            backgroundDisplay != null -> "后台屏未在时限内打开已确认的页面"
                            else -> "目标应用未进入前台"
                        }
                    }
                    showPanelIfReady()
                }
            } catch(failure:Exception){stop(failure.message ?: "控制会话已停止");return}
            handler.postDelayed(this,250)
        }
    }
    private var idleWindow: FloatingNoteWindow? = null
    private var quickCapture: Job? = null
    private var displayCard: MikaDisplayCard? = null

    private fun removeDisplayCard() {
        displayCard?.let { if (it.isAttachedToWindow) getSystemService(WindowManager::class.java).removeViewImmediate(it) }
        displayCard = null
    }

    private fun attachDisplayCard(display: BackgroundDisplay) {
        val frames = checkNotNull(display.agentDisplay)
        if (displayCard?.display === frames) return
        removeDisplayCard()
        val mika = mikaRun
        val steer = if (mika != null) {
            { mikaRun?.let(::promptMikaSteer); Unit }
        } else null
        val card = MikaDisplayCard(this, targetLabel, frames, collectionScope,
            MikaPreviewState(zoomed = true, hidden = false),
            mika?.recordPreview == true, steer) {
            if (activeRequest != null) stop("用户停止采集")
        }
        card.show()
        displayCard = card
    }
    private var observingLock = false
    private val lockReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) { removeIdleWindow(); removeDisplayCard() } else refreshFloatingNotes()
        }
    }

    internal fun refreshFloatingNotes() {
        if (grant != null || pendingStart != null) {
            removeIdleWindow()
            return
        }
        if (Build.VERSION.SDK_INT < 34 || connected !== this ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !getSystemService(android.os.PowerManager::class.java).isInteractive) {
            removeIdleWindow()
            removeDisplayCard()
            return
        }
        removeDisplayCard()
        if (!FloatingNotes.enabled(this)) { removeIdleWindow(); return }
        val current = idleWindow
        if (current != null) current.refresh() else {
            val window = FloatingNoteWindow(this) {
                if (quickCapture?.isActive != true) quickCapture = collectionScope.launch {
                    try {
                        val record = FloatingPageCapture(this@GuiControlService).save(this) { idleWindow != null && connected === this@GuiControlService }
                        val task = record.floating?.tasks?.firstOrNull()
                        val receipt = "已归档 · ${record.displaySourceLabel}" + (task?.let { " · 相关任务：$it" } ?: "")
                        Toast.makeText(this@GuiControlService, receipt, Toast.LENGTH_LONG).show()
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (error: Exception) { Toast.makeText(this@GuiControlService, error.message ?: "采集失败", Toast.LENGTH_SHORT).show() }
                }
            }
            window.show()
            idleWindow = window
        }
    }

    private fun removeIdleWindow() {
        quickCapture?.cancel()
        idleWindow?.close()
        idleWindow = null
    }

    override fun onServiceConnected() {
        connected = this
        if (Build.VERSION.SDK_INT >= 34) ForegroundCollectionWindow.removeOrphans(this)
        lastStatus = "服务已连接，等待选择应用"
        if (!observingLock && Build.VERSION.SDK_INT >= 34) {
            val filter = android.content.IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_SCREEN_ON) }
            registerReceiver(lockReceiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
            observingLock = true
        }
        refreshFloatingNotes()
    }
    private fun detachFloating() {
        if (connected === this) connected = null
        removeDisplayCard()
        removeIdleWindow()
        if (observingLock) { unregisterReceiver(lockReceiver); observingLock = false }
    }
    internal data class MikaUiEvent(val type: Int, val packageName: String, val activity: String?)
    internal val mikaUiEvents = kotlinx.coroutines.flow.MutableSharedFlow<MikaUiEvent>(
        extraBufferCapacity = 64, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    internal var mikaActivityName: String? = null
        private set
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null && mikaRun != null && event.packageName?.toString() == grant?.target &&
            runCatching { sessionWindows().any { it.id == event.windowId } }.getOrDefault(false)) {
            mikaUiEventAt = SystemClock.elapsedRealtime()
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                mikaFrameSinceNanos = maxOf(mikaFrameSinceNanos, event.eventTime * 1_000_000L)
                mikaActivityName = event.className?.toString()
            }
            // Do not retain event text: waits read the currently authorized tree when needed.
            mikaUiEvents.tryEmit(MikaUiEvent(event.eventType, event.packageName.toString(), event.className?.toString()))
        }
        if (grant == null || panel != null) return
        handler.post { showPanelIfReady() }
    }
    private fun showPanelIfReady() {
        val target = grant?.target ?: return
        if (panel != null) return
        // Opening can temporarily show a system confirmation or the app's splash screen.
        val visible = try {
            sessionWindows()
        } catch (failure: IllegalStateException) {
            stop(failure.message ?: "采集窗口已断开")
            return
        }
        val candidate = targetWindow(visible, target)
        val root = candidate?.root
        if (candidate == null || root == null || root.packageName?.toString() != target) return
        try {
            currentWindow(allowInputMethod = mikaRun != null)
            showPanel()
        } catch (_: Exception) { /* short launch grace only */ }
    }
    override fun onInterrupt(){stop("系统中断控制会话")}
    override fun onUnbind(intent:Intent?):Boolean{detachFloating();stop("无障碍服务已断开");if(connected===this)connected=null;return super.onUnbind(intent)}
    override fun onDestroy(){detachFloating();stop("无障碍服务已销毁");collectionScope.cancel();if(connected===this)connected=null;super.onDestroy()}
    /** Used by all authorized collection and control entry points on the main thread. */
    internal suspend fun startSession(
        request: GuiControlRequest,
        useBackground: Boolean,
        checkForeground: () -> Unit,
    ) {
        check(Build.VERSION.SDK_INT >= 34) { "跨应用窗口截图需要 Android 14 及以上" }
        check(activeRequest == null && pendingStart == null) { "已有手机控制会话，请先停止" }
        check(!useBackground || request.supportsBackground) { "此流程需要在主屏手动打开要采集的页面" }
        check(connected === this) { "无障碍服务已断开" }
        checkForeground()
        removeIdleWindow()
        pendingStart = request
        var display: BackgroundDisplay? = null
        try {
            if (useBackground) {
                requireTargetOffMainScreen(request.target)
                withContext(Dispatchers.IO + NonCancellable) {
                    display = BackgroundDisplay.openForAgent(this@GuiControlService, request.launch)
                }
                check(connected === this && pendingStart === request) { "采集已停止或无障碍服务已断开" }
                checkForeground()
                requireTargetOffMainScreen(request.target)
            }
            val now = SystemClock.elapsedRealtime()
            grant = GuiControlSession(request.target, now,
                (request.task as? GuiControlTask.Mika)?.run?.budgetMs ?: 120_000,
                if (request.task is GuiControlTask.Mika) Int.MAX_VALUE else 20)
            activeRequest = request
            mikaActivityName = null
            pendingStart = null
            backgroundDisplay = display
            display = null
            backgroundDisplay?.let(::attachDisplayCard)
            armedUntil = now + if (collectOnly || mikaRun != null) 20_000 else 5_000
            lastStatus = if (useBackground) "等待后台屏打开：$targetLabel" else "等待目标应用进入前台：$targetLabel"
            if (!useBackground) {
                val isCollection = request.task == GuiControlTask.ManualCollection
                if (isCollection) {
                    ForegroundCollectionWindow(this, request.launch).let { window ->
                        foregroundCollection = window
                        window.open()
                    }
                } else startActivity(Intent(request.launch).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            handler.post(watchdog)
        } catch (failure: Exception) {
            stopSession(request, failure.message ?: "无法打开目标应用")
            throw failure
        } finally {
            display?.close()
        }
    }

    internal fun startManual(request: GuiControlRequest, checkForeground: () -> Unit, onError: (Exception) -> Unit) {
        collectionScope.launch {
            try {
                startSession(request, useBackground = false, checkForeground)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onError(failure)
            }
        }
    }

    internal fun stopSession(request: GuiControlRequest, reason: String) {
        if (activeRequest === request || pendingStart === request) stop(reason)
    }
    fun stop(reason:String="用户停止控制会话") {
        val active=grant!=null
        overlayOwnership.retain(emptySet())
        epoch++;grant?.stop();grant=null;handler.removeCallbacks(watchdog);busy=false
        collectionJob?.cancel()
        collectionJob = null
        val interruptedMika = mikaRun
        foregroundCollection?.close()
        foregroundCollection = null
        activeRequest = null
        pendingStart = null
        backgroundDisplay?.close()
        backgroundDisplay = null
        mikaWindowMissingSince = null
        mikaUiEventAt = 0L
        mikaFrameSinceNanos = 0L
        mikaFrameReadLogged = false
        dialog?.dismiss();dialog=null;preview?.recycle();preview=null
        panel?.takeUnless { it === displayCard }?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        panel = null
        refreshFloatingNotes()
        lastStatus=reason
        if(active && !(interruptedMika != null && reason == "手机任务已结束"))android.widget.Toast.makeText(this,reason,android.widget.Toast.LENGTH_LONG).show()
        interruptedMika?.complete("cancelled", reason)
    }
    private fun sessionWindows(): List<AccessibilityWindowInfo> {
        val display = backgroundDisplay ?: return windows
        check(display.connected) { "后台屏助手已断开" }
        return windowsOnAllDisplays.get(display.id).orEmpty()
    }

    private fun targetWindow(windows: List<AccessibilityWindowInfo>, target: String): AccessibilityWindowInfo? {
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        if (mikaRun == null) return apps.singleOrNull()
        if (apps.any { it.root?.packageName?.toString() != target }) return null
        return apps.maxWithOrNull(compareBy<AccessibilityWindowInfo> { it.layer }.thenBy { it.isActive })
    }

    private fun currentWindow(allowInputMethod: Boolean = false):AccessibilityWindowInfo {
        val visibleWindows=sessionWindows()
        overlayOwnership.retain(visibleWindows.filter{it.type==AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY}.map{it.id}.toSet())
        val target = grant?.target ?: error("会话已结束")
        val window = targetWindow(visibleWindows, target) ?: run {
            if (mikaRun != null && visibleWindows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    .all { info -> info.root?.packageName?.toString().let { it == null || it == target } }) {
                throw MikaWindowNotReady()
            }
            error("目标窗口不可见或出现其他应用窗口，控制已停止")
        }
        val root = window.root ?: if (mikaRun != null) throw MikaWindowNotReady() else error("无法识别目标应用窗口")
        val pkg=root.packageName?.toString().orEmpty()
        grant?.requireTarget(SystemClock.elapsedRealtime(),pkg,!getSystemService(KeyguardManager::class.java).isKeyguardLocked,1) ?: error("会话已结束")
        check(window.displayId == (backgroundDisplay?.id ?: 0)) { "目标窗口不在本次授权的屏幕" }
        if (backgroundDisplay != null) requireTargetOffMainScreen(pkg)
        val safe=safeBounds(Rect().also{window.getBoundsInScreen(it)})
        for(other in visibleWindows) {
            if(other.id==window.id)continue
            if (other.type == AccessibilityWindowInfo.TYPE_APPLICATION && other.layer < window.layer &&
                mikaRun != null) continue
            if (allowInputMethod && other.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            if(other.type==AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                overlayOwnership.isOwned(other.id,other.root?.packageName?.toString(),packageName))continue
            val covered=Rect().also{other.getBoundsInScreen(it)}
            // 别的无障碍服务的浮动按钮（例如 Mika 的胶囊）只占一角时不算遮挡目标，
            // 否则两台助手同装时一次采集都开不起来；遮住大半个内容区仍按遮挡处理。
            if (other.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                val overlap = Rect(safe).apply { if (!intersect(covered)) setEmpty() }
                val area = safe.width().toLong() * safe.height()
                val hit = overlap.width().toLong() * overlap.height()
                if (area > 0 && hit * 2 < area) continue
            }
            if (Rect.intersects(safe,covered)) {
                // 手机任务在主屏上跑时,输入法、系统面板、别的浮层常常只是短暂压住目标:
                // 直接判死会让任务在第 1 步就结束,这里改成"等目标重新露出来"的可重试信号。
                if (mikaRun != null) throw MikaWindowNotReady()
                error("输入法、系统面板或其他浮层遮挡目标，控制已停止")
            }
        }
        return window
    }
    private fun safeBounds(window:Rect):Rect {
        if (backgroundDisplay != null) {
            check(!window.isEmpty) { "无法取得后台屏的应用内容区域" }
            return Rect(window)
        }
        val metrics=getSystemService(WindowManager::class.java).currentWindowMetrics
        val insets=metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val safe=Rect(metrics.bounds).apply{left+=insets.left;top+=insets.top;right-=insets.right;bottom-=insets.bottom}
        check(safe.intersect(window) && !safe.isEmpty) { "无法取得安全的应用内容区域" };return safe
    }
    private fun overlayDialog(builder:AlertDialog.Builder, secure:Boolean=false):AlertDialog {
        val value=builder.create();value.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        if (secure) value.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        value.setOnCancelListener{busy=false};dialog=value;value.show();return value
    }
    private fun showPanel() {
        if(panel!=null)return
        val mika = mikaRun
        val display = backgroundDisplay
        if (display != null && Build.VERSION.SDK_INT >= 34) {
            val card = checkNotNull(displayCard)
            panel = card
            if (mika != null) startMikaExecution(mika, card.status)
            return
        }
        val style = if (mika == null) null else GuiCollectionStyle(this)
        val layout = style?.card(compact = true) ?: LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(8,8,8,8);setBackgroundColor(0xee18304f.toInt())}
        val status = style?.label("准备采集…", 12, true) ?: TextView(this).apply{
            text = "ClawMate · $targetLabel\n" + when {
                collectOnly -> "本机采集 / 120秒"
                else -> "120秒 / 最多20次动作"
            }
            setTextColor(-1);textSize=11f
        }
        style?.let { layout.addView(it.badge(if (backgroundDisplay != null) "后台屏 · $targetLabel" else "ClawMate · $targetLabel")) }
        layout.addView(status)
        // 按钮都放进可折叠的容器：收起后只留目标、状态与停止，接近悬浮胶囊的占地。
        val actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun button(label:String,action:()->Unit){actions.addView(Button(this).apply{text=label;textSize=12f;minHeight=0;setOnClickListener{if(!busy)runCatching{currentWindow();action()}.onFailure{stop(it.message ?: "目标应用已变化")}}})}
        if (mika != null) {
            status.text = "正在启动手机控制"
            status.maxLines = 2
            actions.addView(requireNotNull(style).action("人工接管") { stop("自动操作已停止，现在由你操作") })
            actions.addView(requireNotNull(style).action("插话…") { promptMikaSteer(mika) })
        } else if (collectOnly) {
            button("采集当前页"){collectPages(1)}
            button("采集最多${GUI_COLLECTION_PAGE_LIMIT}页"){collectPages(GUI_COLLECTION_PAGE_LIMIT)}
            button("采集最多${GUI_COLLECTION_PAGE_LIMIT}页"){collectWithMika(GUI_COLLECTION_PAGE_LIMIT, CollectionDirection.DOWN, status)}
        } else {
            button("截图 / 点按"){capturePreview()}
            button("向上滑动"){confirmGesture("向上滑动",null)}
            button("向下滑动"){confirmGesture("向下滑动",null)}
            button("返回"){confirmGesture("返回",null)}
        }
        layout.addView(actions)
        var collapsed = false
        layout.addView(Button(this).apply {
            text = "收起"; textSize = 11f; minHeight = 0
            setOnClickListener {
                collapsed = !collapsed
                actions.visibility = if (collapsed) View.GONE else View.VISIBLE
                text = if (collapsed) "展开" else "收起"
            }
        })
        val stopButton = style?.action(if (mika == null) "停止采集" else "停止控制") {
            stop(if (mika == null) "用户停止采集" else "用户停止手机控制")
        } ?: Button(this).apply{
            text=if (collectOnly) "停止采集" else "停止控制"
            setOnClickListener{if (collectOnly) stop("用户停止采集") else stop()}
        }
        layout.addView(stopButton, LinearLayout.LayoutParams(-1, -2).apply { if (style != null) topMargin = style.dp(8) })
        val params=WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,android.graphics.PixelFormat.TRANSLUCENT)
        params.gravity=Gravity.TOP or Gravity.END;params.x=8;params.y=80
        params.width=minOf((150*resources.displayMetrics.density).toInt(),resources.displayMetrics.widthPixels/3)
        if (style != null) { params.width = minOf(style.dp(172), resources.displayMetrics.widthPixels / 2); params.x = style.dp(12); params.y = style.dp(12) }
        getSystemService(WindowManager::class.java).addView(layout, params)
        panel = layout
        lastStatus=if (collectOnly) "本机采集会话进行中：$targetLabel" else "手动控制进行中：$targetLabel"
        if (mika != null && Build.VERSION.SDK_INT >= 34) {
            startMikaExecution(mika, status)
        }
    }

    @RequiresApi(34)
    private fun startMikaExecution(mika: MikaPhoneRun, status: TextView) {
        collectionJob = collectionScope.launch {
            val flag = android.accessibilityservice.AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
            val enableEditor = serviceInfo.flags and flag == 0
            try {
                if (enableEditor) serviceInfo = serviceInfo.apply { flags = flags or flag }
                val target = checkNotNull(grant).target
                val port = MikaScreenPort(this@GuiControlService, mika, target, targetLabel)
                mika.execute(port, target) { status.text = it }
            } finally {
                if (enableEditor) serviceInfo = serviceInfo.apply { flags = flags and flag.inv() }
            }
            if (mikaRun === mika) stop("手机任务已结束")
        }
    }

    internal fun mikaWindow(run: MikaPhoneRun): AccessibilityWindowInfo {
        check(mikaRun === run && panel != null) { "手机控制会话已结束" }
        return currentWindow(allowInputMethod = true)
    }

    internal class MikaWindowNotReady : IllegalStateException("目标窗口暂时无法读取")

    internal fun mikaLastUiEventAt(): Long = mikaUiEventAt

    internal fun mikaCanIdleScroll(run: MikaPhoneRun): Boolean {
        mikaWindow(run)
        val visible = sessionWindows()
        return visible.none { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } &&
            visible.count { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } == 1
    }

    internal suspend fun mikaRelaunch(run: MikaPhoneRun, target: String): ActionResult {
        check(mikaRun === run && grant?.target == target)
        val display = backgroundDisplay ?: return ActionResult.Failed("cold_start_unavailable")
        requireTargetOffMainScreen(target)
        val session = checkNotNull(grant)
        session.consume(SystemClock.elapsedRealtime(), target,
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked, 1)
        mikaFrameSinceNanos = System.nanoTime()
        val accepted = withContext(Dispatchers.IO) { runCatching { display.relaunch(target) }.getOrDefault(false) }
        clearCache()
        run.recordDispatch("cold_start", display.id, accepted)
        return if (accepted) ActionResult.Ok(changed = true) else ActionResult.Failed("cold_start_failed")
    }

    internal fun mikaBounds(window: AccessibilityWindowInfo): Rect = safeBounds(Rect().also(window::getBoundsInScreen))

    internal suspend fun mikaKey(run: MikaPhoneRun, expectedWindow: Int, keyCode: Int): ActionResult {
        val window = mikaWindow(run)
        if (window.id != expectedWindow) return ActionResult.Failed("stale_snapshot")
        val display = backgroundDisplay ?: return ActionResult.Failed("key_not_available_on_main_screen")
        val session = checkNotNull(grant)
        session.consume(SystemClock.elapsedRealtime(), session.target,
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked, 1)
        val accepted = withContext(Dispatchers.IO) { runCatching { display.pressKey(keyCode) }.getOrDefault(false) }
        run.recordDispatch("key_$keyCode", window.displayId, accepted)
        return if (accepted) ActionResult.Ok() else ActionResult.Failed("key_rejected")
    }

    /** Fallback for apps which expose a real editor but no editable accessibility node. */
    @RequiresApi(34)
    internal suspend fun typeInFocusedEditor(run: MikaPhoneRun, windowId: Int, value: String,
        viaDisplayKeys: Boolean = false,
    ): ActionResult {
        val target = checkNotNull(grant).target
        val window = mikaWindow(run)
        check(window.id == windowId && window.displayId == backgroundDisplay?.id)
        val ime = withTimeoutOrNull(1600) {
            while (inputMethod?.currentInputEditorInfo?.packageName != target || inputMethod?.currentInputConnection == null) delay(80)
            inputMethod
        } ?: return ActionResult.Failed("no_focused_editor")
        val editor = ime.currentInputEditorInfo ?: return ActionResult.Failed("no_focused_editor")
        val connection = ime.currentInputConnection ?: return ActionResult.Failed("no_focused_editor")
        val type = editor.inputType
        if (type and android.text.InputType.TYPE_MASK_CLASS != android.text.InputType.TYPE_CLASS_TEXT ||
            type and android.text.InputType.TYPE_MASK_VARIATION in setOf(android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
            return ActionResult.Failed("protected_or_non_text_editor")
        val content = connection.getSurroundingText(1000, 1000, 0) ?: return ActionResult.Failed("editor_unavailable")
        if (content.text.toString() == value) return ActionResult.Ok(verification = com.wangzan101.mika.core.uistate.Verification.MATCH)
        if (content.offset != 0 || content.text.length >= 1000) return ActionResult.Failed("editor_unavailable")
        if (ime.currentInputEditorInfo !== editor || ime.currentInputConnection == null ||
            mikaWindow(run).id != windowId) return ActionResult.Failed("stale_snapshot")
        suspend fun verify(): ActionResult {
            val verified = withTimeoutOrNull(1200) {
                while (ime.currentInputEditorInfo === editor && ime.currentInputConnection != null && mikaWindow(run).id == windowId) {
                    if (connection.getSurroundingText(value.length + 1, value.length + 1, 0)?.text?.toString() == value)
                        return@withTimeoutOrNull true
                    delay(80)
                }
                false
            }
            return if (verified == true) ActionResult.Ok(verification = com.wangzan101.mika.core.uistate.Verification.MATCH)
                else ActionResult.Failed("text_not_verified_inspect_before_retry")
        }
        if (viaDisplayKeys) {
            if (content.text.isNotEmpty()) connection.setSelection(0, content.text.length)
            return withDisplayClipboard(value) {
                val pasted = mikaKey(run, windowId, android.view.KeyEvent.KEYCODE_PASTE)
                if (pasted !is ActionResult.Ok) pasted else verify()
            }
        }
        if (content.text.isNotEmpty()) connection.setSelection(0, content.text.length)
        connection.commitText(value, 1, null)
        run.recordDispatch("focused_editor_commit", window.displayId, true)
        return verify()
    }

    /** Replace the text of the editor the caller has matched in the latest task screenshot. */
    internal suspend fun typeInDisplayEditor(run: MikaPhoneRun, windowId: Int, value: String): ActionResult {
        val window = mikaWindow(run)
        val display = backgroundDisplay?.takeIf { it.id == window.displayId }
            ?: return ActionResult.Failed("no_task_display")
        if (window.id != windowId || value.isBlank() || !MikaInput.allowed(run.goal, value))
            return ActionResult.Failed("stale_snapshot")
        val selected = withContext(Dispatchers.IO) { runCatching { display.selectEditorText() }.getOrDefault(false) }
        if (!selected || mikaWindow(run).id != windowId) return ActionResult.Failed("editor_selection_failed")
        if (com.clawmate.platform.display.fitsDisplayText(value)) {
            val session = checkNotNull(grant)
            session.consume(SystemClock.elapsedRealtime(), session.target,
                !getSystemService(KeyguardManager::class.java).isKeyguardLocked, 1)
            val accepted = withContext(Dispatchers.IO) { runCatching { display.typeAscii(value) }.getOrDefault(false) }
            run.recordDispatch("adb_text", display.id, accepted)
            return if (accepted) ActionResult.Ok() else ActionResult.Failed("adb_input_rejected")
        }
        return withDisplayClipboard(value) {
            val pasted = mikaKey(run, windowId, android.view.KeyEvent.KEYCODE_PASTE)
            if (pasted is ActionResult.Ok) delay(180)
            pasted
        }
    }

    private suspend fun <T> withDisplayClipboard(value: String, action: suspend () -> T): T {
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        val previous = clipboard.primaryClip
        val label = "ClawMate-" + java.util.UUID.randomUUID()
        val clip = android.content.ClipData.newPlainText(label, value).apply {
            description.extras = android.os.PersistableBundle().apply {
                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        return try { action() } finally {
            if (clipboard.primaryClipDescription?.label?.toString() == label) {
                if (previous == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(previous)
            }
        }
    }

    /** A coordinate-anchored type action may use standard paste on its own virtual display. */
    internal suspend fun pasteOnTaskDisplay(run: MikaPhoneRun, windowId: Int, value: String): ActionResult {
        val display = backgroundDisplay ?: return ActionResult.Failed("no_task_display")
        val window = mikaWindow(run)
        if (window.id != windowId || window.displayId != display.id || !MikaInput.allowed(run.goal, value))
            return ActionResult.Failed("stale_snapshot")
        if (!withContext(Dispatchers.IO) { display.selectEditorText() } || mikaWindow(run).id != windowId)
            return ActionResult.Failed("editor_selection_failed")
        getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("ClawMate 输入", value))
        return mikaKey(run, windowId, android.view.KeyEvent.KEYCODE_PASTE)
    }

    /** Read back the selected text only in the task's focused editor. Never persist clipboard contents. */
    internal suspend fun editorMatches(run: MikaPhoneRun, windowId: Int, expected: String): Boolean {
        val display = backgroundDisplay ?: return false
        val window = mikaWindow(run)
        if (window.id != windowId || window.displayId != display.id) return false
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        val nonce = "ClawMate-" + java.util.UUID.randomUUID()
        val previous = clipboard.primaryClip
        if (!withContext(Dispatchers.IO) { display.selectEditorText() } || mikaWindow(run).id != windowId) return false
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(nonce, ""))
        var copiedAt: Long? = null
        return try {
            if (mikaKey(run, windowId, android.view.KeyEvent.KEYCODE_COPY) !is ActionResult.Ok) return false
            withTimeoutOrNull(850) {
                while (clipboard.primaryClipDescription?.label?.toString() == nonce) delay(40)
                val copied = clipboard.primaryClip
                if (copied != null && copied.itemCount == 1 && copied.getItemAt(0).text?.toString() == expected &&
                    mikaWindow(run).id == windowId) {
                    copiedAt = copied.description.timestamp
                    true
                } else false
            } == true
        } finally {
            try {
                if (mikaWindow(run).id == windowId) mikaKey(run, windowId, android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
            } finally {
                val current = clipboard.primaryClipDescription
                if (current?.label?.toString() == nonce || copiedAt != null && current?.timestamp == copiedAt) {
                    if (previous == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(previous)
                }
            }
        }
    }

    internal fun mikaAction(run: MikaPhoneRun, windowId: Int, node: AccessibilityNodeInfo?, action: Int,
        arguments: Bundle? = null,
    ): ActionResult {
        val window = mikaWindow(run)
        if (node == null && backgroundDisplay != null) return ActionResult.Failed("use_visible_back_control")
        if (window.id != windowId || node != null &&
            (!node.refresh() || node.windowId != windowId || node.packageName?.toString() != grant?.target ||
                !node.isVisibleToUser || !node.isEnabled || node.isPassword || node.isAccessibilityDataSensitive)
        ) return ActionResult.Failed("stale_snapshot")
        val session = checkNotNull(grant)
        session.consume(SystemClock.elapsedRealtime(), session.target,
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked, 1)
        val accepted = if (node == null) performGlobalAction(action) else node.performAction(action, arguments)
        run.recordDispatch(if (node == null) "global_$action" else "node_$action", window.displayId, accepted)
        return if (accepted) ActionResult.Ok() else ActionResult.Failed("action_rejected")
    }

    /**
     * Mika 看图用的这一屏截图：只截目标窗口（不含浮窗），尺寸与窗口边界一致。
     * 受保护页面、尺寸不符或系统拒绝时返回 null，由核心按「读不到画面」处理，不伪造空白图。
     */
    @RequiresApi(34)
    internal suspend fun mikaScreenshot(run: MikaPhoneRun, expectedWindow: Int): ByteArray? =
        readMikaWindowImage(run, expectedWindow, ::encodePng)

    @RequiresApi(34)
    internal suspend fun <T : Any> readMikaWindowImage(run: MikaPhoneRun, expectedWindow: Int,
        read: (Bitmap) -> T?,
    ): T? = withContext(Dispatchers.Main.immediate) {
        val window = mikaWindow(run)
        if (window.id != expectedWindow) return@withContext null
        val windowBounds = Rect().also(window::getBoundsInScreen)
        val bounds = mikaBounds(window)
        if (bounds.isEmpty || windowBounds.width().toLong() * windowBounds.height() > 8_000_000) return@withContext null
        val display = backgroundDisplay
        val agent = display?.agentDisplay
        if (display != null && agent != null && display.id == window.displayId && sessionWindows().none { other ->
                other.id != window.id && other.layer >= window.layer &&
                    Rect.intersects(bounds, Rect().also(other::getBoundsInScreen))
            }) {
            val frameSince = maxOf(display.launchedAtNanos, mikaFrameSinceNanos)
            val image = agent.latestFrameBitmap(frameSince)
            if (image != null) {
                try {
                    val current = mikaWindow(run)
                    if (current.id == expectedWindow && mikaBounds(current) == bounds &&
                        Rect(0, 0, image.width, image.height).contains(bounds)) {
                        val crop = Bitmap.createBitmap(image, bounds.left, bounds.top, bounds.width(), bounds.height())
                        try {
                            if (!FrameMath.isBlack(crop.width, crop.height, crop::getPixel)) {
                                if (!mikaFrameReadLogged) {
                                    android.util.Log.i("ClawMateAgentDisplay", "agent_frame_read display=${display.id}")
                                    mikaFrameReadLogged = true
                                }
                                return@withContext read(crop)
                            }
                        } finally {
                            if (crop !== image) crop.recycle()
                        }
                    }
                } finally { image.recycle() }
            }
        }
        val output = CompletableDeferred<T?>()
        val windowId = window.id
        if (display == null) {
            val remaining = lastWindowScreenshotAt + 450 - SystemClock.elapsedRealtime()
            if (remaining > 0) delay(remaining)
            if (mikaWindow(run).id != expectedWindow) return@withContext null
            lastWindowScreenshotAt = SystemClock.elapsedRealtime()
        }
        takeScreenshotOfWindow(windowId, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                if (!output.isActive) {
                    result.hardwareBuffer.close()
                    return
                }
                output.complete(runCatching {
                    readMikaScreenshot(result, run, windowBounds, bounds, windowId, read)
                }.getOrNull())
            }

            override fun onFailure(errorCode: Int) {
                output.complete(null)
            }
        })
        try { withTimeoutOrNull(6_000) { output.await() } } finally { output.cancel() }
    }

    private fun <T : Any> readMikaScreenshot(result: ScreenshotResult, run: MikaPhoneRun,
        windowBounds: Rect, bounds: Rect, windowId: Int, read: (Bitmap) -> T?,
    ): T? {
        val buffer = result.hardwareBuffer
        try {
            val current = mikaWindow(run)
            if (current.id != windowId || Rect().also(current::getBoundsInScreen) != windowBounds ||
                mikaBounds(current) != bounds) return null
            val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return null
            try {
                val software = hardware.copy(Bitmap.Config.ARGB_8888, false) ?: return null
                try {
                    if (software.width != windowBounds.width() || software.height != windowBounds.height()) return null
                    if (bounds == windowBounds) return read(software)
                    val crop = Bitmap.createBitmap(software, bounds.left - windowBounds.left,
                        bounds.top - windowBounds.top, bounds.width(), bounds.height())
                    return try { read(crop) } finally { crop.recycle() }
                } finally {
                    software.recycle()
                }
            } finally {
                hardware.recycle()
            }
        } finally {
            buffer.close()
        }
    }

    private fun encodePng(bitmap: Bitmap): ByteArray? = try {
        java.io.ByteArrayOutputStream().use { out ->
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) out.toByteArray() else null
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Mika 的坐标手势：点是目标窗口内的像素（与读屏快照同一坐标系），这里加上窗口原点并夹在可操作区域内。
     * 与手动控制共用会话额度（一次手势算一次动作）；窗口变了、点被浮窗盖住或不在内容区域时不执行。
     */
    @RequiresApi(34)
    internal suspend fun mikaGesture(run: MikaPhoneRun, expectedWindow: Int?, paths: List<List<Pair<Int, Int>>>,
        durationMs: Long,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        val window = mikaWindow(run)
        if (expectedWindow != null && window.id != expectedWindow) return@withContext ActionResult.Failed("stale_snapshot")
        val bounds = mikaBounds(window)
        if (bounds.width() <= 0 || bounds.height() <= 0) return@withContext ActionResult.Failed("no_window")
        val safe = safeBounds(bounds)
        val covered = Rect()
        if (panel != null && window.displayId == android.view.Display.DEFAULT_DISPLAY) {
            val position = IntArray(2)
            panel?.getLocationOnScreen(position)
            covered.set(position[0], position[1], position[0] + (panel?.width ?: 0), position[1] + (panel?.height ?: 0))
        }
        val strokes = ArrayList<GestureDescription.StrokeDescription>(paths.size)
        for (points in paths) {
            if (points.size < 2 || points.size > 32) return@withContext ActionResult.Failed("invalid_gesture")
            val pixels = points.map { (rawX, rawY) ->
                if (rawX !in 0 until bounds.width() || rawY !in 0 until bounds.height()) {
                    return@withContext ActionResult.Failed("outside_app_area")
                }
                val x = bounds.left + rawX
                val y = bounds.top + rawY
                if (!safe.contains(x, y)) return@withContext ActionResult.Failed("outside_app_area")
                if (!covered.isEmpty && covered.contains(x, y)) return@withContext ActionResult.Failed("covered_by_panel")
                x.toFloat() to y.toFloat()
            }
            val path = Path().apply {
                moveTo(pixels.first().first, pixels.first().second)
                if (pixels.size == 2 && pixels[0] == pixels[1]) {
                    // 单点点按也要有一段路径，系统才认这是手势。
                    lineTo(pixels.first().first + 0.5f, pixels.first().second + 0.5f)
                } else {
                    pixels.drop(1).forEach { (x, y) -> lineTo(x, y) }
                }
            }
            strokes += GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(40, 5_000))
        }
        if (strokes.isEmpty()) return@withContext ActionResult.Failed("invalid_gesture")
        val session = checkNotNull(grant)
        session.consume(SystemClock.elapsedRealtime(), session.target,
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked, 1)
        val display = backgroundDisplay?.takeIf { it.id == window.displayId }
        val endpoints = paths.singleOrNull()?.takeIf { it.size == 2 }
        if (display != null && endpoints != null) {
            val (from, to) = endpoints.map { (x, y) -> bounds.left + x to bounds.top + y }
            val accepted = withContext(Dispatchers.IO) {
                runCatching { display.touch(from, to, durationMs.coerceIn(40, 5_000).toInt()) }.getOrDefault(false)
            }
            run.recordDispatch("adb_touch", display.id, accepted)
            return@withContext if (accepted) ActionResult.Ok() else ActionResult.Failed("adb_input_rejected")
        }
        val finished = CompletableDeferred<Boolean>()
        val gesture = GestureDescription.Builder().setDisplayId(window.displayId)
            .also { builder -> strokes.forEach(builder::addStroke) }.build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (finished.isActive) finished.complete(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (finished.isActive) finished.complete(false)
            }
        }, null)
        run.recordDispatch("gesture", window.displayId, accepted)
        if (!accepted) return@withContext ActionResult.Failed("gesture_rejected")
        when (withTimeoutOrNull(durationMs.coerceIn(40, 5_000) + 3_000) { finished.await() }) {
            true -> ActionResult.Ok()
            false -> ActionResult.Failed("gesture_cancelled")
            null -> ActionResult.Failed("gesture_timeout")
        }
    }

    /** 任务运行中补一句话：交给 Mika 的 RunInbox，在下一步之前读到，不另开任务。 */
    private fun promptMikaSteer(run: MikaPhoneRun) {
        val input = EditText(this).apply {
            hint = "补充要求或更正；任务会在下一步之前读到"
            maxLines = 4
            setTextColor(getColor(com.clawmate.platform.R.color.clawmate_dialog_text))
            setHintTextColor(getColor(com.clawmate.platform.R.color.clawmate_dialog_secondary))
        }
        overlayDialog(AlertDialog.Builder(this, com.clawmate.platform.R.style.ClawMateDialog)
            .setTitle("补充任务指令")
            .setMessage("这句话接在当前任务后面，不会另开新任务。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("发送") { _, _ ->
                val text = input.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    val receipt = run.inbox.steer("steer-" + System.currentTimeMillis(), text.take(2000))
                    lastStatus = if (receipt == com.wangzan101.mika.core.run.InputReceipt.Accepted) {
                        "已插话：" + text.take(40)
                    } else {
                        "任务已结束，未发送插话"
                    }
                    Toast.makeText(this, lastStatus, Toast.LENGTH_SHORT).show()
                }
            }, secure = true)
    }

    private fun requireTargetOffMainScreen(target: String) {
        check(windowsOnAllDisplays.get(android.view.Display.DEFAULT_DISPLAY).orEmpty().none {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName?.toString() == target
        }) {
            "目标应用正在主屏使用，请先离开该应用"
        }
    }

    private fun collectPages(
        maxPages: Int,
        direction: CollectionDirection = CollectionDirection.DOWN,
    ) {
        check(Build.VERSION.SDK_INT >= 34 && collectOnly)
        val window = currentWindow()
        val windowId = window.id
        val bounds = Rect().also(window::getBoundsInScreen)
        val target = checkNotNull(grant).target
        val label = targetLabel
        val turn = epoch
        busy = true
        val job = collectionScope.launch(start = CoroutineStart.LAZY) {
            try {
                val (record) = withTimeout(15_000) {
                    readCollection(windowId, bounds, target, label, maxPages, direction) {}
                }
                if (turn != epoch) return@launch
                if (record.lines.isEmpty()) {
                    busy = false
                    lastStatus = "当前页没有可采集的无障碍文字"
                    Toast.makeText(this@GuiControlService, lastStatus, Toast.LENGTH_LONG).show()
                    return@launch
                }
                saveCollection(record, turn, windowId, bounds) { saved ->
                    if (saved && turn == epoch) {
                        stop("已保存到本机采集记录：$label")
                    }
                }
            } catch (_: TimeoutCancellationException) {
                if (turn == epoch) stop("采集超时，未保存采集内容")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (turn == epoch) stop(failure.message ?: "采集已停止，请在目标页面重试")
            } finally {
                if (turn == epoch) collectionJob = null
            }
        }
        collectionJob = job
        job.start()
    }

    /**
     * 手动采集端口：读当前会话窗口，只开放读屏与滚动。
     * 采集不点、不输入、不返回，避免“采集”变成看不见的界面操作。
     */
    @RequiresApi(34)
    private inner class CollectionScreenPort(private val target: String) : ScreenPort {
        private var sequence = 0
        private var previous: MikaFrame? = null

        private fun readFrame(): MikaFrame {
            clearCache()
            val window = currentWindow(allowInputMethod = true)
            val bounds = Rect().also(window::getBoundsInScreen)
            val root = checkNotNull(window.root) { "无法读取目标窗口" }
            return readMikaFrame(root, bounds, target, "p" + ++sequence)
        }

        override suspend fun snapshot() = readFrame().also { previous = it }.screen
        override suspend fun peek() = readFrame().screen
        override suspend fun screenshotPng(): ByteArray? = null
        override suspend fun listApps() = listOf(target to targetLabel)

        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult {
            val frame = previous ?: readFrame()
            if (snapshotId != null && snapshotId != frame.screen.snapshotId) return ActionResult.Failed("stale_snapshot")
            val scrollable = frame.nodes.filter { it.description.scrollable }
            val node = (if (ref != null) scrollable.firstOrNull { it.description.ref == ref } else scrollable.firstOrNull())
                ?: return ActionResult.Failed("no_scrollable")
            val window = currentWindow(allowInputMethod = true)
            if (window.id != frame.window) return ActionResult.Failed("stale_snapshot")
            val bounds = Rect().also(window::getBoundsInScreen)
            val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            return if (performCollectionAction(node.node, window.id, bounds, action)) ActionResult.Ok()
            else ActionResult.Failed("scroll_rejected")
        }

        override suspend fun waitStable(timeoutMs: Long): Boolean {
            val first = peek()
            delay(timeoutMs.coerceIn(0, 260))
            return first.elements == peek().elements
        }

        override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Failed("collect_only")
        override suspend fun tapXY(x: Int, y: Int) = ActionResult.Failed("collect_only")
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Failed("collect_only")
        override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Failed("collect_only")
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Failed("collect_only")
        override suspend fun back() = ActionResult.Failed("collect_only")
        override suspend fun pressKey(keyCode: Int) = ActionResult.Failed("collect_only")
        override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Failed("collect_only")
    }

    /**
     * 用 Mika 内核的 `phone_collect` 读取当前页及后续页：
     * 同一套工具、同一套去重与停止条件，结果写入本机采集记录。
     */
    private fun collectWithMika(maxPages: Int, direction: CollectionDirection, status: TextView) {
        check(Build.VERSION.SDK_INT >= 34 && collectOnly)
        val window = currentWindow()
        val windowId = window.id
        val bounds = Rect().also(window::getBoundsInScreen)
        val target = checkNotNull(grant).target
        val label = targetLabel
        val turn = epoch
        busy = true
        status.text = "正在读取页面…"
        val job = collectionScope.launch(start = CoroutineStart.LAZY) {
            try {
                val collected = withTimeout(45_000) {
                    toolDispatcher(CollectionScreenPort(target)).collectPages(
                        direction = direction.name.lowercase(),
                        pages = maxPages,
                        maxItems = 300,
                    )
                }
                if (turn != epoch) return@launch
                val lines = MikaCollect.lines(collected.text)
                if (lines.isEmpty()) {
                    busy = false
                    lastStatus = "没有读到可采集的文字（${collected.stoppedBecause}）"
                    status.text = lastStatus
                    Toast.makeText(this@GuiControlService, lastStatus, Toast.LENGTH_LONG).show()
                    return@launch
                }
                val partial = collected.truncated || collected.stoppedBecause !in setOf("page_limit", "item_limit")
                val record = GuiCollection(
                    target, "$label · 页面采集", System.currentTimeMillis(), lines,
                    partial = partial, pages = collected.pages.coerceAtLeast(1),
                )
                status.text = "已读取 ${record.pages} 页 · ${lines.size} 条"
                saveCollection(record, turn, windowId, bounds) { saved ->
                    if (saved) {
                        runCatching {
                            MikaRunLog.append(this@GuiControlService, MikaRunLog.record(
                                "collect", target, label, "", "success",
                                pages = record.pages, items = lines.size, note = collected.stoppedBecause,
                            ))
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                if (turn == epoch) {
                    stop("采集超时，未保存采集内容")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (turn == epoch) {
                    stop(failure.message ?: "采集已停止，请在目标页面重试")
                }
            } finally {
                if (turn == epoch) {
                    collectionJob = null
                    busy = false
                }
            }
        }
        collectionJob = job
        job.start()
    }

    @RequiresApi(34)
    private suspend fun readCollection(
        windowId: Int, bounds: Rect, target: String, label: String, maxPages: Int,
        direction: CollectionDirection, onPage: (Int) -> Unit,
    ): Pair<GuiCollection, String?> {
        var page = readCollectionPage(windowId, bounds, target, label, direction.takeIf { maxPages > 1 })
        val first = page.record
        if (first.lines.isNotEmpty()) onPage(1)
        if (maxPages == 1 || first.lines.isEmpty()) return first to null

        val accumulator = GuiCollectionAccumulator()
        accumulator.append(first)
        val initialScrollNode = page.scrollNode
        var end = "已达到本次采集的 $maxPages 页上限"
        while (accumulator.pages < maxPages) {
            if (accumulator.truncated || !accumulator.hasCapacity) {
                end = "已达到本次文字读取上限"
                break
            }
            val node = page.scrollNode
            if (node == null || node != initialScrollNode || !scrollCollection(node, windowId, bounds, target, direction)) {
                end = "没有可继续滚动的唯一目标区域"
                break
            }
            delay(1_050)
            page = readCollectionPage(windowId, bounds, target, label, direction)
            if (!accumulator.append(page.record)) {
                end = if (accumulator.truncated) "已达到本次文字读取上限" else "翻页后没有新的可采集文字"
                break
            }
            onPage(accumulator.pages)
        }
        return accumulator.record(first, incomplete = true) to end
    }

    @RequiresApi(34)
    private suspend fun readCollectionPage(
        windowId: Int, bounds: Rect, target: String, label: String, scroll: CollectionDirection?,
    ): GuiCollectionPage {
        checkCollectionCapture(windowId, bounds)
        return inspectCollectionPage(windowId, bounds, target, label, scroll)
    }

    @RequiresApi(34)
    private suspend fun inspectCollectionPage(
        windowId: Int, bounds: Rect, target: String, label: String, scroll: CollectionDirection?,
    ): GuiCollectionPage {
        // A scroll may change only child nodes while leaving the active window ID unchanged.
        clearCache()
        val root = checkNotNull(collectionWindow(windowId, bounds).root) { "无法读取目标页面" }
        val area = safeBounds(bounds)
        val page = withContext(Dispatchers.IO) {
            GuiCollection.read(this, root, area, target, label, scroll)
        }
        collectionWindow(windowId, bounds)
        return page
    }

    @RequiresApi(34)
    private suspend fun checkCollectionCapture(windowId: Int, bounds: Rect) {
        captureCollectionFrame(windowId, bounds).recycle()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @RequiresApi(34)
    private suspend fun captureCollectionFrame(windowId: Int, bounds: Rect): Bitmap {
        delay((captureAt + 1_050 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        collectionWindow(windowId, bounds)
        return suspendCancellableCoroutine { ready ->
            screenshot { image, capturedBounds, capturedWindow ->
                if (capturedWindow != windowId || capturedBounds != bounds) {
                    image.recycle()
                    error("采集前窗口已变化")
                }
                if (ready.isActive) ready.resume(image) { image.recycle() } else image.recycle()
            }
        }
    }

    private fun collectionWindow(windowId: Int, bounds: Rect): AccessibilityWindowInfo =
        currentWindow().also { window ->
            check(window.id == windowId && Rect().also(window::getBoundsInScreen) == bounds) {
                "采集期间窗口已变化，请重新采集"
            }
        }

    private fun authorizeCollectionAction(windowId: Int, bounds: Rect): AccessibilityWindowInfo {
        val window = collectionWindow(windowId, bounds)
        val session = checkNotNull(grant)
        session.consume(SystemClock.elapsedRealtime(), session.target,
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked, 1)
        return window
    }

    @RequiresApi(34)
    private fun performCollectionAction(
        node: AccessibilityNodeInfo, windowId: Int, bounds: Rect, action: Int,
        eligible: (AccessibilityNodeInfo) -> Boolean = { true },
    ): Boolean {
        if (node.windowId != windowId || !node.refresh() || !node.isVisibleToUser || !node.isEnabled ||
            node.isPassword || node.isAccessibilityDataSensitive ||
            node.packageName?.toString() != grant?.target || !eligible(node)) return false
        authorizeCollectionAction(windowId, bounds)
        return node.performAction(action)
    }

    @RequiresApi(34)
    private fun scrollCollection(
        node: AccessibilityNodeInfo, windowId: Int, bounds: Rect, target: String, direction: CollectionDirection,
    ): Boolean {
        collectionWindow(windowId, bounds)
        return performCollectionAction(node, windowId, bounds, direction.action.id) {
            it.canScrollCollection(target, safeBounds(bounds), direction)
        }
    }

    private suspend fun saveCollection(record: GuiCollection, turn: Int, windowId: Int, bounds: Rect,
        onDismiss: (Boolean) -> Unit = {},
    ): Boolean {
        val results = CollectionResults()
        val saved = results.save(this, record) {
            check(turn == epoch) { "采集会话已结束" }
            collectionWindow(windowId, bounds)
        }
        if (turn == epoch) busy = false
        if (saved) lastStatus = "已保存到本机采集记录：${record.displaySourceLabel}"
        onDismiss(saved)
        return saved
    }
    private fun screenshot(receive:(Bitmap,Rect,Int)->Unit) {
        check(Build.VERSION.SDK_INT>=34)
        check(SystemClock.elapsedRealtime()-captureAt>=1000) { "截图过于频繁，请稍后重试" }
        captureAt=SystemClock.elapsedRealtime()
        val window=currentWindow();val bounds=Rect().also{window.getBoundsInScreen(it)};val turn=epoch;val windowId=window.id
        check(bounds.width()>0 && bounds.height()>0 && bounds.width().toLong()*bounds.height()<=8000000)
        takeScreenshotOfWindow(windowId,mainExecutor,object:TakeScreenshotCallback {
            override fun onSuccess(result:ScreenshotResult) {
                var image:Bitmap?=null
                try {
                    val buffer=result.hardwareBuffer
                    try{val hardware=Bitmap.wrapHardwareBuffer(buffer,result.colorSpace) ?: error("截图内容不可读");try{image=hardware.copy(Bitmap.Config.ARGB_8888,false)}finally{hardware.recycle()}}finally{buffer.close()}
                    check(turn==epoch && currentWindow().id==windowId) { "截图期间窗口已变化" }
                    val latest=Rect().also{currentWindow().getBoundsInScreen(it)}
                    check(latest==bounds && image!!.width==bounds.width() && image!!.height==bounds.height()) { "窗口尺寸已变化或坐标不匹配" }
                    receive(checkNotNull(image),bounds,windowId);image=null
                }catch(failure:Exception){if(turn==epoch)stop(failure.message ?: "截图失败，控制已停止")}
                finally{image?.recycle()}
            }
            override fun onFailure(errorCode:Int){if(turn==epoch)stop("窗口截图被系统拒绝（$errorCode），请检查是否为受保护页面")}
        })
    }
    private fun fingerprint(bitmap:Bitmap):String {
        val digest=MessageDigest.getInstance("SHA-256");val row=IntArray(bitmap.width);val bytes=ByteArray(bitmap.width*4)
        for(y in 0 until bitmap.height){bitmap.getPixels(row,0,bitmap.width,0,y,bitmap.width,1)
            row.forEachIndexed{x,pixel->for(i in 0..3)bytes[x*4+i]=(pixel ushr (i*8)).toByte()};digest.update(bytes)}
        return digest.digest().joinToString(""){"%02x".format(it)}
    }
    private data class ManualFrame(val id: Int, val bounds: Rect, val hash: String)

    private fun manualScreenshot(receive: (Bitmap, Rect, Int) -> Unit) {
        busy = true
        val turn = epoch
        val delay = (1000L - (SystemClock.elapsedRealtime() - captureAt)).coerceAtLeast(0L)
        handler.postDelayed({
            if (turn == epoch) runCatching { screenshot(receive) }.onFailure { stop(it.message ?: "无法读取目标窗口") }
        }, delay)
    }

    private fun capturePreview() {
        manualScreenshot { image,bounds,windowId ->
            val originalHash=fingerprint(image)
            preview?.recycle();preview=image
            val scale=minOf(1.0,1280.0/maxOf(image.width,image.height))
            val display=Bitmap.createScaledBitmap(image,maxOf(1,(image.width*scale).toInt()),maxOf(1,(image.height*scale).toInt()),true)
            val view=ImageView(this).apply{setImageBitmap(display);adjustViewBounds=true;scaleType=ImageView.ScaleType.FIT_CENTER;minimumHeight=300;contentDescription="跨应用本机截图预览"}
            val dialogValue=overlayDialog(AlertDialog.Builder(this, com.clawmate.platform.R.style.ClawMateDialog).setTitle("本机截图：$targetLabel").setMessage("点按预览选择位置，再确认执行。")
                .setView(view).setNegativeButton("关闭"){_,_->busy=false})
            dialogValue.setOnDismissListener{if(display!==image && !display.isRecycled)display.recycle();if(preview===image){preview=null;if(!image.isRecycled)image.recycle()};busy=false}
            view.setOnTouchListener { v,event ->
                if(event.action==MotionEvent.ACTION_UP) {
                    runCatching {
                        val point=GuiControlSession.mapPoint(event.x,event.y,v.width,v.height,image.width,image.height)
                        val click=point.first+bounds.left to point.second+bounds.top
                        val turn=epoch;dialogValue.dismiss();busy=true
                        handler.postDelayed({if(turn==epoch)runCatching{confirmGesture("点按 (${click.first.toInt()}, ${click.second.toInt()})",click,ManualFrame(windowId,bounds,originalHash))}.onFailure{stop(it.message ?: "点按已取消")}},1100)
                    }.onFailure{android.widget.Toast.makeText(this,it.message ?: "请选择截图中的位置",android.widget.Toast.LENGTH_SHORT).show()}
                };true
            }
        }
    }
    private fun confirmGesture(action:String,point:Pair<Float,Float>?,expected:ManualFrame?=null) {
        manualScreenshot { image,bounds,windowId ->
            val hash = fingerprint(image)
            image.recycle()
            val turn=epoch
            if (expected != null && (expected.hash != hash || expected.id != windowId || expected.bounds != bounds)) {
                stop("预览后画面已变化，未执行点按；请重新开启会话")
                return@manualScreenshot
            }
            overlayDialog(AlertDialog.Builder(this, com.clawmate.platform.R.style.ClawMateDialog).setTitle("确认本次操作？").setMessage("仅对 $targetLabel 执行：$action。请确认当前页面和位置。切换应用或画面变化将拒绝执行。")
                .setNegativeButton("取消"){_,_->busy=false}.setPositiveButton("确认执行"){_,_->
                    // Allow screenshot interval to elapse; never reuse a confirmation
                    // after a session/window change. The fresh image excludes overlays.
                    handler.postDelayed({
                        if(turn!=epoch)return@postDelayed
                        runCatching { screenshot freshShot@ { fresh,current,id ->
                            val matches=id==windowId && current==bounds && fingerprint(fresh)==hash;fresh.recycle()
                            if(!matches){stop("确认期间画面已变化，未执行动作；请重新开启会话");return@freshShot}
                            dispatch(action,point,bounds)
                        }}.onFailure{stop(it.message ?: "操作已取消")}
                    },1100)
                })
        }
    }
    private fun dispatch(action:String,point:Pair<Float,Float>?,bounds:Rect) {
        val window=currentWindow();val current=Rect().also{window.getBoundsInScreen(it)};check(current==bounds)
        val safe=safeBounds(bounds)
        val session=checkNotNull(grant)
        if(action=="返回"){session.consume(SystemClock.elapsedRealtime(),session.target,true,1);check(performGlobalAction(GLOBAL_ACTION_BACK)){"系统拒绝返回"};busy=false;lastStatus="已请求返回；不代表业务任务成功";return}
        val overlay=Rect();panel?.let{val position=IntArray(2);it.getLocationOnScreen(position);overlay.set(position[0],position[1],position[0]+it.width,position[1]+it.height)}
        val path=Path()
        if(point!=null){check(safe.contains(point.first.toInt(),point.second.toInt())){"目标位置不在应用内容区域，未执行动作"};check(!overlay.contains(point.first.toInt(),point.second.toInt())){"目标位置被控制面板遮挡，未执行动作"};path.moveTo(point.first,point.second)}
        else {val x=bounds.exactCenterX();val top=bounds.top+bounds.height()*0.3f;val bottom=bounds.top+bounds.height()*0.7f
            check(safe.contains(x.toInt(),top.toInt()) && safe.contains(x.toInt(),bottom.toInt())){"滑动路径不在应用内容区域"}
            check(!(x>=overlay.left && x<overlay.right && top<overlay.bottom && bottom>overlay.top)){"滑动路径被控制面板遮挡，未执行动作"}
            if(action=="向上滑动"){path.moveTo(x,bottom);path.lineTo(x,top)}else{check(action=="向下滑动");path.moveTo(x,top);path.lineTo(x,bottom)}}
        session.consume(SystemClock.elapsedRealtime(),session.target,true,1)
        busy=true
        val turn=epoch
        check(dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path,0,if(point==null)400 else 80)).build(),object:GestureResultCallback(){
            override fun onCompleted(gestureDescription:GestureDescription?){if(turn==epoch){busy=false;lastStatus="系统确认手势完成；不代表业务任务成功"}}
            override fun onCancelled(gestureDescription:GestureDescription?){if(turn==epoch)stop("系统取消了手势")}
        },handler)){"系统拒绝手势"}
    }
}
