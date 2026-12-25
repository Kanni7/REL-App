package com.robokidz.rclink

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Things the UI may want to tell the user about. */
sealed interface RcEvent {
    data class ConnectionLost(val reason: String) : RcEvent
    data class Reconnecting(val attempt: Int, val of: Int) : RcEvent
    data object Reconnected : RcEvent
    data object ReconnectFailed : RcEvent
}

/**
 * Drives the car over any [RcLink]: streams the current [DriveCommand], stops safely and reconnects.
 *
 * Safety behaviour (the phone side; see the README for what the car must do):
 * - The command is reset to STOP on every connect, on deliberate disconnect and when the link is lost,
 *   so a reconnect never resumes the last movement on its own.
 * - Before a deliberate disconnect a STOP frame is sent.
 * - While connected the current command is re-sent every [Config.resendIntervalMs], so the car can stop
 *   itself when frames stop arriving (car-side watchdog).
 * - Call [stopNow] when the controller screen goes to the background.
 *
 * @param scope where the controller runs its work; use a single-threaded scope such as `viewModelScope`.
 */
class RcController(
    private val link: RcLink,
    private val encoder: CommandEncoder,
    private val scope: CoroutineScope,
    private val config: Config = Config(),
) {
    data class Config(
        /** Minimum gap between two frames, so a fast-moving joystick cannot flood the link. 50 ms = at most 20 frames/s. */
        val minGapMs: Long = 50,
        /** The current command is re-sent this often even if it did not change. 0 = send only on change. */
        val resendIntervalMs: Long = 200,
        /** Reconnect attempts after an unexpected loss. 0 = do not reconnect. */
        val reconnectAttempts: Int = 3,
        /** Wait before the first reconnect attempt; doubled for every further attempt. */
        val reconnectBackoffMs: Long = 500,
    ) {
        init {
            require(minGapMs > 0) { "minGapMs must be > 0" }
            require(resendIntervalMs == 0L || resendIntervalMs >= minGapMs) { "resendIntervalMs must be 0 or >= minGapMs" }
            require(reconnectAttempts >= 0 && reconnectBackoffMs >= 0)
        }
    }

    private val _command = MutableStateFlow(DriveCommand.STOP)

    /** The command currently being sent (STOP while not connected). */
    val command: StateFlow<DriveCommand> = _command.asStateFlow()

    val state: StateFlow<LinkState> get() = link.state

    private val _events = MutableSharedFlow<RcEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<RcEvent> = _events.asSharedFlow()

    private var streamJob: Job? = null
    private var reconnectJob: Job? = null
    private var lastTarget: RcTarget? = null
    private var wantConnected = false

    init {
        scope.launch { link.state.collect(::onState) }
    }

    /** Connects to [target]. Returns true when connected. */
    suspend fun connect(target: RcTarget): Boolean {
        lastTarget = target
        wantConnected = true
        reconnectJob?.cancel()
        _command.value = DriveCommand.STOP
        return link.connect(target)
    }

    /** Stops the car and closes the connection. No automatic reconnect afterwards. */
    suspend fun disconnect() {
        wantConnected = false
        reconnectJob?.cancel()
        _command.value = DriveCommand.STOP
        if (link.state.value is LinkState.Connected) link.send(encoder.encode(DriveCommand.STOP))
        stopStreaming()
        link.disconnect()
    }

    /** Sets what the car should do. Ignored (kept at STOP) while not connected. */
    fun setCommand(command: DriveCommand) {
        if (link.state.value is LinkState.Connected) _command.value = command
    }

    /** Emergency stop: the next frame sent is STOP. */
    fun stopNow() {
        _command.value = DriveCommand.STOP
    }

    private fun onState(s: LinkState) {
        when (s) {
            is LinkState.Connected -> startStreaming()
            is LinkState.Lost -> {
                stopStreaming()
                _command.value = DriveCommand.STOP
                _events.tryEmit(RcEvent.ConnectionLost(s.reason))
                if (wantConnected && reconnectJob?.isActive != true) startReconnecting()
            }
            else -> {
                stopStreaming()
                _command.value = DriveCommand.STOP
            }
        }
    }

    private fun startStreaming() {
        streamJob?.cancel()
        streamJob = scope.launch {
            while (isActive) {
                val sent = _command.value
                link.send(encoder.encode(sent)) // on failure the link reports Lost, which ends this loop
                delay(config.minGapMs)
                if (config.resendIntervalMs > 0) {
                    withTimeoutOrNull(config.resendIntervalMs - config.minGapMs) { _command.first { it != sent } }
                } else {
                    _command.first { it != sent }
                }
            }
        }
    }

    private fun stopStreaming() {
        streamJob?.cancel()
        streamJob = null
    }

    private fun startReconnecting() {
        val target = lastTarget ?: return
        if (config.reconnectAttempts == 0) return
        reconnectJob = scope.launch {
            var wait = config.reconnectBackoffMs
            for (attempt in 1..config.reconnectAttempts) {
                delay(wait)
                if (!wantConnected) return@launch
                _events.emit(RcEvent.Reconnecting(attempt, config.reconnectAttempts))
                if (link.connect(target)) {
                    _events.emit(RcEvent.Reconnected)
                    return@launch
                }
                wait *= 2
            }
            _events.emit(RcEvent.ReconnectFailed)
        }
    }
}
