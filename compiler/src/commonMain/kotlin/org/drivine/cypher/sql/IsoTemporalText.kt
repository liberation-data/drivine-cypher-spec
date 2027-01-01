package org.drivine.cypher.sql

import kotlinx.datetime.LocalDate
import kotlinx.datetime.isoDayNumber
import org.drivine.cypher.time.CommonTime

/**
 * A temporal text in the other forms Neo4j reads, written again in the extended form [Temporals.canonical] reads
 * (drivine-cypher-spec#737): ISO 8601's basic form (`20150721`, `214032.142`), a year and month (`2015-07`), a year
 * alone (`2015`), a week date (`2015-W30-2`), an ordinal date (`2015-202`), a quarter date (`2015-Q3-21`), a time of an
 * hour alone (`21`), an offset of hours alone (`-02`), a comma before a second's fraction (`21:40:32,5`), a year signed or padded
 * past four digits (`+02015-07-21`), and a duration in the alternative form (`P2012-02-02T14:37:21.545`).
 * Each kind is read by its own grammar, as Neo4j reads it (`DateValue.DATE_PATTERN`, `LocalTimeValue.TIME_PATTERN`,
 * `TimeValue.TIME_PATTERN`, `DurationValue.DATE_BASED_PATTERN`): `localtime('2015')` is 20:15, and `date('2015')` the first
 * of January. Its fields are worked out here, a week date or an ordinal day as the calendar date it is, and the checks the
 * extended form has, of a month, a day or an hour past its range, are left to [Temporals.canonical], so they fail with
 * java.time's messages as they do there. A named zone (`[Europe/Stockholm]`) isn't read (#255).
 *
 * A text the extended form already reads is given back as it is, so a statement that compiled before compiles to the same SQL.
 * Only a text the statement writes is read so, by `SqlCypherCompiler`'s `temporal()`: a temporal value given as a value, or
 * a text a parameter gives or the store holds, is read in the extended form alone (#739).
 */
internal object IsoTemporalText {

    /** An offset with seconds, which the store holds none of: [Temporals.canonical]'s caller refuses it by name. */
    class OffsetWithSeconds(val offset: String) : IllegalArgumentException("The offset with seconds '$offset' isn't held by the store.")

    /**
     * A text in a form Neo4j reads whose part is past its range, or which it can't read in that form, with the [code] and the
     * error code [neo4j] Neo4j 2026.11.0 fails it with as the statement runs, which the compiler's refusal of it carries
     * (liberation-data/drivine-cypher-spec#1047): null where that wasn't measured. A [CommonTime.TemporalException], as it was
     * before it carried a code, so each caller that catches one still does.
     */
    class PastRange(message: String, val code: FailCode?, val neo4j: String? = code?.neo4j) : CommonTime.TemporalException(message)

    /** [text], a text of [kind], as the extended form writes it: itself where it is of that form, or of no form Neo4j reads. */
    fun extended(text: String, kind: Temporal): String = when {
        kind == Temporal.DURATION -> if (Temporal.DURATION.regex.matches(text)) text else duration(text) ?: text
        extendedInstant(text) -> text
        else -> instant(text, kind) ?: text
    }

    /**
     * Whether [Temporals.canonical] reads [text] as it is: a year past four digits as one of four, as it reads it, so that
     * such a year's time in another form, `+12345-07-21T2140`, is read here. A year it refuses, of four digits or fewer
     * written with more (`+02015-07-21`), is read here, as Neo4j reads it.
     */
    private fun extendedInstant(text: String): Boolean {
        val stand = Temporals.EXTENDED_YEAR.find(text)?.let {
            if (it.groupValues[1].toLong() in -9999L..9999L) return false
            "2000" + text.substring(it.groupValues[1].length)
        } ?: text
        return Temporal.instants.any { it.regex.matches(stand) }
    }

