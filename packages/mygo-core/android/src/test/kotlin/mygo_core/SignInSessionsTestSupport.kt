package mygo_core

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mygo_core.auth.SignInSessions
import org.junit.After

/**
 * The SignInSessions test classes' shared fixture: a session state machine wired to
 * recording fakes and gated engine calls. Each subclass calls [closeSessions] from its
 * own @After (the gates opened, the scope cancelled).
 */
abstract class SignInSessionsTestSupport {
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    protected val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
    protected val cancels: MutableList<String> = Collections.synchronizedList(ArrayList())
    protected val closed: MutableList<String> = Collections.synchronizedList(ArrayList())
    /** onSignedIn (a new session generation), onBeforeSignIn (the write-ahead mark), onSignInUnchanged. */
    protected val mutated: MutableList<String> = Collections.synchronizedList(ArrayList())
    protected val marked: MutableList<String> = Collections.synchronizedList(ArrayList())
    protected val unchanged: MutableList<String> = Collections.synchronizedList(ArrayList())
    protected val nextId = AtomicInteger(1)
    protected var now = 1_000L

    /** What each attempt's engine call answers, once its gate opens. */
    protected val answers = java.util.concurrent.ConcurrentHashMap<String, String>()
    protected val gates = java.util.concurrent.ConcurrentHashMap<String, CountDownLatch>()

    protected fun gate(attempt: String) = gates.computeIfAbsent(attempt) { CountDownLatch(1) }

    /** ensureEngine: blocks while [engineGate] is closed; [engineEntered] counts its calls. */
    @Volatile protected var engineGate = CountDownLatch(0)
    protected val engineEntered = AtomicInteger(0)
    @Volatile protected var engineFailure: String? = null

    /** Every onActiveChanged, and whether the session lock was free (another thread could take it) meanwhile. */
    protected val activeCalls: MutableList<Boolean> = Collections.synchronizedList(ArrayList())
    protected val activeCallsUnderLock = AtomicInteger(0)

    protected val s: SignInSessions = SignInSessions(
        scope = scope,
        ensureEngine = {
            engineEntered.incrementAndGet()
            engineGate.await(10, TimeUnit.SECONDS)
            engineFailure
        },
        signIn = { plugin, attempt ->
            calls += "$plugin/$attempt"
            gate(attempt).await(10, TimeUnit.SECONDS)
            answers[attempt] ?: """{"ok":false,"code":"internalError","error":"no answer"}"""
        },
        cancelEngine = { plugin, attempt -> cancels += "$plugin/$attempt" },
        onBeforeSignIn = { marked += it },
        onSignedIn = { mutated += it },
        onSignInUnchanged = { unchanged += it },
        closeWindows = { plugin, attempt -> closed += "$plugin/$attempt" },
        onActiveChanged = { active ->
            // hasAnyActive takes the session lock: from another thread it only
            // returns promptly when this callback runs outside that lock.
            val probe = Thread { hasAnyActiveProbe() }
            probe.start()
            probe.join(2_000)
            if (probe.isAlive) activeCallsUnderLock.incrementAndGet()
            activeCalls += active
        },
        sanitize = { it.replace(Regex("MUSIC_U=\\S+"), "MUSIC_U=[redacted]") },
        newAttemptId = { "a${nextId.getAndIncrement()}" },
        clock = { now },
    )

    protected fun hasAnyActiveProbe(): Boolean = s.hasAnyActive()

    protected fun closeSessions() {
        engineGate.countDown()
        gates.values.forEach { it.countDown() }
        scope.cancel()
    }

    protected fun waitFor(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(5)
        }
    }
}
