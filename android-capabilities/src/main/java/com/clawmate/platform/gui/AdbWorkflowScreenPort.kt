package com.clawmate.platform.gui

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.KeyEvent
import com.clawmate.platform.display.BackgroundDisplay
import com.clawmate.platform.display.fitsDisplayText
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.visual.FrameGrid
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class WorkflowVisualObservation(
    val window: Int,
    val screen: ScreenSnapshot,
    val png: ByteArray?,
    val grid: FrameGrid,
    val capturedAtNanos: Long,
    val separateWindow: Boolean = false,
)

internal class WorkflowObservationFailure(
    val reason: String,
    message: String = when (reason) {
        "window_unavailable" -> "暂时无法核实后台屏中的目标窗口"
        "window_changed" -> "读屏期间目标窗口已变化"
        "window_protected" -> "后台屏已锁定或不可用"
        "frame_unavailable" -> "暂时无法取得后台屏画面"
        "png_unavailable" -> "无法编码当前工作流截图"
        else -> "暂时无法核实当前画面"
    },
) : IllegalStateException(message) {
    val retryable: Boolean get() = reason != "window_protected" && reason != "png_unavailable"
}

/** Reads the task display's ImageReader and sends input through its bound shell host. */
internal class AdbWorkflowScreenPort(
    private val activity: Activity,
    private val display: BackgroundDisplay,
    private val target: String,
    private val collectingImages: () -> Boolean = { false },
    private val observeImage: (ByteArray?) -> Unit = {},
) : CollectionScreenPort {
    private val agent = requireNotNull(display.agentDisplay) { "后台屏未连接画面输出" }
    private val keyguard = activity.getSystemService(KeyguardManager::class.java)
    private var lastViewport: Viewport? = null
    private var observationId = 0
    private var snapshotId = 0
    private var frameFloor = display.launchedAtNanos

    override val lastObservedWindow: Int? get() = observationId.takeIf { lastViewport != null }

    private data class Viewport(val hostActivity: String, val bounds: Rect, val displayWidth: Int, val displayHeight: Int) {
        val width: Int get() = bounds.width()
        val height: Int get() = bounds.height()
        fun toDisplay(point: Pair<Int, Int>) = point.first + bounds.left to point.second + bounds.top
    }

    private data class Region(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun pixels(width: Int, height: Int) = Rect(
            left * (width - 1) / 999,
            top * (height - 1) / 999,
            right * (width - 1) / 999 + 1,
            bottom * (height - 1) / 999 + 1,
        )
    }

    private fun displayUsable() =
        display.connected && !activity.isFinishing && !activity.isDestroyed && keyguard?.isKeyguardLocked == false

    private suspend fun viewport(): Viewport? = withContext(Dispatchers.IO) {
        if (!displayUsable()) return@withContext null
        val hostActivity = runCatching { display.observedActivity() }.getOrNull() ?: return@withContext null
        val component = hostActivity.substringBefore('|').substringAfter(':', "")
        if (component.substringBefore('/') != target || '/' !in component) return@withContext null
        val coordinates = hostActivity.substringAfter('|', "").substringBefore('|').split(',')
        if (coordinates.size != 4) return@withContext null
        val (left, top, right, bottom) = coordinates.map { it.toIntOrNull() ?: return@withContext null }
        val bounds = Rect(left, top, right, bottom)
        val displayWidth = agent.width
        val displayHeight = agent.height
        if (bounds.width() <= 1 || bounds.height() <= 1 ||
            !Rect(0, 0, displayWidth, displayHeight).contains(bounds) || !displayUsable()) return@withContext null
        Viewport(hostActivity, bounds, displayWidth, displayHeight)
    }

    private suspend fun awaitViewport(): Viewport? {
        val deadline = SystemClock.elapsedRealtime() + 1_800
        do {
            viewport()?.let { return it }
            if (!displayUsable()) return null
            delay(90)
        } while (SystemClock.elapsedRealtime() < deadline)
        return null
    }

    override suspend fun checkAppAccess() {
        check(awaitViewport() != null) { "后台屏没有当前任务授权的应用窗口" }
    }

    override suspend fun snapshot(): ScreenSnapshot {
        val current = awaitViewport()
        rememberViewport(current)
        val screen = snapshotFor(current)
        if (collectingImages()) observeImage(current?.let { encode(it, Bitmap.CompressFormat.JPEG) })
        return screen
    }

    private fun rememberViewport(current: Viewport?) {
        if (current != lastViewport) {
            lastViewport = current
            observationId++
        }
    }

    private fun snapshotFor(view: Viewport?): ScreenSnapshot {
        snapshotId++
        return ScreenSnapshot(
            "adb-" + display.id + "-" + snapshotId, target.takeIf { view != null }, emptyList(),
            view?.width ?: agent.width, view?.height ?: agent.height,
            protected = !displayUsable(), hasWindow = view != null,
            captureError = "display_capture_unavailable".takeIf { view == null },
        )
    }

    private suspend fun frame(view: Viewport, timeoutMs: Long = 1_500): Bitmap? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            if (viewport() != view) return null
            frameFromObservedViewport(view)?.let { return it }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return null
            delay(minOf(85, remaining))
        } while (true)
    }

    // The caller has just observed this viewport. Check it again after acquiring the frame.
    private suspend fun frameFromObservedViewport(view: Viewport): Bitmap? {
        val image = latestCroppedFrame(view) ?: return null
        var keep = false
        try {
            keep = !isBlack(image) && viewport() == view
            return image.takeIf { keep }
        } finally {
            if (!keep) image.recycle()
        }
    }

    private fun latestCroppedFrame(view: Viewport): Bitmap? =
        agent.latestFrameBitmap(frameFloor)?.let { cropToViewport(it, view) }

    private fun cropToViewport(frame: Bitmap, view: Viewport): Bitmap? {
        var crop: Bitmap? = null
        return try {
            if (frame.width != view.displayWidth || frame.height != view.displayHeight) return null
            crop = Bitmap.createBitmap(frame, view.bounds.left, view.bounds.top, view.width, view.height)
            crop
        } finally {
            if (crop !== frame) frame.recycle()
        }
    }

    private fun isBlack(bitmap: Bitmap): Boolean {
        if (FrameMath.isBlack(bitmap.width, bitmap.height, bitmap::getPixel)) return true
        // Ignore status/navigation bars when Android blanks protected task content.
        val body = Region(80, 180, 920, 840).pixels(bitmap.width, bitmap.height)
        return FrameMath.isBlack(body.width(), body.height()) { x, y ->
            bitmap.getPixel(body.left + x, body.top + y)
        }
    }

    private suspend fun encode(view: Viewport, format: Bitmap.CompressFormat): ByteArray? {
        val image = frame(view) ?: return null
        val bytes = try {
            encodeBitmap(image, format)
        } finally {
            image.recycle()
        }
        return bytes.takeIf { viewport() == view }
    }

    private suspend fun encodeBitmap(image: Bitmap, format: Bitmap.CompressFormat): ByteArray? =
        withContext(Dispatchers.Default) {
            ByteArrayOutputStream().use { out ->
                val quality = if (format == Bitmap.CompressFormat.JPEG) 82 else 100
                if (!image.compress(format, quality, out)) return@use null
                if (format == Bitmap.CompressFormat.JPEG && out.size() > WorkflowResultImages.MAX_IMAGE_BYTES)
                    return@use null
                out.toByteArray()
            }
        }

    /** The Decider's image and frame comparison share the same cropped pixels and coordinates. */
    internal suspend fun observeWorkflowVisual(includePng: Boolean = true): WorkflowVisualObservation {
        val view = workflowViewport() ?: throw WorkflowObservationFailure("window_unavailable")
        val image = latestCroppedFrame(view) ?: throw WorkflowObservationFailure("frame_unavailable")
        val capturedAtNanos = SystemClock.elapsedRealtimeNanos()
        try {
            if (isBlack(image)) throw WorkflowObservationFailure("frame_unavailable")
            val grid = FrameGrid.sample(image.width, image.height, image::getPixel)
                ?: throw WorkflowObservationFailure("frame_unavailable")
            val png = if (includePng) {
                encodeBitmap(image, Bitmap.CompressFormat.PNG) ?: throw WorkflowObservationFailure("png_unavailable")
            } else null
            val jpeg = if (includePng && collectingImages()) encodeBitmap(image, Bitmap.CompressFormat.JPEG) else null
            if (workflowViewport() != view) throw WorkflowObservationFailure("window_changed")
            currentCoroutineContext().ensureActive()
            if (jpeg != null) observeImage(jpeg)
            val separateWindow = view.hostActivity.endsWith("|dim") &&
                (view.width < view.displayWidth * 0.90 || view.height < view.displayHeight * 0.85)
            return WorkflowVisualObservation(requireNotNull(lastObservedWindow), snapshotFor(view), png, grid,
                capturedAtNanos, separateWindow)
        } finally {
            image.recycle()
        }
    }

    private suspend fun workflowViewport(): Viewport? {
        val current = viewport()
        if (!displayUsable()) {
            rememberViewport(null)
            throw WorkflowObservationFailure("window_protected")
        }
        rememberViewport(current)
        return current
    }

    override suspend fun screenshotPng(): ByteArray? =
        awaitViewport()?.let { encode(it, Bitmap.CompressFormat.PNG) }

    override suspend fun standaloneScreenshot(): Pair<ByteArray, ScreenSnapshot> {
        val view = checkNotNull(awaitViewport()) { "后台屏没有当前任务授权的应用窗口" }
        val image = checkNotNull(encode(view, Bitmap.CompressFormat.JPEG)) { "无法取得当前目标窗口的截图" }
        rememberViewport(view)
        return image to snapshotFor(view)
    }

    override suspend fun captureFinalWorkflowImage() {
        observeImage(awaitViewport()?.let { encode(it, Bitmap.CompressFormat.JPEG) })
    }

    override suspend fun frameGrid(): FrameGrid? {
        val image = viewport()?.let { frameFromObservedViewport(it) } ?: return null
        return try {
            FrameGrid.sample(image.width, image.height, image::getPixel)
        } finally {
            image.recycle()
        }
    }

    private fun fingerprint(bitmap: Bitmap, crop: Rect): IntArray =
        FrameMath.lumaGrid(crop.width(), crop.height()) { x, y -> bitmap.getPixel(crop.left + x, crop.top + y) }

    private suspend fun fingerprint(view: Viewport, region: Region): IntArray? {
        val image = frame(view, 0) ?: return null
        return try { fingerprint(image, region.pixels(image.width, image.height)) } finally { image.recycle() }
    }

    override suspend fun waitStable(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(0)
        suspend fun sample(view: Viewport?): IntArray? {
            val image = view?.let { frameFromObservedViewport(it) } ?: return null
            return try { fingerprint(image, FULL_FRAME.pixels(image.width, image.height)) } finally { image.recycle() }
        }
        var view = viewport()
        var earlier = sample(view)
        var unchangedSince = SystemClock.elapsedRealtime()
        while (true) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            delay(minOf(125, remaining))
            val current = viewport()
            val next = sample(current)
            val now = SystemClock.elapsedRealtime()
            if (current != view || earlier == null || next == null || FrameMath.differs(earlier, next)) {
                unchangedSince = now
            } else if (now - unchangedSince >= 250) {
                return true
            }
            view = current
            earlier = next
        }
    }

    override suspend fun readTextRegion(
        left: Int, top: Int, right: Int, bottom: Int, darkInk: Boolean,
    ): List<VisibleTextLine> = emptyList()

    override suspend fun tapObservedPoint(window: Int, x: Int, y: Int): ActionResult {
        val view = lastViewport ?: return ActionResult.Failed("stale_snapshot")
        if (lastObservedWindow != window) return ActionResult.Failed("stale_snapshot")
        val point = x to y
        return touch(view, point, point, 60)
    }

    override suspend fun tapXY(x: Int, y: Int): ActionResult =
        lastObservedWindow?.let { tapObservedPoint(it, x, y) } ?: ActionResult.Failed("stale_snapshot")

    private suspend fun touch(view: Viewport, from: Pair<Int, Int>, to: Pair<Int, Int>, durationMs: Long): ActionResult {
        if (listOf(from, to).any { (x, y) -> x !in 0 until view.width || y !in 0 until view.height })
            return ActionResult.Failed("outside_app_area")
        return dispatch(view) {
            display.touchVerified(it, view.toDisplay(from), view.toDisplay(to), durationMs.coerceIn(40, 5_000).toInt())
        }
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult {
        val view = lastViewport ?: return ActionResult.Failed("stale_snapshot")
        return touch(view, x1 to y1, x2 to y2, durationMs)
    }

    override suspend fun workflowSwipe(gesture: WorkflowSwipe, stockWechatHistory: Boolean): ActionResult {
        val view = viewport() ?: return ActionResult.Failed("target_unavailable")
        val before = fingerprint(view, FULL_FRAME)
        val actual = gesture.forViewport(view.width, view.height, stockWechatHistory)
        val action = touch(view, actual.start, actual.end, actual.durationMs)
        if (action !is ActionResult.Ok) return action
        val settled = waitStable(1500)
        val after = fingerprint(view, FULL_FRAME)
        return action.copy(changed = if (before != null && after != null) FrameMath.differs(before, after) else null,
            settled = settled && after != null)
    }

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult {
        if (ref != null) return ActionResult.Failed("unsupported")
        val view = lastViewport ?: return ActionResult.Failed("stale_snapshot")
        val high = view.height * 32 / 100
        val low = view.height * 72 / 100
        val x = view.width / 2
        return if (down) touch(view, x to low, x to high, 450) else touch(view, x to high, x to low, 450)
    }

    override suspend fun positionCollection(last: Boolean) {
        val view = awaitViewport() ?: return
        // The list may already be at the boundary, which need not produce a frame.
        if (dispatch(view, requireNewFrame = false) { display.seekListBoundaryVerified(it, last) } is ActionResult.Ok) {
            waitStable(700)
        }
    }

    private suspend fun dispatch(view: Viewport, requireNewFrame: Boolean = true, command: (String) -> Boolean): ActionResult {
        // Each verified host command checks the full window token (including bounds) immediately before input.
        if (!displayUsable() || agent.width != view.displayWidth || agent.height != view.displayHeight)
            return ActionResult.Failed("stale_snapshot")
        val before = agent.lastFrameAt() ?: display.launchedAtNanos
        val accepted = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            displayUsable() && runCatching { command(view.hostActivity) }.getOrDefault(false)
        }
        if (!accepted) return ActionResult.Failed("adb_input_rejected")
        if (requireNewFrame) frameFloor = maxOf(frameFloor, before)
        return ActionResult.Ok()
    }

    private fun allowedEditorText(text: String): Boolean =
        text.isNotBlank() && text.none(Char::isISOControl) && MikaInput.allowed("", text)

    override suspend fun typeInObservedEditor(window: Int, text: String, visualPoint: Pair<Int, Int>?): ActionResult {
        if (!allowedEditorText(text))
            return ActionResult.Failed("invalid_input_text")
        val point = visualPoint ?: return ActionResult.Failed("no_focused_editor")
        val view = lastViewport ?: return ActionResult.Failed("stale_snapshot")
        val tapped = tapObservedPoint(window, point.first, point.second)
        if (tapped !is ActionResult.Ok) return tapped
        delay(150)
        val selected = dispatch(view) { display.selectEditorTextVerified(it) }
        if (selected !is ActionResult.Ok) return selected
        // Inspect the next screenshot to confirm the target editor contains the intended text.
        return if (fitsDisplayText(text)) dispatch(view) { display.typeAsciiVerified(it, text) } else paste(view, text)
    }

    private suspend fun paste(view: Viewport, value: String): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (!activity.hasWindowFocus()) return@withContext ActionResult.Failed("clipboard_unavailable")
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
            ?: return@withContext ActionResult.Failed("clipboard_unavailable")
        val previous = clipboard.primaryClip
        if (clipboard.hasPrimaryClip() && previous == null)
            return@withContext ActionResult.Failed("clipboard_unavailable")
        val label = "ClawMate-" + UUID.randomUUID()
        val clip = ClipData.newPlainText(label, value).apply {
            if (Build.VERSION.SDK_INT >= 33) description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        try {
            val pasted = dispatch(view) { display.pressKeyVerified(it, KeyEvent.KEYCODE_PASTE) }
            if (pasted is ActionResult.Ok) delay(180)
            pasted
        } finally {
            if (clipboard.primaryClipDescription?.label?.toString() == label) {
                if (previous == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(previous)
            }
        }
    }

    override suspend fun typeAt(x: Int, y: Int, text: String): ActionResult =
        lastObservedWindow?.let { typeInObservedEditor(it, text, x to y) } ?: ActionResult.Failed("stale_snapshot")

    override suspend fun back(): ActionResult = pressKey(KeyEvent.KEYCODE_BACK)

    override suspend fun pressKey(keyCode: Int): ActionResult {
        if (keyCode != KeyEvent.KEYCODE_BACK) return ActionResult.Failed("unsupported")
        val view = lastViewport ?: return ActionResult.Failed("stale_snapshot")
        return dispatch(view) { display.pressKeyVerified(it, keyCode) }
    }

    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = when {
        packageName != target -> ActionResult.Failed("app_not_approved")
        cold -> ActionResult.Failed("unsupported")
        viewport() == null -> ActionResult.Failed("target_unavailable")
        else -> ActionResult.Ok(changed = false)
    }

    override suspend fun listApps(): List<Pair<String, String>> = listOf(target to target)
    override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Failed("unsupported")
    override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Failed("no_focused_editor")
    override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Failed("no_focused_editor")

    private companion object {
        val FULL_FRAME = Region(0, 0, 999, 999)
    }
}