    private fun instant(text: String, kind: Temporal): String? {
        val g = (PATTERNS[kind] ?: return null).matchEntire(text)?.groupValues ?: return null
        return when (kind) {
            Temporal.DATE -> date(g, 0)
            Temporal.LOCAL_TIME -> time(g, 0)
            Temporal.TIME -> offset(g, TIME_GROUPS).let { zone -> time(g, 0) + zone }
            Temporal.LOCAL_DATE_TIME -> date(g, 0) + clock(g)
            else -> offset(g, DATE_GROUPS + TIME_GROUPS).let { zone -> date(g, 0) + clock(g) + zone }
        }
    }

    /** A moment's time after its date's groups, `T` and the time, or none where it has none, as Neo4j's is optional. */
    private fun clock(g: List<String>) = if (g[DATE_GROUPS + 1].isEmpty() && g[DATE_GROUPS + 5].isEmpty()) "" else "T" + time(g, DATE_GROUPS)

    /**
     * The date of [datePattern]'s groups from [at], as `YYYY-MM-DD`, as Neo4j's `DateValue.parse` reads them: a short form's
     * fields, or else a long form's. A year and month of a month of one digit (`2015-2`) is refused, as Neo4j refuses it,
     * since it reads as a day of the year as well.
     */
    private fun date(g: List<String>, at: Int): String {
        val long = g[at + 1].isEmpty()
        val f = if (long) at + 8 else at
        val year = (if (long) g[at + 9] else g[at + 1]).toInt()
        val month = g[f + 2]
        val day = g[f + 3]
        val week = g[f + 4]
        val quarter = g[f + 6]
        val doy = g[f + 8]
        return when {
            month.isNotEmpty() -> {
                if (day.isEmpty() && month.length == 1) {
                    throw PastRange("Text '${g[0]}' could not be parsed: a year and month write the month in two digits, as Neo4j reads them", FailCode.TEMPORAL_TEXT_FORM)
                }
                "${year(year)}-${two(month.toInt())}-${two(day.ifEmpty { "1" }.toInt())}"
            }
            week.isNotEmpty() -> written(weekDate(year, week.toInt(), g[f + 5].ifEmpty { "1" }.toInt()))
            quarter.isNotEmpty() -> written(quarterDate(year, quarter.toInt(), g[f + 7].ifEmpty { "1" }.toInt()))
            doy.isNotEmpty() -> written(ordinalDate(year, doy.toInt()))
            else -> "${year(year)}-01-01"
        }
    }

    /** The time of [TIME]'s groups from [at], as `hh:mm:ss`, and its fraction as written, a comma as a point. */
    private fun time(g: List<String>, at: Int): String {
        val f = if (g[at + 1].isEmpty()) at + 4 else at
        val fraction = g[f + 4]
        return listOf(g[f + 1], g[f + 2], g[f + 3]).joinToString(":") { two(it.ifEmpty { "0" }.toInt()) } + if (fraction.isEmpty()) "" else ".$fraction"
    }

    /** The offset of [OFFSET]'s groups from [at], as `Z` or `±hh:mm`; none where there is none. One with seconds is refused. */
    private fun offset(g: List<String>, at: Int): String {
        val zone = g[at + 1]
        return when {
            zone.isEmpty() -> ""
            zone.equals("Z", ignoreCase = true) -> "Z"
            g[at + 4].isNotEmpty() -> throw OffsetWithSeconds(zone)
            else -> "${zone[0]}${g[at + 2]}:${g[at + 3].ifEmpty { "00" }}"
        }
    }

