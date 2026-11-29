package com.offkyo.remote.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ToggleIntentTest {
    private var now = 0L
    private val toggle = ToggleIntent(windowMs = 1_000) { now }

    @Test fun firstTapInvertsTheReportedState() {
        assertEquals(true, toggle.next(reported = false))
    }

    @Test fun unknownStateCountsAsOff() {
        assertEquals(true, toggle.next(reported = null))
    }

    @Test fun quickSecondTapUndoesTheFirstBeforeTheEchoArrives() {
        assertEquals(true, toggle.next(reported = false))
        now += 100
        assertEquals(false, toggle.next(reported = false)) // echo not here yet
    }

    @Test fun forgettingTheIntentFollowsTheReportAgain() {
        assertEquals(true, toggle.next(reported = false)) // mute
        toggle.forget() // echo AMT01 arrived, then the IR remote unmuted (AMT00)
        assertEquals(true, toggle.next(reported = false)) // mutes again instead of doing nothing
    }

    @Test fun afterTheWindowTheReportedStateWinsAgain() {
        assertEquals(true, toggle.next(reported = false))
        now += 2_000
        // The receiver ignored us (or someone unmuted with the IR remote): follow the report.
        assertEquals(true, toggle.next(reported = false))
    }
}
