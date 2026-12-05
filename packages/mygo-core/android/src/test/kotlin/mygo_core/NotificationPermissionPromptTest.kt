package mygo_core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import mygo_core.player.NotificationPermissionPrompt
import mygo_core.player.NotificationPermissionPrompt.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [NotificationPermissionPrompt]: its decision and its one-shot, non-blocking prompt state machine. */
class NotificationPermissionPromptTest {

    // ---- shouldPrompt -----------------------------------------------------------

    private fun should(
        sdkInt: Int = 33,
        granted: Boolean = false,
        alreadyAsked: Boolean = false,
        hasActivity: Boolean = true,
        inFlight: Boolean = false,
    ) = NotificationPermissionPrompt.shouldPrompt(sdkInt, granted, alreadyAsked, hasActivity, inFlight)

    @Test fun belowApi33NeverPrompts() {
        assertFalse(should(sdkInt = 32))
        assertFalse(should(sdkInt = 24))
    }

    @Test fun alreadyGrantedNeverPrompts() = assertFalse(should(granted = true))

    @Test fun alreadyAskedNeverPrompts() = assertFalse(should(alreadyAsked = true))

    @Test fun noActivityNeverPrompts() = assertFalse(should(hasActivity = false))

    @Test fun inFlightNeverPrompts() = assertFalse(should(inFlight = true))

    @Test fun api33PlusUngrantedUnaskedWithActivityPrompts() {
        assertTrue(should(sdkInt = 33))
        assertTrue(should(sdkInt = 36))
    }

    // ---- the state machine -----------------------------------------------------------

    /** A fake platform: the persisted flag, the Activity, the dialog and its answer. */
    private class Fake {
        var sdk = 34
        var granted = false
        var asked = false
        /** A resumed Activity shows the app. */
        var resumed = true
        /** The Activity is gone (or paused) by the time the dialog would launch (it throws before launching). */
        var activityGoneAtLaunch = false
        /** launcher.launch itself throws. */
        var launchThrows = false
        var answer = false
        /** Holds the dialog's answer until completed. */
        var hold: CompletableDeferred<Unit>? = null
        var dialogs = 0
        var granteds = 0
        var grantedThrows = false
        var askedReads = 0
        /** machine.isInFlight as seen by each check. */
        val inFlightAtChecks = mutableListOf<Boolean>()

        val machine: NotificationPermissionPrompt.Machine = NotificationPermissionPrompt.Machine(
            sdkInt = { inFlightAtChecks += machine.isInFlight; sdk },
            isGranted = { inFlightAtChecks += machine.isInFlight; granted },
            isAlreadyAsked = { inFlightAtChecks += machine.isInFlight; askedReads++; asked },
            markAsked = { asked = true },
            activityResumed = { inFlightAtChecks += machine.isInFlight; resumed },
            showDialog = { onLaunched ->
                if (activityGoneAtLaunch) throw IllegalStateException("the activity is not resumed")
                if (launchThrows) throw IllegalStateException("launch failed")
                dialogs++
                // Like launchContract: only once launch returned.
                onLaunched()
                hold?.await()
                if (answer) granted = true
                answer
            },
            onGranted = {
                granteds++
                if (grantedThrows) throw IllegalStateException("service gone")
            },
        )
    }

    @Test fun noActivityIsNotMarkedAsked() = runBlocking {
        val f = Fake().apply { resumed = false }
        assertEquals(Outcome.SKIPPED, f.machine.prompt())
        assertFalse(f.asked)
        assertEquals(0, f.dialogs)
    }

    @Test fun nonResumedActivityDoesNotLaunchNorMarkAsked() = runBlocking {
        // Paused / stopping: the check before the dialog skips it.
        val f = Fake().apply { resumed = false }
        assertEquals(Outcome.SKIPPED, f.machine.prompt())
        assertEquals(0, f.dialogs)
        assertFalse(f.asked)
        assertFalse(f.machine.isInFlight)
        // Paused between that check and the launch (launchContract's main-thread re-check).
        f.resumed = true
        f.activityGoneAtLaunch = true
        assertEquals(Outcome.FAILED, f.machine.prompt())
        assertEquals(0, f.dialogs)
        assertFalse(f.asked)
        // Resumed again: a later play still asks.
        f.activityGoneAtLaunch = false
        assertEquals(Outcome.DENIED, f.machine.prompt())
        assertEquals(1, f.dialogs)
        assertTrue(f.asked)
    }

    @Test fun aThrowingLaunchIsNotMarkedAskedAndALaterPlayAsks() = runBlocking {
        val f = Fake().apply { launchThrows = true }
        assertEquals(Outcome.FAILED, f.machine.prompt())
        assertFalse(f.asked)
        assertFalse(f.machine.isInFlight)
        assertEquals(0, f.dialogs)
        f.launchThrows = false
        assertEquals(Outcome.DENIED, f.machine.prompt())
        assertTrue(f.asked)
        assertEquals(1, f.dialogs)
    }