    /**
     * The day [dow] of the week [week] of [year]'s ISO week-based year, as Neo4j's `DateValue.localWeekDate` works it out:
     * from the 4th of January, which is in week 1, and week 53 only where the year has one.
     */
    private fun weekDate(year: Int, week: Int, dow: Int): LocalDate {
        if (week !in 1..53) throw PastRange("Invalid value for WeekOfWeekBasedYear (valid values 1 - 52/53): $week", FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID)
        val jan1 = CommonTime.date(year, 1, 1).dayOfWeek.isoDayNumber
        val weeks = if (jan1 == 4 || (jan1 == 3 && CommonTime.lengthOfYear(year) == 366)) 53 else 52
        if (week > weeks) throw PastRange("Year $year does not contain $week weeks.", FailCode.FRACTION_RANGE)
        if (dow !in 1..7) throw PastRange("Invalid value for DayOfWeek (valid values 1 - 7): $dow", FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID)
        return CommonTime.plusDays(CommonTime.isoWeekOne(year), (week - 1) * 7L + (dow - 1))
    }

    /** The day [doy] of [year], as java.time's `LocalDate.ofYearDay` gives it, and refuses it past the year's days. */
    private fun ordinalDate(year: Int, doy: Int): LocalDate {
        if (doy !in 1..366) throw PastRange("Invalid value for DayOfYear (valid values 1 - 365/366): $doy", FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID)
        if (doy == 366 && CommonTime.lengthOfYear(year) == 365) throw PastRange("Invalid date 'DayOfYear 366' as '$year' is not a leap year", FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID)
        return CommonTime.plusDays(CommonTime.date(year, 1, 1), doy - 1L)
    }

    /** The day [doq] of the quarter [quarter] of [year], as Neo4j's `DateValue.localQuarterDate` works it out and checks it. */
    private fun quarterDate(year: Int, quarter: Int, doq: Int): LocalDate {
        if (quarter == 2 && doq == 92) throw PastRange("Quarter 2 of $year only has 91 days.", null)
        ordinalDate(year, doq)
        val leap = CommonTime.lengthOfYear(year) == 366
        if (quarter == 1 && doq > 90 && (!leap || doq == 92)) throw PastRange("Quarter 1 of $year only has ${if (leap) 91 else 90} days.", null)
        if (quarter !in 1..4) throw PastRange("Invalid value for QuarterOfYear (valid values 1 - 4): $quarter", FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID)
        if (doq > 92) throw PastRange("Invalid value for DayOfQuarter (valid values 1 - 90/92): $doq", FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID)
        return CommonTime.plusDays(CommonTime.date(year, quarter * 3 - 2, 1), doq - 1L)
    }

    /**
     * A duration in ISO 8601's alternative form, `P` and a date (`2012-02-02` or `20120202`) and a time (`T14:37:21.545` or
     * `T143721.545`), either left out, written in its units (`P2012Y2M2DT14H37M21.545S`), as Neo4j's
     * `DurationValue.parseDateDuration` reads it: its months to 12 and days to 31, its hours to 24, and its minutes and
     * seconds to 60. Null where it is of no such form.
     */
    private fun duration(text: String): String? {
        val g = DURATION.matchEntire(text)?.groupValues ?: return null
        val date = g[2].isNotEmpty()
        val f = if (g[7].isNotEmpty()) 6 else 10
        if (!date && g[f + 1].isEmpty()) return null
        fun over(unit: String, value: Long, most: Int) {
            if (value > most) throw PastRange("A duration in ISO 8601's alternative form gives its $unit up to $most, as Neo4j reads it, not $value.", FailCode.FRACTION_RANGE)
        }
        val days = if (!date) "" else {
            val month = g[3].ifEmpty { g[5] }.toLong().also { over("months", it, 12) }
            val day = g[4].ifEmpty { g[6] }.toLong().also { over("days", it, 31) }
            "${g[2].toLong()}Y${month}M${day}D"
        }
        val time = if (g[f + 1].isEmpty()) "" else {
            val (h, m, s) = (1..3).map { g[f + it].ifEmpty { "0" }.toLong() }
            over("hours", h, 24); over("minutes", m, 60); over("seconds", s, 60)
            "T${h}H${m}M$s" + (if (g[f + 4].isEmpty()) "" else ".${g[f + 4]}") + "S"
        }
        return (if (g[1] == "-") "-" else "") + "P" + days + time
    }

    private fun two(n: Int) = n.toString().padStart(2, '0')

