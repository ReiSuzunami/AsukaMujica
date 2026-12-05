package mygo_core.runtime

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mygo_core.CallResult
import mygo_core.MyGoError
import mygo_core.MyGoException
import mygo_core.runtime.BridgeCoordinator.BridgeFailure
import mygo_core.runtime.BridgeCoordinator.TAG
import org.json.JSONArray
import org.json.JSONObject

/**
 * Engine envelopes as [CallResult]s or MyGoExceptions, the stable wire codes
 * of declared errors, and the sanitizer every message shown or logged goes
 * through (stateless; [BridgeCoordinator] answers for them by their old names).
 */
internal object BridgeErrors {
    const val MAX_MESSAGE_CHARS = 500

    /** The data of an engine envelope, as JSON ("null" when absent); throws MyGoException. */
    fun unwrap(envelope: String): String {
        val obj = try {
            JSONObject(envelope)
        } catch (e: Exception) {
            throw bridgeError(MyGoError.INTERNAL_ERROR, "malformed engine response", e)
        }
        if (obj.optBoolean("ok", false)) return dataOf(obj)
        val code = obj.optString("code")
        val message = obj.optString("error").ifEmpty { "engine call failed" }
        throw bridgeError(errorFor(code), message)
    }

    private fun dataOf(obj: JSONObject): String = when (val data = obj.opt("data")) {
        null, JSONObject.NULL -> "null"
        is JSONObject, is JSONArray -> data.toString()
        is String -> JSONObject.quote(data)
        else -> data.toString()
    }

    /** An engine envelope as a CallResult (never throws). */
    fun toCallResult(envelope: String): CallResult = try {
        CallResult(ok = true, code = "", message = "", data = unwrap(envelope))
    } catch (e: MyGoException) {
        failure(e)
    } catch (t: Throwable) {
        CallResult(ok = false, code = CODE_INTERNAL, message = describeSanitized(t), data = "")
    }

    /**
     * Runs block and answers its data as a successful CallResult, or its
     * failure as a coded, sanitized one. Only the caller's own cancellation
     * propagates (nobody waits for that answer); any other cancellation (a
     * superseded load, a dismissed picker) is code "cancelled".
     */
    suspend fun callResult(block: suspend () -> String): CallResult = try {
        CallResult(ok = true, code = "", message = "", data = block())
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        CANCELLED
    } catch (e: MyGoException) {
        failure(e)
    } catch (t: Throwable) {
        Log.w(TAG, "bridge call failed: ${describeSanitized(t)}")
        CallResult(ok = false, code = CODE_INTERNAL, message = describeSanitized(t), data = "")
    }

    fun failure(e: MyGoException): CallResult =
        CallResult(ok = false, code = codeOf(e.error), message = describeSanitized(e), data = "")

    fun failure(code: String, message: String): CallResult =
        CallResult(ok = false, code = code, message = sanitizeMessage(message), data = "")

    const val CODE_INTERNAL = "internalError"
    val CANCELLED = CallResult(ok = false, code = "cancelled", message = "cancelled", data = "")

    fun errorFor(code: String): MyGoError = when (code) {
        "signIn" -> MyGoError.SIGN_IN
        "setup" -> MyGoError.SETUP
        "unavailable" -> MyGoError.UNAVAILABLE
        "unsupported" -> MyGoError.UNSUPPORTED
        "needsNewerApp" -> MyGoError.NEEDS_NEWER_APP
        "originConflict" -> MyGoError.ORIGIN_CONFLICT
        "noRepo" -> MyGoError.NO_REPO
        "busy" -> MyGoError.BUSY
        "cancelled" -> MyGoError.CANCELLED
        "notFound" -> MyGoError.NOT_FOUND
        "alreadyInstalled" -> MyGoError.ALREADY_INSTALLED
        "internalError", "error" -> MyGoError.INTERNAL_ERROR
        else -> MyGoError.INTERNAL_ERROR
    }

    /** The stable wire code of a declared error (CallResult.code, PlaybackState.errorCode). */
    fun codeOf(error: MyGoError): String = when (error) {
        MyGoError.SIGN_IN -> "signIn"
        MyGoError.SETUP -> "setup"
        MyGoError.UNAVAILABLE -> "unavailable"
        MyGoError.UNSUPPORTED -> "unsupported"
        MyGoError.NEEDS_NEWER_APP -> "needsNewerApp"
        MyGoError.ORIGIN_CONFLICT -> "originConflict"
        MyGoError.NO_REPO -> "noRepo"
        MyGoError.BUSY -> "busy"
        MyGoError.INTERNAL_ERROR -> CODE_INTERNAL
        MyGoError.CANCELLED -> "cancelled"
        MyGoError.NOT_FOUND -> "notFound"
        MyGoError.ALREADY_INSTALLED -> "alreadyInstalled"
    }

    /** The code of any failure (a declared error's, else internalError). */
    fun codeOf(t: Throwable): String = when (t) {
        is MyGoException -> codeOf(t.error)
        is CancellationException -> "cancelled"
        else -> CODE_INTERNAL
    }

    /**
     * MyGoException carries only its declared error (the generated class is
     * final); the engine's detailed message rides along as its cause, and is
     * only ever shown or logged through [sanitizeMessage].
     */
    fun bridgeError(error: MyGoError, detail: String, cause: Throwable? = null): MyGoException {
        Log.w(TAG, "${error.name}: ${sanitizeMessage(detail)}")
        val e = MyGoException(error)
        e.initCause(BridgeFailure(detail, cause))
        return e
    }

