package dev.pentoshi.protonx

import dev.pentoshi.protonx.core.CountryFlags
import org.junit.Assert.assertEquals
import org.junit.Test

class CountryFlagsTest {
    @Test
    fun twoLetterCodesBecomeRegionalIndicatorFlags() {
        assertEquals("\uD83C\uDDF3\uD83C\uDDF1", CountryFlags.emoji("NL"))
        assertEquals("\uD83C\uDDFA\uD83C\uDDF8", CountryFlags.emoji("us"))
    }

    @Test
    fun unknownCodesFallBackToTheCode() {
        assertEquals("", CountryFlags.emoji(null))
        assertEquals("X1", CountryFlags.emoji("x1"))
    }
}
