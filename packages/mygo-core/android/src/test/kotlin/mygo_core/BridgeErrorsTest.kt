package mygo_core

import kotlinx.coroutines.runBlocking
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.BridgeErrors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** BridgeCoordinator: envelopes, error codes, callResult and the shared redaction vectors. */
class BridgeErrorsTest : BridgeTestSupport() {
    @Before
    fun setUp() = substituteTheEnvironment()

    @After
    fun tearDown() = restoreTheEnvironment()

    @Test
    fun errorForMapsEveryCode() {
        assertEquals(MyGoError.CANCELLED, BridgeCoordinator.errorFor("cancelled"))
        assertEquals(MyGoError.NOT_FOUND, BridgeCoordinator.errorFor("notFound"))
        assertEquals(MyGoError.ALREADY_INSTALLED, BridgeCoordinator.errorFor("alreadyInstalled"))
        assertEquals(MyGoError.INTERNAL_ERROR, BridgeCoordinator.errorFor("internalError"))
        assertEquals(MyGoError.INTERNAL_ERROR, BridgeCoordinator.errorFor("error"))
        assertEquals(MyGoError.INTERNAL_ERROR, BridgeCoordinator.errorFor("somethingNew"))
        assertEquals(MyGoError.SIGN_IN, BridgeCoordinator.errorFor("signIn"))
        assertEquals(MyGoError.BUSY, BridgeCoordinator.errorFor("busy"))
        // Every declared error round-trips through its wire code.
        for (e in MyGoError.values()) assertEquals(e, BridgeCoordinator.errorFor(BridgeCoordinator.codeOf(e)))
    }

    @Test
    fun envelopesBecomeSanitizedCallResults() {
        val ok = BridgeCoordinator.toCallResult("""{"ok":true,"data":{"id":"p"}}""")
        assertTrue(ok.ok)
        assertEquals("""{"id":"p"}""", ok.data)
        val bad = BridgeCoordinator.toCallResult(
            """{"ok":false,"code":"signIn","error":"need login, Cookie: MUSIC_U=secret1234"}""",
        )
        assertFalse(bad.ok)
        assertEquals("signIn", bad.code)
        assertFalse(bad.message, bad.message.contains("secret1234"))
        assertEquals("", bad.data)
        val legacy = BridgeCoordinator.toCallResult("""{"ok":false,"code":"error","error":"x"}""")
        assertEquals("internalError", legacy.code)
        val garbage = BridgeCoordinator.toCallResult("not json at all")
        assertFalse(garbage.ok)
        assertEquals("internalError", garbage.code)
    }

    @Test
    fun genericSignInCallIsRejected() = runBlocking {
        val r = BridgeCoordinator.call("p", "signIn", "null")
        assertFalse(r.ok)
        assertEquals("unsupported", r.code)
        assertEquals("use startSignIn for sign-in sessions", r.message)
        assertEquals("", r.data)
    }

    @Test
    fun setSettingAndSignOutAreIdentityMethods() {
        assertTrue("setSetting" in BridgeCoordinator.IDENTITY_METHODS)
        assertTrue("signOut" in BridgeCoordinator.IDENTITY_METHODS)
        assertFalse("search" in BridgeCoordinator.IDENTITY_METHODS)
    }

    @Test
    fun callResultMapsThrowables() = runBlocking {
        val ok = BridgeCoordinator.callResult { "\"x\"" }
        assertTrue(ok.ok)
        val declared = BridgeCoordinator.callResult { throw MyGoException(MyGoError.UNAVAILABLE) }
        assertEquals("unavailable", declared.code)
        val other = BridgeCoordinator.callResult { throw IllegalStateException("token=abcdef1234567890 boom") }
        assertEquals("internalError", other.code)
        assertFalse(other.message.contains("abcdef1234567890"))
        // A cancellation that isn't the caller's own (a superseded load) is code "cancelled".
        val cancelled = BridgeCoordinator.callResult { throw kotlinx.coroutines.CancellationException("superseded") }
        assertEquals(BridgeCoordinator.CANCELLED, cancelled)
    }

    // ---- sanitizing: the shared Go/Kotlin vectors ----

    @Test
    fun sanitizeMatchesEverySharedRedactionVector() {
        val root = redactionVectors()
        assertEquals(BridgeCoordinator.MAX_MESSAGE_CHARS, root.getInt("maxChars"))
        val vectors = root.getJSONArray("vectors")
        assertEquals(17, vectors.length())
        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            assertEquals(v.getString("name"), v.getString("expected"), clean(v.getString("input")))
        }
    }

    @Test
    fun sanitizeTruncatesTo500Chars() {
        val raw = "word ".repeat(200)
        val s = clean(raw)
        assertEquals(500, s.length)
        assertTrue(s.endsWith("…"))
        // 500 characters exactly (after trimming): kept whole.
        val fits = "x".repeat(10) + " word".repeat(98)
        assertEquals(500, fits.length)
        assertEquals(fits, clean(fits))
        assertEquals("short", clean("short"))
    }

    @Test
    fun longBlobsKeepTheirKeyAndPadding() {
        val b64 = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVphYmNkZWZn+/=="
        assertEquals("sig=[redacted] next", clean("sig=$b64 next"))
        assertEquals("a [redacted] b", clean("a ${"f".repeat(64)} b"))
        assertEquals("a ${"f".repeat(39)} b", clean("a ${"f".repeat(39)} b"))
    }

    @Test
    fun sanitizeKeepsDiagnosticsAndMasksLongSecretPairs() {
        assertEquals("token=[redacted] after", clean("token=abcdef1234567890 after"))
        assertEquals("password='[redacted]'", clean("password='correct-horse-battery'"))
        assertEquals("sid=abc ok", clean("sid=abc ok"))
        assertEquals("csrf_token: [redacted]", clean("csrf_token: 0123456789abcdef"))
        // Not a key of its own inside another word.
        assertEquals("mytoken=abcdef1234567890", clean("mytoken=abcdef1234567890"))
        assertEquals("error code: 500", clean("error code: 500"))
    }

    @Test
    fun redactUrlKeepsPathsAndMasksQueryValues() {
        val r = BridgeErrors::redactUrl
        assertEquals("https://music.example.com", r("https://music.example.com"))
        assertEquals("https://music.example.com/", r("https://music.example.com/"))
        assertEquals("https://music.example.com:8443/a/b", r("https://user:pw@music.example.com:8443/a/b#x"))
        assertEquals("https://cdn.example.com?sig=[redacted]&[redacted]", r("https://cdn.example.com?sig=1&flag"))
        assertEquals("https://cdn.example.com/s/song.mp3?", r("https://cdn.example.com/s/song.mp3?"))
        assertEquals("[url]", r("no scheme here"))
    }
}
