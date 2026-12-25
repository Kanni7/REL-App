package com.robokidz.rclink

import kotlinx.coroutines.flow.StateFlow

/** How the phone talks to the car. One [RcLink] implementation per kind. */
enum class LinkKind { BLE, CLASSIC, WIFI, FAKE }

/**
 * The car to connect to.
 * @param address BLE / Classic MAC address, Wi-Fi host, or any id for the fake link.
 * @param name Name shown to the user, if known.
 */
data class RcTarget(val address: String, val name: String? = null) {
    val label: String get() = name ?: address
}

/** Connection state of a link. */
sealed interface LinkState {
    /** Not connected, and nobody is trying to connect. Also the state after a deliberate disconnect. */
    data object Disconnected : LinkState

    data class Connecting(val target: RcTarget) : LinkState

    data class Connected(val target: RcTarget) : LinkState

    /** The connection dropped without the user asking (out of range, car switched off, write failed). */
    data class Lost(val target: RcTarget, val reason: String) : LinkState

    /** A connect attempt did not succeed. */
    data class Failed(val target: RcTarget, val reason: String) : LinkState
}

/**
 * One way of sending bytes to the car: BLE, Bluetooth Classic, Wi-Fi or a fake link for testing.
 * The rest of the module (and the host app) only depends on this interface, so the transport can be
 * swapped without touching the controller screen.
 *
 * Implementations must be safe to call from the main thread and may update [state] from any thread.
 */
interface RcLink {
    val kind: LinkKind

    val state: StateFlow<LinkState>

    /**
     * Connects to [target]. Suspends until the link is [LinkState.Connected] (returns true)
     * or the attempt failed (returns false, state [LinkState.Failed]).
     */
    suspend fun connect(target: RcTarget): Boolean

    /** Closes the connection on purpose. State becomes [LinkState.Disconnected]. */
    suspend fun disconnect()

    /**
     * Sends one frame. Returns false when not connected or when the write failed.
     * A failed write on a live connection should move the state to [LinkState.Lost].
     */
    suspend fun send(frame: ByteArray): Boolean
}