    /** The most useful human-readable message of [t] (a MyGoException's engine detail when present). Unsanitized. */
    fun describe(t: Throwable): String = when (t) {
        is MyGoException -> t.cause?.message ?: t.error.message
        else -> t.message ?: t.javaClass.simpleName
    }

    /** [describe], safe to show or log. */
    fun describeSanitized(t: Throwable): String = sanitizeMessage(describe(t))

    // ---- sanitizing ---------------------------------------------------------

    private val HEADER_LINE = Regex(
        """(?i)\b(set-cookie|cookie|proxy-authorization|authorization|(?:[a-z0-9]+-)+[a-z0-9-]*(?:auth|token|key|secret|session)[a-z0-9-]*|[a-z0-9-]*(?:auth|token|key|secret|session)(?:-[a-z0-9]+)+)\s*:\s*[^\r\n]*""",
    )
    private val BEARER = Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{4,}""")

    /** Keys whose `key=value` / `"key":"value"` / `key: value` values (>= 16 chars) are secrets. */
    val SECRET_KEYS = listOf(
        "MUSIC_U", "MUSIC_A", "MUSIC_R_T", "MUSIC_A_T", "__csrf", "csrf_token", "csrf",
        "access_token", "refresh_token", "auth_token", "id_token", "token", "codekey", "unikey",
        "sessionid", "session", "sid", "password", "passwd", "secret", "client_secret", "api_key", "apikey",
        "ticket", "cookie", "authorization",
    )
    private val SECRET_PAIR = Regex(
        """(?i)((?<![A-Za-z0-9_])(?:${SECRET_KEYS.joinToString("|") { Regex.escape(it) }})['"]?\s*[=:]\s*)(?:"((?:[^"\\]|\\.)*)"|'((?:[^'\\]|\\.)*)'|([^\s;&,"'}\]]+))""",
    )

    /** Any `<scheme>://...` URI: http(s), custom OAuth redirect schemes (mygo-music://, com.example.app://...). */
    private val URI = Regex("""(?i)\b([a-z][a-z0-9+.-]*)://[^\s"'<>]+""")
    /** >= 40 base64/hex/url-safe chars (`=` only as trailing padding, so `key=` stays readable). */
    private val LONG_BLOB = Regex("""[A-Za-z0-9+/_-]{40,}={0,2}""")
    private val PATH_BLOB = Regex("""[A-Za-z0-9+_-]{40,}={0,2}""")
    private val CONTROL = Regex("""[\u0000-\u001f\u007f]+""")
    private const val REDACTED = "[redacted]"

    /**
     * A message safe to show the user or write to the log (the rules of
     * tests/redaction_vectors.json, shared with Go): credential header lines,
     * URI userinfo / fragments / query values, Bearer and Basic values, the
     * values (>= 16 chars) of known credential keys and >= 40-char opaque
     * blobs are redacted; URL paths, readable prose and benign JSON stay.
     * Control characters collapse to spaces; at most [MAX_MESSAGE_CHARS].
     *
     * The passes run in Go's order: header lines, Bearer/Basic, credential
     * pairs (before URIs are split out, so a credential whose value is a URL
     * goes whole), then blobs outside URIs and [redactUrl] on each URI.
     */
    fun sanitizeMessage(raw: String): String {
        if (raw.isEmpty()) return ""
        var s = HEADER_LINE.replace(raw) { "${it.groupValues[1]}: $REDACTED" }
        s = BEARER.replace(s) { "${it.groupValues[1]} $REDACTED" }
        s = SECRET_PAIR.replace(s) { m ->
            val (prefix, dq, sq, bare) = m.destructured
            val quote = if (m.groups[2] != null) "\"" else if (m.groups[3] != null) "'" else ""
            val value = dq.ifEmpty { sq.ifEmpty { bare } }
            if (value.length < 16 || value == REDACTED) m.value else "$prefix$quote$REDACTED$quote"
        }
        val out = StringBuilder(s.length)
        var last = 0
        for (m in URI.findAll(s)) {
            out.append(LONG_BLOB.replace(s.substring(last, m.range.first), REDACTED)).append(redactUrl(m.value))
            last = m.range.last + 1
        }
        out.append(LONG_BLOB.replace(s.substring(last), REDACTED))
        var r = CONTROL.replace(out, " ").trim()
        if (r.length > MAX_MESSAGE_CHARS) r = r.take(MAX_MESSAGE_CHARS - 1).trimEnd() + "…"
        return r
    }

    /**
     * scheme://host[:port]/path of a URI of any scheme: userinfo and fragment
     * dropped, every query value (or bare segment) and opaque path segment
     * (signed links) redacted, query keys kept.
     */
    internal fun redactUrl(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return "[url]"
        val rest = url.substring(schemeEnd + 3).substringBefore('#')
        val hostPath = rest.substringBefore('?')
        val slash = hostPath.indexOf('/').let { if (it < 0) hostPath.length else it }
        val authority = hostPath.substring(0, slash).substringAfterLast('@')
        val path = PATH_BLOB.replace(hostPath.substring(slash), REDACTED)
        val query = if ('?' !in rest) "" else "?" + rest.substringAfter('?').split('&').joinToString("&") { p ->
            if (p.isEmpty()) p else if ('=' in p) p.substringBefore('=') + "=" + REDACTED else REDACTED
        }
        return url.substring(0, schemeEnd) + "://" + authority + path + query
    }
}