    private fun year(year: Int) = Temporals.isoYear(year.toLong())

    private fun written(date: LocalDate) = Temporals.isoDate(date)

    /** A letter, of either case where [anyCase], as Neo4j's patterns of a moment or a zoned time read it. */
    private fun letter(c: Char, anyCase: Boolean) = if (anyCase) "[$c${c.lowercaseChar()}]" else "$c"

    /**
     * Neo4j's `DateValue.DATE_PATTERN`, its quarter dates in (`QUARTER_DATES` is on unless a system property turns it off),
     * with positional groups: the short form's year, month, day, week, day of the week, quarter, day of the quarter and day of
     * the year in groups 1 to 8, and the long form's in 9 to 16.
     */
    private fun datePattern(anyCase: Boolean): String {
        val w = letter('W', anyCase)
        val q = letter('Q', anyCase)
        return "(?:([0-9]{4})(?:([0-9]{2})([0-9]{2})?|$w([0-9]{2})([0-9])?|$q([0-9])([0-9]{2})?|([0-9]{3}))" +
            "|([0-9]{4}|[+-][0-9]{1,9})(?:-([0-9]{1,2})(?:-([0-9]{1,2}))?|-?$w([0-9]{1,2})(?:-([0-9]))?|-?$q([0-9])(?:-([0-9]{1,2}))?|-([0-9]{3}))?)"
    }

    /** The groups [datePattern] has. */
    private const val DATE_GROUPS = 16

    /**
     * Neo4j's `LocalTimeValue.TIME_PATTERN`, with positional groups: the long form's hour, minute, second and fraction in
     * groups 1 to 4, and the short form's in 5 to 8.
     */
    private const val TIME = "(?:([0-9]{1,2})(?::([0-9]{1,2})(?::([0-9]{1,2})(?:[.,]([0-9]{1,9}))?)?)?" +
        "|([0-9]{2})(?:([0-9]{2})(?:([0-9]{2})(?:[.,]([0-9]{1,9}))?)?)?)"

    /** The groups [TIME] has. */
    private const val TIME_GROUPS = 8

    /** Neo4j's `TimeValue.OFFSET_PATTERN`, with positional groups: the offset, then its hours, minutes and seconds. */
    private const val OFFSET = "([Zz]|[+-]([0-9]{2})(?::?([0-9]{2})(?::?([0-9]{2}))?)?)"

    /**
     * The text of each kind of instant as Neo4j reads it, the whole text: a date and a local time in upper case alone, and a
     * zoned time, a local moment and a moment in either case. A named zone, which Neo4j reads after an offset, is left out (#255).
     */
    private val PATTERNS = mapOf(
        Temporal.DATE to Regex("^${datePattern(false)}$"),
        Temporal.LOCAL_TIME to Regex("^T?$TIME$"),
        Temporal.TIME to Regex("^[Tt]?$TIME$OFFSET?$"),
        Temporal.LOCAL_DATE_TIME to Regex("^${datePattern(true)}(?:[Tt]$TIME)?$"),
        Temporal.DATE_TIME to Regex("^${datePattern(true)}(?:[Tt]$TIME$OFFSET?)?$"),
    )

    /**
     * Neo4j's `DurationValue.DATE_BASED_PATTERN`, signed and in either case, with positional groups: the sign; the year; the
     * long form's month and day, then the short form's; the time's short form's hour, minute, second and fraction, then its
     * long form's.
     */
    private val DURATION = Regex(
        "^([-+]?)[Pp](?:([0-9]{4})(?:-([0-9]{2})-([0-9]{2})|([0-9]{2})([0-9]{2})))?" +
            "(?:[Tt](?:([0-9]{2})(?:([0-9]{2})(?:([0-9]{2})(?:[.,]([0-9]{1,9}))?)?)?" +
            "|([0-9]{2}):([0-9]{2})(?::([0-9]{2})(?:[.,]([0-9]{1,9}))?)?))?$",
    )
}
