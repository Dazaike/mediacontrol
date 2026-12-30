package com.mediacontrol.remote.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SelectionPinTest {

    private fun session(pkg: String, playing: Boolean, idle: Boolean = !playing) =
        SessionCandidate(pkg, pkg, playing, 0L, idle)

    private fun SelectionPin?.after(vararg live: SessionCandidate) = this?.let { updatePin(it, live.toList()) }

    @Test
    fun `picked player holds while the other one keeps playing`() {
        val pin = SelectionPin("b", ignored = setOf("a"))
            .after(session("a", true), session("b", false))
            .after(session("a", true), session("b", false))
        assertEquals("b", pin?.packageName)
    }

    @Test
    fun `buffering between tracks is not a new start`() {
        val pin = SelectionPin("b", ignored = setOf("a"))
            .after(session("a", false, idle = false), session("b", false))
            .after(session("a", true), session("b", false))
        assertNotNull(pin)
    }

    @Test
    fun `resuming a paused player takes control back`() {
        val pin = SelectionPin("b", ignored = setOf("a"))
            .after(session("a", false), session("b", false))
            .after(session("a", true), session("b", false))
        assertNull(pin)
    }

    @Test
    fun `pick survives while the app is still launching`() {
        val pin = SelectionPin("b", ignored = setOf("a")).after(session("a", true))
        assertNotNull(pin)
    }

    @Test
    fun `pick ends when the picked session goes away`() {
        val pin = SelectionPin("b", ignored = emptySet())
            .after(session("b", false))
            .after(session("a", false))
        assertNull(pin)
    }
}
