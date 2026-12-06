package com.clawmate.platform.display

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import java.util.concurrent.TimeUnit

/** Used only by the authorized display host. Task ids belong to one virtual display session. */
internal class DisplayCollectionTasks(context: Context, private val pkg: String, private val displayId: Int) {
    private val am = context.getSystemService(ActivityManager::class.java)
    private val packageManager = context.packageManager
    private val oldIds: Set<Int>
    private val taskDisplay = android.app.TaskInfo::class.java.getField("displayId")
    private val service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    private val remove = service.javaClass.getMethod("removeTask", Int::class.javaPrimitiveType)

    init {
        @Suppress("DEPRECATION")
        val recent = am.getRecentTasks(Int.MAX_VALUE, ActivityManager.RECENT_WITH_EXCLUDED)
        oldIds = recent.mapTo(mutableSetOf()) { it.persistentId } + running().map { it.taskId }
    }

    @Suppress("DEPRECATION")
    private fun running() = am.getRunningTasks(Int.MAX_VALUE)

    /** Weibo's launcher posts a second start. Keep its display alive until that handoff is visible. */
    fun awaitLauncherRedirect(component: ComponentName?) {
        if (component?.flattenToShortString() != "com.sina.weibo/.SplashActivity") return
        val deadline = SystemClock.elapsedRealtime() + 3_500
        do {
            if (running().any { task ->
                    taskDisplay.getInt(task) == displayId && task.topActivity?.let {
                        it.packageName == pkg && it != component
                    } == true
                }) return
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < deadline)
    }

    internal data class Observation(val identity: String, val bounds: Rect, val dimsBehind: Boolean) {
        val token: String get() = identity + "|" +
            intArrayOf(bounds.left, bounds.top, bounds.right, bounds.bottom).joinToString(",") +
            if (dimsBehind) "|dim" else ""
    }

    /** Match the task created by our launch to WindowManager's focused window on this display. */
    internal fun observe(): Observation? = runCatching {
        val task = running().singleOrNull { taskDisplay.getInt(it) == displayId && it.isVisible }
            ?: return@runCatching null
        val activity = task.topActivity ?: return@runCatching null
        if (task.taskId in oldIds || activity.packageName != pkg ||
            (task.baseIntent?.component?.packageName ?: task.baseActivity?.packageName) != pkg) return@runCatching null
        val uid = packageManager.getPackageUid(pkg, 0)
        val window = focusedWindow(task.taskId, uid) ?: return@runCatching null
        val bounds = window.bounds.let { Rect(it.left, it.top, it.right, it.bottom) }
        Observation(task.taskId.toString() + "." + window.id + ":" + activity.flattenToString(), bounds, window.dimsBehind)
    }.getOrNull()

    private fun focusedWindow(taskId: Int, uid: Int): VerifiedCollectionWindow? {
        // dumpsys enforces the per-service time limit while the output pipe is read.
        val process = ProcessBuilder("/system/bin/dumpsys", "-t", "2", "window", "-a")
            .redirectErrorStream(true).start()
        return try {
            val state = process.inputStream.bufferedReader().useLines { lines ->
                verifiedCollectionWindow(lines, displayId, taskId, uid, pkg)
            }
            state.takeIf { process.waitFor(200, TimeUnit.MILLISECONDS) && process.exitValue() == 0 }
        } finally {
            process.destroyForcibly()
        }
    }

    fun closeWindows() {
        val own = running().filter { task ->
            task.taskId !in oldIds && taskDisplay.getInt(task) == displayId &&
                (task.baseIntent.component?.packageName ?: task.baseActivity?.packageName) == pkg
        }
        for (task in own) remove.invoke(service, task.taskId)
    }
}

internal data class CollectionWindowBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal data class VerifiedCollectionWindow(val id: String, val bounds: CollectionWindowBounds, val dimsBehind: Boolean)

private class WindowState(val id: String) {
    var display: Int? = null
    var task: Int? = null
    var uid: Int? = null
    var packageName: String? = null
    var shown: Boolean? = null
    var flags: String? = null
    var bounds: CollectionWindowBounds? = null

