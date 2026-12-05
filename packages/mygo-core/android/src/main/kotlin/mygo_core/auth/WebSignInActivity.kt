package mygo_core.auth

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.ProfileStore
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.Collections
import java.util.UUID

/**
 * host.webSignIn's window: a WebView on its own throwaway profile
 * ("mygo-signin-<uuid>", so nothing of the app's default CookieManager or of
 * another sign-in is shared or touched), with a Chrome-like User-Agent (no
 * "; wv") and Client Hints. It polls the profile's cookies for `cookiesOf`
 * every 400 ms until every `until` cookie is set (5 minutes at most), hands
 * the Cookie header back to AuthManager, and deletes the profile on the way
 * out.
 */
class WebSignInActivity : AppCompatActivity() {
    private companion object {
        const val TAG = "MyGoWebSignIn"
        const val PROFILE_PREFIX = "mygo-signin-"
        const val POLL_MS = 400L
        const val DEADLINE_MS = 5L * 60L * 1000L

        /** Profiles of sign-ins still open in this process (never purged as stale). */
        val liveProfiles: MutableSet<String> = Collections.synchronizedSet(HashSet())
    }

    private var requestId: String? = null
    private var request: AuthManager.Request? = null
    private var profileName: String? = null
    private var cookieManager: CookieManager? = null
    private var webView: WebView? = null
    private var delivered = false
    private var startedAt = 0L
    private val handler = Handler(Looper.getMainLooper())

