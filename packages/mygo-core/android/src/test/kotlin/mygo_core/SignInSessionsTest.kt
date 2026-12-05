package mygo_core

import kotlinx.coroutines.cancel
import mygo_core.auth.SignInSessions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** SignInSessions: single flight, outcomes, storage mutations, tombstones and prompts. */
class SignInSessionsTest : SignInSessionsTestSupport() {
    @After
    fun tearDown() = closeSessions()

    @Test
    fun singleFlightPerPluginAndSuccess() {
        val r = s.start("p")
        assertTrue(r.ok)
        assertEquals("a1", r.data)
        assertEquals("running", s.current("p").status)
        val busy = s.start("p")
        assertFalse(busy.ok)
        assertEquals("busy", busy.code)
        // Another plugin is independent.
        assertTrue(s.start("q").ok)

        answers["a1"] = """{"ok":true,"data":{"attemptId":"a1","account":{"name":"Rei"},"storageMutated":true}}"""
        gate("a1").countDown()
        waitFor("success") { s.current("p").status == "succeeded" }
        val st = s.current("p")
        assertEquals("a1", st.attemptId)
        assertEquals("""{"name":"Rei"}""", st.accountJson)
        assertTrue(st.storageMutated)
        // Marked before the engine call, one new generation after it (q's attempt is still in the engine).
        assertEquals(1, marked.count { it == "p" })
        assertEquals(listOf("p"), mutated)
        assertTrue(unchanged.isEmpty())
    }

    @Test
    fun failureCarriesCodeAndSanitizedMessage() {
        s.start("p")
        answers["a1"] = """{"ok":false,"code":"signIn","error":"rejected MUSIC_U=abc"}"""
        gate("a1").countDown()
        waitFor("failure") { s.current("p").status == "failed" }
        assertEquals("signIn", s.current("p").errorCode)
        assertEquals("rejected MUSIC_U=[redacted]", s.current("p").errorMessage)
        // A failure that wrote nothing: no new generation, the mark cleared.
        assertEquals(listOf("p"), marked)
        assertTrue(mutated.isEmpty())
        assertEquals(listOf("p"), unchanged)
    }

    @Test
    fun cancelledInEngineSignInWithoutStorageMutationKeepsTheGeneration() {
        s.start("p")
        waitFor("a1 in engine") { calls.contains("p/a1") }
        s.cancel("p", "a1")
        // Tap Sign In, then Cancel: nothing written, so playback and caches stay.
        answers["a1"] = """{"ok":false,"code":"cancelled","error":"sign-in cancelled"}"""
        gate("a1").countDown()
        waitFor("a1 runner exited") { s.phase("a1") == null }
        assertEquals("cancelled", s.current("p").status)
        assertEquals(listOf("p"), marked)
        assertTrue(mutated.isEmpty())
        assertEquals(listOf("p"), unchanged)
    }

    @Test
    fun cancelledInEngineSignInWithStorageMutationStartsANewGeneration() {
        s.start("p")
        waitFor("a1 in engine") { calls.contains("p/a1") }
        s.cancel("p", "a1")
        answers["a1"] = """{"ok":false,"code":"cancelled","error":"sign-in cancelled","data":{"storageMutated":true}}"""
        gate("a1").countDown()
        waitFor("a1 runner exited") { s.phase("a1") == null }
        assertEquals("cancelled", s.current("p").status)
        assertEquals(listOf("p"), mutated)
        assertTrue(unchanged.isEmpty())
    }

    @Test
    fun failedSignInWithTopLevelStorageMutationStartsANewGeneration() {
        s.start("p")
        answers["a1"] = """{"ok":false,"code":"signIn","error":"half way","storageMutated":true}"""
        gate("a1").countDown()
        waitFor("failure") { s.current("p").status == "failed" }
        assertEquals(listOf("p"), mutated)
        assertTrue(unchanged.isEmpty())
    }

    @Test
    fun failedSignInReportsStorageMutationToTheApp() {
        s.start("p")
        answers["a1"] = """{"ok":false,"code":"signIn","error":"half way","data":{"storageMutated":true}}"""
        gate("a1").countDown()
        waitFor("failure") { s.current("p").status == "failed" }
        val st = s.current("p")
        assertEquals("signIn", st.errorCode)
        assertTrue(st.storageMutated)
        assertEquals(listOf("p"), mutated)
    }

    @Test
    fun failedSignInWithoutStorageMutationReportsNone() {
        s.start("p")
        answers["a1"] = """{"ok":false,"code":"signIn","error":"rejected"}"""
        gate("a1").countDown()
        waitFor("failure") { s.current("p").status == "failed" }
        assertFalse(s.current("p").storageMutated)
    }

    @Test
    fun cancelledEnvelopeReportsStorageMutationToTheApp() {
        // The engine's own cancel (no tombstone): the session is still active when the answer lands.
        s.start("p")
        waitFor("a1 in engine") { calls.contains("p/a1") }
        answers["a1"] = """{"ok":false,"code":"cancelled","error":"sign-in cancelled","data":{"storageMutated":true}}"""
        gate("a1").countDown()
        waitFor("cancelled") { s.current("p").status == "cancelled" }
        waitFor("a1 runner exited") { s.phase("a1") == null }
        val st = s.current("p")
        assertEquals("cancelled", st.errorCode)
        assertTrue(st.storageMutated)
        assertEquals(listOf("p"), mutated)
    }

