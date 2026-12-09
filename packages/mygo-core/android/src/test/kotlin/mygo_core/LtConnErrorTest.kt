package mygo_core

import mygo_core.listen.LtConnError
import org.junit.Assert.assertEquals
import org.junit.Test

class LtConnErrorTest {
    @Test
    fun singleFailureIsDebouncedSecondShows() {
        assertEquals("", LtConnError.onReconnecting("", LtConnError.SIGNAL, 1))
        assertEquals(LtConnError.SIGNAL, LtConnError.onReconnecting("", LtConnError.SIGNAL, 2))
        assertEquals(LtConnError.P2P, LtConnError.onReconnecting("", LtConnError.P2P, 3))
    }

    @Test
    fun rejectionIsImmediateAndSticky() {
        assertEquals(LtConnError.REJECTED, LtConnError.onReconnecting("", LtConnError.REJECTED, 1))
        assertEquals(LtConnError.REJECTED, LtConnError.onReconnecting(LtConnError.REJECTED, LtConnError.SIGNAL, 5))
    }

    @Test
    fun unknownReasonKeepsCurrent() {
        assertEquals(LtConnError.P2P, LtConnError.onReconnecting(LtConnError.P2P, "", 4))
        assertEquals("", LtConnError.onReconnecting("", "boom: 10.0.0.2", 4))
    }

    @Test
    fun signalOkClearsServerProblemsButKeepsP2P() {
        assertEquals("", LtConnError.onSignalOk(LtConnError.SIGNAL))
        assertEquals("", LtConnError.onSignalOk(LtConnError.NETWORK))
        assertEquals(LtConnError.P2P, LtConnError.onSignalOk(LtConnError.P2P))
        assertEquals(LtConnError.REJECTED, LtConnError.onSignalOk(LtConnError.REJECTED))
    }
}
