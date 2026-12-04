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
import com.clawmate.app.task.runner.GUI_DIAGNOSTICS
import com.clawmate.app.task.runner.RunStatus
import com.clawmate.app.task.runner.WorkflowStepDiagnosticException
import com.clawmate.platform.display.BackgroundDisplay
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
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
import kotlinx.serialization.json.JsonObject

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
    private val collectOnly: Boolean get() = activeRequest?.task != GuiControlTask.ManualControl && (mikaRun == null || mikaRun?.publicAction != null)
    private val collectionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectionJob: Job? = null
    private val weiboRun get() = (mikaRun?.publicAction as? PublicWorkflowAction.Board)?.run
    private val xhsRun get() = (mikaRun?.publicAction as? PublicWorkflowAction.Notes)?.run
    private val pageRun get() = (activeRequest?.task as? GuiControlTask.Pages)?.run
    private val mikaRun get() = (activeRequest?.task as? GuiControlTask.Mika)?.run
    private var foregroundCollection: ForegroundCollectionWindow? = null
    private var backgroundDisplay: BackgroundDisplay? = null
    private var mikaWindowMissingSince: Long? = null
    private var mikaUiEventAt = 0L
    private var mikaFrameSinceNanos = 0L
    private var mikaFrameReadLogged = false
    private var lastWindowScreenshotAt = 0L
    private var xhsCandidate: Pair<Int, Rect>? = null
    private var xhsCandidateSince = 0L
    private var checkingLaunchAd = false
    private var lastSkipAt = 0L
    private var readingWeiboStory = false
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
                        currentWindow(allowInputMethod = mikaRun != null || pageRun?.awaitingPage == true && !busy)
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
                            backgroundDisplay != null && mikaRun?.workflow?.collection != null ->
                                "目标应用尚未进入可读取页面，请在目标应用中检查首次设置、登录或系统权限后重试"
                            backgroundDisplay != null -> "后台屏未在时限内打开已确认的页面"
                            weiboRun != null -> "微博榜单未在时限内打开"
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
    private var betweenSteps: MikaWorkflowSession? = null
    private var retentionNumber = 0L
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
        val steer = if (mika != null && mika.publicAction == null && mika.workflow?.collection == null) {
            { mikaRun?.let(::promptMikaSteer); Unit }
        } else null
        val card = MikaDisplayCard(this, targetLabel, frames, collectionScope,
            mika?.workflow?.previewState ?: MikaPreviewState(zoomed = true, hidden = false),
            mika?.recordPreview == true, steer) {
            if (activeRequest != null) stop("用户停止采集") else betweenSteps?.close()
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
        if (betweenSteps != null) {
            removeIdleWindow()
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
        betweenSteps?.close()
        betweenSteps = null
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
        val weibo = weiboRun
        val xhs = xhsRun
        if ((weibo != null || xhs != null) && Build.VERSION.SDK_INT >= 33) clearCache()
        val visible = try {
            sessionWindows()
        } catch (failure: IllegalStateException) {
            stop(failure.message ?: "采集窗口已断开")
            return
        }
        if (Build.VERSION.SDK_INT >= 34 && backgroundDisplay != null &&
            (weibo != null || xhs != null || mikaRun?.workflow?.collection != null)) {
            val top = visible.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.maxByOrNull { it.layer }
            if (top?.root?.packageName?.toString() in setOf("com.android.permissioncontroller", "com.google.android.permissioncontroller")) {
                stop("目标应用正在请求系统权限，请先在目标应用中自行处理后重试")
                return
            }
        }
        val candidate = targetWindow(visible, target)
        val root = candidate?.root
        if (candidate == null || root == null || root.packageName?.toString() != target) {
            weibo?.windowReady(null, SystemClock.elapsedRealtime())
            xhsCandidate = null
            return
        }
        try {
            if (checkingLaunchAd && Build.VERSION.SDK_INT >= 34 && dismissStartupAd(candidate, root, target)) return
            if (weibo != null && Build.VERSION.SDK_INT >= 34) {
                val bounds = Rect().also(candidate::getBoundsInScreen)
                val tabs = WeiboGuiWorkflow.boardTabs(root, safeBounds(bounds))
                // A warm task can briefly expose its old rank window before the link creates a new one.
                if (!weibo.windowReady(if (tabs.isEmpty()) null else candidate.id to bounds, SystemClock.elapsedRealtime())) return
            }
            if (xhs != null && Build.VERSION.SDK_INT >= 34) {
                if (!xhs.observeDisplay(candidate.displayId)) return
                val bounds = Rect().also(candidate::getBoundsInScreen)
                val area = safeBounds(bounds)
                val ready = if (xhs.localPolicy || xhs.search.category != null) {
                    XhsGuiWorkflow.tabs(root, area, xhs.keyword).isNotEmpty()
                } else !XhsGuiWorkflow.page(root, area, xhs.keyword)?.excerpts.isNullOrEmpty()
                val next = if (ready) candidate.id to bounds else null
                val now = SystemClock.elapsedRealtime()
                if (!ready && !xhs.linkRetried && armedUntil - now < 14_000 &&
                    currentWindow().id == candidate.id && root.findAccessibilityNodeInfosByText("首页").any {
                        it.packageName?.toString() == target && it.isVisibleToUser &&
                            (it.text?.toString() == "首页" || it.contentDescription?.toString()?.contains("首页") == true)
                    }) {
                    // Some warm launches show the client home first. Replay only the approved URI on its display.
                    xhs.linkRetried = true
                    val display = checkNotNull(backgroundDisplay)
                    collectionScope.launch(Dispatchers.IO) { runCatching { display.reopenLink() } }
                }
                if (next == null || next != xhsCandidate) {
                    xhsCandidate = next
                    xhsCandidateSince = now
                    return
                }
                if (now - xhsCandidateSince < 900) return
            }
            currentWindow(allowInputMethod = pageRun != null || mikaRun != null)
            showPanel()
        } catch (_: Exception) { /* short launch grace only */ }
    }
    @RequiresApi(34)
    private fun dismissStartupAd(window: AccessibilityWindowInfo, root: AccessibilityNodeInfo, target: String): Boolean {
        val bounds = Rect().also(window::getBoundsInScreen)
        if (bounds.isEmpty) return false
        val nodes = listOf("跳过", "关闭广告", "Skip").flatMap { root.findAccessibilityNodeInfosByText(it).orEmpty() }.distinct()
        val button = nodes.singleOrNull { node ->
            val box = Rect().also(node::getBoundsInScreen)
            node.isVisibleToUser && node.isEnabled && !node.isEditable && !node.isPassword && !node.isAccessibilityDataSensitive &&
                node.packageName?.toString() == target && listOf(node.text, node.contentDescription).any { CollectionSplash.isSkip(it.toString()) } &&
                CollectionSplash.inCorner((box.left - bounds.left) * 999 / bounds.width(), (box.top - bounds.top) * 999 / bounds.height(),
                    (box.right - bounds.left) * 999 / bounds.width(), (box.bottom - bounds.top) * 999 / bounds.height())
        } ?: return false
        if (runCatching { collectionWindow(window.id, bounds) }.isFailure) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastSkipAt < 1000) return true
        lastSkipAt = now
        if (button.isClickable && performCollectionAction(button, window.id, bounds, AccessibilityNodeInfo.ACTION_CLICK)) {
            displayCard?.status?.text = "正在跳过开屏广告"
        }
        // Non-clickable countdowns disappear on their own. The normal launch deadline still applies.
        return true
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
                    display = if (request.task is GuiControlTask.Mika) {
                        request.task.run.workflow?.takeDisplay(request.target, required = request.task.run.workflowAction != null)
                            ?: BackgroundDisplay.openForAgent(this@GuiControlService, request.launch,
                                detailedText = request.target == AccountCollectionPage.ELE.pkg && request.task.run.workflow?.collection != null)
                    } else BackgroundDisplay.openForAgent(this@GuiControlService, request.launch)
                }
                check(connected === this && pendingStart === request) { "采集已停止或无障碍服务已断开" }
                checkForeground()
                requireTargetOffMainScreen(request.target)
            }
            val now = SystemClock.elapsedRealtime()
            grant = GuiControlSession(request.target, now,
                (request.task as? GuiControlTask.Mika)?.run?.budgetMs ?: 120_000,
                if (request.task is GuiControlTask.Mika) Int.MAX_VALUE else 20)
            (request.task as? GuiControlTask.Mika)?.run?.workflow?.displayId = display?.id ?: 0
            activeRequest = request
            mikaActivityName = null
            pendingStart = null
            backgroundDisplay = display
            display = null
            checkingLaunchAd = backgroundDisplay != null && (weiboRun != null || xhsRun != null ||
                mikaRun?.let { it.openOnly && it.workflow?.collection != null } == true)
            lastSkipAt = 0L
            backgroundDisplay?.let(::attachDisplayCard)
            weiboRun?.let { it.begin(it.steps.first(), checkNotNull(backgroundDisplay).id) }
            armedUntil = now + if (collectOnly || mikaRun != null) 20_000 else 5_000
            lastStatus = if (useBackground) "等待后台屏打开：$targetLabel" else "等待目标应用进入前台：$targetLabel"
            if (!useBackground) {
                val isCollection = when (val task = request.task) {
                    GuiControlTask.ManualControl -> false
                    is GuiControlTask.Mika -> task.run.workflow?.collection != null
                    else -> true
                }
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
        val interruptedWeibo = weiboRun
        val interruptedXhs = xhsRun
        val interruptedPages = pageRun
        val interruptedMika = mikaRun
        val target = activeRequest?.target
        foregroundCollection?.close()
        foregroundCollection = null
        activeRequest = null
        pendingStart = null
        backgroundDisplay?.let { display ->
            val owner = interruptedMika?.workflow
            if (owner != null && interruptedMika.succeeded && target != null && reason == "手机任务已结束") {
                val generation = ++retentionNumber
                if (owner.retainDisplay(target, display) {
                    handler.post {
                        if (retentionNumber == generation) {
                            betweenSteps = null
                            refreshFloatingNotes()
                        }
                    }
                }) betweenSteps = owner
            } else display.close()
        }
        backgroundDisplay = null
        mikaWindowMissingSince = null
        mikaUiEventAt = 0L
        mikaFrameSinceNanos = 0L
        mikaFrameReadLogged = false
        xhsCandidate = null
        dialog?.dismiss();dialog=null;preview?.recycle();preview=null
        panel?.takeUnless { it === displayCard }?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        panel = null
        refreshFloatingNotes()
        lastStatus=reason
        if(active && !(interruptedMika != null && reason == "手机任务已结束") && !(interruptedMika?.openOnly == true && interruptedMika.succeeded))android.widget.Toast.makeText(this,reason,android.widget.Toast.LENGTH_LONG).show()
        interruptedWeibo?.finish(RunStatus.CANCELLED, reason)
        interruptedXhs?.finish(RunStatus.CANCELLED, reason)
        interruptedPages?.finish(RunStatus.CANCELLED, reason)
        interruptedMika?.complete("cancelled", reason)
    }
    private fun sessionWindows(): List<AccessibilityWindowInfo> {
        val display = backgroundDisplay ?: return windows
        check(display.connected) { "后台屏助手已断开" }
        return windowsOnAllDisplays.get(display.id).orEmpty()
    }

    private fun targetWindow(windows: List<AccessibilityWindowInfo>, target: String): AccessibilityWindowInfo? {
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        if (mikaRun == null && !readingWeiboStory) return apps.singleOrNull()
        if (apps.any { it.root?.packageName?.toString() != target }) return null
        return apps.maxWithOrNull(compareBy<AccessibilityWindowInfo> { it.layer }.thenBy { it.isActive })
    }

    private fun currentWindow(allowInputMethod: Boolean = false):AccessibilityWindowInfo {
        val visibleWindows=sessionWindows()
        overlayOwnership.retain(visibleWindows.filter{it.type==AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY}.map{it.id}.toSet())
        val target = grant?.target ?: error("会话已结束")
        val window = targetWindow(visibleWindows, target) ?: run {
            if ((mikaRun != null || readingWeiboStory) && visibleWindows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    .all { info -> info.root?.packageName?.toString().let { it == null || it == target } }) {
                throw MikaWindowNotReady()
            }
            error("目标窗口不可见或出现其他应用窗口，控制已停止")
        }
        val root = window.root ?: if (mikaRun != null || readingWeiboStory) throw MikaWindowNotReady() else error("无法识别目标应用窗口")
        val pkg=root.packageName?.toString().orEmpty()
        grant?.requireTarget(SystemClock.elapsedRealtime(),pkg,!getSystemService(KeyguardManager::class.java).isKeyguardLocked,1) ?: error("会话已结束")
        check(window.displayId == (backgroundDisplay?.id ?: 0)) { "目标窗口不在本次授权的屏幕" }
        if (backgroundDisplay != null) requireTargetOffMainScreen(pkg)
        val safe=safeBounds(Rect().also{window.getBoundsInScreen(it)})
        for(other in visibleWindows) {
            if(other.id==window.id)continue
            if (other.type == AccessibilityWindowInfo.TYPE_APPLICATION && other.layer < window.layer &&
                (mikaRun != null || readingWeiboStory && other.root?.packageName?.toString() == target)) continue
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
        val weibo = weiboRun
        val xhs = xhsRun
        val pages = pageRun
        val mika = mikaRun
        val display = backgroundDisplay
        if (display != null && Build.VERSION.SDK_INT >= 34) {
            val card = checkNotNull(displayCard)
            panel = card
            if (mika != null) startMikaExecution(mika, card.status)
            return
        }
        val style = if (weibo == null && xhs == null && pages == null && mika == null) null else GuiCollectionStyle(this)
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
        if (weibo != null || xhs != null) {
            status.text = "准备采集"
        } else if (pages != null) {
            status.text = "请打开要采集的页面"
            actions.addView(Button(this).apply {
                text = if (pages.plan.prompt == null) "开始读取" else "开始模型读屏"
                textSize = 12f
                setOnClickListener {
                    if (busy) return@setOnClickListener
                    if (sessionWindows().any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) {
                        status.text = "请收起键盘再开始读取"
                        return@setOnClickListener
                    }
                    runCatching { collectPages(pages.plan.pages, pages.plan.direction, pages, status) }
                        .onFailure { stop(it.message ?: "无法读取页面") }
                }
            })
            actions.addView(Button(this).apply {
                text = "采集（最多 ${pages.plan.pages} 页）"
                textSize = 12f
                setOnClickListener {
                    if (busy) return@setOnClickListener
                    if (sessionWindows().any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) {
                        status.text = "请收起键盘再开始读取"
                        return@setOnClickListener
                    }
                    runCatching { collectWithMika(pages.plan.pages, pages.plan.direction, pages, status) }
                        .onFailure { stop(it.message ?: "无法读取页面") }
                }
            })
        } else if (mika != null) {
            status.text = "正在启动手机控制"
            status.maxLines = 2
            actions.addView(requireNotNull(style).action("人工接管") { stop("自动操作已停止，现在由你操作") })
            actions.addView(requireNotNull(style).action("插话…") { promptMikaSteer(mika) })
        } else if (collectOnly) {
            button("采集当前页"){collectPages(1)}
            button("采集最多${GUI_COLLECTION_PAGE_LIMIT}页"){collectPages(GUI_COLLECTION_PAGE_LIMIT)}
            button("采集最多${GUI_COLLECTION_PAGE_LIMIT}页"){collectWithMika(GUI_COLLECTION_PAGE_LIMIT, CollectionDirection.DOWN, null, status)}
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
        pages?.advance(pages.plan.read, "已打开目标应用，等待手动定位页面")
        lastStatus=if (collectOnly) "本机采集会话进行中：$targetLabel" else "手动控制进行中：$targetLabel"
        if (mika != null && Build.VERSION.SDK_INT >= 34) {
            startMikaExecution(mika, status)
        }
    }

    @RequiresApi(34)
    private fun startMikaExecution(mika: MikaPhoneRun, status: TextView) {
        when (val action = mika.publicAction) {
            is PublicWorkflowAction.Board -> return startWeiboSteps(action.run, status)
            is PublicWorkflowAction.Notes -> return startXhsSteps(action.run, status)
            null -> Unit
        }
        collectionJob = collectionScope.launch {
            if (mika.openOnly) {
                // showPanelIfReady already checked the approved target window on this display.
                mika.complete("success", "已在虚拟屏打开 $targetLabel")
            } else {
                val flag = android.accessibilityservice.AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                val enableEditor = serviceInfo.flags and flag == 0
                try {
                    if (enableEditor) serviceInfo = serviceInfo.apply { flags = flags or flag }
                    val target = checkNotNull(grant).target
                    val port = MikaScreenPort(this@GuiControlService, mika, target, targetLabel)
                    if (mika.workflowAction != null) {
                        try {
                            val output = checkNotNull(mika.workflow).performAction(mika.workflowAction, port)
                            mika.complete("success", "已完成工作流动作 " + mika.workflowAction.action, output)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (diagnostic: WorkflowStepDiagnosticException) {
                            mika.complete(if (diagnostic.needsUser) "needs_user" else "failed", diagnostic.message.orEmpty(),
                                JsonObject(mapOf(GUI_DIAGNOSTICS to diagnostic.diagnostics)))
                        } catch (failure: Exception) {
                            mika.complete(if (failure is CollectionDeclined) "cancelled" else "failed", failure.message ?: "工作流界面动作失败")
                        }
                    } else {
                        mika.execute(port, target) { status.text = it }
                    }
                } finally {
                    if (enableEditor) serviceInfo = serviceInfo.apply { flags = flags and flag.inv() }
                }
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

    fun xhsModelWindowReady(): Boolean = xhsRun != null && panel != null && runCatching {
        currentWindow().root?.packageName?.toString() == XhsGuiWorkflow.PACKAGE
    }.getOrDefault(false)

    fun screenModelWindowReady(): Boolean {
        val (id, bounds) = pageRun?.modelWindow ?: return false
        return panel != null && runCatching { collectionWindow(id, bounds); true }.getOrDefault(false)
    }

    @RequiresApi(34)
    private suspend fun choosePublicTab(collection: VirtualWorkflowCollection, label: String, target: String, proof: String,
        id: Int, bounds: Rect, names: List<String>, tabs: () -> Map<String, AccessibilityNodeInfo>): Int {
        val area = safeBounds(bounds)
        fun entries(): List<DeciderEntry> {
            val nodes = tabs()
            check(nodes.keys.toList() == names) { "公开分类已变化" }
            return names.map { name ->
                val box = Rect().also(nodes.getValue(name)::getBoundsInScreen)
                check(box.intersect(area)) { "分类已离开可见区域" }
                fun x(v: Int) = com.wangzan101.mika.core.uistate.normalize(v - area.left, area.width())
                fun y(v: Int) = com.wangzan101.mika.core.uistate.normalize(v - area.top, area.height())
                DeciderEntry(name, listOf(x(box.left), y(box.top), x(box.right), y(box.bottom)))
            }
        }
        val original = entries()
        val index = collection.chooseEntry(label, target, proof, original) {
            check(entries() == original) { "授权期间公开分类已变化" }
            val jpeg = screenModelImage(id, bounds).substringAfter(',')
            check(entries() == original) { "截图期间公开分类已变化" }
            java.util.Base64.getDecoder().decode(jpeg)
        }
        check(entries() == original) { "等待 Decider 期间公开分类已变化" }
        return index
    }

    @RequiresApi(34)
    private suspend fun selectXhsPublicTab(run: XhsGuiRun, id: Int, bounds: Rect) {
        fun tabs(): Map<String, AccessibilityNodeInfo> {
            clearCache()
            val root = checkNotNull(collectionWindow(id, bounds).root)
            return XhsGuiWorkflow.tabs(root, safeBounds(bounds), run.keyword)
        }
        val names = tabs().keys.toList()
        check(names.isNotEmpty()) { "未识别到小红书公开搜索分类" }
        val handoff = run.targetTab !in names
        val name = if (handoff) {
            names[choosePublicTab(run.collection, "小红书公开搜索分类", run.targetTab, "全部公开笔记的综合搜索结果", id, bounds, names, ::tabs)]
        } else run.targetTab
        check(XhsGuiWorkflow.isPublicTab(name)) { "无法核实所选分类属于公开笔记综合结果" }
        val fresh = tabs()
        check(fresh.keys.toList() == names) { "搜索分类已变化，请重新采集" }
        val tab = fresh.getValue(name)
        if (handoff || !tab.isSelected) {
            check(performCollectionAction(tab, id, bounds, AccessibilityNodeInfo.ACTION_CLICK) { it.isClickable }) {
                "无法打开小红书公开搜索分类"
            }
        }
        check(withTimeoutOrNull(4_000) {
            while (tabs()[name]?.isSelected != true) delay(150)
            true
        } == true) { "未能确认小红书公开搜索分类已选中" }
        run.selectedTab = name
    }

    @RequiresApi(34)
    private fun startXhsSteps(run: XhsGuiRun, status: TextView) {
        val turn = epoch
        val job = collectionScope.launch(start = CoroutineStart.LAZY) {
            try {
                val initial = currentWindow()
                val initialBounds = Rect().also(initial::getBoundsInScreen)
                if (run.localPolicy || run.search.category != null) selectXhsPublicTab(run, initial.id, initialBounds)
                fun observe(): Triple<Int, Rect, XhsPublicPage>? {
                    clearCache()
                    val window = collectionWindow(initial.id, initialBounds)
                    val bounds = Rect().also(window::getBoundsInScreen)
                    val root = window.root ?: return null
                    run.selectedTab?.let { tab ->
                        if (XhsGuiWorkflow.tabs(root, safeBounds(bounds), run.keyword)[tab]?.isSelected != true) return null
                    }
                    val page = XhsGuiWorkflow.page(root, safeBounds(bounds), run.keyword, run.collection.results.review) ?: return null
                    return Triple(window.id, bounds, page)
                }
                var page = withTimeoutOrNull(10_000) {
                    var seen = observe()
                    while (seen == null || seen.third.excerpts.isEmpty()) {
                        delay(300)
                        seen = observe()
                    }
                    seen
                } ?: error("未识别到小红书公开搜索结果，请检查登录状态、网络或客户端版本")
                val excerpts = linkedSetOf<String>()
                val dated = linkedSetOf<String>()
                var pages = 0
                var scrolls = 0
                repeat(8) {
                    val (id, bounds, visible) = page
                    val choices = linkedSetOf<String>()
                    if (pages < XhsGuiWorkflow.MAX_PAGES && excerpts.size < XhsGuiWorkflow.MAX_ENTRIES &&
                        visible.excerpts.any { it !in excerpts }) choices += "read_visible"
                    if (visible.list.isScrollable && scrolls < XhsGuiWorkflow.MAX_PAGES - 1 && excerpts.size < XhsGuiWorkflow.MAX_ENTRIES) {
                        choices += "scroll_forward"
                    }
                    if (excerpts.isNotEmpty()) choices += "finish"
                    check(choices.isNotEmpty()) { "没有可读取的小红书公开笔记" }
                    val action = if (run.prompt == XhsGuiWorkflow.DEFAULT_PROMPT) {
                        when {
                            pages < 2 && "read_visible" in choices -> "read_visible"
                            scrolls == 0 && "scroll_forward" in choices -> "scroll_forward"
                            "finish" in choices -> "finish"
                            else -> error("没有可采集的公开摘录")
                        }
                    } else {
                        status.text = "等待模型选择操作\n已读 $pages 页 · ${excerpts.size} 条"
                        val request = XhsGuiWorkflow.request(run.prompt, choices, pages, excerpts.size)
                        val answer = withTimeoutOrNull(22_000) { run.decide(request) }
                            ?: error("模型选择操作超时")
                        XhsGuiWorkflow.choice(answer, choices)
                    }
                    val fresh = checkNotNull(observe()) { "小红书已离开当前公开搜索页" }
                    check(fresh.first == id && fresh.second == bounds && fresh.third.excerpts == visible.excerpts) {
                        "模型决策期间页面已变化，请重新采集"
                    }
                    when (action) {
                        "read_visible" -> {
                            dated += fresh.third.dated
                            excerpts.addAll(fresh.third.excerpts.filterNot(excerpts::contains).take(XhsGuiWorkflow.MAX_ENTRIES - excerpts.size))
                            pages++
                        }
                        "scroll_forward" -> {
                            status.text = "正在翻页\n已读 $pages 页 · ${excerpts.size} 条"
                            val list = fresh.third.list
                            check(performCollectionAction(list, id, bounds, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
                                it.isScrollable
                            }) {
                                "搜索结果无法继续翻页"
                            }
                            scrolls++
                            delay(700)
                        }
                        "finish" -> {
                            val record = GuiCollection(XhsGuiWorkflow.PACKAGE, "${XhsGuiWorkflow.LABEL} · ${run.keyword}",
                                System.currentTimeMillis(), if (run.collection.results.autoSave) excerpts.filter(dated::contains) else excerpts.toList(),
                                partial = true, pages = pages, reviewDay = run.collection.results.review?.day?.toString().orEmpty())
                            val approved = if (run.collection.results.autoSave) true else {
                                status.text = "等待确认采集预览"
                                confirmXhsPreview(record)
                            }
                            val saved = approved && saveCollection(record, turn, id, bounds)
                            if (saved) run.finish(RunStatus.SUCCESS, "已保存 ${excerpts.size} 条小红书公开笔记摘录", record.lines.joinToString("\n"))
                            else run.finish(RunStatus.CANCELLED, "已取消预览，未保存小红书记录")
                            stop("小红书 AI 采集已结束")
                            return@launch
                        }
                    }
                    page = checkNotNull(observe()) { "小红书已离开当前公开搜索页" }
                }
                error("达到模型决策轮数上限")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (turn == epoch) {
                    val message = failure.message ?: "小红书 AI 采集失败"
                    run.finish(if (failure is CollectionDeclined) RunStatus.CANCELLED else RunStatus.FAILED, message)
                    stop(message)
                }
            }
        }
        collectionJob = job
        job.start()
    }

    private suspend fun confirmXhsPreview(record: GuiCollection): Boolean = suspendCancellableCoroutine { answer ->
        val style = GuiCollectionStyle(this)
        var confirmed = false
        val sheet = style.sheet("${record.displaySourceLabel} · 采集预览", record.description(), "保存到本机",
            content = style.recordContent(record), overlay = true, secure = true) { confirmed = true }
        dialog = sheet
        sheet.setOnDismissListener {
            if (dialog === sheet) dialog = null
            if (answer.isActive) answer.resume(confirmed)
        }
        answer.invokeOnCancellation { handler.post { sheet.dismiss() } }
    }

    @RequiresApi(34)
    private fun startWeiboSteps(run: WeiboGuiRun, status: TextView) {
        val turn = epoch
        val window = currentWindow()
        val bounds = Rect().also(window::getBoundsInScreen)
        var id = window.id
        val area = safeBounds(bounds)
        val job = collectionScope.launch(start = CoroutineStart.LAZY) {
            var record: GuiCollection? = null
            var tabLabel = "热搜"
            try {
                for (step in run.steps) {
                    run.nodes.awaitAdmission(step)
                    run.begin(step, checkNotNull(backgroundDisplay).id)
                    status.text = when (step.action) {
                        WeiboGuiWorkflow.OPEN -> "正在打开微博榜单"
                        WeiboGuiWorkflow.SELECT -> "正在切换到公开热搜"
                        WeiboGuiWorkflow.READ -> "正在读取公开主榜"
                        WeiboGuiWorkflow.PREVIEW -> "正在保存"
                        else -> "等待页面加载"
                    }
                    collectionWindow(id, bounds)
                    val note = when (step.action) {
                        WeiboGuiWorkflow.OPEN -> {
                            check(WeiboGuiWorkflow.boardTabs(checkNotNull(collectionWindow(id, bounds).root), area).isNotEmpty()) { "公开榜单标签未就绪" }
                            "已打开微博榜单"
                        }
                        WeiboGuiWorkflow.SELECT -> {
                            val expected = (step.raw["target_text"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "热搜"
                            val tabs = WeiboGuiWorkflow.boardTabs(checkNotNull(collectionWindow(id, bounds).root), area)
                            val names = tabs.map { it.text.toString() }
                            tabLabel = names.singleOrNull { it == expected } ?: run {
                                val index = choosePublicTab(run.collection, "微博公开榜单标签", expected, "微博热搜主榜", id, bounds, names) {
                                    WeiboGuiWorkflow.boardTabs(checkNotNull(collectionWindow(id, bounds).root), area).associateBy { it.text.toString() }
                                }
                                names[index]
                            }
                            check(tabLabel in setOf("热搜", "热搜榜", "实时热搜", "微博热搜", "热门搜索", "热搜主榜")) {
                                "无法核实候选入口属于微博热搜主榜"
                            }
                            selectWeiboHotTab(id, bounds, area, tabLabel)
                            awaitHotTab(id, bounds, area, tabLabel, selected = true)
                            "已进入公开热搜标签"
                        }
                        WeiboGuiWorkflow.READ -> {
                            readingWeiboStory = true
                            val (boardId, lead) = try {
                                readFirstWeiboStory(id, bounds, area, tabLabel)
                            } finally { readingWeiboStory = false }
                            id = boardId
                            val collected = readWeiboBoard(id, bounds, area, run.limit, status, tabLabel, lead)
                            record = collected
                            "读取 ${collected.lines.size} 条微博热搜"
                        }
                        WeiboGuiWorkflow.PREVIEW -> {
                            val saved = saveCollection(checkNotNull(record), turn, id, bounds)
                            if (!saved) {
                                run.finish(RunStatus.CANCELLED, "已取消预览，未保存微博采集记录")
                                stop("已取消微博采集")
                                return@launch
                            }
                            "已保存到本机"
                        }
                        else -> {
                            delay(checkNotNull(step.seconds) * 1000)
                            "等待完成"
                        }
                    }
                    run.record(RunStatus.SUCCESS, note)
                }
                val saved = checkNotNull(record)
                val coverage = if (saved.partial) "部分榜单" else "完整主榜"
                val storyStatus = if (saved.weibo?.lead != null) "已读取第 1 名公开内容" else "第 1 名正文未核验"
                run.finish(RunStatus.SUCCESS, "已保存 $coverage · ${saved.lines.size} 条微博热搜 · $storyStatus", saved.previewLines().joinToString("\n"))
                stop("微博热搜已保存到本机")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (turn == epoch) {
                    val message = failure.message ?: "微博热搜工作流失败"
                    run.finish(if (failure is CollectionDeclined) RunStatus.CANCELLED else RunStatus.FAILED, message)
                    stop(message)
                }
            }
        }
        collectionJob = job
        job.start()
    }

    @RequiresApi(34)
    private suspend fun readFirstWeiboStory(boardId: Int, bounds: Rect, area: Rect, tabLabel: String): Pair<Int, WeiboLead?> {
        val reader = withContext(Dispatchers.IO) { runCatching { WeiboRankReader() }.getOrNull() }
            ?: return boardId to null
        val title = try {
            var first = readStableWeiboPage(boardId, bounds, area, reader, tabLabel)?.second?.singleOrNull { it.rank == 1 }
            if (first == null) {
                delay(400)
                first = readStableWeiboPage(boardId, bounds, area, reader, tabLabel)?.second?.singleOrNull { it.rank == 1 }
            }
            first?.title
        } finally { reader.close() }
        if (title == null) return boardId to null
        val root = collectionWindow(boardId, bounds).root ?: return boardId to null
        val button = WeiboGuiWorkflow.titleBounds(root, area, title) ?: return boardId to null
        val tap = Path().apply { moveTo(button.exactCenterX(), button.exactCenterY()) }
        if (!dispatchCollectionGesture(boardId, bounds, tap, 70)) return boardId to null

        var detailId: Int? = null
        var lead: WeiboLead? = null
        for (attempt in 1..18) {
            delay(300)
            clearCache()
            val window = try { currentWindow() } catch (_: MikaWindowNotReady) { continue }
            val detail = window.root ?: continue
            if (window.id == boardId) continue
            if (detail.findAccessibilityNodeInfosByText(title).none { it.isVisibleToUser && it.packageName == WeiboGuiWorkflow.PACKAGE }) continue
            detailId = window.id
            lead = WeiboGuiWorkflow.topStory(detail, area, title)
            if (lead != null) break
        }
        if (detailId == null) {
            check(currentWindow().id == boardId) { "无法核实第 1 名话题详情，请返回微博榜单后重试" }
            return boardId to null
        }
        authorizeCollectionAction(detailId, bounds)
        check(backgroundDisplay?.pressKey(android.view.KeyEvent.KEYCODE_BACK) == true) { "无法从话题返回虚拟屏榜单" }
        repeat(22) {
            delay(220)
            clearCache()
            val window = try { currentWindow() } catch (_: MikaWindowNotReady) { return@repeat }
            if (window.root?.let { WeiboGuiWorkflow.hotTab(it, area, tabLabel)?.isSelected } == true &&
                Rect().also(window::getBoundsInScreen) == bounds) return window.id to lead
        }
        error("已读取话题，未核实返回原热搜榜单")
    }

    @RequiresApi(34)
    private suspend fun readWeiboBoard(id: Int, bounds: Rect, area: Rect, limit: Int, status: TextView, tabLabel: String, lead: WeiboLead?): GuiCollection {
        val capturedAt = System.currentTimeMillis()
        val timezone = ZoneId.systemDefault()
        val date = Instant.ofEpochMilli(capturedAt).atZone(timezone).toLocalDate().toString()
        val board = WeiboBoardAccumulator()
        val deadline = SystemClock.elapsedRealtime() + 65_000
        var pages = 0
        var reason = if (limit == 0) "达到翻页上限" else "按工作流设置读取部分条目"
        val reader = withContext(Dispatchers.IO) { runCatching { WeiboRankReader() }.getOrNull() }
        try {
            while (pages < 14 && SystemClock.elapsedRealtime() < deadline) {
                status.text = "正在扫描第 ${pages + 1} 页\n已读取 ${board.size} 条"
                val page = readStableWeiboPage(id, bounds, area, reader, tabLabel)
                collectionWindow(id, bounds)
                if ((page == null || page.second.isEmpty()) && board.size == 0 && SystemClock.elapsedRealtime() < deadline - 55_000) continue
                if (page == null) {
                    reason = "无法识别公开热搜列表"
                    break
                }
                pages++
                val advanced = board.append(if (limit == 0) page.second else page.second.take(limit))
                if (limit != 0) break
                if (board.reachedLastRank || page.first.sectionEnded) {
                    reason = "已到主榜边界，部分名次未能核对"
                    break
                }
                if (!advanced) {
                    reason = "翻页后未发现新词条"
                    break
                }
                val list = page.first.list ?: break
                if (!scrollWeibo(id, bounds, list)) {
                    reason = "微博未接受继续滚动"
                    break
                }
                delay(650)
            }
        } finally { reader?.close() }
        if (SystemClock.elapsedRealtime() >= deadline) reason = "达到扫描时限"
        val complete = limit == 0 && board.complete
        val entries = board.entries().let { rows -> if (complete) rows.filter { it.rank != null }.sortedBy { it.rank } else rows }
        check(entries.isNotEmpty()) { "未读到公开热搜词条，请检查微博页面或网络" }
        val snapshot = WeiboSnapshot(date, timezone.id, entries, complete, if (complete) "已核对全部主榜名次" else reason,
            lead?.takeIf { story -> entries.any { it.rank == 1 && it.title == story.title } })
        return GuiCollection(WeiboGuiWorkflow.PACKAGE, "微博热搜", capturedAt, entries.map(WeiboTopic::display),
            partial = !complete, pages = pages.coerceAtLeast(1), weibo = snapshot)
    }

    @RequiresApi(34)
    private suspend fun readStableWeiboPage(id: Int, bounds: Rect, area: Rect, reader: WeiboRankReader?, tabLabel: String):
        Pair<WeiboVisiblePage, List<WeiboTopic>>? {
        suspend fun readTree(): WeiboVisiblePage? {
            clearCache()
            val root = checkNotNull(collectionWindow(id, bounds).root) { "无法读取微博榜单" }
            return withContext(Dispatchers.IO) { WeiboGuiWorkflow.read(root, area, tabLabel) }
        }
        repeat(3) {
            val before = readTree()
            if (before == null || before.rows.isEmpty()) {
                delay(250)
                return@repeat
            }
            val frame = captureCollectionFrame(id, bounds)
            try {
                val after = readTree()
                if (before == after) return withContext(Dispatchers.IO) {
                    val ranks = runCatching { reader?.ranks(frame, bounds, before.rows).orEmpty() }.getOrDefault(emptyMap())
                    before to before.rows.mapIndexed { index, row -> WeiboTopic(row.title, ranks[index], row.heat) }
                }
            } finally { frame.recycle() }
        }
        return null
    }

    @RequiresApi(34)
    private suspend fun scrollWeibo(id: Int, bounds: Rect, list: Rect): Boolean {
        val height = list.height()
        if (height < 200) return false
        val start = list.bottom - height * .22f
        val end = list.top + height * .34f
        val stroke = Path().apply { moveTo(list.centerX().toFloat(), start); lineTo(list.centerX().toFloat(), end) }
        return dispatchCollectionGesture(id, bounds, stroke, 830)
    }

    @RequiresApi(34)
    private suspend fun selectWeiboHotTab(id: Int, bounds: Rect, area: Rect, label: String) {
        val tab = awaitHotTab(id, bounds, area, label)
        if (tab.isSelected) return
        val button = WeiboGuiWorkflow.hotTabButton(tab, area)
        if (button != null && performCollectionAction(button, id, bounds, AccessibilityNodeInfo.ACTION_CLICK)) return

        // Some displays expose the label without its clickable ancestor.
        val fresh = awaitHotTab(id, bounds, area, label)
        if (fresh.isSelected) return
        val target = checkNotNull(WeiboGuiWorkflow.hotTabBounds(fresh, area)) { "无法识别热搜标签位置" }
        val tap = Path().apply { moveTo(target.exactCenterX(), target.exactCenterY()) }
        check(dispatchCollectionGesture(id, bounds, tap, 70)) { "微博未接受热搜标签操作" }
    }

    @RequiresApi(34)
    private suspend fun dispatchCollectionGesture(id: Int, bounds: Rect, stroke: Path, duration: Long): Boolean {
        val display = authorizeCollectionAction(id, bounds).displayId
        return suspendCancellableCoroutine { ready ->
            val gesture = GestureDescription.Builder().setDisplayId(display)
                .addStroke(GestureDescription.StrokeDescription(stroke, 0, duration)).build()
            val callback = object : GestureResultCallback() {
                override fun onCompleted(description: GestureDescription?) { if (ready.isActive) ready.resume(true) }
                override fun onCancelled(description: GestureDescription?) { if (ready.isActive) ready.resume(false) }
            }
            if (!dispatchGesture(gesture, callback, handler) && ready.isActive) ready.resume(false)
        }
    }

    @RequiresApi(34)
    private suspend fun awaitHotTab(id: Int, bounds: Rect, area: Rect, label: String, selected: Boolean = false): AccessibilityNodeInfo {
        repeat(25) {
            clearCache()
            val root = collectionWindow(id, bounds).root
            val tab = root?.let { WeiboGuiWorkflow.hotTab(it, area, label) }
            if (tab != null && (!selected || tab.isSelected)) return tab
            delay(350)
        }
        error("无法识别公开热搜标签，请检查微博版本或关闭弹窗后重试")
    }
    private fun collectPages(
        maxPages: Int,
        direction: CollectionDirection = CollectionDirection.DOWN,
        run: PageGuiRun? = null,
        status: TextView? = null,
    ) {
        check(Build.VERSION.SDK_INT >= 34 && collectOnly)
        val window = currentWindow()
        val windowId = window.id
        val bounds = Rect().also(window::getBoundsInScreen)
        val target = checkNotNull(grant).target
        val label = targetLabel
        val turn = epoch
        busy = true
        status?.text = "正在读取…"
        val job = collectionScope.launch(start = CoroutineStart.LAZY) {
            try {
                val (record, end) = if (run?.plan?.prompt != null) {
                    readCollectionWithModel(run, windowId, bounds, target, label, status)
                } else {
                    withTimeout(15_000) {
                        readCollection(windowId, bounds, target, label, maxPages, direction) { pages ->
                            status?.text = "已读 $pages 页"
                        }
                    }
                }
                if (turn != epoch) return@launch
                if (record.lines.isEmpty()) {
                    busy = false
                    lastStatus = if (run?.plan?.prompt != null) "模型未从截图中提取到符合提示词的文字" else "当前页没有可采集的无障碍文字"
                    status?.text = "$lastStatus，请换一页"
                    Toast.makeText(this@GuiControlService, lastStatus, Toast.LENGTH_LONG).show()
                    return@launch
                }
                run?.readyToPreview("已读取 ${record.pages} 页、${record.lines.size} 条可见文字")
                saveCollection(record, turn, windowId, bounds) { saved ->
                    if (run != null && turn == epoch) {
                        val message = if (saved) "已保存 ${record.lines.size} 条文字到本机采集记录" else "已取消预览，未保存采集内容"
                        run.finish(if (saved) RunStatus.SUCCESS else RunStatus.CANCELLED, message)
                        stop(message)
                    } else if (saved && turn == epoch) {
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
     * 任务页的本机采集端口：读当前会话窗口，只开放读屏与滚动。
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
    private fun collectWithMika(maxPages: Int, direction: CollectionDirection, run: PageGuiRun?, status: TextView?) {
        check(Build.VERSION.SDK_INT >= 34 && collectOnly)
        val window = currentWindow()
        val windowId = window.id
        val bounds = Rect().also(window::getBoundsInScreen)
        val target = checkNotNull(grant).target
        val label = targetLabel
        val turn = epoch
        busy = true
        status?.text = "正在读取页面…"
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
                    status?.text = lastStatus
                    Toast.makeText(this@GuiControlService, lastStatus, Toast.LENGTH_LONG).show()
                    return@launch
                }
                val partial = collected.truncated || collected.stoppedBecause !in setOf("page_limit", "item_limit")
                val record = GuiCollection(
                    target, "$label · 页面采集", System.currentTimeMillis(), lines,
                    partial = partial, pages = collected.pages.coerceAtLeast(1),
                )
                status?.text = "已读取 ${record.pages} 页 · ${lines.size} 条"
                run?.readyToPreview("已读 ${record.pages} 页、${lines.size} 条")
                saveCollection(record, turn, windowId, bounds) { saved ->
                    if (saved) {
                        runCatching {
                            MikaRunLog.append(this@GuiControlService, MikaRunLog.record(
                                "collect", target, label, "", "success",
                                pages = record.pages, items = lines.size, note = collected.stoppedBecause,
                            ))
                        }
                    }
                    if (run != null && turn == epoch) {
                        run.finish(if (saved) RunStatus.SUCCESS else RunStatus.CANCELLED,
                            if (saved) "已保存 ${lines.size} 条到本机" else "已取消预览，未保存采集内容")
                        stop(if (saved) "采集已结束" else "已取消采集")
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
    private suspend fun readCollectionWithModel(
        run: PageGuiRun, id: Int, bounds: Rect, target: String, label: String, status: TextView?,
    ): Pair<GuiCollection, String> {
        val model = checkNotNull(run.model)
        val prompt = checkNotNull(run.plan.prompt)
        val direction = run.plan.direction
        val original = GuiCollection(target, label, System.currentTimeMillis(), emptyList(), partial = true)
        val accumulator = GuiCollectionAccumulator()
        for (pageNumber in 1..run.plan.pages) {
            status?.text = "模型正在读取第 $pageNumber 页"
            val image = screenModelImage(id, bounds)
            val page = inspectCollectionPage(id, bounds, target, label, direction)
            val scrollNode = page.scrollNode
            val canContinue = scrollNode != null && pageNumber < run.plan.pages
            val request = GuiScreenModel.request(prompt, image, pageNumber, accumulator.entryCount, canContinue)
            run.modelWindow = id to Rect(bounds)
            val raw = try {
                withTimeoutOrNull(22_000) { model.evaluate(request) } ?: error("等待模型读屏超时")
            } finally {
                run.modelWindow = null
            }
            collectionWindow(id, bounds)
            val answer = GuiScreenModel.decision(raw, canContinue)
            accumulator.append(original.copy(lines = answer.lines, partial = false))
            val record = accumulator.record(original, incomplete = true).copy(pages = pageNumber)
            if (answer.action == "finish" || accumulator.truncated || !accumulator.hasCapacity) {
                return record to "请核对模型从截图中提取的文字。"
            }
            check(screenModelImage(id, bounds) == image) { "等待模型时画面已变化，请重新开始读屏" }
            check(scrollCollection(checkNotNull(scrollNode), id, bounds, target, direction)) { "无法继续滚动目标页面" }
            delay(650)
        }
        error("已达到模型读屏页数上限")
    }

    @RequiresApi(34)
    private suspend fun screenModelImage(id: Int, bounds: Rect): String {
        val area = safeBounds(bounds).apply { offset(-bounds.left, -bounds.top) }
        val frame = captureCollectionFrame(id, bounds)
        return try {
            withContext(Dispatchers.IO) { GuiScreenModel.encode(frame, area) }
        } finally {
            frame.recycle()
        }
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
        val results = weiboRun?.collection?.results ?: xhsRun?.collection?.results ?: CollectionResults()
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
