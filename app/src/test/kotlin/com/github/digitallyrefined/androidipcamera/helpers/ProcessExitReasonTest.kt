package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class ProcessExitReasonTest {
    @Test
    fun `names freezer, low memory and signaled exits`() {
        assertEquals("FREEZER (14)", ProcessExitReason.reasonName(14))
        assertEquals("LOW_MEMORY (3)", ProcessExitReason.reasonName(3))
        assertEquals("SIGNALED (2)", ProcessExitReason.reasonName(2))
    }

    @Test
    fun `keeps the number of an unknown reason`() {
        assertEquals("99", ProcessExitReason.reasonName(99))
        assertEquals("126", ProcessExitReason.importanceName(126))
    }

    @Test
    fun `names foreground service and cached importance`() {
        assertEquals("FOREGROUND_SERVICE (125)", ProcessExitReason.importanceName(125))
        assertEquals("CACHED (400)", ProcessExitReason.importanceName(400))
    }

    @Test
    fun `previous exit text includes time, reason, importance, pid and system note`() {
        assertEquals(
            "Previous process (pid 4242) ended 2026-12-12 03:14:07: reason FREEZER (14), " +
                "importance FOREGROUND_SERVICE (125); system note: freezer killed",
            ProcessExitReason.previousExitText("2026-12-12 03:14:07", 14, 125, 4242, "freezer killed")
        )
        assertEquals(
            "Previous process (pid 4242) ended 2026-12-12 03:14:07: reason SIGNALED (2), " +
                "importance CACHED (400); no system note",
            ProcessExitReason.previousExitText("2026-12-12 03:14:07", 2, 400, 4242, " ")
        )
        assertEquals(
            "Previous process (pid 7) ended 2026-12-12 03:14:07: reason 17, importance 126; no system note",
            ProcessExitReason.previousExitText("2026-12-12 03:14:07", 17, 126, 7, null)
        )
    }
}