    private val poll = object : Runnable {
        override fun run() {
            if (delivered) return
            checkCookies()
            if (delivered) return
            if (System.currentTimeMillis() - startedAt > DEADLINE_MS) {
                deliver(Result.failure(IllegalStateException("sign-in timed out")))
                return
            }
            handler.postDelayed(this, POLL_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getStringExtra(AuthManager.EXTRA_REQUEST_ID)
        val reqId = requestId
        val req = AuthManager.request(reqId)
        if (reqId == null || req == null || req.result.isCompleted || req.until.isEmpty() ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) ||
            !AuthManager.windowOpened(reqId, req, this)
        ) {
            // A request lost with its process (or already cancelled), or no
            // isolated profiles: never fall back to the default profile.
            AuthManager.complete(reqId, Result.failure(IllegalStateException("sign-in unavailable")))
            delivered = true
            finish()
            return
        }
        request = req

        purgeStaleProfiles()
        val name = PROFILE_PREFIX + UUID.randomUUID().toString()
        profileName = name
        liveProfiles.add(name)
        val store = ProfileStore.getInstance()
        val profile = store.getOrCreateProfile(name)

        val web = WebView(this)
        // Before the WebView is used for anything else.
        WebViewCompat.setProfile(web, name)
        webView = web
        cookieManager = profile.cookieManager.also { it.setAcceptThirdPartyCookies(web, true) }

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = req.userAgent.ifBlank { chromeLikeUserAgent(WebSettings.getDefaultUserAgent(this@WebSignInActivity)) }
        }
        applyClientHints(web.settings)
        val startedOnHttps = req.url.toUri().scheme.equals("https", ignoreCase = true)
        web.webViewClient = object : WebViewClient() {
            // Main frame (redirects included): https, or http only on an http sign-in.
            // Never intent:/market:/custom schemes.
            override fun shouldOverrideUrlLoading(view: WebView, r: WebResourceRequest): Boolean {
                val scheme = r.url.scheme
                val allowed = if (r.isForMainFrame) {
                    AuthManager.mainFrameAllowed(startedOnHttps, scheme)
                } else {
                    AuthManager.subFrameAllowed(scheme)
                }
                if (!allowed) Log.w(TAG, "blocked a ${if (r.isForMainFrame) "main-frame" else "frame"} navigation to $scheme:")
                return !allowed
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // Fail closed: never proceed past a certificate error.
                Log.w(TAG, "ssl error ${error.primaryError} on ${error.url.toUri().host}")
                handler.cancel()
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) = checkCookies()
            override fun onPageFinished(view: WebView, url: String?) = checkCookies()
        }

        val toolbar = Toolbar(this).apply {
            title = req.name.ifBlank { req.url.toUri().host ?: "" }
            setNavigationIcon(android.R.drawable.ic_menu_close_clear_cancel)
            setNavigationOnClickListener { closeByUser() }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        // Edge-to-edge (targetSdk 35+): keep the bar and page out of the system bars / IME.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else closeByUser()
            }
        })

        startedAt = System.currentTimeMillis()
        web.loadUrl(req.url)
        handler.postDelayed(poll, POLL_MS)
    }

    private fun currentCookie(): String =
        request?.let { cookieManager?.getCookie(it.cookiesOf) }.orEmpty()

    private fun checkCookies() {
        val req = request ?: return
        if (delivered || req.until.isEmpty()) return // (never empty: AuthManager rejects that)
        val cookie = currentCookie()
        if (cookie.isEmpty()) return
        val values = cookieValues(cookie)
        if (req.until.all { !values[it].isNullOrEmpty() }) deliver(Result.success(cookie))
    }

    /** Closing by the user: a last check of the `until` cookies, else cancelled. */
    private fun closeByUser() {
        checkCookies()
        deliver(Result.failure(AuthManager.SignInCancelled()))
    }

    /** cancelSignIn / Go's cancelWebSignIn of this window's attempt (main thread). */
    internal fun cancelFromHost() {
        deliver(Result.failure(AuthManager.SignInCancelled()))
    }

    /**
     * resumeWebSignIn brought this window's document task back with its own
     * request's intent: nothing to reload. An intent naming another request
     * (it can only match this task by its data URI) is ignored.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val id = intent.getStringExtra(AuthManager.EXTRA_REQUEST_ID)
        if (id == null || id != requestId) {
            Log.w(TAG, "ignored a sign-in intent for another request")
            return
        }
        setIntent(intent)
    }

    private fun deliver(result: Result<String>) {
        if (delivered) return
        delivered = true
        handler.removeCallbacks(poll)
        AuthManager.complete(requestId, result)
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        if (!delivered) {
            // The window went away without an answer (its task swiped away from
            // Recents, the process trimming it): the user's cancel.
            delivered = true
            AuthManager.complete(requestId, Result.failure(AuthManager.SignInCancelled()))
        }
        requestId?.let { AuthManager.windowClosed(it) }
        webView?.let { w ->
            (w.parent as? ViewGroup)?.removeView(w)
            w.stopLoading()
            w.destroy()
        }
        webView = null
        cookieManager = null
        profileName?.let { name ->
            liveProfiles.remove(name)
            deleteProfileWithRetry(name, attempts = 10)
        }
        super.onDestroy()
    }

    // ---- profile cleanup -------------------------------------------------------

    @SuppressLint("RequiresFeature")
    private fun deleteProfileWithRetry(name: String, attempts: Int) {
        val main = Handler(Looper.getMainLooper())
        fun attempt(left: Int) {
            try {
                ProfileStore.getInstance().deleteProfile(name)
            } catch (e: IllegalStateException) {
                // The destroyed WebView is still being torn down.
                if (left > 1) main.postDelayed({ attempt(left - 1) }, 500L)
                else Log.w(TAG, "profile $name not deleted yet; purged on the next sign-in", e)
            } catch (t: Throwable) {
                Log.w(TAG, "deleting profile $name failed", t)
            }
        }
        attempt(attempts)
    }

    /** Profiles of earlier sign-ins that a crash or a busy WebView left behind. */
    @SuppressLint("RequiresFeature")
    private fun purgeStaleProfiles() {
        try {
            val store = ProfileStore.getInstance()
            for (n in store.allProfileNames) {
                if (n.startsWith(PROFILE_PREFIX) && n !in liveProfiles) {
                    try {
                        store.deleteProfile(n)
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "purging stale sign-in profiles failed", t)
        }
    }

    // ---- browser identity ------------------------------------------------------

    /** WebView's UA as Chrome's: no "; wv", no "Version/4.0", no "Build/...". */
    private fun chromeLikeUserAgent(ua: String): String = ua
        .replace("; wv)", ")")
        .replace("; wv", "")
        .replace(Regex("""\sVersion/\d+(\.\d+)*"""), "")
        .replace(Regex("""\sBuild/[^;)]*"""), "")
        .replace(Regex("""\s{2,}"""), " ")

    /** Client Hints (Sec-CH-UA*) to match: "Google Chrome" instead of "Android WebView". */
    @SuppressLint("RequiresFeature")
    private fun applyClientHints(settings: WebSettings) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return
        try {
            val current = WebSettingsCompat.getUserAgentMetadata(settings)
            val brands = current.brandVersionList.map { bv ->
                if (bv.brand.contains("WebView", ignoreCase = true)) {
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Google Chrome")
                        .setMajorVersion(bv.majorVersion)
                        .setFullVersion(bv.fullVersion)
                        .build()
                } else {
                    bv
                }
            }
            val metadata = UserAgentMetadata.Builder(current)
                .setBrandVersionList(brands)
                .build()
            WebSettingsCompat.setUserAgentMetadata(settings, metadata)
        } catch (t: Throwable) {
            Log.w(TAG, "Client Hints override failed", t)
        }
    }

    private fun cookieValues(header: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (part in header.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            out[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
        }
        return out
    }
}
