package mygo_core.ui

/**
 * One crossfade's [AmbientBackdropMath.crossfadeScaleTable], valid for
 * exactly the inputs it was built from (the two covers' tones, each layer's
 * peak alpha and the composed surface): the backdrop looks a frame's scale up
 * here instead of re-running ~20k contrast checks on the main thread.
 */
internal class CrossfadeScaleTable private constructor(
    private val bottomTones: IntArray,
    private val bottomMaxAlpha: Float,
    private val topTones: IntArray,
    private val topMaxAlpha: Float,
    private val surface: AmbientBackdropMath.Surface,
    private val table: FloatArray,
) {
    /** Whether this table answers for these inputs (otherwise it must be rebuilt or bypassed). */
    fun matches(
        bottomTones: IntArray, bottomMaxAlpha: Float, topTones: IntArray, topMaxAlpha: Float, surface: AmbientBackdropMath.Surface,
    ): Boolean = surface === this.surface && bottomMaxAlpha == this.bottomMaxAlpha && topMaxAlpha == this.topMaxAlpha &&
        bottomTones.contentEquals(this.bottomTones) && topTones.contentEquals(this.topTones)

    /** The shared scale where the top layer's share of its peak is t (0..1). */
    fun scaleAt(t: Float): Float = AmbientBackdropMath.crossfadeScaleAt(table, t)

    companion object {
        fun build(
            bottomTones: IntArray, bottomMaxAlpha: Float, topTones: IntArray, topMaxAlpha: Float, surface: AmbientBackdropMath.Surface,
        ): CrossfadeScaleTable = CrossfadeScaleTable(
            bottomTones, bottomMaxAlpha, topTones, topMaxAlpha, surface,
            AmbientBackdropMath.crossfadeScaleTable(bottomTones, bottomMaxAlpha, topTones, topMaxAlpha, surface),
        )
    }
}

/**
 * An incoming cover's contrast work, done off the main thread before it is
 * shown: its cap on surface (for dark), and the crossfade's table when a
 * cover is leaving at outgoingMaxAlpha. incomingOnTop: the incoming layer is
 * drawn over the outgoing one.
 */
internal class BackdropPrep(
    val entry: ArtworkBitmaps.Entry,
    val surface: AmbientBackdropMath.Surface,
    val dark: Boolean,
    val cap: Float,
    val table: CrossfadeScaleTable?,
) {
    companion object {
        fun compute(
            entry: ArtworkBitmaps.Entry, surface: AmbientBackdropMath.Surface, dark: Boolean, scrimStrength: Float,
            outgoingTones: IntArray?, outgoingMaxAlpha: Float, incomingOnTop: Boolean,
        ): BackdropPrep {
            val (cap, table) = plan(entry.tones, surface, dark, scrimStrength, outgoingTones, outgoingMaxAlpha, incomingOnTop)
            return BackdropPrep(entry, surface, dark, cap, table)
        }

        /** The incoming cover's (cap, crossfade table) for its tones, as [compute] (plain JVM code). */
        fun plan(
            incomingTones: IntArray, surface: AmbientBackdropMath.Surface, dark: Boolean, scrimStrength: Float,
            outgoingTones: IntArray?, outgoingMaxAlpha: Float, incomingOnTop: Boolean,
        ): Pair<Float, CrossfadeScaleTable?> {
            val cap = AmbientBackdropMath.contrastSafeCap(incomingTones, surface, AmbientBackdropMath.artworkAlpha(dark, 0f))
            val incomingMax = AmbientBackdropMath.shownArtworkAlpha(dark, scrimStrength, cap)
            val table = if (outgoingTones == null || outgoingMaxAlpha <= 0f || incomingMax <= 0f) {
                null
            } else if (incomingOnTop) {
                CrossfadeScaleTable.build(outgoingTones, outgoingMaxAlpha, incomingTones, incomingMax, surface)
            } else {
                CrossfadeScaleTable.build(incomingTones, incomingMax, outgoingTones, outgoingMaxAlpha, surface)
            }
            return cap to table
        }
    }
}
