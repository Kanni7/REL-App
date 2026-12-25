package com.robokidz.rclink

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * What the car should do right now.
 * @param throttle -100 (full reverse) .. 100 (full forward)
 * @param steering -100 (full left) .. 100 (full right)
 */
data class DriveCommand(val throttle: Int, val steering: Int) {
    init {
        require(throttle in -100..100) { "throttle must be in -100..100, was $throttle" }
        require(steering in -100..100) { "steering must be in -100..100, was $steering" }
    }

    val isStop: Boolean get() = throttle == 0 && steering == 0

    companion object {
        val STOP = DriveCommand(0, 0)

        /**
         * Converts a joystick position to a command.
         * @param x -1 (left) .. 1 (right)
         * @param y -1 (down / reverse) .. 1 (up / forward)
         * @param deadZone positions closer to the centre than this (per axis) count as zero.
         */
        fun fromStick(x: Float, y: Float, deadZone: Float = 0.06f): DriveCommand =
            DriveCommand(throttle = axis(y, deadZone), steering = axis(x, deadZone))

        private fun axis(v: Float, deadZone: Float): Int {
            val c = v.coerceIn(-1f, 1f)
            return if (abs(c) < deadZone) 0 else (c * 100).roundToInt()
        }
    }
}

/** Turns a [DriveCommand] into the bytes the car expects. */
fun interface CommandEncoder {
    fun encode(command: DriveCommand): ByteArray
}

/**
 * PLACEHOLDER format until the car's real one is known: `D,<throttle>,<steering>\n` in ASCII,
 * e.g. `D,40,-20\n`. Easy to read in logs and in a serial monitor on an ESP32 test board.
 * Replace with the car's actual protocol.
 */
object PlaceholderTextEncoder : CommandEncoder {
    override fun encode(command: DriveCommand): ByteArray =
        "D,${command.throttle},${command.steering}\n".encodeToByteArray()
}
