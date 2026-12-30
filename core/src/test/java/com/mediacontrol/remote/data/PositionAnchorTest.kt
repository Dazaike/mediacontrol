package com.mediacontrol.remote.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PositionAnchorTest {

    @Test
    fun `position counts from when it was true, not from first display`() {
        val anchor = PositionAnchor(positionMs = 1_000, atMs = 10_000, playing = true)
        assertEquals(121_000L, anchor.positionAt(130_000, durationMs = 200_000))
    }

    @Test
    fun `local pause freezes where playback is, not where it was reported`() {
        val paused = PositionAnchor(1_000, 10_000, true).withPlaying(false, 70_000, 200_000)
        assertEquals(61_000L, paused.positionAt(90_000, 200_000))
    }

    @Test
    fun `local resume advances from the frozen position`() {
        val resumed = PositionAnchor(5_000, 10_000, false).withPlaying(true, 70_000, 200_000)
        assertEquals(8_000L, resumed.positionAt(73_000, 200_000))
    }
}