    @Test
    fun tombstonedAttemptStillReportsStorageMutationOnItsCancelledState() {
        // cancel() ends the session at once; the engine's late answer says it wrote storage anyway.
        s.start("p")
        waitFor("a1 in engine") { calls.contains("p/a1") }
        s.cancel("p", "a1")
        assertEquals("cancelled", s.current("p").status)
        assertFalse(s.current("p").storageMutated)
        answers["a1"] = """{"ok":false,"code":"cancelled","error":"sign-in cancelled","data":{"storageMutated":true}}"""
        gate("a1").countDown()
        waitFor("a1 runner exited") { s.phase("a1") == null }
        val st = s.current("p")
        assertEquals("cancelled", st.status)
        assertEquals("a1", st.attemptId)
        assertTrue(st.storageMutated)
        assertEquals(listOf("p"), mutated)
    }

    @Test
    fun tombstonedLateSuccessIsCancelledButReportsStorageMutation() {
        s.start("p")
        waitFor("a1 in engine") { calls.contains("p/a1") }
        s.onEngineCancelledWeb("p", "a1")
        answers["a1"] = """{"ok":true,"data":{"attemptId":"a1","storageMutated":true}}"""
        gate("a1").countDown()
        waitFor("cancelled") { s.current("p").status == "cancelled" }
        waitFor("a1 runner exited") { s.phase("a1") == null }
        assertTrue(s.current("p").storageMutated)
        assertEquals("", s.current("p").accountJson)
    }

    @Test
    fun tombstonedStorageMutationNeverTouchesANewerAttempt() {
        s.start("p")
        waitFor("a1 in engine") { calls.contains("p/a1") }
        s.cancel("p", "a1")
        s.start("p")
        answers["a1"] = """{"ok":false,"code":"cancelled","data":{"storageMutated":true}}"""
        gate("a1").countDown()
        waitFor("a1 runner exited") { s.phase("a1") == null }
        val st = s.current("p")
        assertEquals("a2", st.attemptId)
        assertFalse(st.storageMutated)
    }

    @Test
    fun anUnpersistedWriteAheadMarkFailsTheAttemptWithoutCallingTheEngine() {
        val failing = SignInSessions(
            scope = scope,
            signIn = { plugin, attempt ->
                calls += "$plugin/$attempt"
                """{"ok":true,"data":{}}"""
            },
            cancelEngine = { _, _ -> },
            onBeforeSignIn = { throw java.io.IOException("failed to persist identityDirty for $it") },
            newAttemptId = { "m1" },
        )
        assertTrue(failing.start("p").ok)
        waitFor("failure") { failing.current("p").status == "failed" }
        assertEquals("internalError", failing.current("p").errorCode)
        assertTrue(calls.isEmpty())
        waitFor("m1 runner exited") { failing.phase("m1") == null }
    }

    @Test
    fun identityChangedReadsSuccessAndStorageMutation() {
        assertTrue(s.identityChanged("""{"ok":true,"data":{"storageMutated":false}}"""))
        assertTrue(s.identityChanged("""{"ok":false,"code":"cancelled","data":{"storageMutated":true}}"""))
        assertTrue(s.identityChanged("""{"ok":false,"storageMutated":true}"""))
        assertFalse(s.identityChanged("""{"ok":false,"code":"cancelled"}"""))
        assertFalse(s.identityChanged("""{"ok":false,"data":{"storageMutated":false}}"""))
        assertFalse(s.identityChanged("not json"))
    }

    @Test
    fun promptsAreFencedByAttemptAndReplayed() {
        s.start("p")
        assertFalse(s.prompt("p", "stale", "qr-old", "old"))
        assertFalse(s.prompt("p", "", "qr", "t"))
        assertTrue(s.prompt("p", "a1", "https://qr", "scan me"))
        val st = s.current("p")
        assertEquals("prompting", st.status)
        assertEquals("https://qr", st.qr)
        assertEquals(listOf(st), s.nonIdle())
        // Still single-flight while prompting.
        assertEquals("busy", s.start("p").code)
    }

    @Test
    fun lateResultOfAnOlderAttemptNeverTouchesTheNewOne() {
        s.start("p")
        s.cancel("p", "a1")
        assertEquals("cancelled", s.current("p").status)
        val second = s.start("p")
        assertEquals("a2", second.data)
        // a1's engine call returns (late) with a success: ignored.
        answers["a1"] = """{"ok":true,"data":{"attemptId":"a1","account":{"name":"old"},"storageMutated":false}}"""
        gate("a1").countDown()
        waitFor("a2 started") { calls.contains("p/a2") }
        assertEquals("a2", s.current("p").attemptId)
        assertEquals("running", s.current("p").status)
    }

