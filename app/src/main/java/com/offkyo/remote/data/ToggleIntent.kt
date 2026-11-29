package com.offkyo.remote.data

/**
 * Works out the target of a toggle (e.g. mute) when the receiver's echo may not have arrived
 * yet. Two quick taps must mean "on, then off", not "on, on". Within [windowMs] of the last
 * tap, the last requested value counts as current; after that, the reported value does.
 */
class ToggleIntent(private val windowMs: Long = 1_500, private val clock: () -> Long) {
    private var last: Boolean? = null
    private var at = 0L

    /** Drop the pending intent: a fresh report arrived, or the command was never sent. */
    fun forget() {
        last = null
    }

    fun next(reported: Boolean?): Boolean {
        val now = clock()
        val current = last?.takeIf { now - at < windowMs } ?: reported ?: false
        return (!current).also {
            last = it
            at = now
        }
    }
}
