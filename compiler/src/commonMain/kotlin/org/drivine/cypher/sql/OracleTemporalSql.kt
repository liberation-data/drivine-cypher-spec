package org.drivine.cypher.sql

import org.drivine.cypher.store.OracleSql
import kotlin.math.abs

/**
 * Oracle's SQL for temporal values: see [TemporalSql]. Oracle reads ISO 8601 text as a JSON value's moment,
 * and has no time of day apart from a day, so a time of day is read on 1970-01-01. Its intervals keep months
 * apart from days.
 *
 * Oracle's calendar is the Julian one before 15 October 1582, where Cypher's is the proleptic Gregorian one, so its
 * answers there were days off Neo4j's (#779). Its timestamps and intervals count days alike either side, so its
 * timestamp here is the moment a value is, and the date Oracle names it by is not read before 1600: a text is read in
 * the year of the same place in the Gregorian calendar's 400-year cycle, 2000 to 2399, where Oracle's calendar is
 * Gregorian, and moved back by as many cycles of 146,097 days, a whole number of weeks; and a timestamp's date, its
 * fields and its truncations are read of it moved so into 2000 to 2399, its year moved back by 400 years a cycle
 * ([cycled]). Days and seconds are added to a timestamp, and taken between two, as Oracle counts them. A value known to
 * be of a year from 1600 on ([adPattern]) is read as it is.
 *
 * @param procedural whether the statement is a block, which reads its own clock
 * @param storedEra the graph whose store keeps the era function a text before 1600 is read through ([gregorian], see
 * `OracleCypherCompiler.eraFunction`) and the function [storedKey] calls, or null where it may keep none: then [Temporals]
 * tests a text's fraction itself
 * @param callsStored called where a statement calls one of the store's era functions
 * @param declaredKey where the store keeps no [storedKey] function, the name of one the query declares for itself, declared
 * by the call; null where it may declare none, in a block or a reduce()'s step, and the key is written inline
 * @param bound as [shared], but binding the values however short they are, where values are bound at all: the year a text
 * is moved by and a timestamp's cycles are short, and read several times each
 */
