package mygo_core.runtime

/**
 * Active-download references per SAF tree URI and the replaced trees
 * whose persisted grant waits for them (not thread-safe: callers hold
 * dirLock).
 */
internal class TreeGrantLedger {
    private val refs = HashMap<String, Int>()
    private val pending = HashSet<String>()

    fun refs(treeUri: String): Int = refs[treeUri] ?: 0

    fun isPending(treeUri: String): Boolean = treeUri in pending

    fun acquire(treeUri: String) {
        refs[treeUri] = refs(treeUri) + 1
    }

    /** treeUri was replaced or reset: true to release its grant now, false when deferred to its last download. */
    fun retire(treeUri: String): Boolean {
        if (refs(treeUri) > 0) {
            pending += treeUri
            return false
        }
        pending -= treeUri
        return true
    }

    /** treeUri was picked again: its grant is kept. */
    fun reclaim(treeUri: String) {
        pending -= treeUri
    }

    /** One download of treeUri ended: true to release its grant now (the last one of a replaced tree). */
    fun release(treeUri: String, current: String?): Boolean {
        val left = refs(treeUri) - 1
        if (left > 0) {
            refs[treeUri] = left
            return false
        }
        refs -= treeUri
        if (treeUri !in pending) return false
        pending -= treeUri
        return treeUri != current
    }
}
