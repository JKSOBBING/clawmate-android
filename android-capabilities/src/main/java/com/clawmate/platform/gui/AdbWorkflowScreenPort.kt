package com.clawmate.platform.gui

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.clawmate.platform.display.BackgroundDisplay
import com.clawmate.platform.display.fitsDisplayText
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.Verification
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.uistate.normalize
import com.wangzan101.mika.core.visual.FrameGrid
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal data class WorkflowVisualObservation(
    val window: Int,
    val screen: ScreenSnapshot,
    val png: ByteArray?,
    val grid: FrameGrid,
    val rows: List<VisibleTextLine>,
    val capturedAtNanos: Long,
    val separateWindow: Boolean = false,
    val ocrIssue: String? = null,
)

internal const val EDITOR_WINDOW_CHANGED = "editor_window_changed"

internal class WorkflowObservationFailure(
    val reason: String,
    message: String = when (reason) {
        "window_unavailable" -> "暂时无法核实后台屏中的目标窗口"
        "window_changed" -> "读屏期间目标窗口已变化"
        "window_protected" -> "后台屏已锁定或不可用"
        "frame_unavailable" -> "暂时无法取得后台屏画面"
        "png_unavailable" -> "无法编码当前工作流截图"
        "ocr_unavailable" -> "暂时无法识别当前画面文字"
        "ocr_empty" -> "当前画面没有可核实的文字"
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
    private val useLocalTextEvidence: Boolean = true,
) : CollectionScreenPort {
    private val agent = requireNotNull(display.agentDisplay) { "后台屏未连接画面输出" }
    private val keyguard = activity.getSystemService(KeyguardManager::class.java)
    private var lastViewport: Viewport? = null
    private var observationId = 0
    private var snapshotId = 0
    private var frameFloor = display.launchedAtNanos
    private var heldFrame: HeldFrame? = null
    private var lastFrameIssue: String? = null

    internal var lastStandaloneScreenshotReused = false
        private set

    override val lastObservedWindow: Int? get() = observationId.takeIf { lastViewport != null }

    private data class Viewport(val hostActivity: String, val bounds: Rect, val displayWidth: Int, val displayHeight: Int) {
        val width: Int get() = bounds.width()
        val height: Int get() = bounds.height()
        fun toDisplay(point: Pair<Int, Int>) = point.first + bounds.left to point.second + bounds.top
    }

    private enum class StillFrameAction { NavigationClick, SeekBoundary, PageSwipe }

    private class HeldFrame(
        val view: Viewport,
        val timestamp: Long,
        val action: StillFrameAction,
        val acceptedAt: Long,
    ) {
        var reported = false
    }

    private data class CapturedFrame(val image: Bitmap, val held: HeldFrame? = null)
    private data class EncodedFrame(val bytes: ByteArray, val reused: Boolean)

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

    private suspend fun viewport(): Viewport? {
        val current = readViewport()
        if (heldFrame?.let { it.view != current } == true) discardHeldFrame("window_changed")
        return current
    }

    private suspend fun readViewport(): Viewport? = withContext(Dispatchers.IO) {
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

    internal suspend fun checkCollectionObservationWindow(window: Int?) {
        if (window == null || workflowViewport() == null || lastObservedWindow != window) {
            throw WorkflowObservationFailure("window_changed")
        }
    }

    override suspend fun snapshot(): ScreenSnapshot {
        val current = awaitViewport()
        rememberViewport(current)
        val screen = snapshotFor(current)
        if (collectingImages()) observeImage(current?.let { encode(it, Bitmap.CompressFormat.JPEG)?.bytes })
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

    private suspend fun frame(view: Viewport, timeoutMs: Long = 1_500): Bitmap? =
        waitForFrame(view, timeoutMs)?.image

    private suspend fun waitForFrame(view: Viewport, timeoutMs: Long = 1_500,
        allowHeldFrame: Boolean = false): CapturedFrame? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            if (viewport() != view) return null
            frameFromObservedViewport(view, allowHeldFrame)?.let { return it }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return null
            delay(minOf(85, remaining))
        } while (true)
    }

    // The caller has just observed this viewport. Check it again after acquiring the frame.
    private suspend fun frameFromObservedViewport(view: Viewport, allowHeldFrame: Boolean = false): CapturedFrame? {
        val frame = latestCroppedFrame(view, allowHeldFrame) ?: return null
        var keep = false
        try {
            if (isBlack(frame.image)) {
                reportFrameIssue("black_frame")
                return null
            }
            keep = viewport() == view && heldFrameStillCurrent(frame, view)
            return frame.takeIf { keep }
        } finally {
            if (!keep) frame.image.recycle()
        }
    }

    private fun latestCroppedFrame(view: Viewport, allowHeldFrame: Boolean): CapturedFrame? {
        val hold = validHeldFrame(view)
        val fresh = agent.latestFrameBitmap(frameFloor)
        if (fresh != null) {
            discardHeldFrame("new_frame")
            return cropToViewport(fresh, view)?.let { CapturedFrame(it) }
        }
        if (!allowHeldFrame || hold == null || SystemClock.elapsedRealtime() - hold.acceptedAt < STILL_FRAME_WAIT_MS) return null
        // ImageReader retains only its latest frame. Reuse the exact validated producer frame,
        // never an earlier copy after a new image, including a black one, has been published.
        val image = agent.latestFrameBitmap(hold.timestamp - 1)?.let { cropToViewport(it, view) } ?: return null
        if (validHeldFrame(view) === hold) return CapturedFrame(image, hold)
        image.recycle()
        return null
    }

    private fun validHeldFrame(view: Viewport): HeldFrame? {
        val hold = heldFrame ?: return null
        val reason = when {
            hold.view != view || !displayUsable() -> "window_changed"
            agent.lastFrameAt() != hold.timestamp -> "new_frame"
            SystemClock.elapsedRealtime() - hold.acceptedAt >= STILL_FRAME_MAX_AGE_MS -> "expired"
            else -> return hold
        }
        discardHeldFrame(reason)
        return null
    }

    private fun heldFrameStillCurrent(frame: CapturedFrame, view: Viewport): Boolean =
        frame.held == null || validHeldFrame(view) === frame.held

    private fun discardHeldFrame(reason: String) {
        val hold = heldFrame ?: return
        heldFrame = null
        Log.d(STILL_FRAME_TAG, "action=${hold.action} stillFrameDiscarded=$reason")
    }

    private fun reportHeldFrame(frame: CapturedFrame) {
        val hold = frame.held ?: return
        if (hold.reported) return
        hold.reported = true
        Log.i(STILL_FRAME_TAG, "action=${hold.action} frameReused=no_new_frame")
    }

    private fun missingFrameReason(): String = when {
        (agent.lastFrameAt() ?: 0L) <= frameFloor -> "no_new_frame"
        lastFrameIssue == "black_frame" -> "black_frame"
        else -> "frame_unavailable"
    }

    private fun reportFrameIssue(reason: String) {
        if (reason != lastFrameIssue) Log.w(STILL_FRAME_TAG, "frameObservation=$reason")
        lastFrameIssue = reason
    }

    private fun failFrame(reason: String, diagnostic: String = reason): Nothing {
        reportFrameIssue(diagnostic)
        throw WorkflowObservationFailure(reason)
    }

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

    private suspend fun encode(view: Viewport, format: Bitmap.CompressFormat): EncodedFrame? {
        repeat(2) {
            val frame = waitForFrame(view, allowHeldFrame = true) ?: run {
                reportFrameIssue(if (viewport() != view) "window_changed" else missingFrameReason())
                return null
            }
            val bytes = try {
                encodeBitmap(frame.image, format)
            } finally {
                frame.image.recycle()
            }
            if (bytes == null) return null
            if (viewport() != view) {
                reportFrameIssue("window_changed")
                return null
            }
            // A real redraw can arrive while the held bitmap is being encoded.
            if (!heldFrameStillCurrent(frame, view)) return@repeat
            reportHeldFrame(frame)
            lastFrameIssue = null
            return EncodedFrame(bytes, reused = frame.held != null)
        }
        return null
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

    /** PNG, OCR and visual comparisons use the same cropped frame and coordinate space. */
    internal suspend fun observeWorkflowVisual(includePng: Boolean = true, allowEmptyOcr: Boolean = false): WorkflowVisualObservation {
        val view = workflowViewport() ?: failFrame("window_unavailable")
        val frame = latestCroppedFrame(view, allowHeldFrame = true) ?: failFrame("frame_unavailable", missingFrameReason())
        val image = frame.image
        val capturedAtNanos = SystemClock.elapsedRealtimeNanos()
        try {
            if (isBlack(image)) failFrame("frame_unavailable", "black_frame")
            val grid = FrameGrid.sample(image.width, image.height, image::getPixel)
                ?: throw WorkflowObservationFailure("frame_unavailable")
            val png = if (includePng) {
                encodeBitmap(image, Bitmap.CompressFormat.PNG) ?: throw WorkflowObservationFailure("png_unavailable")
            } else null
            val captureResult = includePng && collectingImages()
            val jpeg = if (captureResult) encodeBitmap(image, Bitmap.CompressFormat.JPEG) else null
            currentCoroutineContext().ensureActive()
            val rows = if (useLocalTextEvidence) {
                val crop = Rect(0, 0, image.width, image.height)
                recognize(prepareOcr(image, crop, darkInk = false, magnify = false), crop, view)
            } else emptyList()
            if (workflowViewport() != view) failFrame("window_changed")
            if (!heldFrameStillCurrent(frame, view)) failFrame("frame_unavailable", "held_frame_replaced")
            val ocrIssue = when {
                !useLocalTextEvidence -> null
                rows == null -> "ocr_unavailable"
                rows.isEmpty() -> "ocr_empty"
                else -> null
            }
            if (ocrIssue != null && !allowEmptyOcr) throw WorkflowObservationFailure(ocrIssue)
            val screen = snapshotFor(view)
            if (screen.protected) {
                rememberViewport(null)
                throw WorkflowObservationFailure("window_protected")
            }
            currentCoroutineContext().ensureActive()
            reportHeldFrame(frame)
            lastFrameIssue = null
            if (captureResult) observeImage(jpeg)
            // A focused, bounded window that dims the app behind it is strong modal evidence.
            val separateWindow = view.hostActivity.endsWith("|dim") &&
                (view.width < view.displayWidth * 0.90 || view.height < view.displayHeight * 0.85)
            return WorkflowVisualObservation(requireNotNull(lastObservedWindow), screen, png, grid, rows.orEmpty(),
                capturedAtNanos, separateWindow, ocrIssue)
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
        awaitViewport()?.let { encode(it, Bitmap.CompressFormat.PNG)?.bytes }

    override suspend fun standaloneScreenshot(): Pair<ByteArray, ScreenSnapshot> {
        val view = checkNotNull(awaitViewport()) { "后台屏没有当前任务授权的应用窗口" }
        val image = checkNotNull(encode(view, Bitmap.CompressFormat.JPEG)) { "无法取得当前目标窗口的截图" }
        lastStandaloneScreenshotReused = image.reused
        rememberViewport(view)
        return image.bytes to snapshotFor(view)
    }

    override suspend fun captureFinalWorkflowImage() {
        observeImage(awaitViewport()?.let { encode(it, Bitmap.CompressFormat.JPEG)?.bytes })
    }

    override suspend fun frameGrid(): FrameGrid? {
        val image = viewport()?.let { frameFromObservedViewport(it)?.image } ?: return null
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
            val image = view?.let { frameFromObservedViewport(it, allowHeldFrame = true)?.image } ?: return null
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

    override suspend fun readVisibleText(): List<VisibleTextLine>? = readText(FULL_FRAME, false, false)

    override suspend fun readTextRegion(
        left: Int, top: Int, right: Int, bottom: Int, darkInk: Boolean,
    ): List<VisibleTextLine> {
        require(left in 0 until right && right <= 999 && top in 0 until bottom && bottom <= 999)
        return readText(Region(left, top, right, bottom), darkInk, true).orEmpty()
    }

    override suspend fun readWorkflowOcrBatch(
        screen: ScreenSnapshot,
        window: Int,
        probes: List<WorkflowOcrProbe>,
        baseline: FrameGrid?,
        evidenceRegions: List<List<Int>>,
    ): WorkflowOcrBatch {
        val view = lastViewport
        if (view == null || lastObservedWindow != window || target != screen.packageName ||
            view.width != screen.width || view.height != screen.height || viewport() != view)
            return WorkflowOcrBatch("window_changed")
        val image = frame(view) ?: return WorkflowOcrBatch(if (viewport() == view) "frame_unavailable" else "window_changed")
        try {
            val initial = FrameGrid.sample(image.width, image.height, image::getPixel)
                ?: return WorkflowOcrBatch("frame_unavailable")
            if (baseline != null && workflowOcrRegionsChanged(baseline, initial, evidenceRegions))
                return WorkflowOcrBatch("region_changed")
            val samples = probes.map { probe ->
                val (left, top, right, bottom) = probe.region
                val crop = Region(left, top, right, bottom).pixels(image.width, image.height)
                val prepared = prepareOcr(image, crop, darkInk = probe.mode == WorkflowOcrMode.DARK_INK,
                    magnify = true, highlightGreen = probe.mode == WorkflowOcrMode.GREEN_HIGHLIGHT)
                val lines = recognize(prepared, crop, view)
                val status = when {
                    lines == null -> "ocr_unavailable"
                    lines.isEmpty() -> "no_text"
                    else -> "recognized"
                }
                WorkflowOcrSample(probe, status, lines.orEmpty())
            }
            if (viewport() != view || lastObservedWindow != window) return WorkflowOcrBatch("window_changed", samples)
            val after = frame(view, 0)
                ?: return WorkflowOcrBatch(if (viewport() == view) "frame_unavailable" else "window_changed", samples)
            try {
                val final = FrameGrid.sample(after.width, after.height, after::getPixel)
                    ?: return WorkflowOcrBatch("frame_unavailable", samples)
                if (workflowOcrRegionsChanged(initial, final, evidenceRegions))
                    return WorkflowOcrBatch("region_changed", samples)
            } finally {
                after.recycle()
            }
            return WorkflowOcrBatch(samples = samples)
        } finally {
            image.recycle()
        }
    }

    private fun prepareOcr(image: Bitmap, crop: Rect, darkInk: Boolean, magnify: Boolean, highlightGreen: Boolean = false): Bitmap {
        val width = crop.width()
        val height = crop.height()
        val pixels = IntArray(width * height)
        image.getPixels(pixels, 0, width, crop.left, crop.top, width, height)
        if (darkInk || highlightGreen) for (i in pixels.indices) {
            val color = pixels[i]
            val red = Color.red(color)
            val green = Color.green(color)
            val blue = Color.blue(color)
            val ink = if (highlightGreen) green - maxOf(red, blue) >= 25 else maxOf(red, green, blue) < 134
            pixels[i] = if (ink) Color.BLACK else Color.WHITE
        }
        val native = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        if (!magnify || width.toLong() * height * 4 > 5_000_000) return native
        return try { Bitmap.createScaledBitmap(native, width * 2, height * 2, true) } finally { native.recycle() }
    }

    private suspend fun readText(region: Region, darkInk: Boolean, magnify: Boolean): List<VisibleTextLine>? {
        val view = awaitViewport() ?: return unreadable("target_unavailable")
        repeat(2) {
            val image = frame(view) ?: return unreadable("frame_unavailable")
            val crop = region.pixels(image.width, image.height)
            val initial: IntArray
            val prepared: Bitmap
            try {
                initial = fingerprint(image, crop)
                prepared = prepareOcr(image, crop, darkInk, magnify)
            } finally {
                image.recycle()
            }
            val lines = recognize(prepared, crop, view) ?: return unreadable("ocr_unavailable")
            val after = fingerprint(view, region) ?: return unreadable("frame_unavailable_after_ocr")
            if (!FrameMath.pageChanged(initial, after)) {
                if (lines.isEmpty()) unreadable("no_lines")
                return lines
            }
        }
        return unreadable("frame_changed_during_ocr")
    }

    private fun unreadable(reason: String): Nothing? {
        Log.i("ClawMateVisualRead", "display=" + display.id + " stage=ocr reason=" + reason)
        return null
    }

    private suspend fun recognize(bitmap: Bitmap, crop: Rect, view: Viewport): List<VisibleTextLine>? {
        val recognizer = try {
            TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        } catch (_: RuntimeException) {
            bitmap.recycle()
            return null
        }
        val task = try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
        } catch (_: RuntimeException) {
            recognizer.close()
            bitmap.recycle()
            return null
        }
        return withTimeoutOrNull(4_500) {
            suspendCancellableCoroutine { result ->
                task.addOnCompleteListener { outcome ->
                    try {
                        if (!result.isActive) return@addOnCompleteListener
                        val lines = if (outcome.isSuccessful) {
                            val scaleX = crop.width().toDouble() / bitmap.width
                            val scaleY = crop.height().toDouble() / bitmap.height
                            outcome.result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
                                val b = line.boundingBox ?: return@mapNotNull null
                                VisibleTextLine(line.text, listOf(
                                    normalize(crop.left + (b.left * scaleX).toInt(), view.width),
                                    normalize(crop.top + (b.top * scaleY).toInt(), view.height),
                                    normalize(crop.left + (b.right * scaleX).toInt(), view.width),
                                    normalize(crop.top + (b.bottom * scaleY).toInt(), view.height),
                                ))
                            }
                        } else null
                        result.resume(lines)
                    } finally {
                        recognizer.close()
                        bitmap.recycle()
                    }
                }
            }
        }
    }

    override suspend fun tapObservedPoint(window: Int, x: Int, y: Int): ActionResult =
        tapPoint(window, x, y)

    internal suspend fun tapNavigationPoint(window: Int, x: Int, y: Int): ActionResult =
        tapPoint(window, x, y, StillFrameAction.NavigationClick)

    private suspend fun tapPoint(window: Int, x: Int, y: Int, stillAction: StillFrameAction? = null): ActionResult {
        val view = lastViewport ?: return ActionResult.Failed("stale_snapshot")
        if (lastObservedWindow != window) return ActionResult.Failed("stale_snapshot")
        val point = x to y
        return touch(view, point, point, 60, stillAction)
    }

    override suspend fun tapXY(x: Int, y: Int): ActionResult =
        lastObservedWindow?.let { tapObservedPoint(it, x, y) } ?: ActionResult.Failed("stale_snapshot")

    private suspend fun touch(view: Viewport, from: Pair<Int, Int>, to: Pair<Int, Int>, durationMs: Long,
        stillAction: StillFrameAction? = null): ActionResult {
        if (listOf(from, to).any { (x, y) -> x !in 0 until view.width || y !in 0 until view.height })
            return ActionResult.Failed("outside_app_area")
        return dispatch(view, stillAction = stillAction) {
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
        val action = touch(view, actual.start, actual.end, actual.durationMs, StillFrameAction.PageSwipe)
        if (action !is ActionResult.Ok) return action
        val settled = waitStable(1500)
        val after = frameFromObservedViewport(view, allowHeldFrame = true) ?: return action.copy(settled = false)
        try {
            reportHeldFrame(after)
            val changed = if (after.held != null) false else before?.let {
                FrameMath.differs(it, fingerprint(after.image, FULL_FRAME.pixels(after.image.width, after.image.height)))
            }
            return action.copy(changed = changed, settled = settled)
        } finally {
            after.image.recycle()
        }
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
        seekCollectionBoundary(last)
    }

    internal suspend fun seekCollectionBoundary(last: Boolean): ActionResult {
        val view = awaitViewport() ?: return ActionResult.Failed("target_unavailable")
        val action = dispatch(view, stillAction = StillFrameAction.SeekBoundary) { display.seekListBoundaryVerified(it, last) }
        if (action is ActionResult.Ok) waitStable(700)
        return action
    }

    private suspend fun dispatch(view: Viewport, advancesFrame: Boolean = true, stillAction: StillFrameAction? = null,
        command: (String) -> Boolean): ActionResult {
        discardHeldFrame("intervening_action")
        lastFrameIssue = null
        // Each verified host command checks the full window token (including bounds) immediately before input.
        if (!displayUsable() || agent.width != view.displayWidth || agent.height != view.displayHeight)
            return ActionResult.Failed("stale_snapshot")
        val verifiedFrameAt = if (stillAction != null) verifyLatestFrameBeforeInput(view) else null
        val before = agent.lastFrameAt() ?: display.launchedAtNanos
        val accepted = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            displayUsable() && runCatching { command(view.hostActivity) }.getOrDefault(false)
        }
        if (!accepted) return ActionResult.Failed("adb_input_rejected")
        if (advancesFrame) frameFloor = maxOf(frameFloor, before)
        if (stillAction != null && verifiedFrameAt == before && agent.lastFrameAt() == before) {
            heldFrame = HeldFrame(view, before, stillAction, SystemClock.elapsedRealtime())
            viewport()
        }
        return ActionResult.Ok()
    }

    private suspend fun verifyLatestFrameBeforeInput(view: Viewport): Long? {
        if (viewport() != view) return null
        val timestamp = agent.lastFrameAt()?.takeIf { it > frameFloor } ?: return null
        val frame = frameFromObservedViewport(view) ?: return null
        frame.image.recycle()
        return timestamp.takeIf { agent.lastFrameAt() == it }
    }

    /** Paste only in the dedicated editor activity observed by the caller. Null means it was not that activity. */
    suspend fun pasteInEditorActivity(component: String, text: String): ActionResult? {
        val view = lastViewport ?: return null
        val current = view.hostActivity.substringAfter(':').substringBefore('|')
        if (current != component) return null
        if (!allowedEditorText(text)) return ActionResult.Failed("invalid_input_text")
        // The host checks this exact window again for each key. No cursor coordinates or IME on display 0 are used.
        val selected = dispatch(view) { display.selectEditorTextVerified(it) }
        if (selected !is ActionResult.Ok) return selected
        val pasted = paste(view, text)
        if (pasted !is ActionResult.Ok) return pasted
        val matched = clipboardReadback(view, text)
        inputReadback("clipboard", matched)
        return if (matched) pasted.copy(verification = Verification.MATCH)
            else ActionResult.Failed("editor_paste_unverified")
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
        // A search entry can open a different activity. Coordinates approved on the
        // previous screen do not authorize typing into the new one.
        val editor = awaitViewport() ?: return ActionResult.Failed("target_unavailable")
        if (editor != view) return ActionResult.Failed(EDITOR_WINDOW_CHANGED)
        val selected = dispatch(view) { display.selectEditorTextVerified(it) }
        val selectedEditor = awaitViewport() ?: return ActionResult.Failed("target_unavailable")
        if (selectedEditor != view) return ActionResult.Failed(EDITOR_WINDOW_CHANGED)
        if (selected !is ActionResult.Ok) return selected
        val typed = if (fitsDisplayText(text)) dispatch(view) { display.typeAsciiVerified(it, text) } else paste(view, text)
        if (typed !is ActionResult.Ok || !useLocalTextEvidence) return typed

        val copied = clipboardReadback(view, text)
        inputReadback("clipboard", copied)
        if (copied) return typed.copy(verification = Verification.MATCH)

        val center = normalize(point.second, view.height)
        val band = Region(0, (center - 42).coerceAtLeast(0), 999, (center + 42).coerceAtMost(999))
        repeat(2) { attempt ->
            if (viewport() != view) return ActionResult.Failed("stale_snapshot")
            if (readText(band, false, true).orEmpty().any { line ->
                    val content = line.text.trim()
                    content == text || CJK_SPACES.replace(content, "") == text
                }) {
                inputReadback("ocr", true)
                return typed.copy(verification = Verification.MATCH)
            }
            if (attempt == 0) delay(140)
        }
        inputReadback("ocr", false)
        return ActionResult.Failed("text_not_verified_inspect_before_retry")
    }

    private fun inputReadback(source: String, matched: Boolean) {
        Log.i("ClawMateVisualRead", "stage=editor_readback source=" + source + " matched=" + matched)
    }

    private suspend fun clipboardReadback(view: Viewport, expected: String): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (!activity.hasWindowFocus() || viewport() != view) return@withContext false
            val clipboard = activity.getSystemService(ClipboardManager::class.java) ?: return@withContext false
            val previous = clipboard.primaryClip
            if (clipboard.hasPrimaryClip() && previous == null) return@withContext false
            if (dispatch(view, advancesFrame = false) { display.selectEditorTextVerified(it) } !is ActionResult.Ok) return@withContext false

            val marker = "ClawMate-" + UUID.randomUUID()
            clipboard.setPrimaryClip(ClipData.newPlainText(marker, ""))
            var copiedAt: Long? = null
            val matched = try {
                if (dispatch(view, advancesFrame = false) { display.pressKeyVerified(it, KeyEvent.KEYCODE_COPY) } !is ActionResult.Ok) {
                    false
                } else withTimeoutOrNull(1_000) {
                    while (true) {
                        if (!activity.hasWindowFocus()) return@withTimeoutOrNull false
                        val description = clipboard.primaryClipDescription
                        if (description != null && description.label?.toString() != marker) {
                            val copied = clipboard.primaryClip ?: return@withTimeoutOrNull false
                            if (copied.description.timestamp != description.timestamp ||
                                copied.itemCount != 1 || copied.getItemAt(0).text?.toString() != expected)
                                return@withTimeoutOrNull false
                            copiedAt = description.timestamp
                            return@withTimeoutOrNull viewport() == view
                        }
                        delay(40)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                } == true
            } finally {
                val current = clipboard.primaryClipDescription
                if (current?.label?.toString() == marker || copiedAt != null && current?.timestamp == copiedAt) {
                    if (previous == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(previous)
                }
            }
            if (viewport() == view) dispatch(view, advancesFrame = false) {
                display.pressKeyVerified(it, KeyEvent.KEYCODE_DPAD_RIGHT)
            }
            matched
        }

    private suspend fun paste(view: Viewport, value: String): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (!activity.hasWindowFocus()) return@withContext ActionResult.Failed("clipboard_unavailable")
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
            ?: return@withContext ActionResult.Failed("clipboard_unavailable")
        val previous = clipboard.primaryClip
        if (clipboard.hasPrimaryClip() && previous == null) return@withContext ActionResult.Failed("clipboard_unavailable")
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
        const val STILL_FRAME_TAG = "ClawMateFrame"
        const val STILL_FRAME_WAIT_MS = 700L
        const val STILL_FRAME_MAX_AGE_MS = 50_000L
        val FULL_FRAME = Region(0, 0, 999, 999)
        val CJK_SPACES = Regex("""(?<=[\u3400-\u9fff])\s+(?=[\u3400-\u9fff])""")
    }
}

