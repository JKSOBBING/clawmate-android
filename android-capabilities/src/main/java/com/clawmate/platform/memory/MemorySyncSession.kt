package com.clawmate.platform.memory

import java.util.UUID

/** Main-thread state for one Activity. A service grant belongs to one trip to the background. */
class MemorySyncSession(
    private val elapsed: () -> Long,
    private val request: (String) -> Unit,
    private val release: (String) -> Unit,
    private val changed: () -> Unit
) {
    companion object { const val WINDOW_MS = 120_000L }

    data class State(val ready: Boolean, val interruptions: Int)
    private var foreground = false
    private var run: String? = null
    private var window: String? = null
    private var deadline = 0L
    private var granted = false
    private var interruptions = 0

    fun begin(): String {
        check(run == null) { "正在整理资料，请稍后重试" }
        return UUID.randomUUID().toString().also { run = it; interruptions = 0 }
    }

    fun resume() {
        checkDeadline()
        foreground = true
        closeWindow()
        if (run != null) changed()
    }

    fun pause() {
        if (!foreground) return
        foreground = false
        if (run == null) return
        val ticket = UUID.randomUUID().toString()
        window = ticket
        deadline = elapsed() + WINDOW_MS
        try { request(ticket) } catch (e: IllegalStateException) { interrupt(ticket) }
        catch (e: SecurityException) { interrupt(ticket) }
    }

    /** Called after Android promotes the service. Zero means the request is already obsolete. */
    fun grant(ticket: String): Long {
        checkDeadline()
        if (window != ticket) return 0
        granted = true
        changed()
        return (deadline - elapsed()).coerceAtLeast(0)
    }

    fun interrupt(ticket: String) {
        if (window != ticket) return
        interruptions++
        closeWindow()
        changed()
    }

    fun state(id: String): State? {
        if (run != id) return null
        checkDeadline()
        return State(foreground || granted, interruptions)
    }

    fun finish(id: String) {
        if (run == id) close()
    }

    fun close() {
        run = null
        closeWindow()
    }

    private fun checkDeadline() {
        val ticket = window ?: return
        if (elapsed() >= deadline) interrupt(ticket)
    }

    private fun closeWindow() {
        val ticket = window ?: return
        window = null
        granted = false
        release(ticket)
    }
}
