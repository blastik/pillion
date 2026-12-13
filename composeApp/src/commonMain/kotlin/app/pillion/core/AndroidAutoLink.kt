package app.pillion.core

import kotlinx.coroutines.flow.StateFlow

/**
 * Experimental: show Android Auto on an SDL (Motorize-compatible) dash instead of mirroring the phone.
 * Pillion acts as an Android Auto head unit through Android Auto's developer "head unit server".
 * Platforms that can't offer it pass `null` and the Settings section is hidden.
 */
interface AndroidAutoLink {
    /** False when this build has no head-unit certificate (Android Auto mode can't work). */
    val available: Boolean

    /** Whether Start should project Android Auto (true) or mirror the phone screen (false). */
    val enabled: StateFlow<Boolean>
    fun setEnabled(enabled: Boolean)

    /** Android Auto's UI density: lower = bigger text and fewer items on the small dash. */
    val density: StateFlow<Int>
    fun setDensity(dpi: Int)

    /** One-line session status for Settings/Home ("Start the head unit server…", "Projecting", …). */
    val status: StateFlow<String>

    companion object {
        const val MIN_DPI = 100
        const val MAX_DPI = 240
        const val DEFAULT_DPI = 140
        const val DPI_STEP = 20

        fun snapDpi(dpi: Int): Int {
            val clamped = dpi.coerceIn(MIN_DPI, MAX_DPI)
            return MIN_DPI + ((clamped - MIN_DPI + DPI_STEP / 2) / DPI_STEP) * DPI_STEP
        }
    }
}