class OracleTemporalSql(
    shared: (List<String>, (List<String>) -> String) -> String,
    private val procedural: () -> Boolean,
    storedEra: String? = null,
    private val callsStored: () -> Unit = {},
    private val bound: (List<String>, (List<String>) -> String) -> String = shared,
    private val declaredKey: () -> String? = { null },
) : TemporalSql(shared) {

    /** The store's era function, which [gregorian] reads a text through, where it keeps one. */
    private val storedEraText = storedEra?.let(OracleCypherCompiler::eraName)

    /** The store's function [storedKey] calls, where it keeps one. */
    private val storedTemporalKey = storedEra?.let(OracleCypherCompiler::temporalKeyName)


    /** Oracle holds no date before 4712 BC, as its timestamp is read. */
    override val firstYear = -4711

    override fun local(text: String, kind: Temporal) = when (kind) {
        Temporal.DATE -> gregorian(text) { t -> "TO_TIMESTAMP($t, 'SYYYY-MM-DD')" }
        Temporal.LOCAL_DATE_TIME -> gregorian(text) { t -> iso(t, "TIMESTAMP") }
        Temporal.DATE_TIME -> gregorian(text) { t -> iso(unzoned(t), "TIMESTAMP") }
        Temporal.LOCAL_TIME -> iso("'1970-01-01T' || $text", "TIMESTAMP")
        Temporal.TIME -> iso("'1970-01-01T' || ${unzoned(text)}", "TIMESTAMP")
        Temporal.DURATION -> error("a duration is no moment")
    }

    /**
     * The timestamp [read] gives of the ISO 8601 text [text] of a date or a moment, as the proleptic Gregorian calendar names
     * its date: [read] of the text in the year of the same place in the calendar's 400-year cycle from 2000 to 2399, where
     * Oracle's calendar is Gregorian too, so a date it has none of (`1500-02-29`) fails as it does, and that many cycles of
     * 146,097 days earlier or later, as Oracle counts days alike either side of 1582. A text [knownAd] is of a year from 1600
     * on, and [read] as it is. Where the store keeps the era function, the text is read through it first, which refuses a
     * nanosecond past the microsecond (drivine4j#421) and numbers a year BC as Oracle does, with no year 0.
     */
    private fun gregorian(text: String, read: (String) -> String): String {
        if (readsAd(text)) return read(text).also { readFrom1600 += it }
        // A text the statement writes is moved as it compiles. Its fraction was tested then too (`Temporals.held`).
        LITERAL_YEAR.matchEntire(text)?.let { literal ->
            val year = literal.groupValues[1].toLong()
            if (year in 1600..9999) return read(text).also { readFrom1600 += it }
            val cycles = (year + YEARS_BELOW).floorDiv(400) - CYCLES_BELOW
            return "(${read("'${year - 400 * cycles}${literal.groupValues[2]}'")} + NUMTODSINTERVAL(${CYCLE * cycles}, 'DAY'))"
        }
        // The text is read through the era function once, for its test: its year, renumbered there, is written over.
        return shared(listOf(text)) { (t) ->
            val era = storedEraText?.let { callsStored(); "$it($t)" } ?: t
            bound(listOf("(TO_NUMBER(REGEXP_SUBSTR($t, '^-?[0-9]+')) + $YEARS_BELOW)")) { (y) ->
                val moved = "REGEXP_REPLACE($era, '^-?[0-9]+', TO_CHAR(2000 + MOD($y, 400)))"
                "(${read(moved)} + NUMTODSINTERVAL($CYCLE * (FLOOR($y / 400) - $CYCLES_BELOW), 'DAY'))"
            }
        }
    }

    /**
     * [body] of the timestamp [timestamp] moved by whole 400-year cycles of the Gregorian calendar to a moment from 2000 to
     * 2399, where Oracle's calendar is Gregorian, and the cycles it was moved back by, a SQL number (the year it names is
     * 400 years later a cycle): or of [timestamp] itself, and null, where it is [knownAd], from 1600 on. A cycle is 146,097
     * days, a whole number of weeks, so the date moved has the same month, day, weekday, week and day of the year. Oracle's
     * count of a timestamp of 1 BC is put right as it is moved ([earlyIn1Bc]), which takes it into 2400.
     */
    private fun cycled(timestamp: String, body: (moved: String, cycles: String?) -> String): String {
        if (from1600(timestamp)) return body(timestamp, null)
        return shared(listOf(timestamp)) { (t) ->
            // Counted a year early, a timestamp of 1 BC is moved a cycle more, into 2400, and its year is that many cycles less.
            shared(listOf("FLOOR((CAST($t AS DATE) - DATE '2000-01-01') / $CYCLE)")) { (k) -> body("($t - NUMTODSINTERVAL($CYCLE * $k - ${earlyIn1Bc(t)}, 'DAY'))", k) }
        }
    }

    /**
     * The days Oracle's arithmetic counts the timestamp [timestamp] early by, a SQL number: where it is of 1 BC, Oracle's year
     * -1, Oracle counts it as the same day of 2 BC, as though it numbered 1 BC the year 0, so 365 days early in January and
     * February and 366 from March, past 1 BC's leap day; 0 of any other year. A timestamp Oracle works out into 1 BC it names
     * rightly. So a timestamp `+` or `-` an interval, or a date less another, is put right by these days: else `date({year:
     * 0})`, moved into 2000 to 2399 and back, was written `-0001-01-01`, and the day of the week of 0001-01-01, of the Monday
     * before it in 1 BC, 372 (#779). [timestamp] is read once: its year and month, `SYYYYMM`, is -112 in December of 1 BC and
     * -101 in its January, the 1st and the 12th of `WIDTH_BUCKET`'s buckets of one from -112, and any other year's in neither.
     */
    private fun earlyIn1Bc(timestamp: String) =
        "DECODE(WIDTH_BUCKET(TO_NUMBER(TO_CHAR($timestamp, 'SYYYYMM')), -112, -100, 12), 0, 0, 13, 0, 11, 365, 12, 365, 366)"

    /**
     * The timestamps [gregorian] reads of a text of a year from 1600 on as it is, and [truncate]'s of those to a year or less,
     * of none before 1599: Oracle names each by the Gregorian calendar, and none is of 1 BC.
     */
    private val readFrom1600 = HashSet<String>()

    /** Whether [timestamp] is of a year from 1600 on: [knownAd], or one of [readFrom1600]. */
    private fun from1600(timestamp: String) = readsAd(timestamp) || timestamp in readFrom1600

    /** The year Cypher numbers of [moved]'s, where [cycled] moved it back by [cycles]. */
    private fun movedYear(moved: String, cycles: String?) = cycles?.let { "(EXTRACT(YEAR FROM $moved) + 400 * $it)" } ?: "EXTRACT(YEAR FROM $moved)"

    /**
     * The timestamp of the date [year]-[month]-[day] at midnight, SQL numbers each, as the proleptic Gregorian calendar names it:
     * see [gregorian]. Its digits are written as one number, so the date is null where a number is, where Oracle's `||` would
     * have joined the rest. [plus], an interval, is added with the cycles, in one step from a timestamp of 2000 to 2399: added
     * to the date moved back, which may be of 1 BC, Oracle would count from a year early ([earlyIn1Bc]).
     */
    private fun dateOf(year: String, month: String, day: String, plus: String? = null): String = shared(listOf("($year + $YEARS_BELOW)")) { (y) ->
        val cycles = "NUMTODSINTERVAL($CYCLE * (FLOOR($y / 400) - $CYCLES_BELOW), 'DAY')"
        "(TO_TIMESTAMP(TO_CHAR((2000 + MOD($y, 400)) * 10000 + $month * 100 + $day), 'YYYYMMDD') + ${plus?.let { "($cycles + $it)" } ?: cycles})"
    }

    /** The days of the month [month] of the year [year], SQL numbers each, by the proleptic Gregorian calendar. */
    private fun daysIn(year: String, month: String) = "CASE WHEN $month IN (4, 6, 9, 11) THEN 30 WHEN $month = 2 THEN CASE WHEN MOD($year, 4) = 0 AND " +
        "(MOD($year, 100) <> 0 OR MOD($year, 400) = 0) THEN 29 ELSE 28 END ELSE 31 END"

    /** A text of a year from 1600 on, where Oracle's calendar is Gregorian from the year before on, so its ISO weeks are too. */
    override fun adPattern(kind: Temporal): String? = kind.adPattern?.let { "^(1[6-9]|[2-9][0-9])[0-9]{2}" + it.removePrefix("^[1-9][0-9]{3}") }

    override fun adYear(text: String) = "(SUBSTR($text, 1, 1) IN ('2', '3', '4', '5', '6', '7', '8', '9') OR SUBSTR($text, 1, 2) IN ('16', '17', '18', '19'))"

    /** A millennium, a century or a decade of a year from 1600 on may be before 1582. */
    override fun truncatesAd(unit: String) = unit !in YEARS_OF

    /**
     * Where the store keeps the era functions, its era function refuses a nanosecond past the microsecond as it reads the
     * text, once (drivine4j#421): a moment's text is read through it where the test of a year from 1600 on leaves it, which
     * a text past the microsecond is ([adPattern]), and a time of day's, which has no such test, is given through it.
     * A text that may be either is tested by [Temporals] instead: the function renumbers a moment's year BC, so `-0044-02-29`
     * read as a time of day's base was `-0046-02-29`, no date.
     */
    override fun heldMicros(text: String, kinds: List<Temporal>): String? {
        val era = storedEraText ?: return null
        val times = kinds.filter { it == Temporal.LOCAL_TIME || it == Temporal.TIME }
        if (times.isEmpty()) return text
        if (times.size < kinds.size) return null
        callsStored()
        return "$era($text)"
    }

    override fun utc(text: String, kind: Temporal) = when (kind) {
        Temporal.DATE_TIME -> gregorian(text) { t -> "CAST(SYS_EXTRACT_UTC(${iso(t, "TIMESTAMP WITH TIME ZONE")}) AS TIMESTAMP)" }
        Temporal.TIME -> "CAST(SYS_EXTRACT_UTC(${iso("'1970-01-01T' || $text", "TIMESTAMP WITH TIME ZONE")}) AS TIMESTAMP)"
        else -> local(text, kind)
    }

    /**
     * The digits the text opens with, and their sign; but the year of the timestamp where the text is [knownAd], of a year
     * from 1600 on, as reading the timestamp's is quicker on Oracle than a regular expression.
     */
    override fun textYear(text: String, kind: Temporal) = when {
        kind != Temporal.DATE && kind != Temporal.LOCAL_DATE_TIME && kind != Temporal.DATE_TIME -> null
        readsAd(text) -> "EXTRACT(YEAR FROM ${local(text, kind)})"
        else -> "TO_NUMBER(REGEXP_SUBSTR($text, '^-?[0-9]+'))"
    }

    /**
     * The date [cycled] reads, its year as Cypher numbers it, `0000` for 1 BC and `-0044` for 45 BC: `FM0000` writes one below 0
     * signed. Null where [timestamp] is: no part is a literal, which Oracle's `||` would keep.
     */
    override fun date(timestamp: String, then: String): String =
        if (readsAd(timestamp)) super.date(timestamp, then)
        else cycled(timestamp) { moved, cycles -> "TO_CHAR(${movedYear(moved, cycles)}, 'FM0000') || TO_CHAR($moved, '\"-\"MM-DD$then')" }

    override fun year(timestamp: String) = cycled(timestamp, ::movedYear)

    /** A date's year, month and day are [cycled]'s; a time's fields are Oracle's, as a day's hours are alike in either calendar. */
    override fun extract(field: String, timestamp: String) = when (field) {
        "YEAR" -> year(timestamp)
        "MONTH", "DAY" -> cycled(timestamp) { moved, _ -> "EXTRACT($field FROM $moved)" }
        else -> super.extract(field, timestamp)
    }

    override fun weekYear(timestamp: String) = cycled(timestamp) { moved, cycles ->
        cycles?.let { "(TO_NUMBER(TO_CHAR($moved, 'IYYY')) + 400 * $it)" } ?: "TO_NUMBER(TO_CHAR($moved, 'IYYY'))"
    }

    override fun week(timestamp: String) = cycled(timestamp) { moved, _ -> "TO_NUMBER(TO_CHAR($moved, 'IW'))" }

    override fun ordinalDay(timestamp: String) = cycled(timestamp) { moved, _ -> "TO_NUMBER(TO_CHAR($moved, 'DDD'))" }

    override fun dayOfQuarter(timestamp: String) = cycled(timestamp) { moved, _ -> "(TRUNC(CAST($moved AS DATE)) - TRUNC(CAST($moved AS DATE), 'Q') + 1)" }

    /**
     * The clock as a query starts. A block reads it once, into its variable [NOW], where each statement of the block
     * would read it as that statement starts, and a statement's clock is one in Cypher.
     */
    override val now get() = if (procedural()) NOW else CLOCK

    /** The store's [OracleCypherCompiler.temporalKeyFunction], where it keeps the era's functions: the inline SQL is long. */
    override fun storedKey(text: String, kind: Temporal): String? = storedKeyOf(text, "'${kind.function}'")

    /**
     * Where the store keeps none, the query's own copy of it, declared before the query as `WITH FUNCTION`, which takes no
     * privilege to make: written inline, Oracle took minutes to plan a statement that worked out a key of a sum of a kind it
     * reads from the store (#161).
     */
    override fun storedKeyOf(text: String, kind: String): String? =
        storedTemporalKey?.let { callsStored(); "$it($kind, $text)" } ?: declaredKey()?.let { "$it($kind, $text)" }

    override fun integer(text: String) = "TO_NUMBER($text)"

    override fun digits(n: String, width: Int) = "LPAD(TO_CHAR($n), $width, '0')"

    override fun div(a: String, b: String) = "TRUNC($a / $b)"

    override fun matches(text: String, pattern: String) = "REGEXP_LIKE($text, $pattern)"

    override fun group(text: String, pattern: String, group: Int) = "REGEXP_SUBSTR($text, $pattern, 1, 1, NULL, $group)"

    override fun number(text: String) = "TO_NUMBER($text)"

    override fun double(number: String) = "TO_BINARY_DOUBLE($number)"

    override fun doubleOf(n: Long) = "${n}d"

    override fun truncDouble(double: String) = "TRUNC($double)"

    /**
     * One past a Long is the Long nearest it, where the cast of an infinity, or one past `NUMBER`'s range, fails; NaN, which the
     * cast fails too, and which Oracle orders past every number, is 0, as Java's `(long)` makes it. Any other by halves at 2^32
     * ([OracleSql.wholeNumber]): `CAST` of a `BINARY_DOUBLE` keeps 17 digits, so `duration({seconds: 1152921504606846977}) * 1.0`
     * was 24 seconds over (#254).
     */
    override fun wholeOfDouble(double: String) = shared(listOf(double)) { (d) ->
        "CASE WHEN $d IS NAN THEN 0 WHEN $d >= 9223372036854775807d THEN 9223372036854775807 WHEN $d <= -9223372036854775808d THEN -9223372036854775808 ELSE ${OracleSql.wholeNumber(d)} END"
    }

    /** NaN, which Oracle orders past every number, passes none, as Java compares it. */
    override fun pastLong(double: String) = "$double > $TWO_TO_63 AND $double IS NOT NAN OR $double < -$TWO_TO_63"

    override fun sortable(timestamp: String) = "TO_CHAR($timestamp, 'YYYY-MM-DD\"T\"HH24:MI:SS.FF6')"

    override fun micros(timestamp: String) = "TO_CHAR($timestamp, 'FF6')"

    /**
     * Of the days since 1970-01-01, a Thursday, as Oracle counts them alike either side of 1582, put right in 1 BC ([earlyIn1Bc]):
     * 2,800,003 is 3 more than a multiple of 7, and keeps any day of its range past 0.
     */
    override fun dayOfWeek(timestamp: String) =
        if (from1600(timestamp)) "(MOD(TRUNC(CAST($timestamp AS DATE)) - DATE '1970-01-01' + 2800003, 7) + 1)"
        else shared(listOf(timestamp)) { (t) -> "(MOD(TRUNC(CAST($t AS DATE)) - DATE '1970-01-01' + ${earlyIn1Bc(t)} + 2800003, 7) + 1)" }

    /**
     * The year and month [months] later, of the date [cycled] reads, by numbers; then the day of the month, or the month's last
     * where it has fewer, by the proleptic Gregorian calendar ([dateOf]), and the time of day with the fraction of a second.
     * `ADD_MONTHS` counted months by Oracle's calendar, which took `2000-02-29` 500 years back to a Julian `1500-02-29` (#779).
     * No months written, a duration of days or seconds alone, leave [timestamp] as it is.
     */
    override fun addMonths(timestamp: String, months: String) = if (NO_MONTHS.matches(months)) timestamp else shared(listOf(timestamp, months)) { (t, m) ->
        cycled(t) { moved, cycles ->
            shared(listOf("(${movedYear(moved, cycles)} * 12 + EXTRACT(MONTH FROM $moved) - 1 + $m)", "EXTRACT(DAY FROM $moved)")) { (n, d) ->
                shared(listOf("FLOOR($n / 12)")) { (y) ->
                    shared(listOf("($n - 12 * $y + 1)")) { (month) ->
                        dateOf(y, month, "LEAST($d, ${daysIn(y, month)})", "($t - CAST(TRUNC(CAST($t AS DATE)) AS TIMESTAMP))")
                    }
                }
            }
        }
    }

    /**
     * The whole days of the seconds added with [days], and the seconds left, under a day: `NUMTODSINTERVAL` of seconds past some
     * ten digits fails (ORA-01873), so `datetime.fromepoch(62167219201, 0)` failed (#769). A number written under 10^9 seconds is
     * given as it is. The days and the seconds are added in one step, put right where the timestamp is of 1 BC ([earlyIn1Bc]):
     * Oracle counts from 1 BC a year early, a timestamp it works out into 1 BC among them.
     */
    override fun addTime(timestamp: String, days: String, seconds: String): String {
        if (from1600(timestamp)) return added(timestamp, days, seconds)
        return shared(listOf(timestamp)) { (t) -> added(t, "$days + ${earlyIn1Bc(t)}", seconds) }
    }

    /** [addTime], of [timestamp] that is of no year of 1 BC, or put right in [days]. */
    private fun added(timestamp: String, days: String, seconds: String): String {
        fun split(s: String) = "($timestamp + (NUMTODSINTERVAL($days + FLOOR($s / 86400), 'DAY') + NUMTODSINTERVAL($s - 86400 * FLOOR($s / 86400), 'SECOND')))"
        val written = seconds.toDoubleOrNull()
        return when {
            written != null && abs(written) < 1e9 -> "($timestamp + (NUMTODSINTERVAL($days, 'DAY') + NUMTODSINTERVAL($seconds, 'SECOND')))"
            written != null -> split(seconds)
            else -> shared(listOf(seconds)) { (s) -> split(s) }
        }
    }

    /** The months between the calendar months, less one where [to]'s day and time of the month are short of [from]'s. */
    override fun monthsBetween(from: String, to: String) = shared(listOf(from, to)) { (f, t) ->
        val (since, until) = listOf(f, t).map { "TO_CHAR(${extract("DAY", it)}, 'FM00') || TO_CHAR($it, 'HH24MISSFF6')" }
        shared(listOf("((${year(t)} - ${year(f)}) * 12 + ${extract("MONTH", t)} - ${extract("MONTH", f)})")) { (m) ->
            "($m - CASE WHEN $m > 0 AND $until < $since THEN 1 WHEN $m < 0 AND $until > $since THEN -1 ELSE 0 END)"
        }
    }

    /** The time from [from] to [to], put right where either is of 1 BC ([earlyIn1Bc]). */
    override fun secondsBetween(from: String, to: String) = shared(listOf(from, to)) { (f, t) ->
        val interval = "($t - $f)"
        // The epoch and a value from 1600 on are of no year 1 BC.
        fun early(of: String) = if (from1600(of) || of == epoch) null else earlyIn1Bc(of)
        val put = listOfNotNull(early(t)?.let { " + $it * 86400" }, early(f)?.let { " - $it * 86400" }).joinToString("")
        "(EXTRACT(DAY FROM $interval) * 86400 + EXTRACT(HOUR FROM $interval) * 3600 + EXTRACT(MINUTE FROM $interval) * 60 + EXTRACT(SECOND FROM $interval)$put)"
    }

    /**
     * `TRUNC` of a date to a format model: `IYYY` is the first day of the ISO week-based year. A year, a quarter, a month and
     * a week are those of the timestamp [cycled] reads, moved back, and a day, an hour and a minute Oracle's, as a day is
     * alike in either calendar. A millennium, a century and a decade are the first day of the year less its years into
     * the span (see [YEARS_OF]).
     */
    override fun truncate(unit: String, timestamp: String): String? =
        truncated(unit, timestamp)?.also { if (unit !in YEARS_OF && from1600(timestamp)) readFrom1600 += it }

    /** [truncate], of no timestamp it notes. */
    private fun truncated(unit: String, timestamp: String): String? {
        val dated = mapOf("year" to "YYYY", "weekYear" to "IYYY", "quarter" to "Q", "month" to "MM", "week" to "IW")[unit]
        val timed = mapOf("day" to "DD", "hour" to "HH24", "minute" to "MI")[unit]
        return when {
            dated != null -> cycled(timestamp) { moved, cycles ->
                val cut = "CAST(TRUNC(CAST($moved AS DATE), '$dated') AS TIMESTAMP)"
                cycles?.let { "($cut + NUMTODSINTERVAL($CYCLE * $it, 'DAY'))" } ?: cut
            }
            timed != null -> "CAST(TRUNC(CAST($timestamp AS DATE), '$timed') AS TIMESTAMP)"
            unit == "second" -> "CAST(CAST($timestamp AS DATE) AS TIMESTAMP)"
            unit == "millisecond" -> "TO_TIMESTAMP(TO_CHAR($timestamp, 'SYYYY-MM-DD HH24:MI:SS.FF3'), 'SYYYY-MM-DD HH24:MI:SS.FF3')"
            unit == "microsecond" -> timestamp
            unit in YEARS_OF -> shared(listOf(year(timestamp))) { (y) -> dateOf("($y - MOD($y, ${YEARS_OF.getValue(unit)}))", "1", "1") }
            else -> null
        }
    }

    /** The moment the ISO 8601 text [text] writes, as Oracle reads it out of JSON, as [type]. */
    private fun iso(text: String, type: String) = "JSON_VALUE(JSON_SCALAR($text), '\$' RETURNING $type)"

    companion object {
        /** The clock as the query that reads it starts, in UTC. */
        const val CLOCK = "CAST(SYS_EXTRACT_UTC(SYSTIMESTAMP) AS TIMESTAMP)"

        /** The variable a block reads [CLOCK] into as it starts. */
        const val NOW = "cy_now"

        /** A number of months the statement writes as none: see [addMonths]. */
        private val NO_MONTHS = Regex("""\(*(TO_NUMBER\('0'\)|0)\)*""")

        /** The days of the Gregorian calendar's 400-year cycle: 20,871 weeks. */
        const val CYCLE = 146097L

        /**
         * Years added to one before a year's place in the 400-year cycle is taken, so that it is a remainder of a number above 0
         * for every year Oracle holds, from 4712 BC; a whole number of cycles, [CYCLES_BELOW], so the year from 2000 to 2399 of
         * the same place is 2000 more than that remainder, and the year itself that many cycles less [CYCLES_BELOW] before it.
         */
        const val YEARS_BELOW = 5200L

        /** [YEARS_BELOW]'s cycles, and the 5 from the year 0 to 2000. */
        const val CYCLES_BELOW = 18L

        /** An ISO 8601 text of a date or a moment written in the statement: its year, and what follows it. */
        private val LITERAL_YEAR = Regex("'(-?[0-9]{4})(-[0-9]{2}-[0-9]{2}[^']*)'")
    }
}
