package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A duration's range, as Neo4j holds one (#491): its seconds written to nine places at most, and its length in seconds, a
 * month as 2629746 of them and a day as 86400, within a 64-bit integer either way.
 */
class DurationRangeTest {

    @Test
    fun secondsPastNinePlacesAreTold() {
        for (text in listOf("PT0.0000000001S", "PT1.0000000000S", "PT-1.1234567895S", "-PT1.1234567895S", "-PT-0.0000000001S", "P1DT1H1M0.0000000001S")) {
            assertTrue(Temporals.pastNanoseconds(text), text)
            assertNull(Temporals.canonical(text, Temporal.DURATION), text)
        }
    }

    @Test
    fun secondsToNinePlacesOrAFractionOfALargerUnitAreNot() {
        for (text in listOf("PT1.123456789S", "-PT-1.123456789S", "PT1S", "P0.0000000001D", "PT0.0000000001H", "P1D", "PT1H")) assertFalse(Temporals.pastNanoseconds(text), text)
        assertEquals("PT0.00000864S", Temporals.canonical("P0.0000000001D", Temporal.DURATION))
        assertFalse(Regex(Temporals.PAST_NANOS_PATTERN).containsMatchIn("PT0.0000000001H1S"))
        assertTrue(Regex(Temporals.PAST_NANOS_PATTERN).containsMatchIn("-PT-1.0000000000S"))
    }

    private fun past(text: String) = Temporals.pastLongLength(Temporals.canonical(text, Temporal.DURATION)!!)

    @Test
    fun aLengthWithinALongIsTakenToEitherEnd() {
        for (text in listOf("PT9223372036854775807S", "PT-9223372036854775808S", "-PT9223372036854775808S", "P106751991167300D", "P106751991167300DT55807S", "P-106751991167300DT-55808S", "P3507324296M", "PT0S")) {
            assertFalse(past(text), text)
        }
    }

    @Test
    fun aLengthPastALongIsToldByMonthsDaysAndSecondsTogether() {
        for (text in listOf("PT9223372036854775808S", "PT-9223372036854775809S", "-PT9223372036854775809S", "P106751991167301D", "P-106751991167301D", "P1M106751991167300D", "PT2562047788015216H", "P106751991167300DT55808S", "P-106751991167300DT-55809S", "PT9223372036854775807.000000001S", "P1000000000000000000Y")) {
            assertTrue(past(text), text)
        }
    }

    @Test
    fun aMonthCountsAsItsAverageSecondsAndAFractionOfOneAsItsDaysAndSeconds() {
        // 3507324295523 months is 348649 seconds short of a Long's end; a tenth of a month is 262974.6 seconds, a half 1314873.
        assertFalse(past("P3507324295523MT348649S"))
        assertTrue(past("P3507324295523MT348650S"))
        assertFalse(past("P3507324295523.1M"))
        assertTrue(past("P3507324295523.5M"))
        assertTrue(past("P3507324295524M"))
    }
}
