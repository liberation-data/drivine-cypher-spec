package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.IsoTemporalText
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.Temporal
import org.drivine.cypher.sql.Temporals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * drivine-cypher-spec#737: a temporal function's text the statement writes is read in every form Neo4j reads, as the
 * openCypher TCK's Temporal2 has them: ISO 8601's basic form, a year and month, a year alone, a week date, an ordinal date,
 * an hour alone, an offset of hours alone, and a duration in the alternative form. The SQL stores refused each but the
 * extended form ("'20150721' is no date"). Each text gives the canonical text Neo4j's value has, compiles on each SQL store
 * to the SQL its extended form compiles to, and runs on SQLite in memory; the stores' own steps are the spec's, in
 * `temporal.yaml` and `refusals.yaml`.
 */
class IsoTemporalTextTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    /** The first value of the one row [cypher] gives on SQLite, as JSON text. */
    private fun value(cypher: String): String = SqliteStore().use { store -> store.rows(cypher, emptyMap()).single() }

    /** That [function] of [text] is the value of the canonical text [canonical], on every store. */
    private fun reads(function: String, text: String, canonical: String) {
        val kind = Temporal.ofFunction(function)!!
        assertEquals(canonical, Temporals.canonical(IsoTemporalText.extended(text, kind), kind), "$function('$text')")
        compilers.forEach { compiler ->
            assertEquals(compiler.compile("RETURN $function('$canonical') AS v"), compiler.compile("RETURN $function('$text') AS v"), "$function('$text')")
        }
        assertEquals("\"$canonical\"", value("RETURN toString($function('$text'))"), "$function('$text')")
    }

    /** That [function] of [text] is refused with [message] on every store. */
    private fun refused(function: String, text: String, message: String) = compilers.forEach { compiler ->
        assertEquals(message, assertThrows<CompilerException> { compiler.compile("RETURN $function('$text')") }.message, "$function('$text')")
    }

    @Test
    fun `each text of the TCK's Temporal2 gives the value Neo4j gives`() {
        listOf(
            // Temporal2 [1] to [5] and [7], each but those of the extended form: the function, the text, and Neo4j's value.
            Triple("date", "20150721", "2015-07-21"),
            Triple("date", "2015-07", "2015-07-01"),
            Triple("date", "201507", "2015-07-01"),
            Triple("date", "2015-W30-2", "2015-07-21"),
            Triple("date", "2015W302", "2015-07-21"),
            Triple("date", "2015-W30", "2015-07-20"),
            Triple("date", "2015W30", "2015-07-20"),
            Triple("date", "2015-202", "2015-07-21"),
            Triple("date", "2015202", "2015-07-21"),
            Triple("date", "2015", "2015-01-01"),
            Triple("localtime", "214032.142", "21:40:32.142"),
            Triple("localtime", "214032", "21:40:32"),
            Triple("localtime", "2140", "21:40:00"),
            Triple("localtime", "21", "21:00:00"),
            Triple("time", "214032.142Z", "21:40:32.142Z"),
            Triple("time", "214032-0100", "21:40:32-01:00"),
            Triple("time", "2140-00:00", "21:40:00Z"),
            Triple("time", "2140-02", "21:40:00-02:00"),
            Triple("time", "22+18:00", "22:00:00+18:00"),
            Triple("localdatetime", "2015-W30-2T214032.142", "2015-07-21T21:40:32.142"),
            Triple("localdatetime", "2015-202T21:40:32", "2015-07-21T21:40:32"),
            Triple("localdatetime", "2015T214032", "2015-01-01T21:40:32"),
            Triple("localdatetime", "20150721T21:40", "2015-07-21T21:40:00"),
            Triple("localdatetime", "2015-W30T2140", "2015-07-20T21:40:00"),
            Triple("localdatetime", "2015202T21", "2015-07-21T21:00:00"),
            Triple("datetime", "2015-W30-2T214032.142Z", "2015-07-21T21:40:32.142Z"),
            Triple("datetime", "2015-202T21:40:32+01:00", "2015-07-21T21:40:32+01:00"),
            Triple("datetime", "2015T214032-0100", "2015-01-01T21:40:32-01:00"),
            Triple("datetime", "20150721T21:40-01:30", "2015-07-21T21:40:00-01:30"),
            Triple("datetime", "2015-W30T2140-00:00", "2015-07-20T21:40:00Z"),
            Triple("datetime", "2015-W30T2140-02", "2015-07-20T21:40:00-02:00"),
            Triple("datetime", "2015202T21+18:00", "2015-07-21T21:00:00+18:00"),
            Triple("duration", "P2012-02-02T14:37:21.545", "P2012Y2M2DT14H37M21.545S"),
        ).forEach { (function, text, canonical) -> reads(function, text, canonical) }
    }

    @Test
    fun `the other forms Neo4j's grammar reads are read as it reads them`() {
        listOf(
            // A month and a day of one digit in the long form, a signed year, and a year of more than four digits.
            Triple("date", "2015-7-2", "2015-07-02"),
            Triple("date", "+2015-07-21", "2015-07-21"),
            // A year of four digits or fewer written with more, which the extended form refuses.
            Triple("date", "+02015-07-21", "2015-07-21"),
            // Either side of the year the extended form reads past four digits: 9999 padded is read here, and -10000 padded there.
            Triple("date", "+09999-12-31", "9999-12-31"),
            Triple("date", "-010000-01-01", "-10000-01-01"),
            Triple("datetime", "-00044-03-15T12:00Z", "-0044-03-15T12:00:00Z"),
            Triple("date", "-44-3-15", "-0044-03-15"),
            Triple("date", "+12345-W01-1", "+12345-01-01"),
            Triple("date", "-12345-200", "-12345-07-19"),
            // A week date's week 1 may start in the year before, and week 53 end in the year after, where the year has it.
            Triple("date", "2015-W01-1", "2014-12-29"),
            Triple("date", "2015-W53-7", "2016-01-03"),
            Triple("date", "2020-W53", "2020-12-28"),
            Triple("date", "2020-W53-7", "2021-01-03"),
            Triple("date", "2015W1-3", "2014-12-31"),
            // The last day of a leap year, a day of the year in the basic form, and a quarter date, which Neo4j reads (`QUARTER_DATES` is on).
            Triple("date", "2016-366", "2016-12-31"),
            Triple("date", "2015071", "2015-03-12"),
            Triple("date", "2015-Q3-21", "2015-07-21"),
            Triple("date", "2015Q321", "2015-07-21"),
            Triple("date", "2015-Q2", "2015-04-01"),
            Triple("date", "2016-Q1-91", "2016-03-31"),
            Triple("date", "2015-Q4-92", "2015-12-31"),
            // A local time is the hour and minute of a year's digits, a `T` before it, a comma before its fraction, an hour of one digit.
            Triple("localtime", "2015", "20:15:00"),
            Triple("localtime", "T2140", "21:40:00"),
            Triple("localtime", "21:40:32,5", "21:40:32.500"),
            Triple("localtime", "9:5", "09:05:00"),
            Triple("localtime", "214032.123456789", "21:40:32.123456789"),
            // A zoned time or a moment in either case, an offset without a colon, and with no offset at UTC.
            Triple("time", "t2140z", "21:40:00Z"),
            Triple("time", "9+0530", "09:00:00+05:30"),
            Triple("time", "2140", "21:40:00Z"),
            Triple("datetime", "2015w302t2140z", "2015-07-21T21:40:00Z"),
            Triple("datetime", "2015", "2015-01-01T00:00:00Z"),
            Triple("datetime", "2015-Q3-21T21+01", "2015-07-21T21:00:00+01:00"),
            Triple("localdatetime", "2015-07-21t21:40", "2015-07-21T21:40:00"),
            Triple("localdatetime", "201507", "2015-07-01T00:00:00"),
            // A year past four digits in the extended form, and its time in another.
            Triple("localdatetime", "+12345-07-21T2140", "+12345-07-21T21:40:00"),
            Triple("datetime", "-12345-07-21T21:40:32,5+01", "-12345-07-21T21:40:32.500+01:00"),
            // A duration in the alternative form: its date or its time alone, in the basic form, signed, in either case.
            Triple("duration", "P20120202T143721,5", "P2012Y2M2DT14H37M21.5S"),
            Triple("duration", "-P2012-02-02", "P-2012Y-2M-2D"),
            Triple("duration", "+PT14:37", "PT14H37M"),
            Triple("duration", "pt14", "PT14H"),
            Triple("duration", "P0000-00-00T24:60:60", "PT25H1M"),
        ).forEach { (function, text, canonical) -> reads(function, text, canonical) }
    }

    @Test
    fun `a text past the calendar's days or Neo4j's grammar is refused`() {
        listOf(
            // A year and month of a month of one digit, which reads as a day of the year too, as Neo4j refuses it.
            Triple("date", "2015-2", "'2015-2' is no date: Text '2015-2' could not be parsed: a year and month write the month in two digits, as Neo4j reads them"),
            // Week 53 of a year that has 52, and a week or a day of the week past any.
            Triple("date", "2016-W53", "'2016-W53' is no date: Year 2016 does not contain 53 weeks."),
            Triple("date", "2015-W54", "'2015-W54' is no date: Invalid value for WeekOfWeekBasedYear (valid values 1 - 52/53): 54"),
            Triple("date", "2015-W00", "'2015-W00' is no date: Invalid value for WeekOfWeekBasedYear (valid values 1 - 52/53): 0"),
            Triple("date", "2015W308", "'2015W308' is no date: Invalid value for DayOfWeek (valid values 1 - 7): 8"),
            // A day of the year past the year's days.
            Triple("date", "2015-366", "'2015-366' is no date: Invalid date 'DayOfYear 366' as '2015' is not a leap year"),
            Triple("date", "2016367", "'2016367' is no date: Invalid value for DayOfYear (valid values 1 - 365/366): 367"),
            // A month or a day past its range in the basic form, refused as its extended form is.
            Triple("date", "20151301", "'20151301' is no date: Text '2015-13-01' could not be parsed: Invalid value for MonthOfYear (valid values 1 - 12): 13"),
            Triple("date", "20150230", "'20150230' is no date: Text '2015-02-30' could not be parsed: Invalid date 'FEBRUARY 30'"),
            Triple("localtime", "2460", "'2460' is no localtime: Text '24:60:00' could not be parsed: Invalid value for MinuteOfHour (valid values 0 - 59): 60"),
            // A day of a quarter past the quarter's days.
            Triple("date", "2015-Q2-92", "'2015-Q2-92' is no date: Quarter 2 of 2015 only has 91 days."),
            Triple("date", "2015-Q1-91", "'2015-Q1-91' is no date: Quarter 1 of 2015 only has 90 days."),
            Triple("date", "2015-Q5", "'2015-Q5' is no date: Invalid value for QuarterOfYear (valid values 1 - 4): 5"),
            // A duration in the alternative form with a month, a day or an hour past its range.
            Triple("duration", "P2012-13-01", "'P2012-13-01' is no duration: A duration in ISO 8601's alternative form gives its months up to 12, as Neo4j reads it, not 13."),
            Triple("duration", "P2012-01-32", "'P2012-01-32' is no duration: A duration in ISO 8601's alternative form gives its days up to 31, as Neo4j reads it, not 32."),
            Triple("duration", "PT25", "'PT25' is no duration: A duration in ISO 8601's alternative form gives its hours up to 24, as Neo4j reads it, not 25."),
            // Of no form Neo4j reads: a basic date of nine digits, a date with a time, a local time with an offset, and a moment's offset with no time.
            Triple("date", "201507211", "'201507211' is no date."),
            Triple("date", "20150721T2140", "'20150721T2140' is no date."),
            Triple("localtime", "2140Z", "'2140Z' is no localtime."),
            Triple("datetime", "2015-07-21+01:00", "'2015-07-21+01:00' is no datetime."),
            // A year padded to ten digits, past the nine Neo4j reads.
            Triple("date", "+0000002015-07-21", "'+0000002015-07-21' is no date."),
        ).forEach { (function, text, message) -> refused(function, text, message) }
    }

    @Test
    fun `a moment in a time zone by name is read on SQLite, and refused as not compiled on Postgres and Oracle`() {
        // SQLite holds a moment in a zone by name (#255); Postgres and Oracle refuse one till they do.
        listOf(
            "2015-07-21T21:40:32.142+02:00[Europe/Stockholm]" to "2015-07-21T21:40:32.142+02:00[Europe/Stockholm]",
            "2015-07-21T21:40:32.142-04[America/New_York]" to "2015-07-21T21:40:32.142-04:00[America/New_York]",
        ).forEach { (text, canonical) ->
            assertEquals("\"$canonical\"", value("RETURN toString(datetime('$text'))"), "datetime('$text')")
            compilers.filter { it !is SqliteCypherCompiler }.forEach { compiler ->
                val zone = text.substringAfter('[').removeSuffix("]")
                assertEquals(
                    "The time zone '$zone' is Cypher, and is not compiled to SQL yet.",
                    assertThrows<CompilerException> { compiler.compile("RETURN datetime('$text')") }.message,
                    "${compiler::class.simpleName}: datetime('$text')",
                )
            }
        }
    }

    @Test
    fun `an offset with seconds is refused as not compiled yet, in the basic form too`() {
        listOf(
            Triple("time", "123456+020559", "+020559"),
            Triple("time", "2140+01:00:30", "+01:00:30"),
            Triple("time", "2140+01:0030", "+01:0030"),
            Triple("datetime", "2015-W30T2140-013015", "-013015"),
        ).forEach { (function, text, offset) -> refused(function, text, "The offset with seconds '$offset' is Cypher, and is not compiled to SQL yet.") }
    }

    @Test
    fun `the spec's steps give their rows on SQLite, and its refusals are refused on every store`() {
        val case = CypherSpec.load("temporal.yaml").cases.single { it.name == "A temporal text in the other forms Neo4j reads" }
        case.steps.forEach { step ->
            if (step.error != null) {
                compilers.forEach { compiler -> assertThrows<CompilerException>(step.cypher) { compiler.compile(step.cypher) } }
            } else {
                assertEquals(step.rows!!.map { ObjectMapper().writeValueAsString(it) }, SqliteStore().use { it.rows(step.cypher, emptyMap()) }, step.cypher)
            }
        }
    }

    @Test
    fun `a text of the extended form is given back as it is`() {
        mapOf(
            Temporal.DATE to listOf("2015-07-21", "-0044-03-15", "+999999999-12-31", "2015-07-21T21:40", "2015-13-01"),
            Temporal.LOCAL_TIME to listOf("21:40", "21:40:32.142", "21:40:32.142+01:00", "24:00"),
            Temporal.TIME to listOf("21:40:32+0100", "21:40Z", "21:40"),
            Temporal.LOCAL_DATE_TIME to listOf("2015-07-21T21:40:32.123456789", "2015-07-21"),
            Temporal.DATE_TIME to listOf("2015-07-21T21:40:32.142+01:00", "+12345-07-21T21:40Z", "2015-07-21T21:40-0130"),
            Temporal.DURATION to listOf("P1Y2M3DT4H5M6S", "-P1D", "PT0.0000000001S", "P-1M106751991167300D"),
        ).forEach { (kind, texts) -> texts.forEach { text -> assertSame(text, IsoTemporalText.extended(text, kind), "${kind.function}('$text')") } }
    }
}
