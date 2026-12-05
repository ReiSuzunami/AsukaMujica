package mygo_core

import android.content.SharedPreferences
import java.io.File
import java.nio.file.Files
import java.util.Collections
import mygo_core.runtime.BridgeCoordinator
import org.json.JSONObject
import org.junit.After
import org.junit.Before

/**
 * The BridgeCoordinator test classes' shared fixtures: in-memory preferences, a temp
 * cache root, and the engine, playback, audio purge and download drain substituted.
 * Gradle runs every test class in one JVM against the BridgeCoordinator singleton,
 * so each subclass calls [substituteTheEnvironment] / [restoreTheEnvironment] from
 * its own @Before / @After.
 */
abstract class BridgeTestSupport {
    protected fun clean(raw: String) = BridgeCoordinator.sanitizeMessage(raw)

    protected fun tempDir(): File = Files.createTempDirectory("mygo-art").toFile()

    /** tests/redaction_vectors.json, found by walking up from the working directory. */
    protected fun redactionVectors(): JSONObject {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, "tests/redaction_vectors.json")
            if (f.isFile) return JSONObject(f.readText())
            dir = dir.parentFile
        }
        throw AssertionError("tests/redaction_vectors.json not found above ${System.getProperty("user.dir")}")
    }

    /** An in-memory SharedPreferences (only what the session generations use is needed). */
    protected class FakePrefs : SharedPreferences {
        val values = HashMap<String, Any?>()
        var commits = 0
        /** Every commit fails (a full disk): nothing is written, false answered. */
        @Volatile var failCommits = false

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as String? ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as Float? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as Boolean? ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = Editor()

        inner class Editor : SharedPreferences.Editor {
            private val puts = HashMap<String, Any?>()
            private val removes = HashSet<String>()
            override fun putString(key: String, value: String?) = apply { puts[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { puts[key] = values }
            override fun putInt(key: String, value: Int) = apply { puts[key] = value }
            override fun putLong(key: String, value: Long) = apply { puts[key] = value }
            override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
            override fun remove(key: String) = apply { removes += key }
            override fun clear() = apply { removes += values.keys }
            override fun commit(): Boolean {
                if (failCommits) return false
                for (k in removes) values.remove(k)
                values.putAll(puts)
                commits++
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    protected val prefs = FakePrefs()
    protected lateinit var cacheRoot: File
    protected val artworkRoot: File get() = File(cacheRoot, BridgeCoordinator.ARTWORK_DIR)
    protected val events: MutableList<String> = Collections.synchronizedList(ArrayList())
    protected val audioPurged: MutableList<String> = Collections.synchronizedList(ArrayList())

    protected val origPurgeAudio = BridgeCoordinator.purgeAudio
    protected val origStopPlayback = BridgeCoordinator.stopPlayback
    protected val origCall = BridgeCoordinator.nativeCall
    protected val origSetSetting = BridgeCoordinator.nativeSetSetting
    protected val origConfirm = BridgeCoordinator.nativeConfirmInstall
    protected val origRemove = BridgeCoordinator.nativeRemovePlugin
    protected val origCancelDownloads = BridgeCoordinator.cancelDownloads
    protected val drained: MutableList<String> = Collections.synchronizedList(ArrayList())

    protected fun substituteTheEnvironment() {
        cacheRoot = tempDir()
        BridgeCoordinator.resetSessionStateForTest()
        BridgeCoordinator.testPrefs = prefs
        BridgeCoordinator.testCacheDir = cacheRoot
        BridgeCoordinator.purgeAudio = { audioPurged += it }
        BridgeCoordinator.stopPlayback = { id, reason -> events += "stop:$id:$reason" }
        BridgeCoordinator.nativeCall = { id, method, _ ->
            events += "go:$method:$id"
            """{"ok":true,"data":null}"""
        }
        BridgeCoordinator.nativeSetSetting = { _, _, _ -> """{"ok":true,"data":null}""" }
        BridgeCoordinator.nativeConfirmInstall = { _, _ -> """{"ok":true,"data":{"id":"p"}}""" }
        BridgeCoordinator.nativeRemovePlugin = { """{"ok":true,"data":null}""" }
        BridgeCoordinator.cancelDownloads = { drained += it }
    }

    protected fun restoreTheEnvironment() {
        BridgeCoordinator.resetSessionStateForTest()
        BridgeCoordinator.testPrefs = null
        BridgeCoordinator.testCacheDir = null
        BridgeCoordinator.purgeAudio = origPurgeAudio
        BridgeCoordinator.stopPlayback = origStopPlayback
        BridgeCoordinator.nativeCall = origCall
        BridgeCoordinator.nativeSetSetting = origSetSetting
        BridgeCoordinator.nativeConfirmInstall = origConfirm
        BridgeCoordinator.nativeRemovePlugin = origRemove
        BridgeCoordinator.cancelDownloads = origCancelDownloads
        cacheRoot.deleteRecursively()
    }

    /** A cover of pluginId's generation gen, on disk. */
    protected fun cover(pluginId: String, gen: Long): File =
        File(BridgeCoordinator.artworkGenDir(artworkRoot, pluginId, gen).apply { mkdirs() }, "c").apply { writeText("png") }
}
