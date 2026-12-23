package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import org.junit.Assert.assertEquals
import org.junit.Test

/** How big a version change is, from the two version texts alone. */
class VersionJumpTest {

    private fun check(expected: String?, old: String, new: String) = assertEquals("$old → $new", expected, VersionJump.label(old, new))

    @Test
    fun theFirstNumberThatDiffersSaysHowBig() {
        check("major", "3.9.1", "4.0.0")
        check("minor", "3.8.0", "3.9.0")
        check("patch", "3.8.0", "3.8.3")
        check("patch", "7.8.0.1", "7.8.0.2")
        check("minor", "2.9", "2.10") // as numbers, not as text
    }

    @Test
    fun aMissingNumberIsZero() {
        check("patch", "1.86", "1.86.2")
        check("major", "5", "6.1")
    }

    @Test
    fun suffixesDontHideTheNumbers() {
        check("major", "32.1.2-jre", "33.0.0-jre")
        check("minor", "31.1-jre", "31.2-jre")
        check("patch", "1.5.8.RELEASE", "1.5.16.RELEASE")
        check("patch", "4.1.53.Final", "4.1.91.Final")
        check("patch", "v1.2.3", "v1.2.4")
        check("minor", "2025.0.7", "2025.1.0")
    }

    @Test
    fun onlyTheSuffixDiffers() {
        check("same numbers, other suffix", "2.0.0-M24", "2.0.0-M25")
        check("same numbers, other suffix", "6.0.0-RC1", "6.0.0")
        check("same numbers, other suffix", "1.0", "1.0.0")
    }

    @Test
    fun anOlderVersionIsSaid() {
        check("major, older than before", "4.0.0", "3.9.9")
        check("patch, older than before", "3.8.3", "3.8.0")
    }

    @Test
    fun noLabelWithoutNumbersToCompare() {
        check(null, "Greenwich.SR1", "Hoxton.SR3")
        check(null, "20030203.000550", "2.11.0") // a date
        check(null, "20231013", "20240303")
        check(null, "\${x.version}", "1.0")
        check(null, "[1.0,2.0)", "2.0")
    }
}
