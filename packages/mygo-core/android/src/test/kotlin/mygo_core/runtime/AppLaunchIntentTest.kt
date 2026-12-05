package mygo_core.runtime

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [buildHostIntent]: the host Activity directly when it resolves, else the launcher intent. */
class AppLaunchIntentTest {

    private data class FakeIntent(val pkg: String, val cls: String, val flags: Int = 0)

    private class Fake(
        val hostResolves: Boolean,
        /** What getLaunchIntentForPackage answers: the current launcher alias, or null. */
        val launcherCls: String?,
    ) : LaunchIntents<FakeIntent> {
        val resolved = mutableListOf<FakeIntent>()
        override fun explicit(pkg: String, cls: String) = FakeIntent(pkg, cls)
        override fun resolves(intent: FakeIntent): Boolean {
            resolved += intent
            return hostResolves && intent.cls == HOST_ACTIVITY_CLASS
        }
        override fun launcher(pkg: String) = launcherCls?.let { FakeIntent(pkg, it, Intent.FLAG_ACTIVITY_NEW_TASK) }
        override fun addFlags(intent: FakeIntent, flags: Int) = intent.copy(flags = intent.flags or flags)
    }

    private val pkg = "dev.asukamujica.app"
    private val hostFlags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP

    @Test fun hostResolvesTargetsHostActivityNotTheLauncherAlias() {
        val fake = Fake(hostResolves = true, launcherCls = "dev.asuka.AppIcon.vinylDark")
        assertEquals(FakeIntent(pkg, "dev.asuka.AsukaActivity", hostFlags), buildHostIntent(pkg, fake))
        assertEquals(listOf(FakeIntent(pkg, "dev.asuka.AsukaActivity")), fake.resolved)
    }

    @Test fun hostResolvesEvenWithNoLauncherIntent() {
        val fake = Fake(hostResolves = true, launcherCls = null)
        assertEquals(FakeIntent(pkg, HOST_ACTIVITY_CLASS, hostFlags), buildHostIntent(pkg, fake))
    }

    @Test fun hostMissingFallsBackToLauncherWithSingleTop() {
        val fake = Fake(hostResolves = false, launcherCls = "com.example.MainActivity")
        assertEquals(
            FakeIntent(pkg, "com.example.MainActivity", Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            buildHostIntent(pkg, fake),
        )
    }

    @Test fun neitherResolvesAnswersNull() = assertNull(buildHostIntent(pkg, Fake(hostResolves = false, launcherCls = null)))

    @Test fun flagsAreTheRealIntentConstants() {
        // The stubbed android.jar keeps its compile-time constants: guard against a zeroed flag.
        assertEquals(0x10000000, Intent.FLAG_ACTIVITY_NEW_TASK)
        assertEquals(0x20000000, Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
