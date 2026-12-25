package org.drivine.cypher

import org.drivine.cypher.time.CommonZones
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Month
import java.time.ZoneOffset
import java.time.zone.ZoneOffsetTransition
import java.time.zone.ZoneOffsetTransitionRule
import java.time.zone.ZoneRules
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * CommonZones answers as `java.time.zone.ZoneRules` does over the same rules: each zone's rules, as ZoneTables holds them, are
 * made into `java.time`'s own (`ZoneRules.of`), and the two are asked alike, of every zone, the offset at instants around
 * each change and across the years, and the offsets of local moments around each change and across the years
 * (liberation-data/drivine-cypher-spec#255). That the tables are Neo4j's JVM's own is `gen/tz-data.sh --check`'s.
 */
class CommonZonesTest {

    private fun offset(seconds: Int) = ZoneOffset.ofTotalSeconds(seconds)

    /** [rules] as `java.time`'s own rules. */
    private fun javaRules(rules: CommonZones.Rules): ZoneRules {
        val changes = rules.changes.map { ZoneOffsetTransition.of(LocalDateTime.ofEpochSecond(it.at, 0, offset(it.before)), offset(it.before), offset(it.after)) }
        val yearly = rules.yearly.map { y ->
            val endOfDay = y.second == 86400
            ZoneOffsetTransitionRule.of(
                Month.of(y.month), y.dayOfMonth, if (y.dayOfWeek == 0) null else DayOfWeek.of(y.dayOfWeek),
                if (endOfDay) LocalTime.MIDNIGHT else LocalTime.ofSecondOfDay(y.second.toLong()), endOfDay,
                when (y.definition) { 'U' -> ZoneOffsetTransitionRule.TimeDefinition.UTC; 'S' -> ZoneOffsetTransitionRule.TimeDefinition.STANDARD; else -> ZoneOffsetTransitionRule.TimeDefinition.WALL },
                offset(y.standard), offset(y.before), offset(y.after),
            )
        }
        return ZoneRules.of(offset(rules.initial), offset(rules.initial), emptyList(), changes, yearly)
    }

    @Test
    fun `every zone's offsets are java_time's over the same rules, at instants and of local moments`() {
        val random = Random(255)
        var asked = 0
        for (id in CommonZones.ids) asked += compare(id, CommonZones.rules(id)!!, random)
        assertTrue(asked > 1_000_000, "asked $asked")
    }

    /**
     * Rules no zone of the tables has, but a later database may: a day counted back from February's end, with and without a
     * day of the week, a change at the end of the day, a time of the standard offset and of UTC, two changes within a day, and
     * a zone of yearly rules alone or of no change at all.
     */
    @Test
    fun `rules no zone has yet are java_time's too`() {
        val random = Random(2550)
        val h = 3600
        fun yearly(month: Int, dayOfMonth: Int, dayOfWeek: Int, second: Int, definition: Char, before: Int, after: Int) =
            CommonZones.Yearly(month, dayOfMonth, dayOfWeek, second, definition, h, before, after)
        val lastSundayOfFebruary = listOf(yearly(2, -1, 7, 2 * h, 'U', h, 2 * h), yearly(10, 25, 7, 86400, 'S', 2 * h, h))
        val lastDaysOfFebruary = listOf(yearly(2, -2, 0, 86400, 'W', h, 2 * h), yearly(11, 1, 3, 0, 'U', 2 * h, h))
        // An hour repeated and, five hours on, one skipped, in September 2001: ending at the offset the yearly rules give then.
        val twoInADay = listOf(CommonZones.Change(1_000_000_000L, 2 * h, h), CommonZones.Change(1_000_000_000L + 5 * h, h, 2 * h))
        val cases = mapOf(
            "last Sunday of February, end of day" to CommonZones.Rules(2 * h, twoInADay, lastSundayOfFebruary),
            "days back from February's end" to CommonZones.Rules(2 * h, twoInADay, lastDaysOfFebruary),
            "yearly rules alone" to CommonZones.Rules(h, emptyList(), lastSundayOfFebruary),
            "two changes within a day, no yearly rules" to CommonZones.Rules(2 * h, twoInADay, emptyList()),
            "no change at all" to CommonZones.Rules(-2 * h - 1800, emptyList(), emptyList()),
        )
        for ((label, rules) in cases) assertTrue(compare(label, rules, random) > 1_000, label)
    }

    /** Asks [ours] and `java.time`'s rules of the same alike, as [id]; how many it asked. */
    private fun compare(id: String, ours: CommonZones.Rules, random: Random): Int {
        var asked = 0
        val java = javaRules(ours)
        val instants = buildList {
            for (c in ours.changes) { add(c.at - 1); add(c.at); add(c.at + 1) }
            for (year in listOf(-5000L, -1L, 0L, 1L, 1600L, 1900L, 1970L, 2000L, 2024L, 2037L, 2038L, 2100L, 2500L, 9999L, 100000L, 999999999L)) {
                val day = CommonZones.epochDay(year, 1, 1)
                for (d in 0 until 366 step 7) add((day + d) * 86400 + random.nextLong(86400))
            }
            if (ours.yearly.isNotEmpty()) for (year in listOf(-5000L, -1L, 0L, 1L, 2000L, 2030L, 2100L, 2437L, 9999L, 123456L)) for (c in ours.changesOf(year)) { add(c.at - 1); add(c.at); add(c.at + 1) }
            repeat(200) { add(random.nextLong(-62135596800L * 3, 253402300799L * 4)) }
        }
        for (at in instants) {
            assertEquals(java.getOffset(Instant.ofEpochSecond(at)).totalSeconds, ours.offsetAt(at), "$id at $at")
            asked++
        }
        // Local moments: around each change, by the minute, and the instants above read as local.
        val locals = buildList {
            for (c in ours.changes.takeLast(40)) for (m in -90..90 step 15) add(c.at + c.before + m * 60L)
            // The edges of each hour skipped or repeated, of every change.
            for (c in ours.changes) for (edge in listOf(c.at + c.before, c.at + c.after)) { add(edge - 1); add(edge) }
            if (ours.yearly.isNotEmpty()) for (year in listOf(-5000L, 2000L, 2030L, 2100L, 2500L, 9999L)) for (c in ours.changesOf(year)) {
                for (m in -90..90 step 15) add(c.at + c.before + m * 60L)
                for (edge in listOf(c.at + c.before, c.at + c.after)) { add(edge - 1); add(edge) }
            }
            addAll(instants.filter { it in -31557014167219200L..31556889864403199L })
        }
        for (local in locals) {
            val ldt = LocalDateTime.ofEpochSecond(local, 0, ZoneOffset.UTC)
            val expected = java.getValidOffsets(ldt).map { it.totalSeconds }
            assertEquals(expected, ours.validOffsets(local), "$id valid offsets of $ldt")
            val transition = java.getTransition(ldt)
            val gap = ours.gapAt(local)
            if (expected.isEmpty()) {
                assertTrue(transition != null && transition.isGap, "$id: java has no gap at $ldt")
                assertEquals(transition.offsetBefore.totalSeconds to transition.offsetAfter.totalSeconds, gap?.let { it.before to it.after }, "$id gap at $ldt")
            } else {
                assertEquals(null, gap, "$id: no gap at $ldt")
            }
            asked++
        }
        return asked
    }
}
