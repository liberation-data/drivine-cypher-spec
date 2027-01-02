package org.drivine.cypher.sql

import org.drivine.cypher.time.CommonZones
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [Temporal.zoneForm] against every text measured on Neo4j 2026.11.0 ([ZoneFormTable]) and every zone id the module holds, on
 * every target, so the rule a zone is read by at compile time and at run time is Neo4j's (liberation-data/drivine-cypher-spec#1044).
 */
class ZoneFormTest {
    @Test
    fun eachMeasuredTextHasTheFormNeo4jsAnswerGives() {
        assertEquals(177, ZoneFormTable.rows.size)
        val wrong = ZoneFormTable.rows.filter { Temporal.zoneForm(it.text) != it.form }
            .map { "'${it.text}': ${Temporal.zoneForm(it.text)}, not ${it.form} (Neo4j: ${it.neo4j})" }
        assertEquals(emptyList(), wrong)
        // A text Neo4j answers is accepted; one it fails is none.
        for (row in ZoneFormTable.rows) assertEquals(row.neo4j != "22000>22N11", Temporal.zoneForm(row.text).accepted, row.text)
    }

    @Test
    fun eachZoneTheModuleHoldsIsARegionInAnyCase() {
        assertEquals(604, ZoneFormTable.ids.size)
        assertEquals(CommonZones.ids, ZoneFormTable.ids.toSet())
        for (id in ZoneFormTable.ids) {
            assertEquals(ZoneForm.REGION, Temporal.zoneForm(id), id)
            assertEquals(ZoneForm.REGION, Temporal.zoneForm(id.uppercase()), id.uppercase())
            assertEquals(ZoneForm.REGION, Temporal.zoneForm(id.lowercase()), id.lowercase())
        }
    }

    @Test
    fun aStoreThatHoldsNoZonesNameTellsEachMeasuredTextByItsShape() {
        // Postgres's and Oracle's run-time test, which has no zone's names (noZone): a text Neo4j reads is never failed as no
        // zone, and one it fails is failed so but where it is shaped as a zone's name, not held there until #255. UTC, GMT or UT
        // and a sign start no zone's name, so a text that does and is no zone of ZONE_HELD_NOT_YET (`UTC+1`) is failed so.
        val shape = Regex(Temporal.ZONE_NAME_SHAPE)
        val held = Regex(Temporal.ZONE_HELD_NOT_YET)
        val prefixed = Regex(Temporal.ZONE_PREFIX_SIGN)
        for (id in ZoneFormTable.ids) for (text in listOf(id, id.uppercase(), id.lowercase())) {
            assertTrue(shape.matches(text), text)
            assertTrue(!prefixed.containsMatchIn(text), text)
        }
        val named = { text: String -> shape.matches(text) && !prefixed.containsMatchIn(text) }
        for (row in ZoneFormTable.rows) {
            val noZone = !Regex(Temporal.ZONE).matches(row.text) && !held.matches(row.text) && !named(row.text)
            if (row.form != ZoneForm.NO_ZONE) assertTrue(!noZone, row.text)
            else if (!noZone) assertTrue(named(row.text) && CommonZones.id(row.text) == null, row.text)
            if (Regex("(?i)(UTC|GMT|UT)[+-].*").matches(row.text) && row.form == ZoneForm.NO_ZONE) assertTrue(noZone, row.text)
        }
    }

    @Test
    fun theFormsOfTheIssue() {
        fun form(vararg texts: String) = texts.map { Temporal.zoneForm(it) }.distinct()
        assertEquals(listOf(ZoneForm.OFFSET), form("Z", "+01:00", "-18:00", "+18:00", "+00:00"))
        assertEquals(listOf(ZoneForm.HELD_NOT_YET), form("z", "ut", "UT", "utc+01:00", "gmt-02:30", "UTC+01:00:00", "+01:30:45", "+18:00:00"))
        assertEquals(listOf(ZoneForm.REGION), form("UTC", "gmt", "Europe/Paris", "europe/paris", "GMT0", "Etc/GMT-0"))
        assertEquals(
            listOf(ZoneForm.NO_ZONE),
            form("a", "", " ", "EST", "01:00", "Europe Paris", "abc/def", "UTC+1", "GMT+2", "UT+1", "UTC+0", "GMT-0", "+01", "+0100", "+24:00", "+18:01", "Z\n", "Z "),
        )
        assertTrue(ZoneForm.entries.filter { it.accepted } == listOf(ZoneForm.OFFSET, ZoneForm.HELD_NOT_YET, ZoneForm.REGION))
    }
}
