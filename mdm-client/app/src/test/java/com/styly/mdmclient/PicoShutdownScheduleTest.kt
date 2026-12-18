package com.styly.mdmclient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PicoShutdownScheduleTest {

    @Test
    fun `reads the captured disabled status even when the old repeat mask remains`() {
        val schedule = parsePicoShutdownScheduleStatus(
            """{"open":false,"curTime":1796799340000,"time":"15:55","repeatMode":127}"""
        )

        assertEquals(PicoShutdownSchedule(false), schedule)
    }

    @Test
    fun `reads the captured enabled recurring status without changing its bitmask`() {
        val schedule = parsePicoShutdownScheduleStatus(
            """{"open":true,"curTime":1796712920000,"time":"15:55","repeatMode":127}"""
        )

        assertEquals(PicoShutdownSchedule(true, hour = 15, minute = 55, repeat = 127), schedule)
    }

    @Test
    fun `preserves an explicit zero repeat one-shot and reads only the time fields`() {
        // Constructed compatibility case; the saved device capture confirmed repeatMode=0
        // only with open=false, so this is not represented as a captured PICO response.
        val schedule = parsePicoShutdownScheduleStatus(
            """{"open":true,"time":"08:30:00","repeatMode":0}"""
        )

        assertEquals(PicoShutdownSchedule(true, hour = 8, minute = 30, repeat = 0), schedule)
    }

    @Test
    fun `accepts numeric open flags and legacy string encodings`() {
        assertTrue(parsePicoShutdownScheduleStatus(
            """{"open":1,"time":"1:06","repeatMode":"65"}"""
        ).enabled)
        assertFalse(parsePicoShutdownScheduleStatus("""{"open":0}""").enabled)
        assertTrue(parsePicoShutdownScheduleStatus(
            """{"open":"TRUE","time":"01:06","repeatMode":65}"""
        ).enabled)
        assertFalse(parsePicoShutdownScheduleStatus("""{"open":"false"}""").enabled)
    }

    @Test
    fun `rejects unknown open values instead of treating them as disabled`() {
        listOf(
            "{}",
            """{"open":"0"}""",
            """{"open":"yes"}""",
            """{"open":2}""",
            """{"open":1.0}""",
        ).forEach { raw ->
            assertRejected(raw)
        }
    }

    @Test
    fun `rejects incomplete or malformed active schedules`() {
        listOf(
            """{"open":true,"time":"08:30"}""",
            """{"open":true,"time":"08:30","repeatMode":"many"}""",
            """{"open":true,"time":"08:30","repeatMode":128}""",
            """{"open":true,"time":"24:00","repeatMode":127}""",
            """{"open":true,"time":"08:60","repeatMode":127}""",
            """{"open":true,"time":"08:30:60","repeatMode":127}""",
            """{"open":true,"time":"08:30:00:00","repeatMode":127}""",
            """{"open":true,"time":"08:xx","repeatMode":127}""",
        ).forEach { raw ->
            assertRejected(raw)
        }
    }

    private fun assertRejected(raw: String) {
        try {
            parsePicoShutdownScheduleStatus(raw)
            throw AssertionError("Expected invalid shutdown status to be rejected: $raw")
        } catch (_: IllegalArgumentException) {
            // Expected: callers fail closed when an active status is unreadable.
        } catch (_: org.json.JSONException) {
            // Missing or malformed JSON fields also fail closed.
        }
    }
}
