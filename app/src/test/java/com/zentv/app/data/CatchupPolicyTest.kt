package com.zentv.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 频道回看可用性名单与运行时更新。 */
class CatchupPolicyTest {

    @Test
    fun drmChannelsCannotCatchupOrSeek() {
        listOf(
            "600001806", "600001807", "600001809", "600001815",
            "600098637", "600001810", "600002264", "600099502",
        ).forEach { pid ->
            assertEquals(CatchupPolicy.Status.DRM, CatchupPolicy.status(pid))
            assertFalse(CatchupPolicy.canCatchup(pid))
            assertFalse(CatchupPolicy.canSeek(pid))
            assertTrue(CatchupPolicy.blockedMessage(pid).isNotEmpty())
        }
    }

    @Test
    fun unavailableChannelsCannotCatchupOrSeek() {
        listOf(
            "600001811", "600014550", "600084704", "600084758",
            "600084782", "600084744", "600084781",
        ).forEach { pid ->
            assertEquals(CatchupPolicy.Status.UNAVAILABLE, CatchupPolicy.status(pid))
            assertFalse(CatchupPolicy.canCatchup(pid))
            assertFalse(CatchupPolicy.canSeek(pid))
            assertTrue(CatchupPolicy.blockedMessage(pid).isNotEmpty())
        }
    }

    @Test
    fun ordinaryChannelsStayClear() {
        listOf("600001859", "600001818", "600002475").forEach { pid ->
            assertEquals(CatchupPolicy.Status.CLEAR, CatchupPolicy.status(pid))
            assertTrue(CatchupPolicy.canCatchup(pid))
            assertTrue(CatchupPolicy.canSeek(pid))
            assertEquals("", CatchupPolicy.blockedMessage(pid))
        }
    }

    @Test
    fun runtimeDetectionOverridesTheSnapshot() {
        CatchupPolicy.markDrm("test-channel")
        assertEquals(CatchupPolicy.Status.DRM, CatchupPolicy.status("test-channel"))
        assertFalse(CatchupPolicy.canSeek("test-channel"))

        CatchupPolicy.markUnavailable("test-channel")
        assertEquals(CatchupPolicy.Status.UNAVAILABLE, CatchupPolicy.status("test-channel"))

        CatchupPolicy.markClear("test-channel")
        assertEquals(CatchupPolicy.Status.CLEAR, CatchupPolicy.status("test-channel"))
        assertTrue(CatchupPolicy.canCatchup("test-channel"))
    }
}
