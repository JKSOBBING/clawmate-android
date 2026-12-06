package com.clawmate.platform.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayCollectionWindowTest {
    @Test fun focusedWindowRetainsItsBoundsAndIgnoresOtherDisplays() {
        val window = requireNotNull(verifiedCollectionWindow(
            dump(
                record(flags = "DIM_BEHIND"),
                record(id = "cafe", display = 0, uid = 2000, pkg = "com.android.shell"),
                record(id = "feed", shown = "false", uid = 10002, pkg = "com.example.other"),
            ),
            displayId = 42, taskId = 55, uid = 10001, pkg = "com.example.target",
        ))
        assertEquals("ab12", window.id)
        assertEquals(CollectionWindowBounds(100, 200, 980, 2100), window.bounds)
        assertTrue(window.dimsBehind)
    }

    @Test fun rejectsSecureForeignOrUnverifiableWindow() {
        val rejected = listOf(
            dump(record(flags = "SECURE")),
            dump(record(flags = "0x2000")),
            dump(record(uid = 10002)),
            dump(record(pkg = "com.example.other")),
            dump(record(task = 56)),
            dump(record(frame = "[100,200][100,2100]")),
            dump(record(), focused = "feed"),
            dump(record(), record(id = "feed", uid = 10002, pkg = "com.example.other")),
            dump(record(), record(id = "cafe", shown = "unknown")),
        )
        rejected.forEachIndexed { index, lines ->
            assertNull("Rejected window sample #$index",
                verifiedCollectionWindow(lines, displayId = 42, taskId = 55, uid = 10001, pkg = "com.example.target"))
        }
    }

    private fun dump(vararg records: String, focused: String = "ab12"): Sequence<String> = """
        WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
          Display: mDisplayId=42
            mCurrentFocus=Window{$focused u0 com.example.target/.MainActivity}
        WINDOW MANAGER WINDOWS (dumpsys window windows)
        ${records.joinToString("\n")}
    """.trimIndent().lineSequence()

    private fun record(
        id: String = "ab12",
        display: Int = 42,
        task: Int = 55,
        uid: Int = 10001,
        pkg: String = "com.example.target",
        shown: String = "true",
        flags: String = "LAYOUT_IN_SCREEN",
        frame: String = "[100,200][980,2100]",
    ): String = """
        Window #0 Window{$id u0 $pkg/.MainActivity}:
          mDisplayId=$display taskId=$task
          mOwnerUid=$uid package=$pkg
          isOnScreen=$shown
          fl=$flags
          Frames: frame=$frame
    """.trimIndent()
}
