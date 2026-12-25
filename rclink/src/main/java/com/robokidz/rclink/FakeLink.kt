package com.robokidz.rclink

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A pretend car, for the emulator (which has no Bluetooth) and for unit tests.
 * Records every frame it "receives" and can simulate a dropped connection or an unreachable car.
 */
class FakeLink(private val connectDelayMs: Long = 400) : RcLink {
    override val kind = LinkKind.FAKE

    private val _state = MutableStateFlow<LinkState>(LinkState.Disconnected)
    override val state: StateFlow<LinkState> = _state.asStateFlow()

    /** When false, connect attempts fail (car switched off / out of range). */
    @Volatile var reachable: Boolean = true

    private val _framesReceived = MutableStateFlow(0)
    val framesReceived: StateFlow<Int> = _framesReceived.asStateFlow()

    private val _lastFrame = MutableStateFlow<ByteArray?>(null)
    val lastFrame: StateFlow<ByteArray?> = _lastFrame.asStateFlow()

    private val history = ArrayDeque<ByteArray>()

    /** The most recent frames received (at most 500), oldest first. */
    fun history(): List<ByteArray> = synchronized(history) { history.toList() }

    override suspend fun connect(target: RcTarget): Boolean {
        _state.value = LinkState.Connecting(target)
        delay(connectDelayMs)
        return if (reachable) {
            _state.value = LinkState.Connected(target)
            true
        } else {
            _state.value = LinkState.Failed(target, "Simulated: the car did not answer")
            false
        }
    }

    override suspend fun disconnect() {
        _state.value = LinkState.Disconnected
    }

    override suspend fun send(frame: ByteArray): Boolean {
        if (_state.value !is LinkState.Connected) return false
        synchronized(history) {
            history.addLast(frame)
            if (history.size > 500) history.removeFirst()
        }
        _lastFrame.value = frame
        _framesReceived.value += 1
        return true
    }

    /** Pretends the connection dropped (e.g. the car drove out of range). */
    fun simulateDrop(reason: String = "Simulated: car out of range") {
        val s = _state.value
        if (s is LinkState.Connected) _state.value = LinkState.Lost(s.target, reason)
    }
}
