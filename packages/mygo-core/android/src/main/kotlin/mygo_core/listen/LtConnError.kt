package mygo_core.listen

/**
 * Which connection problem the room shows, from Go's room events (`reason` buckets, never raw
 * errors): "signal_unreachable", "network", "p2p_limited", "rejected", or "" for none.
 */
internal object LtConnError {
    const val SIGNAL = "signal_unreachable"
    const val NETWORK = "network"
    const val P2P = "p2p_limited"
    const val REJECTED = "rejected"
    private val known = setOf(SIGNAL, NETWORK, P2P, REJECTED)

    /** A failed attempt: a refusal shows at once; anything else only from the 2nd failure in a row (~1s). */
    fun onReconnecting(current: String, reason: String, failStreak: Int): String = when {
        current == REJECTED -> REJECTED
        reason !in known -> current
        reason == REJECTED || failStreak >= 2 -> reason
        else -> current
    }

    /** The signal server answered again: server/network problems are over; a P2P one stays until connected. */
    fun onSignalOk(current: String): String = if (current == SIGNAL || current == NETWORK) "" else current
}
