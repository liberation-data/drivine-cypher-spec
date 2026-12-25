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
        for (id in CommonZones.ids) {
            val ours = CommonZones.rules(id)!!
            val java = javaRules(ours)
            val instants = buildList {
                for (c in ours.changes) { add(c.at - 1); add(c.at); add(c.at + 1) }
                for (year in listOf(-5000L, -1L, 0L, 1L, 1600L, 1900L, 1970L, 2000L, 2024L, 2037L, 2038L, 2100L, 2500L, 9999L, 100000L, 999999999L)) {
                    val day = CommonZones.epochDay(year, 1, 1)
                    for (d in 0 until 366 step 7) add((day + d) * 86400 + random.nextLong(86400))
                }
                if (ours.yearly.isNotEmpty()) for (year in listOf(2030L, 2100L, 2437L, 9999L, 123456L)) for (c in ours.changesOf(year)) { add(c.at - 1); add(c.at); add(c.at + 1) }
                repeat(200) { add(random.nextLong(-62135596800L * 3, 253402300799L * 4)) }
            }
            for (at in instants) {
                assertEquals(java.getOffset(Instant.ofEpochSecond(at)).totalSeconds, ours.offsetAt(at), "$id at $at")
                asked++
            }
            // Local moments: around each change, by the minute, and the instants above read as local.
            val locals = buildList {
                for (c in ours.changes.takeLast(40)) for (m in -90..90 step 15) add(c.at + c.before + m * 60L)
                if (ours.yearly.isNotEmpty()) for (year in listOf(2030L, 2500L, 9999L)) for (c in ours.changesOf(year)) for (m in -90..90 step 15) add(c.at + c.before + m * 60L)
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
        }
        assertTrue(asked > 1_000_000, "asked $asked")
    }
}
