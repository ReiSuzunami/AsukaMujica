package mygo_core.runtime

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import mygo_core.player.StreamRegistry
import mygo_core.runtime.ArtworkCachePaths.Companion.artworkPluginDir
import mygo_core.runtime.ArtworkCachePaths.Companion.purgeOtherGens
import mygo_core.runtime.BridgeCoordinator.ARTWORK_DIR
import mygo_core.runtime.BridgeCoordinator.TAG
import org.json.JSONObject

/**
 * Per-plugin session generations and the write-ahead identityDirty marks
 * around identity-changing engine calls. genLock is a JVM monitor (reentrant:
 * [counter] runs while it is held). Depends on [ArtworkCachePaths] only; the
 * preferences, cache root and audio purge come in as lambdas read at call time.
 */
internal class SessionGenTracker(
    private val prefsOf: () -> SharedPreferences,
    private val cacheDirOf: () -> File,
    private val purgeAudio: (String) -> Unit,
    private val artwork: ArtworkCachePaths,
) {
    private val prefs: SharedPreferences get() = prefsOf()
    private val cacheDir: File get() = cacheDirOf()

    /**
     * Per-plugin session generation, part of every audio and artwork cache key
     * and of every remote playback session. Persisted in [PREFS] as
     * `sessionGen:<id>`, with a write-ahead `identityDirty:<id>` flag set
     * before any identity-changing engine call: a process death between Go's
     * write and the commit of the new generation leaves the flag, and the next
     * process purges the caches and advances the generation before any read.
     */
    private val sessionGens = ConcurrentHashMap<String, AtomicLong>()
    private val genLocks = ConcurrentHashMap<String, Any>()
    /** Identity-changing calls in flight per plugin: the flag is cleared only once none is. */
    private val dirtyOps = ConcurrentHashMap<String, Int>()

    private fun genLock(pluginId: String): Any = genLocks.computeIfAbsent(pluginId) { Any() }

    private fun counter(pluginId: String): AtomicLong = sessionGens[pluginId] ?: synchronized(genLock(pluginId)) {
        sessionGens.getOrPut(pluginId) { AtomicLong(recoverSessionGen(prefs, pluginId, ::purgeDiskCaches)) }
    }

    fun sessionGen(pluginId: String): Long = counter(pluginId).get()

    /**
     * Write-ahead: before an engine call that may change pluginId's identity
     * (synchronous commit). The generation is loaded first, so a flag a
     * previous process left is recovered (and purged) now, and a concurrent
     * [sessionGen] never takes this live flag for a crash. Throws when the
     * flag can't be persisted, before anything reaches the engine.
     */
    fun markIdentityDirty(pluginId: String) {
        synchronized(genLock(pluginId)) {
            counter(pluginId)
            dirtyOps.merge(pluginId, 1, Int::plus)
            val ok = prefs.edit().putBoolean(dirtyKey(pluginId), true).commit()
            if (!ok) {
                releaseDirtyOp(pluginId)
                throw IOException("failed to persist identityDirty for $pluginId")
            }
        }
    }

    /** The identity-changing call ended without a change: no new generation. */
    fun clearIdentityDirty(pluginId: String) {
        synchronized(genLock(pluginId)) {
            if (releaseDirtyOp(pluginId)) prefs.edit(commit = true) { remove(dirtyKey(pluginId)) }
        }
    }

    /** Whether no identity-changing call of pluginId is in flight any more. */
    private fun releaseDirtyOp(pluginId: String): Boolean =
        dirtyOps.computeIfPresent(pluginId) { _, n -> if (n > 1) n - 1 else null } == null

    /**
     * pluginId's identity changed: a new generation (in memory first), its
     * covers and audio purged, relays of the old generation released, and the
     * generation committed with the dirty flag cleared (synchronously). Never
     * stops playback by itself.
     */
    fun commitIdentityChange(pluginId: String): Long = synchronized(genLock(pluginId)) {
        val c = counter(pluginId)
        val old = c.get()
        val next = old + 1L
        c.set(next)
        artwork.forgetArtwork(pluginId)
        // Every older generation's covers (never next's, which may be written already) and all audio.
        purgeArtwork { purgeOtherGens(File(cacheDir, ARTWORK_DIR), pluginId, next) }
        purgeAudioOf(pluginId)
        try {
            val stale = StreamRegistry.unregisterByPluginSession(pluginId, old)
            if (stale.isNotEmpty()) VirtualSpawnManager.releaseRelays(stale)
        } catch (t: Throwable) {
            Log.w(TAG, "releasing relays of an old generation failed: ${t.javaClass.simpleName}")
        }
        val idle = releaseDirtyOp(pluginId)
        prefs.edit(commit = true) {
            putLong(genKey(pluginId), next)
            if (idle) remove(dirtyKey(pluginId))
        }
        next
    }

    /** A recovered crash: no generation of pluginId is in use yet, so all its covers and audio go. */
    private fun purgeDiskCaches(pluginId: String) {
        purgeArtwork { artworkPluginDir(File(cacheDir, ARTWORK_DIR), pluginId).deleteRecursively() }
        purgeAudioOf(pluginId)
    }

    private inline fun purgeArtwork(purge: () -> Unit) {
        try {
            purge()
        } catch (e: Exception) {
            Log.w(TAG, "purging artwork cache failed: ${e.javaClass.simpleName}")
        }
    }

    private fun purgeAudioOf(pluginId: String) {
        try {
            purgeAudio(pluginId)
        } catch (e: Exception) {
            Log.w(TAG, "purging an audio cache failed: ${e.javaClass.simpleName}")
        }
    }

    /** block (an engine call that may change pluginId's identity) between the write-ahead flag and its commit. */
    fun <T> identityChange(pluginId: String, block: () -> T): T {
        markIdentityDirty(pluginId)
        val result = try {
            block()
        } catch (t: Throwable) {
            clearIdentityDirty(pluginId)
            throw t
        }
        commitIdentityChange(pluginId)
        return result
    }

    /**
     * An identity-changing engine call answering an envelope (returned as is):
     * committed as a new generation when it succeeded, or when Go reports
     * that it persisted the change before failing (`data.persisted`, e.g.
     * settings.json written before the plugin's setSetting callback threw);
     * otherwise the mark is cleared.
     */
    fun identityEnvelope(pluginId: String, call: () -> String): String {
        markIdentityDirty(pluginId)
        val envelope = try {
            call()
        } catch (t: Throwable) {
            clearIdentityDirty(pluginId)
            throw t
        }
        if (identityPersisted(envelope)) commitIdentityChange(pluginId) else clearIdentityDirty(pluginId)
        return envelope
    }

    /** [BridgeCoordinator.resetSessionStateForTest]'s part: every generation and in-flight mark forgotten. */
    fun resetForTest() {
        sessionGens.clear()
        dirtyOps.clear()
    }

    companion object {
        private fun genKey(pluginId: String) = "sessionGen:$pluginId"
        private fun dirtyKey(pluginId: String) = "identityDirty:$pluginId"

        /** (generation, whether caches must be purged) of a persisted generation and its dirty flag. */
        fun reconcileDirtyGen(savedGen: Long, dirty: Boolean): Pair<Long, Boolean> =
            if (dirty) (savedGen + 1L) to true else savedGen to false

        /** A plugin's generation on first use in a process, recovering a dirty flag left by a process death. */
        internal fun recoverSessionGen(p: SharedPreferences, pluginId: String, purge: (String) -> Unit): Long {
            val (gen, dirty) = reconcileDirtyGen(p.getLong(genKey(pluginId), 0L), p.getBoolean(dirtyKey(pluginId), false))
            if (dirty) {
                purge(pluginId)
                p.edit(commit = true) { putLong(genKey(pluginId), gen).remove(dirtyKey(pluginId)) }
            }
            return gen
        }

        /** Whether an envelope reports a change that reached disk: ok, or `data.persisted`. */
        internal fun identityPersisted(envelope: String): Boolean = try {
            val obj = JSONObject(envelope)
            obj.optBoolean("ok", false) || obj.optJSONObject("data")?.optBoolean("persisted", false) == true
        } catch (_: Exception) {
            false
        }

        /** Whether a (failed) envelope reports that the plugin's data was wiped anyway (`data.dataReset`). */
        fun dataResetOf(envelope: String?): Boolean = try {
            envelope != null && JSONObject(envelope).optJSONObject("data")?.optBoolean("dataReset", false) == true
        } catch (_: Exception) {
            false
        }
    }
}
