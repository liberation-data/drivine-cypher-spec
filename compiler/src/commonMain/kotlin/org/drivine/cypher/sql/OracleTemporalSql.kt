package org.drivine.cypher.sql

import org.drivine.cypher.store.OracleSql
import kotlin.math.abs
import kotlin.math.floor

/** The SQL of a timestamp that works its moved timestamp and cycles out, and writes [body] of them: see `OracleTemporalSql.moved`. */
private typealias Moved = (body: (moved: String, cycles: String) -> String) -> String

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
 * ([cycled]). Days and seconds are added to a timestamp so moved, and taken between two, and the cycles beside them. A
 * timestamp that may be of a year about 1 BC, where Oracle's own count of days is broken, is never worked out: its SQL
 * gives a function the timestamp moved and the cycles ([moved]). A value known to be of a year from 1600 on ([adPattern]),
 * as the clock is, and what a duration the statement writes moves it to while it stays so ([OracleStatementState.pastDays]), is read as it is.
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


    /**
     * A moment of a year from 1600 on is read and moved later as it is ([addTime]), so a stored one takes a branch of its own: some
     * 8% more SQL, where none of it but the branch is worked out. Moved earlier, it may be before 1600, so is moved as any other.
     */
    override fun movesKnownAd(sign: Int) = sign > 0

    /**
     * A timestamp of a text that may be before 1600 is read through the era function and moved by its 400-year cycles, so a
     * side of `duration.between` read for each pair of kinds took Oracle minutes to plan (#870): read once a side here.
     */
    override val readsSidesOnce = true

    /** `JSON_VALUE(... RETURNING TIMESTAMP)`, as a text of fields is read, gives null of February 31, where Neo4j fails (#882). */
    override val readsBadDatesAsNull = true

    /** Oracle holds no date before 4712 BC, as its timestamp is read. */
    override val firstYear = -4711

    override fun local(text: String, kind: Temporal) = when (kind) {
        Temporal.DATE -> gregorian(text) { t -> "TO_TIMESTAMP($t, 'SYYYY-MM-DD')" }
        Temporal.LOCAL_DATE_TIME -> gregorian(text) { t -> iso(t, "TIMESTAMP") }
        Temporal.DATE_TIME -> gregorian(text) { t -> iso(unzoned(t), "TIMESTAMP") }
        Temporal.LOCAL_TIME -> iso("'1970-01-01T' || $text", "TIMESTAMP").also { oracleStatement.readFrom1600 += it }
        Temporal.TIME -> iso("'1970-01-01T' || ${unzoned(text)}", "TIMESTAMP").also { oracleStatement.readFrom1600 += it }
        Temporal.DURATION -> error("a duration is no moment")
    }

    /**
     * The timestamp [read] gives of the ISO 8601 text [text] of a date or a moment, as the proleptic Gregorian calendar names
     * its date: [read] of the text in the year of the same place in the calendar's 400-year cycle from 2000 to 2399, where
     * Oracle's calendar is Gregorian too, so a date it has none of (`1500-02-29`) fails as it does, [moved] by that many
     * cycles of 146,097 days. A text [knownAd], or written of a timestamp from 1600 on ([textOf]), is of a year from 1600 on,
     * and [read] as it is. Where the store keeps the era function, the text is read through it first, which refuses a
     * nanosecond past the microsecond (drivine4j#421). Where [read] reads the text at another offset than its own ([atOffset]),
     * its wall clock may be a day past the text's year, of 10000 where that is 9999, which Oracle's timestamp holds none of:
     * so only a text the statement writes of 1600 to 9998 is read as it is there, and any other, known from 1600 on or not,
     * is moved by its cycles.
     */
    private fun gregorian(text: String, atOtherOffset: Boolean = false, read: (String) -> String): String {
        if (!atOtherOffset && (readsAd(text) || known1600(text))) return noted(read(text), daysPast1600(text))
        // A text the statement writes is moved as it compiles. Its fraction was tested then too (`Temporals.held`).
        LITERAL_YEAR.matchEntire(text)?.let { literal ->
            val year = literal.groupValues[1].toLong()
            if (year in 1600..(if (atOtherOffset) 9998 else 9999)) return read(text).also { oracleStatement.readFrom1600 += it }
            val cycles = (year + YEARS_BELOW).floorDiv(400) - CYCLES_BELOW
            val stand = read("'${year - 400 * cycles}${literal.groupValues[2]}'")
            return moved { body -> body(stand, "$cycles") }
        }
        // The text is read through the era function once, for its test: its year, renumbered there, is written over.
        return moved { body ->
            shared(listOf(text)) { (t) ->
                val era = storedEraText?.let { callsStored(); "$it($t)" } ?: t
                bound(listOf("(TO_NUMBER(REGEXP_SUBSTR($t, '^-?[0-9]+')) + $YEARS_BELOW)")) { (y) ->
                    body(read("REGEXP_REPLACE($era, '^-?[0-9]+', TO_CHAR(2000 + MOD($y, 400)))"), "(FLOOR($y / 400) - $CYCLES_BELOW)")
                }
            }
        }
    }

    /**
     * The timestamp [work] gives its body: a timestamp from 2000 to 2399, or a day about, and the cycles of 146,097 days the
     * value is after it, a SQL number. Oracle names the years about 1 BC by none of its rules (#779): it reads `-0001` as 1
     * BC but counts that year's days as though it were 2 BC, refuses `0000` and `-0001-02-29`, and a timestamp worked out
     * into the year between is written `0001` or `-0001`, and counted on as a day of either. So the timestamp of the value
     * itself, which may be of that year, is worked out nowhere a function here reads it: each reads the timestamp moved and
     * its cycles, [cycled], and works out its own of those, through the SQL [work] writes, or of the names the value is
     * bound to ([stepped]). It is the SQL given back, which a function of no store's own may read, but none does.
     */
    private fun moved(work: Moved): String = work { m, k -> "($m + NUMTODSINTERVAL($CYCLE * $k, 'DAY'))" }.also { oracleStatement.worked[it] = work }

    /**
     * [body] of the timestamp [timestamp] moved by whole 400-year cycles of the Gregorian calendar to a moment from 2000 to
     * 2399, or a day about, where Oracle's calendar is Gregorian, and the cycles the value is after it, a SQL number (the year
     * it names is 400 years earlier a cycle): or of [timestamp] itself, and null, where it is from 1600 on ([from1600]). A
     * cycle is 146,097 days, a whole number of weeks, so the date moved has the same month, day, weekday, week and day of the
     * year. A timestamp [moved] is read so through the SQL that worked it out; one of neither is moved by the days Oracle
     * counts from 2000, as it is of no year about 1 BC that a statement writes ([OracleStatementState.unmovedReads]).
     */
    private fun cycled(timestamp: String, body: (moved: String, cycles: String?) -> String): String {
        if (from1600(timestamp)) return body(timestamp, null)
        oracleStatement.worked[timestamp]?.let { work -> return work { m, k -> shared(listOf(m, k)) { (m, k) -> body(m, k) } } }
        oracleStatement.unmovedReads++
        return shared(listOf(timestamp)) { (t) ->
            shared(listOf("FLOOR((CAST($t AS DATE) - DATE '2000-01-01') / $CYCLE)")) { (k) -> body("($t - NUMTODSINTERVAL($CYCLE * $k, 'DAY'))", k) }
        }
    }

    /** [cycled], of a timestamp from 1600 on as itself, 0 cycles after it. */
    private fun movedOrOwn(timestamp: String, body: (moved: String, cycles: String) -> String): String =
        if (from1600(timestamp)) shared(listOf(timestamp)) { (t) -> body(t, "0") } else cycled(timestamp) { m, k -> body(m, k!!) }

    /** [body] of [timestamp] moved ([cycled]) where it was [moved], or of itself: of its time of day, alike in either calendar. */
    private fun clockOf(timestamp: String, body: (String) -> String): String = oracleStatement.worked[timestamp]?.invoke { m, _ -> body(m) } ?: body(timestamp)

    /** The days past 1600-01-01 [value], one of [OracleStatementState.readFrom1600], is known to be at least: see [OracleStatementState.pastDays]. */
    private fun daysPast1600(value: String): Long = oracleStatement.pastDays[value] ?: if (value == CLOCK || value == NOW) CYCLE else 0

    /** [value], noted as one of [OracleStatementState.readFrom1600], [days] past 1600-01-01 at least. */
    private fun noted(value: String, days: Long = 0): String = value.also {
        oracleStatement.readFrom1600 += it
        if (days > 0) oracleStatement.pastDays[it] = days else oracleStatement.pastDays -= it
    }

    /**
     * A text written of a timestamp from 1600 on is of a year from 1600 on too, a day less past it for its offset: so
     * `datetime() - duration('P7D')` reads the clock's text back as it is ([gregorian]).
     */
    override fun textOf(timestamp: String, text: String): String = if (from1600(timestamp)) noted(text, daysPast1600(timestamp) - 1) else text

    /**
     * A text of a timestamp from 1600 on's fields in its own year, of six fraction digits at most, is of a year from 1600 on too,
     * but of no day past 1600-01-01 that is known: so a truncation that lays fields over a value from 1600 on, where they hold
     * so (no year given, a unit of the value's own year, each fraction field written: [Temporals]' `overridden`), is read back
     * as it is, and a truncation of it too, where each was moved by its 400-year cycles, and Oracle took minutes to plan four
     * such deep (#870).
     */
    override fun sameYear(timestamp: String, text: String): String = if (from1600(timestamp)) noted(text) else text

    /** A subquery that gives a value from 1600 on, a timestamp or its text, gives one as many days past 1600-01-01. */
    override fun subquery(value: String, subquery: String): String = if (known1600(value)) noted(subquery, daysPast1600(value)) else subquery

    /** Whether [timestamp] is of a year from 1600 on: [knownAd], one of [OracleStatementState.readFrom1600], the epoch or the clock. */
    private fun from1600(timestamp: String) = readsAd(timestamp) || known1600(timestamp)

    /** The year Cypher numbers of [moved]'s, where [cycled] moved it back by [cycles]. */
    private fun movedYear(moved: String, cycles: String?) = cycles?.let { "(EXTRACT(YEAR FROM $moved) + 400 * $it)" } ?: "EXTRACT(YEAR FROM $moved)"

    /**
     * A timestamp [moved] is bound in two steps: the [interval] from 2000-01-01 to the value, which Oracle counts of no date,
     * the one column the SQL that works it out is written in; then the moment of 2000 to 2399, or a day about, and the cycles
     * after it, read of the interval as [decoded] reads it, which the subquery's body reads by name. Any other value is bound as
     * it is, and a name bound to one from 1600 on is from 1600 on too ([from1600]).
     */
    override fun stepped(value: String): Pair<String, (String) -> List<String>>? =
        if (value in oracleStatement.worked) interval(value) to { i -> listOf(movedOf(i, cyclesOf(i)), cyclesOf(i)) } else null

    override fun named(value: String, names: List<String>): String {
        if (value in oracleStatement.worked) return moved { body -> body(names[0], names[1]) }
        val name = names.single()
        if (known1600(value)) noted(name, daysPast1600(value)) else { oracleStatement.readFrom1600 -= name; oracleStatement.pastDays -= name }
        if (QUOTED.matches(value)) oracleStatement.literals[name] = value else oracleStatement.literals -= name
        return name
    }

    /**
     * What the statement being written knows of its values: keyed by SQL that reads the names it binds ([shared]), which the
     * next statement binds its own to (drivine-cypher-spec#975). Kept, a truncation of a year bound to names the last read as
     * from 1600 on was read so too, and its test of a year Oracle holds none of left out. Made anew as each statement or fragment
     * starts ([started]), as [TemporalSql]'s own is.
     */
    private class OracleStatementState {
        /**
         * Oracle's timestamp of a value that may be of a year before 1600, as SQL that works it out of a timestamp [Moved] gives
         * its body, and its body's SQL is written where the value is read: see [moved].
         */
        val worked = HashMap<String, Moved>()

        /**
         * How many timestamps [cycled] has moved by the days Oracle counts from 2000 that were neither from 1600 on nor [moved]:
         * read by a test, which holds a statement that may work out a year about 1 BC to none.
         */
        var unmovedReads = 0

        /**
         * The timestamps [gregorian] reads of a text of a year from 1600 on as it is, [truncate]'s of those to a year or less, of
         * none before 1599, those [addTime] moves and leaves from 1600 on, a time of day's, the texts written of them ([textOf]),
         * and the names they are bound to: Oracle names each by the Gregorian calendar, and none is of a year about 1 BC.
         */
        val readFrom1600 = HashSet<String>()

        /**
         * The days past 1600-01-01 each of [readFrom1600] is known to be at least, where more than 0: the clock's, of a year
         * from 2000 on, 400 years' ([CYCLE]), and of what is worked out of it ([addTime]) and written of it ([textOf]). So the
         * days a duration the statement writes takes off the clock leave it from 1600 on, read and added to as it is.
         */
        val pastDays = HashMap<String, Long>()

        /** The literal each name the compiler bound one to reads: see [boundLiteral]. */
        val literals = HashMap<String, String>()
    }

    /** The statement or fragment being written: see [OracleStatementState]. */
    private var oracleStatement = OracleStatementState()

    /** [OracleStatementState.unmovedReads] of the statement written last. Read by a test. */
    internal val unmovedReads: Int get() = oracleStatement.unmovedReads

    override fun started() {
        super.started()
        oracleStatement = OracleStatementState()
    }

    /** A duration the statement writes, bound beside a long value, is read as it compiles all the same, so [addTime] knows its sign. */
    override fun boundLiteral(name: String): String? = oracleStatement.literals[name]

    /**
     * A `CASE` of timestamps one of which is [moved] is of the intervals from 2000-01-01 to each, read back as [column]'s is,
     * so no timestamp of the value is worked out: see [moved]. One of none is as it is written, from 1600 on where each is.
     */
    override fun case(case: ((String) -> String) -> String): String {
        var moves = false
        var native = true
        val plain = case { t -> t.also { moves = moves || t in oracleStatement.worked; native = native && known1600(t) } }
        if (!moves) return plain.also { if (native) oracleStatement.readFrom1600 += it }
        return moved { body -> shared(listOf(case(::interval))) { (i) -> decoded(i, body) } }
    }

    /**
     * The interval from 2000-01-01 to the value of the timestamp [timestamp], which Oracle counts of no date: of a timestamp
     * [moved], its cycles' days and the interval to the timestamp moved.
     */
    private fun interval(timestamp: String): String {
        oracleStatement.worked[timestamp]?.let { work -> return work { m, k -> "(NUMTODSINTERVAL($CYCLE * $k, 'DAY') + ($m - $Y2000))" } }
        if (!known1600(timestamp)) oracleStatement.unmovedReads++
        return "($timestamp - $Y2000)"
    }

    /**
     * [body] of the moment 2000-01-01 and the [interval] after it are, moved by whole cycles into 2000 to 2399, or a day about,
     * and the cycles: `EXTRACT(DAY …)` of an interval below 0 is its whole days, below 0 too, so the moment moved is from a day
     * before 2000 to 2399's end.
     */
    private fun decoded(interval: String, body: (moved: String, cycles: String) -> String): String =
        shared(listOf(cyclesOf(interval))) { (k) -> body(movedOf(interval, k), k) }

    /** The cycles of the [interval] from 2000-01-01, as [decoded] reads them. */
    private fun cyclesOf(interval: String) = "FLOOR(EXTRACT(DAY FROM $interval) / $CYCLE)"

    /** The moment 2000-01-01 and the [interval] after it are, moved back by [cycles], as [decoded] reads it. */
    private fun movedOf(interval: String, cycles: String) = "($Y2000 + ($interval - NUMTODSINTERVAL($CYCLE * $cycles, 'DAY')))"

    /** Of two timestamps either of which is not from 1600 on, the time between them, [secondsBetween]. */
    override fun later(x: String, y: String) = if (from1600(x) && from1600(y)) super.later(x, y) else "${secondsBetween(y, x)} > 0"

    /** [from1600], of a timestamp written as no [knownAd] test, which would note a text read as from 1000 on. */
    private fun known1600(timestamp: String) = timestamp in oracleStatement.readFrom1600 || timestamp == epoch || timestamp == CLOCK || timestamp == NOW

    /**
     * The timestamp of the date [year]-[month]-[day] at midnight, SQL numbers each, as the proleptic Gregorian calendar names it,
     * and [plus], an interval under a day, later, as [moved] takes it: see [gregorian]. Its digits are written as one number,
     * so the date is null where a number is, where Oracle's `||` would have joined the rest.
     */
    private fun dateOf(year: String, month: String, day: String, plus: String? = null): Moved = { body ->
        shared(listOf("($year + $YEARS_BELOW)")) { (y) ->
            val date = "TO_TIMESTAMP(TO_CHAR((2000 + MOD($y, 400)) * 10000 + $month * 100 + $day), 'YYYYMMDD')"
            body(plus?.let { "($date + $it)" } ?: date, "(FLOOR($y / 400) - $CYCLES_BELOW)")
        }
    }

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

    /**
     * The text's moment at UTC moved by the offset's seconds, in the year of its place in the 400-year cycle as [utc] reads it:
     * moving the moment after it is read would move a timestamp Oracle can't tell is from 1600 on by its cycles, which took
     * Oracle minutes more to plan a stored value's `duration.between` (#876, as #870). The seconds are added to the timestamp in
     * its cycle's year, from 2000 to 2399, where Oracle's own arithmetic is the calendar's, not by `AT TIME ZONE`, which reads no
     * offset past about ±15:59 (ORA-01874) where Cypher's run to ±18:00. A moment the statement writes in 9999, or one known only
     * to be from 1600 on (a sum, a truncation, a stored text), is read in its cycle's year too: at an offset east of it, its wall
     * clock may be of 10000, which Oracle's timestamp holds none of, and gave years of nothing (`P22767YT14H` for fourteen hours).
     */
    override fun atOffset(text: String, offsetSeconds: String) = gregorian(text, atOtherOffset = true) { t ->
        "(CAST(SYS_EXTRACT_UTC(${iso(t, "TIMESTAMP WITH TIME ZONE")}) AS TIMESTAMP) + NUMTODSINTERVAL($offsetSeconds, 'SECOND'))"
    }

    override fun utc(text: String, kind: Temporal) = when (kind) {
        Temporal.DATE_TIME -> gregorian(text) { t -> "CAST(SYS_EXTRACT_UTC(${iso(t, "TIMESTAMP WITH TIME ZONE")}) AS TIMESTAMP)" }
        Temporal.TIME -> "CAST(SYS_EXTRACT_UTC(${iso("'1970-01-01T' || $text", "TIMESTAMP WITH TIME ZONE")}) AS TIMESTAMP)".also { oracleStatement.readFrom1600 += it }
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

    /** A date's year, month and day are [cycled]'s; a time's fields are Oracle's, as a day's hours are alike in either calendar ([clockOf]). */
    override fun extract(field: String, timestamp: String) = when (field) {
        "YEAR" -> year(timestamp)
        "MONTH", "DAY" -> cycled(timestamp) { moved, _ -> "EXTRACT($field FROM $moved)" }
        else -> clockOf(timestamp) { super.extract(field, it) }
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

    /** NaN, which Oracle holds equal to itself. */
    override fun nanDouble(double: String) = "$double IS NAN"

    override fun sortable(timestamp: String) = "TO_CHAR($timestamp, 'YYYY-MM-DD\"T\"HH24:MI:SS.FF6')"

    override fun micros(timestamp: String) = clockOf(timestamp) { "TO_CHAR($it, 'FF6')" }

    override fun clock(timestamp: String) = clockOf(timestamp) { super.clock(it) }

    override fun present(timestamp: String) = clockOf(timestamp) { super.present(it) }

    /** A timestamp [moved] is named by its year, which a refusal of it names ([longYear]). */
    override fun asText(timestamp: String) = oracleStatement.worked[timestamp]?.invoke { m, k -> "TO_CHAR(${movedYear(m, k)})" } ?: super.asText(timestamp)

    /**
     * A timestamp [moved] is of a year Oracle's holds none of where its year is: worked out of no timestamp of its own, it
     * fails so by name, where Oracle's failed as it was worked out. Any other Oracle's timestamp holds.
     */
    override fun longYear(timestamp: String) = oracleStatement.worked[timestamp]?.invoke { m, k -> "${movedYear(m, k)} NOT BETWEEN -4712 AND 9999" }

    /**
     * Of the days since 1970-01-01, a Thursday, of the timestamp [cycled] reads, as a cycle is a whole number of weeks:
     * 2,800,003 is 3 more than a multiple of 7, and keeps any day of its range past 0.
     */
    override fun dayOfWeek(timestamp: String) = cycled(timestamp) { moved, _ -> "(MOD(TRUNC(CAST($moved AS DATE)) - DATE '1970-01-01' + 2800003, 7) + 1)" }

    /**
     * The year and month [months] later, of the date [cycled] reads, by numbers; then the day of the month, or the month's last
     * where it has fewer, by the proleptic Gregorian calendar ([dateOf]), and the time of day with the fraction of a second.
     * `ADD_MONTHS` counted months by Oracle's calendar, which took `2000-02-29` 500 years back to a Julian `1500-02-29` (#779).
     * No months written, a duration of days or seconds alone, leave [timestamp] as it is.
     */
    override fun addMonths(timestamp: String, months: String) = if (NO_MONTHS.matches(months)) timestamp else moved { body ->
        shared(listOf(timestamp, months)) { (t, m) ->
            cycled(t) { moved, cycles ->
                shared(listOf("(${movedYear(moved, cycles)} * 12 + EXTRACT(MONTH FROM $moved) - 1 + $m)", "EXTRACT(DAY FROM $moved)")) { (n, d) ->
                    shared(listOf("FLOOR($n / 12)")) { (y) ->
                        shared(listOf("($n - 12 * $y + 1)")) { (month) ->
                            dateOf(y, month, "LEAST($d, ${daysIn(y, month)})", "($moved - CAST(TRUNC(CAST($moved AS DATE)) AS TIMESTAMP))")(body)
                        }
                    }
                }
            }
        }
    }

    /**
     * [timestamp] moved ([movedOrOwn]) the days and seconds later, and then by whole cycles back into 2000 to 2399, or a day
     * about, its cycles that many more: so Oracle adds to and works out no timestamp but one from 1600 on, whatever the
     * days. A timestamp from 1600 on and days and seconds the statement writes that leave it from 1600 on ([daysPast1600]),
     * as any none below 0 do, are added as they are, the sum from 1600 on too.
     */
    override fun addTime(timestamp: String, days: String, seconds: String): String {
        val past = if (!from1600(timestamp)) null else least(days)?.let { d -> least(seconds)?.let { s -> floor(daysPast1600(timestamp) + d + s / 86400).toLong() } }
        if (past != null && past >= 0) {
            return noted(split(days, seconds) { d, s -> "($timestamp + (NUMTODSINTERVAL($d, 'DAY') + NUMTODSINTERVAL($s, 'SECOND')))" }, past)
        }
        return moved { body ->
            movedOrOwn(timestamp) { m, k ->
                split(days, seconds) { days, s ->
                    shared(listOf(days)) { (d) ->
                        shared(listOf("FLOOR((TRUNC(CAST($m AS DATE)) - DATE '2000-01-01' + $d) / $CYCLE)")) { (q) ->
                            body("($m + (NUMTODSINTERVAL($d - $CYCLE * $q, 'DAY') + NUMTODSINTERVAL($s, 'SECOND')))", if (k == "0") q else "($k + $q)")
                        }
                    }
                }
            }
        }
    }

    /**
     * The least the number [n] is, where the statement writes it ([WRITTEN]): of a date's seconds ([DATE_SECONDS]), which are
     * the seconds written or their whole days, toward 0, the seconds written where below 0, else 0. Null where only the store
     * can tell.
     */
    private fun least(n: String): Double? {
        fun value(match: MatchResult, from: Int) = (match.groupValues[from].ifEmpty { match.groupValues[from + 1] }).toDouble() * (if (match.groupValues[1] == "-") -1 else 1)
        WRITTEN.matchEntire(n)?.let { return value(it, 2) }
        return DATE_SECONDS.matchEntire(n)?.takeIf { it.groupValues[2] + it.groupValues[3] == it.groupValues[4] + it.groupValues[5] }?.let { minOf(value(it, 4), 0.0) }
    }

    /**
     * [body] of the whole days of the seconds added with [days], and the seconds left, under a day: `NUMTODSINTERVAL` of seconds
     * past some ten digits fails (ORA-01873), so `datetime.fromepoch(62167219201, 0)` failed (#769). A number written under 10^9
     * seconds is given as it is, and one past it split as written, bound to no name.
     */
    private fun split(days: String, seconds: String, body: (days: String, seconds: String) -> String): String {
        val written = seconds.toDoubleOrNull()
        fun whole(s: String) = body("$days + FLOOR($s / 86400)", "$s - 86400 * FLOOR($s / 86400)")
        return when {
            written == null -> shared(listOf(seconds)) { (s) -> whole(s) }
            abs(written) < 1e9 -> body(days, seconds)
            else -> whole(seconds)
        }
    }

    /** [calendarMonths], of the dates [cycled] reads and the time of day written to the microsecond ([clockOf]). */
    override fun monthsBetween(from: String, to: String) = calendarMonths(from, to) { t -> clockOf(t) { c -> "TO_CHAR($c, 'HH24MISSFF6')" } }

    /**
     * The time from [from] to [to]: of two from 1600 on, the interval between them; else the interval between the two moved
     * ([movedOrOwn]), and the days of the cycles between them.
     */
    override fun secondsBetween(from: String, to: String): String {
        fun seconds(interval: String) =
            "(EXTRACT(DAY FROM $interval) * 86400 + EXTRACT(HOUR FROM $interval) * 3600 + EXTRACT(MINUTE FROM $interval) * 60 + EXTRACT(SECOND FROM $interval))"
        if (from1600(from) && from1600(to)) return shared(listOf(from, to)) { (f, t) -> seconds("($t - $f)") }
        return movedOrOwn(from) { f, fromCycles ->
            movedOrOwn(to) { t, toCycles -> "(${seconds("($t - $f)")} + ($toCycles - $fromCycles) * ${CYCLE * 86400})" }
        }
    }

    /**
     * `TRUNC` of a date to a format model: `IYYY` is the first day of the ISO week-based year. A year, a quarter, a month and
     * a week, and a day, an hour, a minute, a second and a millisecond, are those of the timestamp [cycled] reads, [moved]
     * by its cycles, or of a timestamp from 1600 on itself. A millennium, a century and a decade are the first day of the
     * year less its years into the span (see [YEARS_OF]).
     */
    override fun truncate(unit: String, timestamp: String): String? {
        val dated = mapOf("year" to "YYYY", "weekYear" to "IYYY", "quarter" to "Q", "month" to "MM", "week" to "IW")[unit]
        val timed = mapOf("day" to "DD", "hour" to "HH24", "minute" to "MI")[unit]
        val cut: ((String) -> String)? = when {
            dated != null -> { t -> "CAST(TRUNC(CAST($t AS DATE), '$dated') AS TIMESTAMP)" }
            timed != null -> { t -> "CAST(TRUNC(CAST($t AS DATE), '$timed') AS TIMESTAMP)" }
            unit == "second" -> { t -> "CAST(CAST($t AS DATE) AS TIMESTAMP)" }
            unit == "millisecond" -> { t -> "TO_TIMESTAMP(TO_CHAR($t, 'SYYYY-MM-DD HH24:MI:SS.FF3'), 'SYYYY-MM-DD HH24:MI:SS.FF3')" }
            unit == "microsecond" -> { t -> t }
            else -> null
        }
        return when {
            cut == null && unit !in YEARS_OF -> null
            // Asked whether the unit is one at all.
            timestamp == "NULL" -> "NULL"
            unit in YEARS_OF -> moved { body -> shared(listOf(year(timestamp))) { (y) -> dateOf("($y - MOD($y, ${YEARS_OF.getValue(unit)}))", "1", "1")(body) } }
            from1600(timestamp) -> cut!!(timestamp).also { oracleStatement.readFrom1600 += it }
            unit == "microsecond" -> timestamp
            else -> moved { body -> cycled(timestamp) { moved, cycles -> body(cut!!(moved), cycles!!) } }
        }
    }

    /** The moment the ISO 8601 text [text] writes, as Oracle reads it out of JSON, as [type]. */
    private fun iso(text: String, type: String) = "JSON_VALUE(JSON_SCALAR($text), '\$' RETURNING $type)"

    companion object {
        /** The clock as the query that reads it starts, in UTC. */
        const val CLOCK = "CAST(SYS_EXTRACT_UTC(SYSTIMESTAMP) AS TIMESTAMP)"

        /** The variable a block reads [CLOCK] into as it starts. */
        const val NOW = "cy_now"

        /** `2000-01-01`, the moment a timestamp's cycles are counted from. */
        private const val Y2000 = "TIMESTAMP '2000-01-01 00:00:00'"

        /** A number the statement writes, of its sign, as [Temporals] writes a duration's days or seconds: see [least]. */
        private const val NUMBER = """(?:TO_NUMBER\('(-?[0-9]+(?:\.[0-9]+)?)'\)|(-?[0-9]+(?:\.[0-9]+)?))"""

        /** A number of days or seconds the statement writes: see [least]. */
        private val WRITTEN = Regex("""(-?)\(*$NUMBER\)*""")

        /** A date's seconds of a duration the statement writes, its whole days or its seconds as they are: see [least]. */
        private val DATE_SECONDS = Regex("""(-?)\(CASE WHEN [^']* THEN TRUNC\($NUMBER / 86400\) \* 86400 ELSE $NUMBER END\)""")

        /** A number of months the statement writes as none: see [addMonths]. */
        private val NO_MONTHS = Regex("""-?\(*(TO_NUMBER\('0'\)|0)\)*""")

        /** A SQL text literal, as a duration the statement writes is. */
        private val QUOTED = Regex("""'(?:[^']|'')*'""")

        /** The days of the Gregorian calendar's 400-year cycle: 20,871 weeks. */
        const val CYCLE = 146097L

        /**
         * Years added to one before a year's place in the 400-year cycle is taken, so that it is a remainder of a number above 0
         * for every year Cypher has, from -999,999,999: Oracle's `MOD` of a number below 0 is below 0, so a year before Oracle's
         * first, read from a text as the statement runs or worked out, lifted by too few was moved 400 years off. A whole number
         * of cycles, [CYCLES_BELOW], so the year from 2000 to 2399 of the same place is 2000 more than that remainder, and the
         * year itself that many cycles less [CYCLES_BELOW] before it.
         */
        const val YEARS_BELOW = 1_000_000_000L

        /** [YEARS_BELOW]'s cycles, and the 5 from the year 0 to 2000. */
        const val CYCLES_BELOW = 2_500_005L

        /** An ISO 8601 text of a date or a moment written in the statement: its year, and what follows it. */
        private val LITERAL_YEAR = Regex("'(-?[0-9]{4})(-[0-9]{2}-[0-9]{2}[^']*)'")
    }
}
