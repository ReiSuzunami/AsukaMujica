package mygo_core

import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import mygo_core.auth.SignInSessions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** SignInSessions: cancel vs ensureEngine, ownership, and one session generation per success. */
class SignInSessionOwnershipTest : SignInSessionsTestSupport() {
    @After
    fun tearDown() = closeSessions()

    // ---- cancel vs ensureEngine, ownership ----

    @Test
    fun cancelDuringEnsureEngineNeverCallsSignInAndTheNextAttemptStartsCleanly() {
        engineGate = CountDownLatch(1)
        assertTrue(s.start("p").ok)
        waitFor("a1 inside ensureEngine") { engineEntered.get() == 1 }
        assertEquals(SignInSessions.Phase.PRE_ENGINE, s.phase("a1"))

        assertTrue(s.cancel("p", "a1"))
        assertEquals("cancelled", s.current("p").status)
        assertEquals(SignInSessions.Phase.CANCELLED, s.phase("a1"))
        // Not in the engine yet: nothing to cancel there either.
        assertTrue(cancels.isEmpty())

        // ensureEngine returns after the cancel: Go's signIn is never invoked for a1.
        engineGate.countDown()
        waitFor("a1's runner finished") { s.phase("a1") == null }
        Thread.sleep(50)
        assertFalse(calls.contains("p/a1"))
        assertEquals("cancelled", s.current("p").status)
        // Cancelled before entering Go engine: never marked nor mutated.
        assertTrue(marked.isEmpty())
        assertTrue(mutated.isEmpty())

        // Attempt B starts cleanly and reaches the engine.
        val b = s.start("p")
        assertTrue(b.ok)
        assertEquals("a2", b.data)
        waitFor("a2 in engine") { calls.contains("p/a2") }
        assertEquals(listOf("p/a2"), calls.toList())
        assertEquals(SignInSessions.Phase.IN_ENGINE, s.phase("a2"))
        answers["a2"] = """{"ok":true,"data":{"attemptId":"a2","account":{"name":"B"},"storageMutated":false}}"""
        gate("a2").countDown()
        waitFor("a2 succeeded") { s.current("p").status == "succeeded" }
        assertEquals("a2", s.current("p").attemptId)
    }

    @Test
    fun ensureEngineFailureEndsTheAttemptWithoutSignIn() {
        engineFailure = """{"ok":false,"code":"setup","error":"engine not initialized MUSIC_U=x1"}"""
        s.start("p")
        waitFor("failed") { s.current("p").status == "failed" }
        assertEquals("setup", s.current("p").errorCode)
        assertEquals("engine not initialized MUSIC_U=[redacted]", s.current("p").errorMessage)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun cancelChecksOwnershipBeforeTouchingAnything() {
        s.start("p")
        s.start("q")
        waitFor("both in engine") { calls.contains("p/a1") && calls.contains("q/a2") }
        s.windowChanged("q", "a2", open = true)
        // q's attempt through p: refused, nothing tombstoned, closed or cancelled.
        assertFalse(s.cancel("p", "a2"))
        assertFalse(s.isTombstoned("a2"))
        assertTrue(closed.isEmpty())
        assertTrue(cancels.isEmpty())
        assertEquals("running", s.current("q").status)
        assertTrue(s.current("q").hasWebWindow)
        // An unknown attempt id: the same.
        assertFalse(s.cancel("p", "nope"))
        assertFalse(s.isTombstoned("nope"))
        assertTrue(closed.isEmpty())
        assertEquals("running", s.current("p").status)
    }

    @Test
    fun startRegistersTheAttemptBeforeItIsVisibleAsRunning() {
        // A cancel issued the moment "running" is observable always finds the attempt.
        val seen = java.util.concurrent.atomic.AtomicBoolean(false)
        engineGate = CountDownLatch(1)
        val watcher = Thread {
            while (s.current("p").status != "running") Thread.yield()
            seen.set(s.cancel("p", s.current("p").attemptId))
        }
        watcher.start()
        s.start("p")
        watcher.join(5_000)
        assertTrue(seen.get())
        engineGate.countDown()
        waitFor("a1 finished") { s.phase("a1") == null }
        assertFalse(calls.contains("p/a1"))
        assertEquals("cancelled", s.current("p").status)
        // Cancelled before entering Go engine: never marked nor mutated.
        assertTrue(marked.isEmpty())
        assertTrue(mutated.isEmpty())
    }

    // ---- one session generation per success, keep-alive notifications ----

    @Test
    fun successWithoutStorageMutationStillStartsANewSessionGeneration() {
        s.start("p")
        answers["a1"] = """{"ok":true,"data":{"attemptId":"a1","account":{"name":"mem"},"storageMutated":false}}"""
        gate("a1").countDown()
        waitFor("success") { s.current("p").status == "succeeded" }
        assertFalse(s.current("p").storageMutated)
        assertEquals(listOf("p"), mutated)
        assertTrue(unchanged.isEmpty())
    }

    @Test
    fun activeChangesAreDeliveredOutsideTheSessionLock() {
        s.start("p")
        answers["a1"] = """{"ok":false,"code":"signIn","error":"rejected"}"""
        gate("a1").countDown()
        waitFor("failure") { s.current("p").status == "failed" }
        waitFor("inactive delivered") { activeCalls.lastOrNull() == false }
        assertEquals(listOf(true, false), activeCalls.toList())
        assertEquals(0, activeCallsUnderLock.get())
    }

    @Test
    fun everyNewAttemptNotifiesActiveSoAnEndedKeepAliveRestarts() {
        s.start("p")
        s.start("q") // already active: still announced (the keep-alive may have timed out)
        assertEquals(listOf(true, true), activeCalls.toList())
        s.start("p") // busy: nothing new
        assertEquals(listOf(true, true), activeCalls.toList())
        assertEquals(0, activeCallsUnderLock.get())
    }

    @Test
    fun lateStorageMutationAfterSheetClearBroadcastsIdleInvalidationWithoutRevivingSheet() = kotlinx.coroutines.runBlocking {
        val seen = Collections.synchronizedList(mutableListOf<SignInSessionState>())
        val collector = scope.launch(Dispatchers.Unconfined) {
            s.transitions.collect { seen.add(it) }
        }
        try {
            val att = s.start("p").data
            waitFor("in engine") { s.phase(att) == SignInSessions.Phase.IN_ENGINE }
            // User cancels and the dismissed sheet clears native state to idle BEFORE Go finishes.
            assertTrue(s.cancel("p", att))
            s.clear("p")
            assertEquals(SignInSessions.IDLE, s.current("p").status)

            // Go finishes teardown reporting storageMutated=true.
            answers[att] = """{"ok":false,"code":"cancelled","data":{"attemptId":"$att","storageMutated":true}}"""
            gate(att).countDown()
            waitFor("idle invalidation broadcast") {
                seen.any { it.pluginId == "p" && it.attemptId == att && it.status == SignInSessions.IDLE && it.storageMutated }
            }
            // Dismissed sheet stays idle and is never revived or marked succeeded.
            assertEquals(SignInSessions.IDLE, s.current("p").status)
            assertEquals("", s.current("p").attemptId)
        } finally {
            collector.cancel()
        }
    }
}
