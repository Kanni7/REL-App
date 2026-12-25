package com.robokidz.rclink

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RcControllerTest {
    private val car = RcTarget("fake:1", "Test car")

    private class Rig(val link: FakeLink, val controller: RcController, val events: MutableList<RcEvent>) {
        fun frames() = link.history().map { it.decodeToString().trim() }
    }

    private fun TestScope.rig(config: RcController.Config = RcController.Config()): Rig {
        val link = FakeLink(connectDelayMs = 100)
        val controller = RcController(link, PlaceholderTextEncoder, backgroundScope, config)
        val events = mutableListOf<RcEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.events.collect { events += it } }
        return Rig(link, controller, events)
    }

    @Test
    fun firstFrameIsStopThenTheNewCommand() = runTest {
        val r = rig()
        assertTrue(r.controller.connect(car))
        runCurrent()
        r.controller.setCommand(DriveCommand(50, -10))
        advanceTimeBy(60)
        assertEquals(listOf("D,0,0", "D,50,-10"), r.frames())
    }

    @Test
    fun currentCommandIsResentWhileUnchanged() = runTest {
        val r = rig()
        r.controller.connect(car)
        runCurrent()
        r.controller.setCommand(DriveCommand(30, 0))
        advanceTimeBy(1_010)
        // Connected at t=100 ms. Sent on change at t=150 (after the 50 ms gap), then every 200 ms: 350, 550, 750, 950.
        assertEquals(5, r.frames().count { it == "D,30,0" })
    }

    @Test
    fun joystickFloodIsRateLimited() = runTest {
        val r = rig()
        r.controller.connect(car)
        runCurrent()
        repeat(100) { i -> r.controller.setCommand(DriveCommand(i % 100, 0)); advanceTimeBy(1) }
        // 100 changes in 100 ms but at most one frame per 50 ms (+ the first STOP).
        assertTrue("sent ${r.frames().size}", r.frames().size <= 3)
    }

    @Test
    fun commandsAreIgnoredWhileDisconnected() = runTest {
        val r = rig()
        r.controller.setCommand(DriveCommand(100, 0))
        assertEquals(DriveCommand.STOP, r.controller.command.value)
    }

    @Test
    fun deliberateDisconnectSendsStopLast() = runTest {
        val r = rig()
        r.controller.connect(car)
        runCurrent()
        r.controller.setCommand(DriveCommand(80, 0))
        advanceTimeBy(60)
        r.controller.disconnect()
        runCurrent()
        assertEquals("D,0,0", r.frames().last())
        assertEquals(LinkState.Disconnected, r.link.state.value)
        advanceTimeBy(10_000)
        assertTrue("no reconnect after a deliberate disconnect", r.events.isEmpty())
    }

    @Test
    fun afterALossTheCarIsNotResumedOnReconnect() = runTest {
        val r = rig()
        r.controller.connect(car)
        runCurrent()
        r.controller.setCommand(DriveCommand(80, 0))
        advanceTimeBy(60)
        r.link.simulateDrop()
        runCurrent()
        assertEquals(DriveCommand.STOP, r.controller.command.value)
        val before = r.frames().size

        advanceTimeBy(500 + 100 + 10) // backoff + connect delay
        assertTrue(r.link.state.value is LinkState.Connected)
        assertEquals("D,0,0", r.frames()[before]) // first frame after reconnecting is STOP, not 80
        assertEquals(
            listOf(RcEvent.ConnectionLost("Simulated: car out of range"), RcEvent.Reconnecting(1, 3), RcEvent.Reconnected),
            r.events,
        )
    }

    @Test
    fun givesUpAfterTheConfiguredAttempts() = runTest {
        val r = rig()
        r.controller.connect(car)
        runCurrent()
        r.link.reachable = false
        r.link.simulateDrop()
        advanceTimeBy(500 + 1_000 + 2_000 + 3 * 100 + 10)
        assertTrue(r.link.state.value is LinkState.Failed)
        assertEquals(RcEvent.ReconnectFailed, r.events.last())
        assertEquals(3, r.events.count { it is RcEvent.Reconnecting })
    }

    @Test
    fun stickMapping() {
        assertEquals(DriveCommand(100, -100), DriveCommand.fromStick(-1f, 1f))
        assertEquals(DriveCommand.STOP, DriveCommand.fromStick(0.03f, -0.05f)) // inside the dead zone
        assertEquals(DriveCommand(-50, 25), DriveCommand.fromStick(0.25f, -0.5f))
        assertEquals(DriveCommand(100, 0), DriveCommand.fromStick(0f, 7f)) // clamped
        assertFalse(runCatching { DriveCommand(101, 0) }.isSuccess)
        assertEquals("D,40,-20\n", PlaceholderTextEncoder.encode(DriveCommand(40, -20)).decodeToString())
    }
}
