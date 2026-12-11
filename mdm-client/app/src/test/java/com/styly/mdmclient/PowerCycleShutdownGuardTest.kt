package com.styly.mdmclient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PowerCycleShutdownGuardTest {

    @Test
    fun `active recurring schedule returns the shutdown refusal`() {
        assertEquals(
            PowerCycleTimers.ArmOutcome.REFUSED_SHUTDOWN_SCHEDULE,
            PowerCycleTimers.shutdownScheduleGuard(
                parsePicoShutdownScheduleStatus(
                    """{"open":true,"time":"15:55","repeatMode":127}"""
                )
            ),
        )
    }

    @Test
    fun `unreadable schedule returns the shutdown refusal`() {
        val unreadable = runCatching {
            parsePicoShutdownScheduleStatus("""{"open":true,"time":"15:55"}""")
        }.getOrNull()

        assertEquals(
            PowerCycleTimers.ArmOutcome.REFUSED_SHUTDOWN_SCHEDULE,
            PowerCycleTimers.shutdownScheduleGuard(unreadable),
        )
    }

    @Test
    fun `disabled and explicit zero repeat schedules keep existing non recurring behavior`() {
        assertNull(PowerCycleTimers.shutdownScheduleGuard(PicoShutdownSchedule(false)))
        assertNull(
            PowerCycleTimers.shutdownScheduleGuard(
                parsePicoShutdownScheduleStatus(
                    """{"open":true,"time":"08:30:00","repeatMode":0}"""
                )
            )
        )
    }
}
