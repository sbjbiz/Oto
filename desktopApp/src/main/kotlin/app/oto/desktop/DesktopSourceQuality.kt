package app.oto.desktop

import java.util.Locale

/** The quality tiers an addon's rows and answers are sorted into, read from how they describe themselves. */
internal object DesktopSourceQuality {
    const val LOSSLESS = "LOSSLESS"
    const val DOLBY = "DOLBY"
    private const val HIGH = "HIGH"
    private const val LOW = "LOW"

    /** The tier [text] describes — "FLAC 24-bit", "320 kbps", "Dolby Atmos" — or null when it says none. */
    fun qualityTier(text: String): String? {
        val value = text.uppercase(Locale.ROOT)
        return when {
            "ATMOS" in value || "DOLBY" in value || "EAC3" in value || "E-AC-3" in value -> DOLBY
            "LOSSLESS" in value || "FLAC" in value || "ALAC" in value ||
                "HI-RES" in value || "HIRES" in value || "24-BIT" in value -> LOSSLESS
            Regex("\\b(320|256|192)\\s*KBPS\\b").containsMatchIn(value) || "HIGH" in value -> HIGH
            Regex("\\b(64|96|128)\\s*KBPS\\b").containsMatchIn(value) || "LOW" in value -> LOW
            else -> null
        }
    }
}