    fun read(line: String) {
        when {
            line.startsWith("mDisplayId=") && display == null -> {
                display = integerField(line, "mDisplayId")
                task = integerField(line, "taskId")
            }
            line.startsWith("mOwnerUid=") && uid == null -> {
                uid = integerField(line, "mOwnerUid")
                packageName = line.substringAfter(" package=", "").substringBefore(' ')
            }
            line.startsWith("isOnScreen=") && shown == null -> {
                shown = when (line.substringAfter('=').substringBefore(' ')) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
            }
            line.startsWith("fl=") && flags == null -> flags = line.substringAfter('=')
            line.startsWith("Frames:") && bounds == null -> {
                val match = WINDOW_BOUNDS.find(line) ?: return
                val (left, top, right, bottom) = match.destructured
                bounds = CollectionWindowBounds(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())
                    .takeIf { it.left < it.right && it.top < it.bottom }
            }
        }
    }

    fun isApproved(uid: Int, pkg: String): Boolean {
        val value = flags ?: return false
        if (this.uid != uid || packageName != pkg || SECURE_FLAG.containsMatchIn(value)) return false
        val hex = value.trimStart().takeIf { it.startsWith("0x") } ?: return true
        val bits = hex.removePrefix("0x").takeWhile { it.isDigit() || it.lowercaseChar() in 'a'..'f' }.toLongOrNull(16)
        return bits != null && bits and 0x2000L == 0L
    }

    fun dimsBehind(): Boolean {
        val value = flags?.trimStart() ?: return false
        if (DIM_BEHIND.containsMatchIn(value)) return true
        val bits = value.takeIf { it.startsWith("0x") }?.removePrefix("0x")
            ?.takeWhile { it.isDigit() || it.lowercaseChar() in 'a'..'f' }?.toLongOrNull(16) ?: return false
        return bits and 0x2L != 0L
    }
}

private fun integerField(line: String, name: String): Int? =
    line.splitToSequence(' ').firstOrNull { it.startsWith(name + "=") }?.substringAfter('=')?.toIntOrNull()

private val DISPLAY_HEADER = Regex("""^Display: mDisplayId=(\d+)(?:\s|$)""")
private val FOCUSED_WINDOW = Regex("""^mCurrentFocus=Window\{([a-fA-F0-9]+)\s""")
private val WINDOW_HEADER = Regex("""^Window #\d+\s+Window\{([a-fA-F0-9]+)\s""")
private val WINDOW_BOUNDS = Regex("""\bframe=\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
private val SECURE_FLAG = Regex("""\b(?:FLAG_)?SECURE\b""")
private val DIM_BEHIND = Regex("""\b(?:FLAG_)?DIM_BEHIND\b""")

internal fun verifiedCollectionWindow(
    lines: Sequence<String>, displayId: Int, taskId: Int, uid: Int, pkg: String,
): VerifiedCollectionWindow? {
    var displaySection = false
    var windowSection = false
    var display: Int? = null
    var focus: String? = null
    var window: WindowState? = null
    val windows = mutableListOf<WindowState>()
    var chars = 0L
    for (raw in lines) {
        chars += raw.length
        if (chars > 2_000_000) return null
        val line = raw.trim()
        if (line.startsWith("WINDOW MANAGER ")) {
            displaySection = line.startsWith("WINDOW MANAGER DISPLAY CONTENTS")
            windowSection = line.startsWith("WINDOW MANAGER WINDOWS")
        }
        if (displaySection) {
            DISPLAY_HEADER.find(line)?.let { display = it.groupValues[1].toIntOrNull() }
            if (display == displayId && line.startsWith("mCurrentFocus=")) {
                focus = FOCUSED_WINDOW.find(line)?.groupValues?.get(1)
            }
        } else if (windowSection) {
            val id = WINDOW_HEADER.find(line)?.groupValues?.get(1)
            if (id != null) window = WindowState(id).also(windows::add)
            else window?.read(line)
        }
    }
    if (focus == null || windows.any { it.display == null }) return null
    val onScreen = windows.filter { it.display == displayId && it.shown != false }
    if (onScreen.any { it.shown != true || !it.isApproved(uid, pkg) }) return null
    val focused = onScreen.singleOrNull { it.id == focus && it.task == taskId && it.bounds != null } ?: return null
    return VerifiedCollectionWindow(focused.id, requireNotNull(focused.bounds), focused.dimsBehind())
}
