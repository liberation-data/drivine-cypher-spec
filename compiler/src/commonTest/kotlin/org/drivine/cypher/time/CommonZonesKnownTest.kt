package org.drivine.cypher.time

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A zone's offsets as Neo4j 2026.10.1 gives them (temporal.yaml's cases of a moment in a zone by name), on every target: the
 * JVM's answers are `java.time`'s (CommonZonesTest), and these hold Wasm and native to the same (liberation-data/drivine-cypher-spec#255).
 */
class CommonZonesKnownTest {
    private fun local(year: Long, month: Int, day: Int, hour: Int, minute: Int = 0) = CommonZones.epochDay(year, month, day) * 86400 + hour * 3600 + minute * 60

    @Test
    fun theDatabaseIsNeo4jsAndAZoneIsReadInAnyCase() {
        assertEquals("2026e", CommonZones.VERSION)
        assertEquals("Europe/Stockholm", CommonZones.id("europe/stockholm"))
        assertEquals("US/Eastern", CommonZones.id("US/Eastern"))
        assertEquals("UTC", CommonZones.id("UTC"))
        assertEquals(null, CommonZones.id("Mars/Olympus"))
        assertEquals(null, CommonZones.id("GMT+2"))
    }

    @Test
    fun offsetsInAnyYear() {
        val stockholm = CommonZones.rules("Europe/Stockholm")!!
        assertEquals(listOf(7200), stockholm.validOffsets(local(2020, 6, 1, 12)))
        assertEquals(1591005600L, local(2020, 6, 1, 12) - 7200)
        assertEquals(listOf(7200), stockholm.validOffsets(local(2500, 7, 1, 12)))
        assertEquals(listOf(3208), stockholm.validOffsets(local(1800, 7, 1, 12)))
        assertEquals(listOf(-18000), CommonZones.rules("America/New_York")!!.validOffsets(local(9999, 12, 31, 23, 59)))
    }

    @Test
    fun aGapAndAnOverlap() {
        val stockholm = CommonZones.rules("Europe/Stockholm")!!
        val gap = local(2020, 3, 29, 2, 30)
        assertEquals(emptyList(), stockholm.validOffsets(gap))
        assertEquals(3600 to 7200, stockholm.gapAt(gap)!!.let { it.before to it.after })
        assertEquals(listOf(7200, 3600), stockholm.validOffsets(local(2020, 10, 25, 2, 30)))
    }
}