    @Test
    fun nextAttemptWaitsForThePreviousEngineCall() {
        s.start("p")
        waitFor("a1 running in engine") { calls.contains("p/a1") }
        s.cancel("p", "a1")
        s.start("p")
        Thread.sleep(100)
        assertFalse("a2 must wait for a1's engine call", calls.contains("p/a2"))
        gate("a1").countDown()
        waitFor("a2 runs") { calls.contains("p/a2") }
    }

    @Test
    fun cancelTombstonesClosesWindowsAndCancelsEngine() {
        s.start("p")
        waitFor("a1 running in engine") { calls.contains("p/a1") }
        assertEquals(SignInSessions.Phase.IN_ENGINE, s.phase("a1"))
        s.windowChanged("p", "a1", open = true)
        assertTrue(s.current("p").hasWebWindow)
        assertTrue(s.cancel("p", "a1"))
        assertTrue(s.isTombstoned("a1"))
        assertEquals(listOf("p/a1"), closed)
        assertEquals(listOf("p/a1"), cancels)
        val st = s.current("p")
        assertEquals("cancelled", st.status)
        assertFalse(st.hasWebWindow)
        // A late prompt of the cancelled attempt is dropped.
        assertFalse(s.prompt("p", "a1", "qr", "t"))
        assertEquals("cancelled", s.current("p").status)
    }

    @Test
    fun cancelWithEmptyAttemptTargetsTheActiveOne() {
        s.start("p")
        assertTrue(s.cancel("p", ""))
        assertEquals("cancelled", s.current("p").status)
        assertFalse(s.cancel("p", "")) // nothing active any more
    }

    @Test
    fun engineCancelBeforeWebSignInTombstonesTheAttempt() {
        // Go's cancelWebSignIn may reach the host before the webSignIn it targets.
        s.start("p")
        waitFor("a1 running in engine") { calls.contains("p/a1") }
        s.onEngineCancelledWeb("p", "a1")
        assertTrue(s.isTombstoned("a1")) // webSignIn(a1) will answer cancelled at once
        assertEquals(listOf("p/a1"), closed)
        assertTrue(cancels.isEmpty()) // never calls back into the engine
        // The engine's own answer then ends the session as cancelled.
        answers["a1"] = """{"ok":false,"code":"cancelled","error":"sign-in cancelled"}"""
        gate("a1").countDown()
        waitFor("cancelled") { s.current("p").status == "cancelled" }
    }

    @Test
    fun lateSuccessAfterCancelStillInvalidatesWrittenStorage() {
        s.start("p")
        waitFor("a1 running in engine") { calls.contains("p/a1") }
        s.onEngineCancelledWeb("p", "a1")
        answers["a1"] = """{"ok":true,"data":{"attemptId":"a1","storageMutated":true}}"""
        gate("a1").countDown()
        waitFor("cancelled") { s.current("p").status == "cancelled" }
        waitFor("a1 runner exited") { s.phase("a1") == null }
        assertEquals(listOf("p"), mutated)
    }

    @Test
    fun cancelBeforeTheEngineCallStartsSkipsIt() {
        // The previous attempt still unwinds, so a2 waits; cancelling a2 meanwhile
        // means its engine call never happens at all.
        s.start("p")
        waitFor("a1 running in engine") { calls.contains("p/a1") }
        s.cancel("p", "a1")
        s.start("p")
        s.cancel("p", "a2")
        gate("a1").countDown()
        Thread.sleep(100)
        assertFalse(calls.contains("p/a2"))
        assertEquals("cancelled", s.current("p").status)
        assertEquals("a2", s.current("p").attemptId)
    }

    @Test
    fun tombstonesExpire() {
        s.start("p")
        s.cancel("p", "a1")
        assertTrue(s.isTombstoned("a1"))
        now += SignInSessions.TOMBSTONE_MS + 1
        assertFalse(s.isTombstoned("a1"))
        assertFalse(s.isTombstoned(""))
    }

    @Test
    fun clearOnlyResetsTerminalStates() {
        s.start("p")
        s.clear("p")
        assertEquals("running", s.current("p").status)
        s.cancel("p", "a1")
        s.clear("p")
        assertEquals("idle", s.current("p").status)
        assertTrue(s.nonIdle().isEmpty())
        s.clear("unknown") // no-op
        assertEquals("idle", s.current("unknown").status)
    }

    @Test
    fun windowClosingClearsTheFlagEvenAfterTheOutcome() {
        s.start("p")
        s.windowChanged("p", "a1", open = true)
        answers["a1"] = """{"ok":true,"data":{"attemptId":"a1","storageMutated":false}}"""
        gate("a1").countDown()
        waitFor("success") { s.current("p").status == "succeeded" }
        assertFalse(s.current("p").hasWebWindow)
        s.windowChanged("p", "a1", open = false)
        assertFalse(s.current("p").hasWebWindow)
    }

    @Test
    fun blankPluginIsRejected() {
        val r = s.start(" ")
        assertFalse(r.ok)
        assertEquals("notFound", r.code)
    }
}
