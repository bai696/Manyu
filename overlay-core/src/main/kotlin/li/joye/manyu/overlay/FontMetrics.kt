package li.joye.manyu.overlay

/**
 * Font measurement abstraction. Android supplies a Paint-backed implementation,
 * the host preview supplies an AWT one. Sizes are page pixels.
 */
interface FontMetrics {
    fun advance(text: String, size: Float): Float

    /** Distance above the baseline; negative, like android.graphics.Paint.FontMetrics.ascent. */
    fun ascent(size: Float): Float

    /** Distance below the baseline; positive. */
    fun descent(size: Float): Float
}
