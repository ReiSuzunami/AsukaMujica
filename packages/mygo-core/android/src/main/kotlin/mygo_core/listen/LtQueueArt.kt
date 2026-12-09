package mygo_core.listen

import org.json.JSONArray
import org.json.JSONObject

/**
 * Background cover prefetch for the room queue beyond the current track (pure JVM; side effects
 * through [Effects]). Each peer resolves covers only for items it sourced (its private track),
 * publishes them as room-scoped art blobs and announces `source.queueArt` ({itemId, artBlobId}
 * pairs only, §3.3); the other peer pulls them. One resolve and one pull at a time, upcoming items
 * first (play order after the current one, wrapping), only once the current track is PLAYING, so
 * audio never waits on covers. Removed items, a revoked plugin and room exit drop their covers.
 * Main thread only.
 */
internal class LtQueueArtPrefetch(private val fx: Effects) {
    interface Effects {
        val localPeerId: String
        val connected: Boolean
        /** Private plugin of an item this peer sourced, "" when unknown. */
        fun pluginOf(itemId: String): String
        /** Starts resolving + publishing [itemId]'s cover; answers [onResolved] / [onResolveFailed]. */
        fun resolve(itemId: String)
        fun cancelResolve()
        fun announce(payload: JSONObject)
        fun announceRevoke(itemIds: List<String>) {}
        fun revoke(blobId: String)
        /** Starts pulling [blobId]; answers [onPulled] / [onPullFailed]. False when it could not start. */
        fun pull(blobId: String): Boolean
        fun cancelPull(blobId: String)
        /** Deletes this device's files of [blobId]. */
        fun delete(blobId: String)
        /** The set of displayable covers changed. */
        fun changed()
    }

    companion object {
        /** Spec §3.3 artwork blob cap. */
        const val MAX_ART_BYTES = 1L shl 20
        /** Upcoming items considered, in play order after the current one. */
        const val WINDOW = 40
        /** Covers stop being fetched once this much is held on this device. */
        const val MAX_TOTAL_BYTES = 24L shl 20

        /** Items to prefetch for, upcoming first: play order after the current item, wrapping, current excluded. */
        fun order(snap: LtWireSnapshot): List<String> {
            val ids = snap.items.mapTo(HashSet()) { it.itemId }
            val order = snap.playOrder.filter { it in ids }.ifEmpty { snap.items.map { it.itemId } }
            val pos = order.indexOf(snap.currentItemId)
            val rotated = if (pos < 0) order else order.subList(pos + 1, order.size) + order.subList(0, pos)
            return rotated.filter { it != snap.currentItemId }.take(WINDOW)
        }

        fun announcePayload(entries: List<Pair<String, String>>): JSONObject = JSONObject().put(
            "arts",
            JSONArray().apply { entries.forEach { (itemId, blobId) -> put(JSONObject().put("itemId", itemId).put("artBlobId", blobId)) } },
        )

        fun parseAnnounce(payload: JSONObject): List<Pair<String, String>> {
            val arr = payload.optJSONArray("arts") ?: return emptyList()
            return (0 until minOf(arr.length(), LtSequencer.MAX_QUEUE_SIZE)).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val itemId = o.optString("itemId")
                val blobId = o.optString("artBlobId")
                if (itemId.isEmpty() || !LtBlobMeta.isValidBlobId(blobId)) null else itemId to blobId
            }
        }

        fun revokePayload(itemIds: List<String>): JSONObject = JSONObject().put("itemIds", JSONArray().apply { itemIds.forEach(::put) })

