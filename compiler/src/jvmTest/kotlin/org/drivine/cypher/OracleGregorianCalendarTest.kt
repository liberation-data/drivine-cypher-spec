package org.drivine.cypher

import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.OracleTemporalSql
import org.drivine.cypher.sql.OracleTemporalSql.Companion.CYCLE
import org.drivine.cypher.sql.OracleTemporalSql.Companion.CYCLES_BELOW
import org.drivine.cypher.sql.OracleTemporalSql.Companion.YEARS_BELOW
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.TemporalArithmeticFunction
import org.drivine.cypher.sql.Temporals
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Oracle's calendar is the Julian one before 15 October 1582, where Cypher's is the proleptic Gregorian one (#779), and
 * about 1 BC it follows no rule. A value that may be of a year before 1600 is held as a timestamp from 2000 to 2399 and the
 * whole 400-year cycles it is after it: a text before is read in the year of the same place in the cycle, and a
 * timestamp's date, fields, truncations and arithmetic are worked out of it moved so, never of the moment itself
 * (`OracleTemporalSql`). No store runs here, so the arithmetic the SQL writes is worked out in Kotlin, by the same numbers,
 * and checked against java.time for every day Oracle holds; and the SQL is checked to read Oracle's calendar only of a
 * moved timestamp, and to work out no moment of its own. The spec's cases "Dates before 1582 as the proleptic Gregorian
 * calendar has them" and "Years before 1" hold the store to Neo4j's answers.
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
    fun `a year before Oracle's first, read from a text as the statement runs or worked out, is moved by its own place in the cycle`() {
        // A text read from the store or given, `-6001-06-15`, and a year worked out, as `date('-4711-06-15') - duration({years: 1000})`,
        // are moved by the year as Oracle's `MOD` and `FLOOR` take it (`gregorian`, `dateOf`): `MOD` of a number below 0 is below
        // 0, so a year lifted to no number above 0 was moved 400 years off, and its weekYear and the time to it with it, unrefused.
        val random = Random(7791)
        for (year in listOf(-4713L, -5199L, -5200L, -5201L, -6001L, -9999L, -10000L, -999_999L, -999_999_999L) + List(10_000) { random.nextLong(-999_999L, -4712L) }) {
            val lifted = year + YEARS_BELOW
            // Oracle's MOD, of the dividend's sign, as Kotlin's `%` is; and its FLOOR.
            val stand = 2000 + lifted % 400
            val cycles = Math.floorDiv(lifted, 400L) - CYCLES_BELOW
            assertTrue(stand in 2000..2399, "$year: $stand")
            assertEquals(year, stand + 400 * cycles, "$year")
        }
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

    @Test
    fun `Oracle names no day of the year about 1 BC by a rule, as measured, so none is worked out`() {
        // Oracle 23ai, `TO_TIMESTAMP(d, 'SYYYY-MM-DD')`, and its `TO_CHAR(…, 'J')`: each text Oracle reads is the Julian day of
        // the year it writes read as astronomical, so its `-0001`, which it names 1 BC, is counted as 2 BC.
        val read = mapOf(
            "-0003-12-31" to 1720327L, "-0002-01-01" to 1720328L, "-0002-12-31" to 1720692L, "-0001-01-01" to 1720693L, "-0001-02-28" to 1720751L,
            "-0001-03-01" to 1720752L, "-0001-06-15" to 1720858L, "-0001-12-31" to 1721057L, "0001-01-01" to 1721424L, "0001-02-28" to 1721482L,
            "0001-03-01" to 1721483L, "0001-12-31" to 1721788L, "0002-01-01" to 1721789L,
        )
        for ((text, j) in read) {
            val (year, month, day) = Regex("(-?[0-9]{4})-([0-9]{2})-([0-9]{2})").matchEntire(text)!!.destructured
            assertEquals(j, ofJulian(year.toLong(), month.toLong(), day.toLong()) + 2440588, text)
        }
        // So the 366 days between its -0001-12-31 and its 0001-01-01, the Julian year 0, have no text it reads: it refuses `0000`
        // and `-0001-02-29`. A day worked out into them it writes `0001` or `-0001` by the way it came, and counts on as such a
        // day: `-0001-12-31` + 1 day is written 0001-01-01, `-0001-03-01` + 365 days 0001-02-29, and 0001-02-28 - 365 days
        // -0001-02-29, a text it refuses. No correction of its count fits each.
        val unnamed = (read.getValue("-0001-12-31") + 1 until read.getValue("0001-01-01")).map { it - 2440588 }
        assertEquals(366, unnamed.size)
        assertTrue(unnamed.all { julian(it).first == 0L })
        // Cypher's year 0 is a day from them at most: a timestamp of it, or of the days about it, is never worked out (`moved`).
        var date = LocalDate.of(-1, 12, 30)
        while (date.isBefore(LocalDate.of(0, 12, 30))) {
            assertTrue(date.toEpochDay() in unnamed, "$date")
            date = date.plusDays(1)
        }
    }

    /** The date of the timestamp of the epoch day [day] and [seconds] past its midnight. */
    private fun at(day: Long, seconds: Double) = LocalDate.ofEpochDay(day + Math.floorDiv(Math.floor(seconds).toLong(), 86400L))

    @Test
    fun `days and seconds added move a timestamp within 2000 to 2399, or a few years about, and the cycles count the rest`() {
        val random = Random(7790)
        // Each start is moved (2000-01-01 to 2400-01-01, as `decoded` and `dateOf` give it) or one from 1600 on, at 0 cycles.
        val starts = listOf(LocalDate.of(1999, 12, 31), LocalDate.of(2000, 1, 1), LocalDate.of(2399, 12, 31), LocalDate.of(2400, 1, 1), LocalDate.of(1600, 1, 1), last) +
            List(2_000) { LocalDate.ofEpochDay(random.nextLong(LocalDate.of(1600, 1, 1).toEpochDay(), last.toEpochDay())) }
        val span = last.toEpochDay() - first.toEpochDay()
        for (start in starts) for (days in listOf(0L, -1L, 1L, -719528L, CYCLE, -CYCLE, span, -span) + List(20) { random.nextLong(-span, span) }) {
            for (seconds in listOf(0.0, -0.000001, 86399.999999, -999_999_999.0, 999_999_999.0, 62167219201.0, -62167219201.0)) {
                val m = start.toEpochDay()
                // As `split` writes them: seconds past 10^9 are whole days and the seconds left, under a day.
                val (d, s) = if (kotlin.math.abs(seconds) < 1e9) days to seconds
                    else (days + Math.floorDiv(seconds.toLong(), 86400L)) to (seconds - 86400 * Math.floor(seconds / 86400))
                val q = Math.floorDiv(m - y2000 + d, CYCLE)
                val moved = at(m + d - CYCLE * q, s)
                assertTrue(moved.year in 1968..2432, "$start + $days d $seconds s: $moved")
            }
        }
    }

    @Test
    fun `an interval from 2000 read back is a moment of 2000 to 2399, or a day about, and its cycles`() {
        val random = Random(77900)
        val span = (last.toEpochDay() - first.toEpochDay()) * 86400
        for (seconds in listOf(0L, -1L, 1L, -86399L, -86400L, -CYCLE * 86400, -CYCLE * 86400 - 1, CYCLE * 86400 - 1) + List(100_000) { random.nextLong(-span, span) }) {
            // `EXTRACT(DAY …)` of an interval is its whole days toward 0, of its sign.
            val days = seconds / 86400
            val cycles = Math.floorDiv(days, CYCLE)
            val moved = y2000 * 86400 + seconds - CYCLE * 86400 * cycles
            val date = LocalDate.ofEpochDay(Math.floorDiv(moved, 86400L))
            assertTrue(!date.isBefore(LocalDate.of(1999, 12, 31)) && date.isBefore(LocalDate.of(2400, 1, 1)), "$seconds: $date")
            assertEquals(y2000 * 86400 + seconds, moved + CYCLE * 86400 * cycles)
        }
    }

    /** Statements whose answers Oracle gave wrong about 1 BC on #779's store runs. */
    private val aboutYear0 = listOf(
        "RETURN [toString(date({year: 0})), toString(date({year: -1})), toString(date({year: -44, month: 3, day: 15})), toString(localdatetime({year: 0, month: 1, day: 1}))]",
        "WITH null AS n RETURN toString(date({year: n, week: 2}))",
        "UNWIND [[0, 2, 1], [-44, 11, 5]] AS p RETURN toString(date({year: p[0], week: p[1], dayOfWeek: p[2]}))",
        "RETURN toString(datetime.fromepoch(-62167219201, 0))",
        "RETURN toString(datetime('1970-01-01T00:00Z') + duration({days: -719528}))",
        "RETURN [toString(date('0001-01-01') - duration('P1D')), toString(date('-0001-12-31') + duration('P1D')), toString(duration.between(date('0000-01-01'), date('0001-01-01')))]",
        "RETURN [date('0001-01-01').dayOfWeek, date('0001-01-01').week, date('0001-01-01').weekYear, toString(date.truncate('millennium', date('-0001-06-01')))]",
        "UNWIND [0, -1] AS y CREATE (n:CyTemporal {day: date({year: y, month: 3, day: 15}), at: datetime({year: y, month: 3, day: 15, hour: 12, timezone: '+02:00'})})",
        "MATCH (n:CyTemporal) RETURN [n.day.year, n.at.year, toString(n.day + duration('P1D')), n.day < date('0001-01-01'), toString(duration.between(n.day, n.at))]",
        "RETURN toString(duration.between(date(\$a), date(\$b)))",
        // Truncated to a unit of a day or less: the time of day cut off the moved timestamp, its cycles kept.
        "RETURN [toString(datetime.truncate('day', datetime('0000-06-15T10:30:45.123456Z'))), toString(datetime.truncate('hour', datetime('0000-06-15T10:30:45.123456Z'))), " +
            "toString(datetime.truncate('second', datetime('0000-06-15T10:30:45.123456Z'))), toString(datetime.truncate('millisecond', datetime('0000-06-15T10:30:45.123456Z'))), " +
            "toString(localdatetime.truncate('microsecond', localdatetime('0000-06-15T10:30:45.123456')))]",
    )

    @Test
    fun `no timestamp that may be of a year about 1 BC is worked out, nor read unmoved, by any statement of the spec`() {
        val parameters = mapOf("a" to "-0001-06-15", "b" to "0000-06-15")
        val spec = listOf("queries.yaml", "writes.yaml", "temporal.yaml", "refusals.yaml").flatMap { file -> CypherSpec.load(file).cases.flatMap { it.steps } }
            .map { it.cypher to it.parameters }
        var temporal = 0
        for ((cypher, given) in aboutYear0.map { it to parameters } + spec) for (eraStored in listOf(true, false)) {
            val compiler = OracleCypherCompiler("g", eraStored = eraStored)
            val sql = try {
                compiler.compile(cypher, given).sql
            } catch (e: Exception) {
                if (cypher in aboutYear0) throw e
                continue
            }
            if ("146097" in sql) temporal++
            // A value moved back by its cycles, the moment it is, is written nowhere: each function reads it moved.
            assertFalse(MOMENT in sql, "$cypher: $sql")
            assertEquals(0, compiler.unmovedReads, cypher)
            if (cypher in aboutYear0) assertTrue("146097" in sql, cypher)
        }
        assertTrue(temporal > 500, "$temporal")
        // Nor by the store's function of temporal arithmetic.
        assertFalse(MOMENT in TemporalArithmeticFunction.oracle("g"))
    }

    /** A timestamp moved back by its cycles, as `OracleTemporalSql.moved` writes it. */
    private val MOMENT = " + NUMTODSINTERVAL(146097 * "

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
        // A binding in two steps reads its columns of the first's, `FROM (…) shNi`.
        return columns.map { it.trim().substringBefore(" FROM (SELECT /*+ NO_MERGE */ ").substringBeforeLast(" AS v") }
    }

    /** The time between two timestamps bound to names, as `secondsBetween` reads it, or the interval a moved one is bound as. */
    private val INTERVAL = Regex("""\([A-Za-z0-9_.]+ - [A-Za-z0-9_.]+\)|sh[0-9]+i\.v[0-9]+""")

    /**
     * Whether [timestamp], SQL in [sql], is one [OracleTemporalSql] moved into 2000 to 2399: a text read in its year of the
     * cycle, a date of fields made there, the moment of an interval from 2000 read back, days added to one, or one of those
     * truncated; or a name `shN.vM` bound to it, the column `vM` of the subquery `shN`.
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
        TRUNCATED.matchEntire(read)?.let { return moved(it.groupValues[1], sql) }
        return MOVED.any { it.containsMatchIn(read) }
    }

    /** A timestamp truncated, as `OracleTemporalSql.truncate` writes it. */
    private val TRUNCATED = Regex("""CAST\(TRUNC\(CAST\((.*) AS DATE\), '[A-Z0-9]+'\) AS TIMESTAMP\)""")

    /** The ways [moved] reads a timestamp of 2000 to 2399 written there. */
    private val MOVED = listOf(
        // A text read in its year of the cycle: written in the statement, or worked out as it runs.
        Regex("""^TO_TIMESTAMP\('2[0-3][0-9]{2}-"""), Regex("""^(TO_TIMESTAMP|JSON_VALUE|CAST\(SYS_EXTRACT_UTC)\(.*'\^-\?\[0-9\]\+', TO_CHAR\(2000 \+ MOD\("""),
        // A date of fields, the interval from 2000 read back, and days added to one moved back into the cycle.
        Regex("""^\(?TO_TIMESTAMP\(TO_CHAR\(\(2000 \+ MOD\("""), Regex("""^\(TIMESTAMP '2000-01-01 00:00:00' \+ \("""),
        Regex("""^\(.* \+ \(NUMTODSINTERVAL\(.* - 146097 \* """),
        // A time of day, read on 1970-01-01.
        Regex("""^JSON_VALUE\(JSON_SCALAR\('1970-01-01T' \|\| """),
    )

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
        "RETURN [toString(datetime.truncate('day', datetime('1500-06-15T10:30:45.123456Z'))), toString(datetime.truncate('minute', datetime('1500-06-15T10:30:45.123456Z'))), " +
            "toString(datetime.truncate('second', datetime('1500-06-15T10:30:45.123456Z'))), toString(datetime.truncate('millisecond', datetime('1500-06-15T10:30:45.123456Z')))]",
        "RETURN [datetime('1500-06-15T10:00Z').epochMillis, datetime('0001-01-01T00:00Z').epochSeconds]",
        // Days a parameter gives, worked out as the statement runs: a map of whole numbers it writes is a duration it writes (#870).
        "CREATE (n:CyTemporal {d: date('1500-06-15')}) RETURN [n.d.dayOfWeek, n.d.week, n.d.ordinalDay, toString(n.d + duration({days: \$n})), n.d.year]",
        "MATCH (n:CyTemporal) RETURN [n.d.dayOfWeek, n.d.week, n.d.weekYear, n.d.ordinalDay, n.d.dayOfQuarter, toString(n.d + duration({months: 1})), toString(date.truncate('quarter', n.d))]",
        "RETURN [date(\$d).week, toString(date(\$d) + duration({months: -1})), toString(localdatetime(\$l) - duration({days: 100}))]",
    )

    @Test
    fun `Oracle's calendar is read only of a timestamp moved into 2000 to 2399, or of a value from 1600 on`() {
        for (eraStored in listOf(true, false)) for (cypher in statements) {
            val sql = oracle(cypher, eraStored, mapOf("d" to "1500-06-15", "l" to "1500-06-15T10:00", "n" to 1))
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

    /** Whether [sql] works out no timestamp moved into the cycle, nor a year's place in it. */
    private fun native(sql: String) = "146097" !in sql && "2000 + MOD(" !in sql

    @Test
    fun `a duration map of whole numbers the statement writes is the duration it writes, beside a stored value or a written one`() {
        // Worked out as it compiles (#870): a stored value takes the branch of one from 1600 on, read as it is, and a text from
        // 1600 on is read and added to as it is, as `duration('P1D')` is, where the map's was moved by the 400-year cycles.
        for (eraStored in listOf(true, false)) for ((map, text) in listOf(
            "MATCH (n:CyTemporal) RETURN toString(n.d + duration({days: 1}))" to "MATCH (n:CyTemporal) RETURN toString(n.d + duration('P1D'))",
            "MATCH (n:CyTemporal) RETURN toString(n.at - duration({hours: -2, minutes: 30}))" to "MATCH (n:CyTemporal) RETURN toString(n.at - duration('PT-1H-30M'))",
            "RETURN toString(localdatetime('2024-03-15T10:00:00') + duration({months: 1, days: 2}))" to "RETURN toString(localdatetime('2024-03-15T10:00:00') + duration('P1M2D'))",
            // Fields of either sign, none, weeks, a field written null beside one that isn't, and a length near a Long's.
            "RETURN toString(duration({weeks: 1, days: -1}))" to "RETURN toString(duration('P6D'))",
            "RETURN toString(duration({months: -14}))" to "RETURN toString(duration('P-1Y-2M'))",
            "RETURN toString(duration({days: 0}))" to "RETURN toString(duration('PT0S'))",
            "RETURN toString(duration({years: null, hours: 1}))" to "RETURN toString(duration('PT1H'))",
            "RETURN toString(duration({seconds: 9223372036854775807}))" to "RETURN toString(duration('PT9223372036854775807S'))",
        )) assertEquals(oracle(text, eraStored), oracle(map, eraStored), map)
        assertTrue(native(oracle("RETURN toString(localdatetime('2024-03-15T10:00:00') + duration({minutes: 5}))")))
        // A map with a float, or a field worked out, is worked out as the statement runs.
        assertFalse(native(oracle("UNWIND [5] AS m RETURN toString(localdatetime('2024-03-15T10:00:00') + duration({minutes: m}))")))
    }

    @Test
    fun `a duration map of no years nor months adds no months, where its fields are worked out`() {
        // Its months are none whatever the fields are (#870); a map that names years or months, null or not, adds them.
        val addsMonths = "* 12 + EXTRACT(MONTH FROM"
        fun added(map: String) = oracle("UNWIND [5] AS m RETURN toString(localdatetime('2024-03-15T10:00:00') + duration($map))")
        for (map in listOf("{minutes: m}", "{weeks: m, days: m, seconds: m}")) assertFalse(addsMonths in added(map), map)
        for (map in listOf("{months: m}", "{years: m, minutes: m}", "{months: null, minutes: m}")) assertTrue(addsMonths in added(map), map)
    }

    @Test
    fun `a truncation that lays fields other than the year over a value from 1600 on is read as it is, four deep`() {
        val four = "RETURN " + "datetime.truncate('second', ".repeat(4) + "datetime('2017-10-11T12:31:14+01:00')" + ", {hour: 3})".repeat(4) + ".hour"
        for (eraStored in listOf(true, false)) assertTrue(native(oracle(four, eraStored)), "$eraStored")
        // A year laid over it, or a day of the week that may move it before 1600, is moved by its cycles.
        assertFalse(native(oracle("RETURN datetime.truncate('second', datetime('2017-10-11T12:31:14+01:00'), {year: 1500}).hour")))
        assertFalse(native(oracle("RETURN toString(date.truncate('week', date('1600-01-01'), {dayOfWeek: 1}))")))
        // So is the text laid over a value before 1600, cut by a unit that keeps its year: read in its year of the cycle.
        for (unit in listOf("year", "day", "second")) {
            assertTrue("TO_CHAR(2000 + MOD(" in oracle("RETURN datetime.truncate('$unit', datetime('1500-10-11T12:31:14Z'), {hour: 3}).hour"), unit)
            assertFalse("TO_CHAR(2000 + MOD(" in oracle("RETURN datetime.truncate('$unit', datetime('2017-10-11T12:31:14Z'), {hour: 3}).hour"), unit)
        }
        // So is one laid over a week's or a week-based year's cut, which may be of the year before: nested, each would be a year
        // earlier, and read as it is, one before 1582 would be read in Oracle's Julian calendar. A day's is of the value's year.
        fun twice(unit: String) = "RETURN toString(datetime.truncate('second', datetime.truncate('$unit', datetime('1600-01-01T00:00Z'), {month: 1, day: 1}), {hour: 2}))"
        for (unit in listOf("week", "weekYear")) assertFalse(native(oracle(twice(unit))), unit)
        assertTrue(native(oracle(twice("day"))))
        // A millisecond or a microsecond the store gives may run past six digits: the text is read through the era function,
        // which refuses it, where read as it is the digits past the microsecond were dropped. One the statement writes is tested.
        for (field in listOf("millisecond", "microsecond", "nanosecond")) {
            val stored = oracle("MATCH (n:CyTemporal) RETURN toString(datetime.truncate('day', datetime('2020-05-05T10:00Z'), {$field: n.f}))")
            assertTrue("g_era(" in stored, field)
            assertTrue(native(oracle("RETURN toString(datetime.truncate('day', datetime('2020-05-05T10:00Z'), {$field: 5}))")), field)
        }
        // A microsecond or a nanosecond the statement writes added to the fraction a cut to the millisecond or the microsecond
        // keeps is tested against what it is added to, so is of six digits too.
        for ((unit, field) in listOf("millisecond" to "microsecond", "millisecond" to "nanosecond", "microsecond" to "nanosecond")) {
            assertTrue(native(oracle("RETURN toString(datetime.truncate('$unit', datetime('2020-05-05T10:00:00.123456Z'), {$field: 999}))")), "$unit $field")
        }
        // Any other field the store gives is read alike either way, as the era function tests it for nothing, and so as it is.
        for (field in listOf("month", "day", "hour", "minute", "second")) {
            assertTrue(native(oracle("MATCH (n:CyTemporal) RETURN toString(datetime.truncate('day', datetime('2020-05-05T10:00Z'), {$field: n.f}))")), field)
        }
        // Each unit that cuts a value to a moment of its own year is read as it is, a week's or a decade's or longer one's not.
        for (unit in listOf("year", "quarter", "month", "day", "hour", "minute", "second", "millisecond", "microsecond")) {
            assertTrue(native(oracle("RETURN toString(datetime.truncate('$unit', datetime('2020-05-05T10:00:00.123456Z'), {hour: 3}))")), unit)
        }
        // A millennium, a century or a decade of a value from 1600 on may be before it: its fields are laid over a moved value.
        for (unit in listOf("millennium", "century", "decade")) assertFalse(native(oracle("RETURN datetime.truncate('$unit', datetime('1650-10-11T12:31:14Z'), {hour: 3}).hour")), unit)
    }

    @Test
    fun `duration between a value whose kind only the store knows and another reads each side through the era function once`() {
        // Read as one text a side, of its kind and the other's (#870): read for each pair of kinds, a stored side was read
        // through the era function 15 times, and Oracle took minutes to plan it. A side whose kind the statement knows is
        // read so too, beside a stored one.
        for (function in listOf("between", "inMonths", "inDays", "inSeconds")) for ((from, to) in listOf(
            "n.from" to "n.to", "date('2024-01-01')" to "n.to", "n.from" to "localtime('10:00')", "datetime('1500-01-01T00:00Z')" to "n.to",
        )) {
            val cypher = "MATCH (n:CyTemporal) RETURN duration.$function($from, $to)"
            val sql = oracle(cypher)
            assertTrue(Regex("g_era\\(").findAll(sql).count() <= 2, "$cypher: $sql")
            assertTrue(dateAsMoment in sql, "$cypher: $sql")
            // Postgres and SQLite read each pair's side as a timestamp of its own, as before.
            for (store in listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g"))) assertFalse(dateAsMoment in store.compile(cypher, emptyMap()).sql, "$cypher on $store")
        }
    }

    @Test
    fun `a side of duration between is read once only where the compiler binds it`() {
        // Written out at each read, a side read once would be written again wherever the duration reads it: so each pair's
        // side is read as a timestamp of its own there.
        // Each value shared is bound to a name of its own, and kept, so the SQL stays short (written out, it ran the JVM out of
        // memory): whether a side is read once is the flag's alone.
        fun between(binding: Boolean): String {
            val values = mutableListOf<String>()
            val bound: (List<String>, (List<String>) -> String) -> String = { texts, body -> values += texts; body(texts.indices.map { "b${values.size}_$it" }) }
            return Temporals(OracleTemporalSql(bound, { false }, "g"), bound) { binding }.betweenTags("k1", "t1", "k2", "t2") + values.joinToString(" ")
        }
        assertTrue(dateAsMoment in between(binding = true))
        assertFalse(dateAsMoment in between(binding = false))
    }

    /** How a date's text is read as a moment where a side of `duration.between` is read as one text (`Temporals.sideText`). */
    private val dateAsMoment = " || 'T00:00:00'"

    @Test
    fun `the clock, and a duration the statement writes taken off it within 400 years, are read and moved as they are`() {
        // The clock is of a year from 2000 on: so its text is read back as it is, and a duration the statement writes added to it
        // or taken off it, the commonest "the last 7 days", leaves it from 1600 on. A duration bound beside its long text is read
        // as it compiles all the same.
        for (cypher in listOf(
            "RETURN toString(datetime() + duration('P7D'))", "RETURN toString(datetime() - duration('P7D'))",
            "MATCH (n:CyTemporal) WHERE n.at > datetime() - duration('P7D') RETURN n.at", "RETURN toString(date() - duration('P30D'))",
            "RETURN toString(localdatetime() + duration('PT1H'))", "RETURN toString(datetime() - duration('P146096D'))",
            "RETURN toString(datetime() - duration('P7DT36H'))", "RETURN toString(datetime() - duration('P7D') - duration('PT36H'))", "RETURN (datetime() - duration('P7D')).week",
            // A time below 0 taken off, of a duration whose days are above it, takes the clock later.
            "RETURN toString(datetime() - duration('P146096DT-48H'))",
        )) for (eraStored in listOf(true, false)) assertTrue(native(oracle(cypher, eraStored)), cypher)
        // One that may take it before 1600 is moved: 400 years of days or of months, or a duration not written.
        for (cypher in listOf(
            "RETURN toString(datetime() - duration('P146097D'))", "RETURN toString(datetime() - duration('P146096D') - duration('P1D'))",
            "RETURN toString(datetime() - duration('P400Y'))", "RETURN toString(datetime() - duration({days: \$n}))",
            // A second or a nanosecond past those days, the nanosecond carried beside the timestamp, or months of either sign.
            "RETURN toString(datetime() - duration('P146096DT1S'))", "RETURN toString(datetime() - duration('P146096DT0.000000001S'))",
            "RETURN toString(datetime() - duration('P-1M1D'))",
        )) assertFalse(native(oracle(cypher, parameters = mapOf("n" to 7))), cypher)
    }

    @Test
    fun `a moment from 1600 on and a duration the statement writes that leaves it so are moved as it is`() {
        // `TO_NUMBER('1')`, as a duration's days are written, and a date's seconds, its whole days toward 0, are read as they
        // compile: none below 0 leaves a moment from 1600 on so.
        for (cypher in listOf(
            "RETURN toString(date('2020-01-31') + duration('P1D'))", "RETURN toString(localdatetime('1600-01-01T00:00') + duration('PT1S'))",
            "RETURN toString(datetime('2020-01-01T00:00Z') + duration('P1DT-1H'))", "RETURN toString(date('2020-01-31') - duration('-P1D'))",
        )) assertTrue(native(oracle(cypher)), cypher)
        // Taken back, or a moment that may be before 1600, it is moved.
        for (cypher in listOf(
            "RETURN toString(date('1600-01-01') - duration('P1D'))", "RETURN toString(date('1500-01-01') + duration('P1D'))", "RETURN toString(datetime('1599-12-31T23:59Z') + duration('PT1M'))",
            "RETURN toString(date('2020-01-31') + duration('P1M'))",
        )) assertFalse(native(oracle(cypher)), cypher)
    }

    @Test
    fun `a stored moment from 1600 on moved later takes a branch that reads it as it is`() {
        // The branch of a text of a year from 1600 on ([adPattern]) reads it as it is, and adds the duration as it is; any other
        // text takes the moved one, which is written still.
        val stored = "JSON_VALUE(n1.props, '\$.t.v')"
        val later = oracle("MATCH (n:E) RETURN toString(n.t + duration('P1D'))")
        assertTrue("(JSON_VALUE(JSON_SCALAR(REGEXP_REPLACE($stored, '(Z|[+-][0-9]{2}:?[0-9]{2})\$', '')), '\$' RETURNING TIMESTAMP) + (NUMTODSINTERVAL(" in later, later)
        assertTrue("146097" in later, later)
        // Taken earlier, it may be before 1600: no branch of its own, which would be the moved SQL again.
        assertFalse("(JSON_VALUE(JSON_SCALAR(REGEXP_REPLACE($stored, " in oracle("MATCH (n:E) RETURN toString(n.t - duration('P1D'))"))
    }

    @Test
    fun `a text written in the statement before 1600 is read in its year of the cycle as it compiles`() {
        // -44: lifted by YEARS_BELOW, the 356th year of a cycle: 2356, and 6 cycles of 146,097 days before it.
        val sql = oracle("RETURN toString(date('-0044-03-15') + duration('P1D'))")
        assertTrue("TO_TIMESTAMP('2356-03-15', 'SYYYY-MM-DD')" in sql && "(-6 + " in sql, sql)
        assertFalse("g_era(" in sql, sql)
        // One from 1600 on is read as it is.
        assertTrue("TO_TIMESTAMP('1970-01-01', 'SYYYY-MM-DD')" in oracle("RETURN date('1970-01-01').week"))
        // A text given is read through the era function where the store keeps it, once, its year written over.
        val given = oracle("RETURN toString(date(\$d) + duration('P1D'))", parameters = mapOf("d" to "1500-06-15"))
        assertTrue("REGEXP_REPLACE(g_era(" in given && "'^-?[0-9]+', TO_CHAR(2000 + MOD(" in given, given)
        assertFalse("REGEXP_REPLACE(g_era(" in oracle("RETURN toString(date(\$d) + duration('P1D'))", eraStored = false, parameters = mapOf("d" to "1500-06-15")))
    }
}
