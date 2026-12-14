package dev.pentoshi.protonx.core

/** ISO 3166-1 alpha-2 country code to its flag emoji, falling back to the code itself. */
object CountryFlags {
    private const val REGIONAL_INDICATOR_A = 0x1F1E6

    fun emoji(code: String?): String {
        val iso = code?.trim()?.uppercase().orEmpty()
        if (iso.length != 2 || iso.any { it !in 'A'..'Z' }) return iso
        return iso.map { letter ->
            String(Character.toChars(REGIONAL_INDICATOR_A + (letter - 'A')))
        }.joinToString("")
    }
}
