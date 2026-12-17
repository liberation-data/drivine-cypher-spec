package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.OracleTemporalSql.Companion.CYCLE
import org.drivine.cypher.sql.OracleTemporalSql.Companion.CYCLES_BELOW
import org.drivine.cypher.sql.OracleTemporalSql.Companion.YEARS_BELOW
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Oracle's calendar is the Julian one before 15 October 1582, where Cypher's is the proleptic Gregorian one (#779). Its
 * timestamp holds the moment a value is, as Oracle counts days alike either side, and the date Oracle names it by is read
 * only from 1600 on: a text before is read in the year of the same place in the Gregorian 400-year cycle from 2000 to
 * 2399 and moved back by whole cycles, and a timestamp's date, fields and truncations are read of it moved into 2000 to
 * 2399 (`OracleTemporalSql`). No store runs here, so the arithmetic the SQL writes is worked out in Kotlin, by the same
 * numbers, and checked against java.time for every day Oracle holds; and the SQL is checked to read Oracle's calendar only
 * of a moved timestamp. The spec's case "Dates before 1582 as the proleptic Gregorian calendar has them" holds the store to
 * Neo4j's answers.
 */
class OracleGregorianCalendarTest {

    /** Oracle's first day, 1 January 4712 BC in its Julian calendar: 24 November 4713 BC in the Gregorian one, the year -4712. */
    private val first = LocalDate.of(-4712, 11, 24)

    private val last = LocalDate.of(9999, 12, 31)

    /** `DATE '2000-01-01'`, the day [cycledBy] counts from. */
    private val y2000 = LocalDate.of(2000, 1, 1).toEpochDay()

    /** The year of the same place in the cycle a text's year [year] is read in, and the cycles back to it: as `gregorian` writes it. */
    private fun standIn(year: Long): Pair<Long, Long> {
        val lifted = year + YEARS_BELOW
        // Oracle's MOD and FLOOR, of a number above 0.
        assertTrue(lifted > 0, "$year")
        return (2000 + lifted % 400) to (Math.floorDiv(lifted, 400L) - CYCLES_BELOW)
    }

    /** The cycles a timestamp of the epoch day [day], and the fraction [fraction] of a day past it, is moved back by: as `cycled` writes it. */
    private fun cycledBy(day: Long, fraction: Double = 0.0): Long = Math.floor((day - y2000 + fraction) / CYCLE).toLong()

    @Test
    fun `a year's text read in the year of its place in the cycle names the same day, for every year Oracle holds`() {
        for (year in -4712L..9999L) {
            val (stand, cycles) = standIn(year)
            assertTrue(stand in 2000..2399, "$year")
            assertEquals(year, stand + 400 * cycles, "$year")
            assertEquals(java.time.Year.isLeap(year), java.time.Year.isLeap(stand), "$year")
            for (month in 1..12) {
                val days = LocalDate.of(stand.toInt(), month, 1).lengthOfMonth()
                for (day in listOf(1, days)) {
                    val read = LocalDate.of(stand.toInt(), month, day).toEpochDay() + CYCLE * cycles
                    assertEquals(LocalDate.of(year.toInt(), month, day).toEpochDay(), read, "$year-$month-$day")
                }
            }
        }
        // A day the Gregorian calendar has none of, Oracle has none of in the year it is read in: it fails, as Neo4j fails it.
        for (year in listOf(1500L, 1100L, 100L, -100L)) assertFalse(java.time.Year.isLeap(standIn(year).first), "$year")
        // And Oracle's own leap days BC and in the gap are Gregorian ones, or none, there.
        assertTrue(java.time.Year.isLeap(standIn(-4).first) && java.time.Year.isLeap(standIn(0).first))
    }

    @Test
    fun `a timestamp moved into 2000 to 2399 has the same fields, its years 400 a cycle, for every day Oracle holds`() {
        var date = first
        while (!date.isAfter(last)) {
            val day = date.toEpochDay()
            val cycles = cycledBy(day)
            // The time of day changes no cycle.
            assertEquals(cycles, cycledBy(day, 0.99999999), "$date")
            val moved = LocalDate.ofEpochDay(day - CYCLE * cycles)
            assertTrue(moved.year in 2000..2399, "$date")
            assertEquals(date.year.toLong(), moved.year + 400 * cycles, "$date")
            assertEquals(date.monthValue, moved.monthValue, "$date")
            assertEquals(date.dayOfMonth, moved.dayOfMonth, "$date")
            assertEquals(date.dayOfWeek, moved.dayOfWeek, "$date")
            assertEquals(date.dayOfYear, moved.dayOfYear, "$date")
            assertEquals(date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), moved.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), "$date")
            assertEquals(date.get(IsoFields.WEEK_BASED_YEAR).toLong(), moved.get(IsoFields.WEEK_BASED_YEAR) + 400 * cycles, "$date")
            assertEquals(date.get(IsoFields.DAY_OF_QUARTER), moved.get(IsoFields.DAY_OF_QUARTER), "$date")
            // Truncated where it is moved, and moved back.
            fun back(of: LocalDate) = LocalDate.ofEpochDay(of.toEpochDay() + CYCLE * cycles)
            assertEquals(date.with(java.time.DayOfWeek.MONDAY), back(moved.with(java.time.DayOfWeek.MONDAY)), "$date")
            assertEquals(date.withDayOfMonth(1), back(moved.withDayOfMonth(1)), "$date")
            assertEquals(date.with(TemporalAdjusters.firstDayOfYear()), back(moved.with(TemporalAdjusters.firstDayOfYear())), "$date")
            assertEquals(date.with(IsoFields.DAY_OF_QUARTER, 1), back(moved.with(IsoFields.DAY_OF_QUARTER, 1)), "$date")
            fun weekYearStart(d: LocalDate) = d.with(IsoFields.WEEK_OF_WEEK_BASED_YEAR, 1).with(java.time.DayOfWeek.MONDAY)
            assertEquals(weekYearStart(date), back(weekYearStart(moved)), "$date")
            // The day of the week, of the days since 1970 as `dayOfWeek` counts them, past 0 for every day Oracle holds.
            assertTrue(day + 2800003 > 0)
            assertEquals(date.dayOfWeek.value.toLong(), (day + 2800003) % 7 + 1, "$date")
            date = date.plusDays(1)
        }
    }

    /** The days of the month, as `daysIn` writes them, Oracle's `MOD` of the dividend's sign, as Kotlin's `%` is. */
    private fun daysIn(year: Long, month: Long) = when {
        month in listOf(4L, 6L, 9L, 11L) -> 30L
        month == 2L -> if (year % 4 == 0L && (year % 100 != 0L || year % 400 == 0L)) 29L else 28L
        else -> 31L
    }

    /** The date `addMonths` writes of [date] [months] later, of the numbers it works out, and the day `dateOf` reads it at. */
    private fun addMonths(date: LocalDate, months: Long): LocalDate {
        val n = date.year * 12L + date.monthValue - 1 + months
        val year = Math.floorDiv(n, 12L)
        val month = n - 12 * year + 1
        val day = minOf(date.dayOfMonth.toLong(), daysIn(year, month))
        val (stand, cycles) = standIn(year)
        return LocalDate.ofEpochDay(LocalDate.of(stand.toInt(), month.toInt(), day.toInt()).toEpochDay() + CYCLE * cycles)
    }

    @Test
    fun `months added are worked out by the Gregorian calendar's years and month lengths`() {
        val random = Random(779)
        val dates = listOf(LocalDate.of(2000, 2, 29), LocalDate.of(1500, 1, 31), LocalDate.of(1582, 10, 15), LocalDate.of(-4, 2, 29), LocalDate.of(0, 3, 31)) +
            List(20_000) { LocalDate.ofEpochDay(random.nextLong(LocalDate.of(-4700, 1, 1).toEpochDay(), LocalDate.of(9990, 1, 1).toEpochDay())) }
        for (date in dates) for (months in listOf(0L, 1L, -1L, 12L, -6000L, -240L, 13L, -25L) + random.nextLong(-100L, 100L)) {
            val expected = date.plusMonths(months)
            if (expected.isBefore(LocalDate.of(-4711, 1, 1)) || expected.isAfter(last)) continue
            assertEquals(expected, addMonths(date, months), "$date + $months months")
        }
    }

    @Test
    fun `a millennium, a century and a decade start on the first of the year Neo4j counts toward zero`() {
        for (year in -4711L..9999L) for (span in listOf(1000L, 100L, 10L)) {
            val start = year - year % span
            val (stand, cycles) = standIn(start)
            assertEquals(LocalDate.of(start.toInt(), 1, 1).toEpochDay(), LocalDate.of(stand.toInt(), 1, 1).toEpochDay() + CYCLE * cycles, "$year $span")
        }
    }

    /** The Julian calendar's date, its year astronomical, of the epoch day [day]: as Oracle names a day before 15 October 1582. */
    private fun julian(day: Long): Triple<Long, Long, Long> {
        val c = day + 2440588 + 32082
        val d = Math.floorDiv(4 * c + 3, 1461L)
        val e = c - Math.floorDiv(1461 * d, 4L)
        val m = Math.floorDiv(5 * e + 2, 153L)
        return Triple(d - 4800 + Math.floorDiv(m, 10L), m + 3 - 12 * Math.floorDiv(m, 10L), e - Math.floorDiv(153 * m + 2, 5L) + 1)
    }

    /** The epoch day of the Julian date [year]-[month]-[day], its year astronomical; a day past the month's end the next month's. */
    private fun ofJulian(year: Long, month: Long, day: Long): Long {
        val a = Math.floorDiv(14 - month, 12L)
        val y = year + 4800 - a
        val m = month + 12 * a - 3
        return day + Math.floorDiv(153 * m + 2, 5L) + 365 * y + Math.floorDiv(y, 4L) - 32083 - 2440588
    }

    /**
     * The epoch day Oracle's arithmetic counts a timestamp of the epoch day [day] as: of 1 BC, Oracle's year -1, the same month
     * and day of 2 BC, as the store run of #779 measured (`date({year: 0})` written -0001-01-01, `datetime.fromepoch(-62167219201,
     * 0)` -0002-12-31T23:59:59Z, a week date of the year 0 a year and a day early) and Oracle's day of the week of 0001-01-01,
     * 372, before it. Any other day as it is.
     */
    private fun oracleCount(day: Long): Long = julian(day).let { (year, month, dayOf) -> if (year == 0L) ofJulian(-1, month, dayOf) else day }

    /**
     * `earlyIn1Bc`, as the SQL writes it, of the timestamp Oracle names by the epoch day [day]: `WIDTH_BUCKET` of its `SYYYYMM`,
     * Oracle numbering 1 BC -1, read as `DECODE` reads it.
     */
    private fun earlyIn1Bc(day: Long): Long = julian(day).let { (year, month, _) ->
        val oracleYear = if (year <= 0) year - 1 else year
        val v = if (oracleYear < 0) oracleYear * 100 - month else oracleYear * 100 + month
        // WIDTH_BUCKET(v, -112, -100, 12): 0 below, 13 from -100, else 1 + the whole steps of one past -112.
        when (if (v < -112) 0L else if (v >= -100) 13L else v + 112 + 1) { 0L, 13L -> 0L; 11L, 12L -> 365L; else -> 366L }
    }

    /**
     * The date `cycled` reads of the epoch day [day], Oracle counting it as [oracleCount] does, its cycles of that count, and
     * moved by them and put right by [early], or not. Moved so, it is of 2000 to 2400, where Oracle's calendar is Gregorian.
     */
    private fun cycledDate(day: Long, early: Long): Triple<Long, Int, Int> {
        val cycles = Math.floorDiv(oracleCount(day) - y2000, CYCLE)
        val moved = LocalDate.ofEpochDay(oracleCount(day) + early - CYCLE * cycles)
        assertTrue(moved.year in 1999..2400, "$moved")
        return Triple(moved.year + 400 * cycles, moved.monthValue, moved.dayOfMonth)
    }

    @Test
    fun `a timestamp of 1 BC, the year 0, is counted as Oracle counts it and put right, and the years about it`() {
        // As the store run gave them, uncorrected.
        fun uncorrected(date: LocalDate) = cycledDate(date.toEpochDay(), 0)
        assertEquals(Triple(-1L, 1, 1), uncorrected(LocalDate.of(0, 1, 1)))
        assertEquals(Triple(-2L, 12, 31), uncorrected(LocalDate.of(-1, 12, 31)))
        // Oracle's Julian 0001-01-01, a Saturday, less its ISO week's Monday, Julian 1 BC December 27th, as the day of its week.
        val julianFirst = ofJulian(1, 1, 1)
        assertEquals(Triple(0L, 12L, 27L), julian(julianFirst - 5))
        assertEquals(372L, julianFirst - oracleCount(julianFirst - 5) + 1)
        // Every day from 3 BC to AD 2, put right: its date, its day of the week, days added, and the time between two.
        var date = LocalDate.of(-2, 1, 1)
        while (date.isBefore(LocalDate.of(3, 1, 1))) {
            val day = date.toEpochDay()
            val early = earlyIn1Bc(day)
            assertEquals(Triple(date.year.toLong(), date.monthValue, date.dayOfMonth), cycledDate(day, early), "$date")
            assertEquals(date.dayOfWeek.value.toLong(), (oracleCount(day) + early + 2800003) % 7 + 1, "$date")
            for (days in listOf(-800L, -366L, -1L, 1L, 365L, 800L)) assertEquals(day + days, oracleCount(day) + days + early, "$date + $days")
            for (other in listOf(LocalDate.of(1970, 1, 1), LocalDate.of(0, 6, 30), LocalDate.of(-1, 2, 28))) {
                val o = other.toEpochDay()
                assertEquals(day - o, (oracleCount(day) + early) - (oracleCount(o) + earlyIn1Bc(o)), "$date - $other")
            }
            date = date.plusDays(1)
        }
    }

    @Test
    fun `Oracle's arithmetic of a timestamp that may be of 1 BC is put right in one step`() {
        for (cypher in listOf(
            "RETURN toString(date({year: 0}))",
            "RETURN toString(datetime.fromepoch(-62167219201, 0))",
            "UNWIND [[0, 2, 1]] AS p RETURN toString(date({year: p[0], week: p[1], dayOfWeek: p[2]}))",
            "RETURN toString(duration.between(date(\$a), date(\$b)))",
            "RETURN toString(date(\$a) + duration({months: 1, days: 1}))",
        )) for (eraStored in listOf(true, false)) {
            val sql = oracle(cypher, eraStored, mapOf("a" to "-0001-06-15", "b" to "0000-06-15"))
            assertTrue("WIDTH_BUCKET(TO_NUMBER(TO_CHAR(" in sql, "$cypher: $sql")
            // No timestamp has an interval added to it twice over: the second step would be of one that may be of 1 BC.
            assertFalse(Regex("""\+ NUMTODSINTERVAL\([^']*'DAY'\) \+ NUMTODSINTERVAL\(""").containsMatchIn(sql), "$cypher: $sql")
        }
        // A value from 1600 on is no year 1 BC.
        for (cypher in listOf("RETURN date('2024-01-01').dayOfWeek", "RETURN datetime('2024-01-01T10:00Z').epochSeconds", "RETURN date('1600-01-01').week")) {
            val sql = oracle(cypher)
            assertFalse("WIDTH_BUCKET(" in sql || "146097" in sql, "$cypher: $sql")
        }
    }

    private fun oracle(cypher: String, eraStored: Boolean = true, parameters: Map<String, Any?> = emptyMap()) =
        OracleCypherCompiler("g", eraStored = eraStored).compile(cypher, parameters).sql

    /** Each argument of [function] calls in [sql] that its first argument opens with [opening], from there to its comma or its close at the same depth. */
    private fun arguments(sql: String, opening: String): List<String> = Regex(Regex.escape(opening)).findAll(sql).map { match ->
        var depth = 0
        val start = match.range.last + 1
        var end = start
        while (end < sql.length) {
            val c = sql[end]
            if (c == '\'') { end = sql.indexOf('\'', end + 1).let { if (it < 0) sql.length else it } }
            else if (c == '(') depth++
            else if (c == ')') { if (depth == 0) break; depth-- }
            else if (depth == 0 && (c == ',' || sql.startsWith(" FROM ", end) || sql.startsWith(" AS DATE", end))) break
            end++
        }
        sql.substring(start, minOf(end, sql.length))
    }.toList()

    /** The columns of a subquery's select list [list], each split at its comma at depth 0, its ` AS vN` dropped. */
    private fun columns(list: String): List<String> {
        val columns = mutableListOf<String>()
        var depth = 0
        var start = 0
        var i = 0
        while (i < list.length) {
            when (list[i]) {
                '\'' -> i = list.indexOf('\'', i + 1).let { if (it < 0) list.length else it }
                '(' -> depth++
                ')' -> depth--
                ',' -> if (depth == 0) { columns += list.substring(start, i); start = i + 1 }
            }
            i++
        }
        columns += list.substring(start)
        return columns.map { it.trim().substringBeforeLast(" AS v") }
    }

    /** The time between two timestamps bound to names, as `secondsBetween` reads it. */
    private val INTERVAL = Regex("""\([A-Za-z0-9_.]+ - [A-Za-z0-9_.]+\)""")

    /**
     * Whether [timestamp], SQL in [sql], is one [OracleTemporalSql]'s `cycled` moved into 2000 to 2399: written there, or a
     * name `shN.vM` bound to it, the column `vM` of the subquery `shN`.
     */
    private fun moved(timestamp: String, sql: String): Boolean {
        val read = timestamp.trim()
        Regex("""(sh[0-9]+)\.v([0-9]+)""").matchEntire(read)?.let { name ->
            val (alias, column) = name.destructured
            // The subquery that binds it, its select list from its opening to its close, read with its quoted texts skipped.
            val opening = "(SELECT /*+ NO_MERGE */ "
            val (start, end) = Regex(Regex.escape(opening)).findAll(sql).map { it.range.first }.map { at ->
                var depth = 0
                var i = at
                while (i < sql.length) {
                    when (sql[i]) {
                        '\'' -> i = sql.indexOf('\'', i + 1).let { if (it < 0) sql.length else it }
                        '(' -> depth++
                        ')' -> if (--depth == 0) break
                    }
                    i++
                }
                at + 1 to i
            }.firstOrNull { (_, close) -> sql.startsWith(") $alias)", close) } ?: return false
            val columns = columns(sql.substring(start + "SELECT /*+ NO_MERGE */ ".length, end))
            val bound = columns.getOrNull(column.toInt() - 1) ?: return false
            return moved(bound, sql)
        }
        return read.startsWith("(") && "- NUMTODSINTERVAL(146097 * " in read
    }

    /** The statements of the spec's case, and some of their values given or stored. */
    private val statements = listOf(
        "RETURN toString(date('1970-01-01') + duration({days: -171000}))",
        "RETURN toString(datetime('1600-01-01T00:00+05:00') + duration({days: -10000, hours: 3}))",
        "RETURN toString(date('2000-02-29') + duration({years: -500}))",
        "RETURN toString(duration.between(date('1582-09-20'), date('1582-11-10')))",
        "RETURN [date('1500-06-15').week, date('1500-06-15').weekYear, date('1500-06-15').ordinalDay, date('1500-06-15').dayOfQuarter, date('1500-06-15').quarter, date('1500-06-15').dayOfWeek]",
        "RETURN toString(date({year: -4, ordinalDay: 60}))",
        "RETURN toString(date({year: 0, quarter: 1, dayOfQuarter: 60}))",
        "RETURN toString(date({date: date('1500-06-15'), week: 5}))",
        "RETURN [toString(date.truncate('week', date('1582-10-15'))), toString(date.truncate('weekYear', date('1500-06-15'))), toString(date.truncate('millennium', date('1500-06-15')))]",
        "RETURN toString(datetime.truncate('week', datetime('1500-06-15T10:00Z')))",
        "RETURN [datetime('1500-06-15T10:00Z').epochMillis, datetime('0001-01-01T00:00Z').epochSeconds]",
        "CREATE (n:CyTemporal {d: date('1500-06-15')}) RETURN [n.d.dayOfWeek, n.d.week, n.d.ordinalDay, toString(n.d + duration({days: 1})), n.d.year]",
        "MATCH (n:CyTemporal) RETURN [n.d.dayOfWeek, n.d.week, n.d.weekYear, n.d.ordinalDay, n.d.dayOfQuarter, toString(n.d + duration({months: 1})), toString(date.truncate('quarter', n.d))]",
        "RETURN [date(\$d).week, toString(date(\$d) + duration({months: -1})), toString(localdatetime(\$l) - duration({days: 100}))]",
    )

    @Test
    fun `Oracle's calendar is read only of a timestamp moved into 2000 to 2399, or of a value from 1600 on`() {
        for (eraStored in listOf(true, false)) for (cypher in statements) {
            val sql = oracle(cypher, eraStored, mapOf("d" to "1500-06-15", "l" to "1500-06-15T10:00"))
            // Months are added by numbers, not by Oracle's calendar, and no date is written of Oracle's year BC.
            for (julian in listOf("ADD_MONTHS(", "LAST_DAY(", "'IW') + 1)", "_era_date(", "LTRIM(TO_CHAR(")) assertFalse(julian in sql, "$julian in $cypher: $sql")
            // The days of an interval, the time between two timestamps, are no date's: read beside its hours, which no moved date is.
            val days = arguments(sql, "EXTRACT(DAY FROM ").filterNot { INTERVAL.matches(it.trim()) || "EXTRACT(HOUR FROM $it)" in sql }
            val reads = arguments(sql, "EXTRACT(YEAR FROM ") + arguments(sql, "EXTRACT(MONTH FROM ") + days +
                listOf("IW", "IYYY", "DDD", "\"-\"MM-DD").flatMap { format -> arguments(sql, "TO_CHAR(").filter { arguments(sql, "TO_CHAR($it, '$format").isNotEmpty() } } +
                listOf("IW", "IYYY", "YYYY", "Q", "MM").flatMap { format -> arguments(sql, "TRUNC(CAST(").filter { "TRUNC(CAST($it AS DATE), '$format')" in sql } }
            // Epoch seconds are of the time since 1970, as Oracle counts it, and read no date.
            assertTrue(reads.isNotEmpty() || ".epoch" in cypher, cypher)
            // The fast branch of a stored value of a year from 1600 on reads it as it is: a JSON value's read of the stored text.
            for (read in reads) assertTrue(moved(read, sql) || read.startsWith("JSON_VALUE(") || read.startsWith("TO_TIMESTAMP(JSON_VALUE("), "$read in $cypher")
        }
    }

    @Test
    fun `a text written in the statement before 1600 is read in its year of the cycle as it compiles`() {
        // -44: 5156 years lifted, the 356th of a cycle, 12 cycles: 2356, and 6 cycles of 146,097 days before it.
        val sql = oracle("RETURN toString(date('-0044-03-15') + duration('P1D'))")
        assertTrue("TO_TIMESTAMP('2356-03-15', 'SYYYY-MM-DD') + NUMTODSINTERVAL(-876582, 'DAY')" in sql, sql)
        assertFalse("g_era(" in sql, sql)
        // One from 1600 on is read as it is.
        assertTrue("TO_TIMESTAMP('1970-01-01', 'SYYYY-MM-DD')" in oracle("RETURN date('1970-01-01').week"))
        // A text given is read through the era function where the store keeps it, once, its year written over.
        val given = oracle("RETURN toString(date(\$d) + duration('P1D'))", parameters = mapOf("d" to "1500-06-15"))
        assertTrue("REGEXP_REPLACE(g_era(" in given && "'^-?[0-9]+', TO_CHAR(2000 + MOD(" in given, given)
        assertFalse("REGEXP_REPLACE(g_era(" in oracle("RETURN toString(date(\$d) + duration('P1D'))", eraStored = false, parameters = mapOf("d" to "1500-06-15")))
    }
}