    @Test fun checksRunOnlyWhileHoldingTheGuardSoADelayedCallerRechecksAsked() = runBlocking {
        val f = Fake()
        f.hold = CompletableDeferred()
        val first = async { f.machine.prompt() }
        yield()
        assertEquals(1, f.dialogs)
        assertEquals(1, f.askedReads)
        // A caller arriving while the first dialog shows is turned away by the
        // guard before reading anything.
        assertEquals(Outcome.SKIPPED, f.machine.prompt())
        assertEquals(1, f.askedReads)
        f.hold!!.complete(Unit)
        assertEquals(Outcome.DENIED, first.await())
        // A delayed caller after the first finished re-reads the flag it wrote.
        assertEquals(Outcome.SKIPPED, f.machine.prompt())
        assertEquals(2, f.askedReads)
        assertEquals(1, f.dialogs)
        assertTrue(f.inFlightAtChecks.isNotEmpty())
        assertTrue(f.inFlightAtChecks.all { it })
        assertFalse(f.machine.isInFlight)
    }

    @Test fun activityGoneAtLaunchIsNotMarkedAskedAndALaterPlayAsks() = runBlocking {
        val f = Fake().apply { activityGoneAtLaunch = true }
        assertEquals(Outcome.FAILED, f.machine.prompt())
        assertFalse(f.asked)
        assertFalse(f.machine.isInFlight)
        f.activityGoneAtLaunch = false
        assertEquals(Outcome.DENIED, f.machine.prompt())
        assertTrue(f.asked)
        assertEquals(1, f.dialogs)
    }

    @Test fun marksAskedOnceLaunchedAndNeverAsksAgain() = runBlocking {
        val f = Fake()
        f.hold = CompletableDeferred()
        val pending = async { f.machine.prompt() }
        yield()
        // Marked as soon as the dialog shows, before its answer.
        assertTrue(f.asked)
        f.hold!!.complete(Unit)
        assertEquals(Outcome.DENIED, pending.await())
        assertEquals(0, f.granteds)
        assertEquals(Outcome.SKIPPED, f.machine.prompt())
        assertEquals(1, f.dialogs)
    }

    @Test fun grantRefreshesTheNotification() = runBlocking {
        val f = Fake().apply { answer = true }
        assertEquals(Outcome.GRANTED, f.machine.prompt())
        assertEquals(1, f.granteds)
        assertTrue(f.asked)
        // Granted now: nothing more to ask.
        f.asked = false
        assertEquals(Outcome.SKIPPED, f.machine.prompt())
        assertEquals(1, f.dialogs)
    }

    @Test fun aFailingRefreshStillReportsTheGrant() = runBlocking {
        val f = Fake().apply { answer = true; grantedThrows = true }
        assertEquals(Outcome.GRANTED, f.machine.prompt())
        assertEquals(1, f.granteds)
        assertFalse(f.machine.isInFlight)
    }

    @Test fun concurrentPromptsLaunchOneDialog() = runBlocking {
        val f = Fake().apply { asked = false }
        // The flag is only read, never written, before the dialog: hold it unmarked
        // so only the in-flight guard can stop the second prompt.
        val machine = NotificationPermissionPrompt.Machine(
            sdkInt = { 33 },
            isGranted = { false },
            isAlreadyAsked = { false },
            markAsked = {},
            activityResumed = { true },
            showDialog = { onLaunched ->
                f.dialogs++
                onLaunched()
                f.hold?.await()
                false
            },
            onGranted = {},
        )
        f.hold = CompletableDeferred()
        val first = async { machine.prompt() }
        yield()
        assertTrue(machine.isInFlight)
        val second = async { machine.prompt() }
        assertEquals(Outcome.SKIPPED, second.await())
        f.hold!!.complete(Unit)
        assertEquals(Outcome.DENIED, first.await())
        assertEquals(1, f.dialogs)
        assertFalse(machine.isInFlight)
    }

    @Test fun requestIfNeededNeverBlocksTheCaller() = runBlocking {
        val f = Fake()
        f.hold = CompletableDeferred()
        val job = f.machine.requestIfNeeded(this)
        assertNotNull(job)
        // The caller is back at once while the dialog still waits for the user.
        assertTrue(job!!.isActive)
        yield()
        assertEquals(1, f.dialogs)
        assertTrue(f.machine.isInFlight)
        f.hold!!.complete(Unit)
        job.join()
        assertFalse(f.machine.isInFlight)
    }

    @Test fun throwingChecksSkipQuietly() = runBlocking {
        val machine = NotificationPermissionPrompt.Machine(
            sdkInt = { 33 },
            isGranted = { throw IllegalStateException("no context") },
            isAlreadyAsked = { false },
            markAsked = {},
            activityResumed = { true },
            showDialog = { error("must not launch") },
            onGranted = {},
        )
        assertEquals(Outcome.SKIPPED, machine.prompt())
    }

    @Test fun belowApi33TheMachineNeverLaunches() = runBlocking {
        val f = Fake().apply { sdk = 32 }
        assertEquals(Outcome.SKIPPED, f.machine.prompt())
        assertEquals(0, f.dialogs)
        assertFalse(f.asked)
    }
}