        fun parseRevoke(payload: JSONObject): List<String> {
            val arr = payload.optJSONArray("itemIds") ?: return emptyList()
            return (0 until minOf(arr.length(), LtSequencer.MAX_QUEUE_SIZE)).mapNotNull { i -> arr.optString(i).takeIf { it.isNotEmpty() } }
        }
    }

    private class Art(val blobId: String, val own: Boolean, val bytes: Long, val pluginId: String)

    private val arts = LinkedHashMap<String, Art>()
    private val offers = LinkedHashMap<String, String>()
    private val failed = HashSet<String>()
    private val revokedPlugins = HashSet<String>()
    private val pendingRevokes = LinkedHashSet<String>()
    private var resolving = ""
    private var resolvingPlugin = ""
    private var pulling: Pair<String, String>? = null
    private var totalBytes = 0L
    private var snap = LtWireSnapshot()

    /** Art blob displayed for [itemId] on this device, or null. */
    fun blobFor(itemId: String): String? = arts[itemId]?.blobId
    val heldBytes: Long get() = totalBytes
    val resolvingItemId: String get() = resolving
    val pullingBlobId: String get() = pulling?.second.orEmpty()

    fun onSnapshot(next: LtWireSnapshot) {
        snap = next
        val live = next.items.mapTo(HashSet()) { it.itemId }
        var dropped = false
        for (id in arts.keys.toList()) if (id !in live) { drop(id); dropped = true }
        offers.keys.retainAll(live)
        failed.retainAll(live)
        pendingRevokes.retainAll(live)
        pulling?.let { (id, blobId) -> if (id !in live) { pulling = null; fx.cancelPull(blobId); fx.delete(blobId) } }
        if (resolving.isNotEmpty() && resolving !in live) { resolving = ""; fx.cancelResolve() }
        if (dropped) fx.changed()
        pump()
    }

    private fun pump() {
        if (snap.phase != LtPhase.PLAYING || totalBytes >= MAX_TOTAL_BYTES) return
        val order = order(snap)
        val byId = snap.items.associateBy { it.itemId }
        if (resolving.isEmpty()) {
            order.firstOrNull { id ->
                byId[id]?.sourcePeer == fx.localPeerId && id !in arts && id !in failed && fx.pluginOf(id).let { it.isNotEmpty() && it !in revokedPlugins }
            }?.let { id ->
                resolving = id; resolvingPlugin = fx.pluginOf(id)
                fx.resolve(id)
            }
        }
        if (pulling == null && fx.connected) {
            order.firstOrNull { it in offers && it !in arts }?.let { id ->
                val blobId = offers.getValue(id)
                if (fx.pull(blobId)) pulling = id to blobId else offers.remove(id)
            }
        }
    }

    /** This peer's cover for [itemId] is published as [blobId] ([bytes] on disk). */
    fun onResolved(itemId: String, blobId: String, bytes: Long) {
        if (resolving != itemId) { fx.revoke(blobId); fx.delete(blobId); return }
        val plugin = resolvingPlugin
        resolving = ""; resolvingPlugin = ""
        val oldBytes = arts[itemId]?.bytes ?: 0L
        val overBudget = totalBytes - oldBytes + bytes > MAX_TOTAL_BYTES
        if (snap.items.none { it.itemId == itemId } || plugin in revokedPlugins || overBudget) {
            if (overBudget) failed += itemId
            fx.revoke(blobId); fx.delete(blobId); pump(); return
        }
        arts.remove(itemId)?.let { old -> totalBytes -= old.bytes; if (old.own) fx.revoke(old.blobId); fx.delete(old.blobId) }
        arts[itemId] = Art(blobId, own = true, bytes = bytes, pluginId = plugin)
        totalBytes += bytes
        if (fx.connected) fx.announce(announcePayload(listOf(itemId to blobId)))
        fx.changed()
        pump()
    }

    fun onResolveFailed(itemId: String) {
        if (resolving != itemId) return
        resolving = ""; resolvingPlugin = ""
        failed += itemId
        pump()
    }

    /** `source.queueArt` from [fromPeer]: only items that peer sourced and still in the queue. */
    fun onAnnounce(fromPeer: String, entries: List<Pair<String, String>>) {
        if (fromPeer.isEmpty() || fromPeer == fx.localPeerId) return
        val byId = snap.items.associateBy { it.itemId }
        for ((itemId, blobId) in entries) {
            if (byId[itemId]?.sourcePeer != fromPeer || arts[itemId]?.blobId == blobId || pulling?.second == blobId) continue
            offers[itemId] = blobId
        }
        pump()
    }

    fun isPull(blobId: String): Boolean = blobId.isNotEmpty() && pulling?.second == blobId

    fun onPulled(blobId: String, bytes: Long) {
        val (itemId, b) = pulling?.takeIf { it.second == blobId } ?: return
        pulling = null
        offers.remove(itemId)
        val oldBytes = arts[itemId]?.bytes ?: 0L
        if (snap.items.none { it.itemId == itemId } || bytes !in 1..MAX_ART_BYTES || totalBytes - oldBytes + bytes > MAX_TOTAL_BYTES) {
            fx.delete(b)
        } else {
            arts.remove(itemId)?.let { old -> totalBytes -= old.bytes; fx.delete(old.blobId) }
            arts[itemId] = Art(b, own = false, bytes = bytes, pluginId = "")
            totalBytes += bytes
            fx.changed()
        }
        pump()
    }

    fun onPullFailed(blobId: String) {
        val (itemId, b) = pulling?.takeIf { it.second == blobId } ?: return
        pulling = null
        offers.remove(itemId)
        fx.delete(b)
        pump()
    }

    /** Reconnected: flush pending revocations, then re-announce every cover this peer published. */
    fun resend() {
        if (pendingRevokes.isNotEmpty()) {
            fx.announceRevoke(pendingRevokes.toList())
            pendingRevokes.clear()
        }
        val own = arts.filter { it.value.own }.map { it.key to it.value.blobId }
        if (own.isNotEmpty()) fx.announce(announcePayload(own))
    }

    /** Disconnected: a running pull is lost and offers are re-announced after reconnecting. */
    fun onDisconnected() {
        pulling?.let { (_, blobId) -> fx.cancelPull(blobId); fx.delete(blobId) }
        pulling = null
        offers.clear()
    }

    /** Sign-out / plugin removal: revoke and delete every cover resolved through [pluginId]. */
    fun onPluginRevoked(pluginId: String) {
        if (pluginId.isEmpty()) return
        revokedPlugins += pluginId
        val revokedIds = ArrayList<String>()
        for ((id, art) in arts.toList()) if (art.own && art.pluginId == pluginId) { drop(id); revokedIds += id }
        if (resolving.isNotEmpty() && resolvingPlugin == pluginId) { resolving = ""; resolvingPlugin = ""; fx.cancelResolve() }
        if (revokedIds.isNotEmpty()) {
            if (fx.connected) fx.announceRevoke(revokedIds) else pendingRevokes += revokedIds
            fx.changed()
        }
        pump()
    }

    /** `source.queueArtRevoke` from [fromPeer]: drop already-pulled/queued covers sourced by that peer. */
    fun onRemoteRevoke(fromPeer: String, itemIds: List<String>) {
        if (fromPeer.isEmpty() || fromPeer == fx.localPeerId || itemIds.isEmpty()) return
        val byId = snap.items.associateBy { it.itemId }
        var dropped = false
        for (id in itemIds) {
            if (byId[id]?.sourcePeer != fromPeer) continue
            offers.remove(id)
            pulling?.takeIf { it.first == id }?.let { (_, blobId) -> pulling = null; fx.cancelPull(blobId); fx.delete(blobId) }
            if (arts[id]?.own == false) { drop(id); dropped = true }
        }
        if (dropped) fx.changed()
        pump()
    }

    /** Room exit / restart: revoke, cancel and delete everything (the room queue itself is going away). */
    fun cancelAll() {
        for (id in arts.keys.toList()) drop(id)
        pulling?.let { (_, blobId) -> fx.cancelPull(blobId); fx.delete(blobId) }
        if (resolving.isNotEmpty()) fx.cancelResolve()
        pulling = null; resolving = ""; resolvingPlugin = ""
        offers.clear(); failed.clear(); revokedPlugins.clear(); pendingRevokes.clear(); totalBytes = 0L
        snap = LtWireSnapshot()
    }

    private fun drop(itemId: String) {
        val art = arts.remove(itemId) ?: return
        totalBytes -= art.bytes
        if (art.own) fx.revoke(art.blobId)
        fx.delete(art.blobId)
    }
}
