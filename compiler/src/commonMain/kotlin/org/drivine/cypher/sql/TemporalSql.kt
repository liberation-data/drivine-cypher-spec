package org.drivine.cypher.sql

/**
 * A store's SQL for temporal values, which [Temporals] works openCypher's out of. Its texts and timestamps are
 * SQL: a text is a value's ISO 8601 text, a timestamp a SQL timestamp of no zone, a number a SQL number.
 * [shared] is the compiler's: a value it is given is written once where it is read more than once.
 */
abstract class TemporalSql(protected val shared: (List<String>, (List<String>) -> String) -> String) {

    /** The wall clock the text [text] of [kind] reads, an offset it has left out: a date at its midnight, a time of day on 1970-01-01. */
    abstract fun local(text: String, kind: Temporal): String

    /** The moment the text [text] of [kind] is, in UTC; for a kind of no zone, the wall clock it reads. */
    abstract fun utc(text: String, kind: Temporal): String

    /**
     * The wall clock, at the offset of [offsetSeconds] (a SQL number), of the moment the datetime text [text] is: what
     * `duration.between` counts two datetimes' months and days on (drivine-cypher-spec#876). The moment at UTC moved by the
     * seconds, here.
     */
    open fun atOffset(text: String, offsetSeconds: String): String = addTime(utc(text, Temporal.DATE_TIME), "0", offsetSeconds)

    /** The moment the statement runs, in UTC. */
    abstract val now: String

    /** Whether the text [text] matches the regular expression [pattern], a SQL text. */
    abstract fun matches(text: String, pattern: String): String

    /** The text the group [group] of the regular expression [pattern] matches in [text]: null where it matches none. */
    abstract fun group(text: String, pattern: String, group: Int): String

    /**
     * The regular expression [pattern], one of [Temporal]'s or of an offset's, as [matches], [group] and [replace] are given it on this store:
     * as it is, where `^` is the text's start and `$` its end, as Postgres reads them. Oracle's `$` matches before a line
     * break that ends the text too: [whole] writes a test of the whole of a text.
     */
    open fun regex(pattern: String): String = pattern

    /**
     * [pattern], which ends with `$`, as [regex] writes it, ending at the text's end alone: a test of the whole of a text, as
     * of a time zone or of a text's kind read as the statement runs. Oracle's `$` matches before a line break that ends the
     * text too, where `'+01:00\n'` read as an offset gave a value that Neo4j fails (liberation-data/drivine-cypher-spec#1045),
     * and `'2020-01-01\n'` read as a date gave one (#1051).
     */
    open fun whole(pattern: String): String = regex(pattern)

    /** The text [text] as a number: null where it is null or empty. */
    abstract fun number(text: String): String

    /** The timestamp [timestamp] as a text of one width, `2024-03-15T10:30:00.000000`, which orders as the timestamps do. */
    abstract fun sortable(timestamp: String): String

    /** The microseconds of the second of the timestamp [timestamp], as six digits. */
    abstract fun micros(timestamp: String): String

    /** The time of day of the timestamp [timestamp] to the second, `10:30:00`. */
    open fun clock(timestamp: String): String = "$toChar($timestamp, 'HH24:MI:SS')"

    /** Whether the timestamp [timestamp] is not null, a SQL condition. */
    open fun present(timestamp: String): String = "$timestamp IS NOT NULL"

    /** The timestamp [timestamp] as text of the store's [textType], as a refusal names it. */
    open fun asText(timestamp: String): String = "CAST($timestamp AS $textType)"

    /**
     * Where the store binds [value], which the compiler binds in a subquery, in two steps: the column of the first step, and
     * the columns of the second, of the first's name. Null where it binds it as it is, as a store that holds a timestamp as
     * SQL's does (see Oracle's).
     */
    open fun stepped(value: String): Pair<String, (String) -> List<String>>? = null

    /** The SQL the subquery's body reads [value] by, of the names [names] of its columns: see [stepped]. */
    open fun named(value: String, names: List<String>): String = names.single()

    /**
     * The timestamp a `CASE` [case] writes of timestamps, each its argument's: as it writes it, where the store holds a
     * timestamp as SQL's (see Oracle's).
     */
    open fun case(case: ((String) -> String) -> String): String = case { it }

    /** The text [text] the compiler writes of the timestamp [timestamp]: as it is, where the store reads every text alike (see Oracle's). */
    open fun textOf(timestamp: String, text: String): String = text

    /**
     * The text [text] the compiler writes of fields of the timestamp [timestamp] in its own year, whatever its month, day and time of
     * day, and of six fraction digits at most: as it is, where the store reads every text alike (see Oracle's).
     */
    open fun sameYear(timestamp: String, text: String): String = text

    /**
     * Whether `duration.between` of a value whose kind only the store knows reads each side as one text first, of its kind and
     * the other's, and that text as one timestamp: so a store whose read of a timestamp is long reads it once a side, not
     * once for each pair of kinds (see Oracle's). Elsewhere each pair's side is read as a timestamp of its own.
     */
    open val readsSidesOnce: Boolean = false

    /** The subquery [subquery], which gives [value] of the names it binds: as it is (see Oracle's). */
    open fun subquery(value: String, subquery: String): String = subquery

    /** The SQL literal the compiler bound to the name [name], where the store reads it as the literal (see Oracle's): else null. */
    open fun boundLiteral(name: String): String? = null

    /** Whether the timestamp [x] is later than [y], a SQL condition. */
    open fun later(x: String, y: String): String = "$x > $y"

    /** The ISO day of the week of [timestamp], from 1 for Monday to 7. */
    abstract fun dayOfWeek(timestamp: String): String

    /** The ISO week of [timestamp], from 1 to 53. */
    open fun week(timestamp: String): String = number("$toChar($timestamp, 'IW')")

    /** The day of the year of [timestamp], from 1. */
    open fun ordinalDay(timestamp: String): String = number("$toChar($timestamp, 'DDD')")

    /** The day of the quarter of [timestamp], from 1. */
    open fun dayOfQuarter(timestamp: String): String = "(${ordinalDay(timestamp)} - ${ordinalDay(truncate("quarter", timestamp)!!)} + 1)"

    /** [timestamp] [months] later, a day past the month's end its last day. */
    abstract fun addMonths(timestamp: String, months: String): String

    /** [timestamp] [days] and [seconds] later, numbers each. Where the store's time is [exactTime], [seconds] is whole. */
    abstract fun addTime(timestamp: String, days: String, seconds: String): String

    /**
     * Whether the store works out time in whole numbers alone (SQLite, whose functions Drivine registers): a duration
     * added as whole seconds and nanoseconds ([addExactTime]), the time between two timestamps as whole seconds and the
     * nanoseconds past them ([exactBetween]), and a clock's seconds as nanoseconds ([nanosOfMinute]). [Temporals] then
     * never reads a float of seconds, which loses the fraction's last digits in binary (`22.14199996`, drivine4j#418),
     * and never a count of nanoseconds, which a 64-bit integer holds for only ±292 years. A store with SQL's own
     * arithmetic of exact decimals (Postgres, Oracle) works out [secondsBetween] and `extract(SECOND)` instead.
     */
    open val exactTime: Boolean = false

    /**
     * Whether the store's [local] and [utc] of a text with more than six digits of a second cut it to the microsecond, as
     * SQLite's host function does, and not round it, as Postgres's and Oracle's casts do: then [Temporals] needn't cut the
     * text first (drivine-cypher-spec#246).
     */
    open val cutsPastMicros: Boolean = false

    /**
     * Whether a moment moved by a duration the statement writes, later or with [sign] -1 earlier, has a branch of its own for an
     * ordinary text ([knownAd]), as a field read has: where the SQL of several moves has room for it, as Postgres's has
     * (drivine-cypher-spec#449), and where the branch reads the moment as it is (see Oracle's).
     */
    open fun movesKnownAd(sign: Int): Boolean = false

    /** Where [exactTime]: [timestamp] [days], [seconds] and [nanos] later, whole numbers each, the nanoseconds any number of them. */
    open fun addExactTime(timestamp: String, days: String, seconds: String, nanos: String): String =
        throw UnsupportedOperationException("This store adds a number of seconds: see addTime.")

    /**
     * Where [exactTime]: the whole seconds from [from] to [to], floored, and the nanoseconds past them, from 0 to
     * 999,999,999, whole numbers each, so their sum is the exact time between them.
     */
    open fun exactBetween(from: String, to: String): Pair<String, String> =
        throw UnsupportedOperationException("This store works out the seconds between two timestamps: see secondsBetween.")

    /** Where [exactTime]: the nanoseconds of the minute of [timestamp], its seconds and their fraction, a whole number. */
    open fun nanosOfMinute(timestamp: String): String =
        throw UnsupportedOperationException("This store extracts a timestamp's SECOND: see extract.")

    /** The whole months from [from] to [to], as a calendar counts them: negative where [to] is before. */
    abstract fun monthsBetween(from: String, to: String): String

    /**
     * [monthsBetween] as java.time's `LocalDateTime.until` counts them, and so Neo4j: the months between the calendar months,
     * less one where [to]'s day and time of the month are short of [from]'s ([clock] writes a timestamp's time of day as a
     * text that sorts as it does). And one more where [to] is the first of a month at an earlier time of day than [from]'s:
     * java.time takes it a day back, to the last of the month before, and where that month is shorter than [from]'s day, that
     * month is not whole either (Jan 31 23:00 to Mar 1 01:00 is no month; drivine-cypher-spec#897). Backward, alike, of [to]
     * on the last of its month, at a later time of day. Worked out of the years, months and days, with no timestamp moved.
     */
    protected fun calendarMonths(from: String, to: String, clock: (String) -> String): String = shared(listOf(from, to)) { (f, t) ->
        shared(listOf(year(f), extract("MONTH", f), extract("DAY", f), clock(f), year(t), extract("MONTH", t), extract("DAY", t), clock(t))) { v ->
            val (yf, mf, df, cf) = v.take(4)
            val (yt, mt, dt, ct) = v.drop(4)
            val shorter = "($dt < $df OR $dt = $df AND $ct < $cf)"
            val longer = "($dt > $df OR $dt = $df AND $ct > $cf)"
            shared(listOf("(($yt - $yf) * 12 + $mt - $mf)")) { (m) ->
                // The days of the month before [to]'s: December's, 31, before January.
                val before = "CASE WHEN $mt = 1 THEN 31 ELSE ${daysIn(yt, "$mt - 1")} END"
                "($m - CASE WHEN $m > 0 AND $shorter THEN 1 + CASE WHEN $dt = 1 AND $ct < $cf AND $before < $df THEN 1 ELSE 0 END " +
                    "WHEN $m < 0 AND ($longer OR $dt = ${daysIn(yt, mt)} AND $ct > $cf AND $dt < $df) THEN -1 ELSE 0 END)"
            }
        }
    }

    /** The seconds from [from] to [to], a fraction of one among them. */
    abstract fun secondsBetween(from: String, to: String): String

    /** [timestamp] truncated to [unit], one of [UNITS], as Neo4j truncates: null for another unit. */
    abstract fun truncate(unit: String, timestamp: String): String?

    /** The name of the function that writes a timestamp or a number as text in a pattern (`'YYYY-MM-DD'`, `'FM0000'`), as Postgres's and Oracle's `to_char` does. */
    open val toChar = "to_char"

    /** The name of the function that cuts a number's fraction off, as `TRUNC` does. */
    open val trunc = "TRUNC"

    /**
     * The number [number] as one [trunc] keeps exact, and the sums it is in with it: see [Temporals.text]. Postgres's `TRUNC` of
     * a whole number is of double precision, its preferred number type, which keeps 15 digits or so (#498).
     */
    open fun exact(number: String) = number

    /** [number] rounded half away from zero to [places] places, a number of the store's: see [Temporals.text]. */
    open fun round(number: String, places: Int) = "ROUND($number, $places)"

    /** The number [number] rounded down to a whole number, as `FLOOR` does. */
    open fun floor(number: String) = "FLOOR($number)"

    /** The timestamp of the epoch, 1970-01-01 at midnight. */
    open val epoch = "TIMESTAMP '1970-01-01 00:00:00'"

    /** [dividend] divided by [divisor], numbers each, with its fraction kept where both are whole numbers. */
    open fun quotient(dividend: String, divisor: String) = "$dividend / $divisor"

    /**
     * The number [number] as the store's IEEE double, nearest it, as Java's `(double)` makes one of a long: a duration scaled
     * by a number is worked out in doubles, as Neo4j works it out (`Temporals.approximated`, #254).
     */
    abstract fun double(number: String): String

    /**
     * The divisor [double], the double of the SQL number [number], where [integral], a SQL condition, says whether it is an
     * integer: an integer zero fails the statement, by the store's division of a number by zero, as Neo4j fails one (`/ by
     * zero`); a float zero is a double still, which a part is divided by as Java divides doubles ([quotientOfDoubles]), as Neo4j's
     * `DurationValue.div` divides by it. SQLite never divides here: it scales a duration by its host function
     * (`SqliteCypherCompiler.scaled`), which does the same.
     */
    open fun doubleDivisor(double: String, number: String, integral: String): String = "CASE WHEN $integral THEN ${double("$number + 0 / $number")} ELSE $double END"

    /**
     * The double [dividend] divided by the double [divisor] as Java divides doubles, IEEE's: by zero an infinity of the
     * dividend's sign, or NaN for zero or NaN. As the store divides doubles, where it does so (Oracle's `BINARY_DOUBLE`).
     */
    open fun quotientOfDoubles(dividend: String, divisor: String) = "($dividend / $divisor)"

    /**
     * Whether the double [double] passes a Long, as Java's `safeDoubleToLong` tells it in Neo4j: past 2^63 or below its negative;
     * an infinity does, and NaN, which Java compares as no number, doesn't. A store that orders NaN past every number, as
     * Postgres's and Oracle's do, tests for it.
     */
    open fun pastLong(double: String) = "$double > $TWO_TO_63 OR $double < -$TWO_TO_63"

    /**
     * Whether the double [double] is NaN, which Neo4j 2026.11.0's `safeDoubleToLong` fails as no Long, where 2026.10.1 made it
     * 0 (liberation-data/drivine-cypher-spec#899): as IEEE compares NaN, unequal to itself. A store that holds NaN equal to
     * itself, as Postgres's and Oracle's do, tests for it.
     */
    open fun nanDouble(double: String) = "$double <> $double"

    /** The whole number [n] as a double literal of the store's. */
    abstract fun doubleOf(n: Long): String

    /** The double [double] cut toward zero, a double still, as Java's `(long)` cuts one. */
    abstract fun truncDouble(double: String): String

    /**
     * The whole double [double], cut already ([truncDouble]), as a number of the store's exact type, as Java's `(long)` makes
     * one: past a Long, the Long nearest it, not a failure (the statement fails such a part by name, `Temporals.approximated`),
     * and NaN 0.
     */
    abstract fun wholeOfDouble(double: String): String

    /** The field [field] (`YEAR`, `MONTH`, `DAY`, `HOUR`, `MINUTE`, `SECOND` with its fraction) of the timestamp [timestamp], a number. */
    open fun extract(field: String, timestamp: String) = "EXTRACT($field FROM $timestamp)"

    /**
     * Whether the store numbers a year BC from -1, with no year 0, as Postgres and Oracle do, where Cypher numbers years
     * astronomically: 0 for 1 BC and -44 for 45 BC. Where it does, a year before 1 is one more than the store's.
     */
    open val numbersBcFromOne = true

    /**
     * Where [kind] has a date, the regular expression for a text of it that the store reads as it is, as ISO 8601 writes it,
     * where [knownAd] is told so: [Temporal.adPattern], of a year from 1000 on. Null for a kind of no date.
     */
    open fun adPattern(kind: Temporal): String? = kind.adPattern

    /** The test of a tag's canonical text [text] that its year opens with the digits [adPattern] takes: the first not 0. */
    open fun adYear(text: String): String = "SUBSTR($text, 1, 1) IN ('1', '2', '3', '4', '5', '6', '7', '8', '9')"

    /**
     * Whether a truncation to [unit] of a value [knownAd] is one the store reads and writes as it is too ([asAd]): of a year
     * after 0, as every unit's of a year from 1000 on is.
     */
    open fun truncatesAd(unit: String): Boolean = true

    /**
     * Whether the timestamp [timestamp] is of a year the store's text can't write, a SQL condition: such a moment fails by name
     * where its text is written (#263). Null where the store's timestamp holds no such year, as Oracle's, which fails as the
     * year is worked out: but Oracle's of a moment moved into 2000 to 2399 (#779) is a year of numbers, tested so.
     */
    open fun longYear(timestamp: String): String? = null

    /** The first year, as Cypher numbers it, the store's timestamp holds: a value made of fields of one before it fails by name (#263). */
    open val firstYear = -9999

    /** The store's type of a text a number or a timestamp is cast to, as a refusal of a year it doesn't hold names it. */
    open val textType = "VARCHAR(40)"

    /**
     * Where [exactTime], a condition that fails the statement by name where the duration text [text] is longer than a duration
     * can be (`Temporals.pastLongLength`), and is false otherwise, worked out exactly: the store's whole numbers overflow to
     * floats past a Long, so its SQL can't tell such a length exactly (#498). Null where the store's numbers hold it.
     */
    open fun durationHeld(text: String): String? = null

    /**
     * Where [exactTime], the duration text of the fields [fields], SQL numbers each by Cypher's names (`years`, `months`, `weeks`,
     * `days`, `hours`…), worked out exactly, failing by name where its length passes a Long (`Temporals.PAST_LONG`): the store's
     * whole numbers overflow to floats past one, so its SQL can't work out a field at either end of one (#498). Null where the
     * store's numbers hold it.
     */
    open fun durationOfFields(fields: Map<String, String>): String? = null

    /**
     * The year of [timestamp], a number, as Cypher numbers it: the store's own, where it numbers years so. A store that
     * [numbersBcFromOne] gives its own (Postgres's, Oracle's).
     */
    open fun year(timestamp: String): String = extract("YEAR", timestamp)

    /**
     * The year of the ISO 8601 text [text] of [kind], a date or a moment, a number, read off the text: the digits before
     * its month, with their sign, are the year as Cypher numbers it, so the text needs no [era] nor a cast to give it.
     * Null for a time of day, and where the store reads the year off the timestamp, as it numbers years so already.
     */
    open fun textYear(text: String, kind: Temporal): String? = null

    /** The year of the ISO week of [timestamp], a number, as Cypher numbers a year: a store that [numbersBcFromOne] gives its own. */
    open fun weekYear(timestamp: String): String = number("$toChar($timestamp, 'IYYY')")

    /**
     * The date of [timestamp] as ISO 8601 writes it, `2024-03-15`, followed by the `to_char` pattern [then]: its year as
     * Cypher numbers it, `0000` for 1 BC and `-0044` for 45 BC. A store's own, and its [era], read their operand twice at
     * most: a value an aggregate's argument reads is bound nowhere, and is written out again wherever it is read.
     */
    open fun date(timestamp: String, then: String = ""): String = "$toChar($timestamp, 'YYYY-MM-DD$then')"

    /**
     * The ISO 8601 text [text] of a date or a moment, its year numbered as Cypher numbers it, as the store reads one:
     * itself, where the store numbers years so too, or the year is after 0. A store's own reads [text] more than once, so
     * binds it with [shared]: written out twice, a text that is itself a truncation or a value made of fields tripled the statement.
     */
    open fun era(text: String): String = text

    /** The texts [knownAd] has been told are AD, where the SQL it writes reads them. */
    private val ad = ArrayList<String>()

    /** Whether [eraOf] has read a text [knownAd] was told is AD, since the [knownAd] it is in began. */
    private var readAd = false

    /**
     * The SQL [block] writes, reading each of [texts] as a text of a year from 1000 on, as a store reads ISO 8601: where a
     * test the statement makes first, a kind's [Temporal.adPattern], has told it so. [eraOf] then reads such a text as it
     * is, so an ordinary date costs neither [era]'s rewrite nor its test. And whether it read one so: where it did not, the
     * SQL is what [block] writes anyway.
     */
    fun knownAd(texts: List<String>, block: () -> String): Pair<String, Boolean> {
        val outer = readAd
        readAd = false
        ad += texts
        try {
            val sql = block()
            return sql to readAd
        } finally {
            repeat(texts.size) { ad.removeAt(ad.lastIndex) }
            readAd = outer || readAd
        }
    }

    /** Whether [text] is [knownAd] where the SQL being written reads it, which it then reads as a store reads ISO 8601. */
    fun readsAd(text: String): Boolean = (text in ad).also { if (it) readAd = true }

    /**
     * The SQL [block] writes, each of [derived] [knownAd] in it where [of] is: a value worked out of [of] whose year is after 0
     * where [of]'s is from 1000 on, as a truncation's, or [of] itself bound to a name. Not always from 1000 on itself (the
     * week-based year of `1000-01-01` starts on `0999-12-30`), but a store writes and reads every year after 0 as ISO 8601 does.
     */
    fun asAd(of: String, derived: List<String>, block: () -> String): String = if (readsAd(of)) knownAd(derived, block).first else block()

    /** [era] of [text], [unzoned] first where [zoned]: [text] as it is where it is [knownAd]. */
    protected fun eraOf(text: String, zoned: Boolean = false): String {
        val local = if (zoned) unzoned(text) else text
        return if (readsAd(text)) local else era(local)
    }

    /**
     * [bc], what a store reads or writes [value] as where its year may be BC, where [test], a cheap test of [value], says it
     * may be; and [ad], how it reads or writes an ordinary one, otherwise, so an ordinary date costs [test] and no more.
     * A long [value] is one written out where it is read, as in an aggregate's argument, which binds nothing: then [bc]
     * alone, which reads it twice where the test reads it four times, so a value read again and again doubles at each
     * reading, not quadruples. A [value] that reads one the compiler bound in a subquery ([BOUND]) is one it worked out,
     * not one read from the store, and is not tested either: Oracle plans a statement whose subqueries test such values a
     * great deal slower (the min and max of a list of moments worked out item by item took 12 seconds to plan, 4 without).
     * A [value] [knownAd] is [ad] alone.
     */
    protected fun bcOnly(value: String, test: String, bc: String, ad: String = value) = when {
        readsAd(value) -> ad
        value.length > GUARDED_UP_TO || value == "NULL" || BOUND.containsMatchIn(value) -> bc
        else -> "CASE WHEN $test THEN $bc ELSE $ad END"
    }

    // ----- The sort key's text and integer arithmetic: see [Temporals.sortKey] -----

    /**
     * The sort key of the canonical text [text] of [kind] as a function the store keeps works it out, the same as
     * [Temporals.sortKey]'s SQL: null where the store keeps none, and the SQL is written inline.
     */
    open fun storedKey(text: String, kind: Temporal): String? = null

    /** As [storedKey], of a value whose kind's word the SQL [kind] gives: null where the store keeps no such function. */
    open fun storedKeyOf(text: String, kind: String): String? = null

    /** As [storedKeyOf], where a comparison or an order reads the key: a store may cut it from the text where it can. */
    open fun comparedKeyOf(text: String, kind: String): String? = storedKeyOf(text, kind)

    /** The whole number the text [text] of digits, signed or not, is, as a 64-bit integer. */
    open fun integer(text: String) = "CAST($text AS INTEGER)"

    /** The place of the first [char], a one-character SQL text, in [text], from 1: 0 where it has none. */
    open fun position(text: String, char: String) = "INSTR($text, $char)"

    /** The whole number [n], at least 0, as the text of its digits, `0`s before them to make [width]. */
    abstract fun digits(n: String, width: Int): String

    /** The remainder of the whole numbers [a] by [b], of [a]'s sign. */
    open fun mod(a: String, b: String) = "MOD($a, $b)"

    /**
     * Whether the store reads the text of a date of no such day (`2024-02-31`) as null, not failing: so a value made of fields
     * tests its day against its month's last itself ([Temporals.of]), as Neo4j fails it (drivine-cypher-spec#882).
     */
    open val readsBadDatesAsNull: Boolean = false

    /** The days of the month [month] of the year [year], SQL numbers each, by the proleptic Gregorian calendar. */
    fun daysIn(year: String, month: String) = "CASE WHEN $month IN (4, 6, 9, 11) THEN 30 WHEN $month = 2 THEN CASE WHEN ${mod(year, "4")} = 0 AND " +
        "(${mod(year, "100")} <> 0 OR ${mod(year, "400")} = 0) THEN 29 ELSE 28 END ELSE 31 END"

    /**
     * The text [text] of one of [kinds], read so that the store's [local] or [utc] of it fails by name where its fraction of a
     * second goes past the microsecond, the text written once (drivine4j#421); null where the store can't, and [Temporals]
     * tests it first, which writes it out twice where nothing binds it.
     */
    open fun heldMicros(text: String, kinds: List<Temporal>): String? = null


    /**
     * [text], or where its fraction of a second goes past the microsecond, the text with [SUB_MICRO_WRITTEN] in place of its
     * nanoseconds, the text written once: for a store whose read of a text that is no temporal value fails, quoting the text,
     * so the failure names why (drivine4j#421). A text read as it is is unchanged. The words are few, as a statement that
     * reads a value beside a walk writes them in each copy of it.
     */
    protected fun microsWritten(text: String) = replace(text, "'([.][0-9]{6})[0-9]{0,2}[1-9][0-9]*'", "'\\1 $SUB_MICRO_WRITTEN'")

    /** What [microsWritten] writes in place of a nanosecond past the microsecond. */
    protected val SUB_MICRO_WRITTEN = "past the microsecond (drivine4j#421)"

    /** The whole quotient of the whole numbers [a], at least 0, by [b]. */
    abstract fun div(a: String, b: String): String

    /**
     * [a] divided by [b] and cut toward zero, [a] a number of any places: a duration's seconds by an hour's or a minute's. A
     * store whose division rounds its quotient to fewer places than [a] holds works it out otherwise: see Postgres's.
     */
    open fun truncatedQuotient(a: String, b: String) = "$trunc($a / $b)"

    /** The text [text] with every match of [pattern], a SQL text, replaced by [replacement]. */
    open fun replace(text: String, pattern: String, replacement: String) = "REGEXP_REPLACE($text, $pattern, $replacement)"

    /**
     * The text of the moment in a time zone by name [moment], a SQL text, moved by the duration text [duration], later or with
     * [sign] -1 earlier, as Neo4j moves one (#255): its months and days on its wall clock, resolved in the zone, its time on its
     * instant. Null on a store that holds no moment in a zone by name yet.
     */
    open fun zonedMoved(moment: String, duration: String, sign: Int): String? = null

    /**
     * Whether the store holds a moment in a time zone by name (#255): its tag's `z`, read with its text, and a moment's text
     * with the zone after its offset. Where it doesn't, every statement compiles as it did before zones, byte for byte.
     */
    open val zonesHeld: Boolean = false

    /**
     * The id of the time zone by name the SQL text [zone] names, as the module's zones write it, null where it names none: on a
     * store that holds the zones' names alone, SQLite's host. Null on one that holds none, which tests a zone's name by
     * [Temporal.ZONE_NAME_SHAPE] alone (liberation-data/drivine-cypher-spec#1044).
     */
    open fun zoneId(zone: String): String? = null

    /** The time zone by name [zone], a SQL text, as a moment's text writes it after its offset: `[Europe/Stockholm]` (#255). */
    open fun bracketed(zone: String): String = "('[' || $zone || ']')"

    /**
     * The canonical text of the moment the SQL text [text] writes in a time zone by name, `…[Europe/Stockholm]`, its wall clock
     * resolved there as a literal's is, or at the offset [hint], a SQL text, where the zone has it then (#255). Null on a store
     * that holds no moment in a zone by name yet.
     */
    open fun zonedAt(text: String, hint: String? = null): String? = null

    /** The canonical text of the moment [text] at the same instant in the time zone by name [zone], a SQL text (#255): null as [zonedAt]. */
    open fun zonedIn(text: String, zone: String): String? = null

    /**
     * The duration text between the moment [from], in a zone by name, and the moment [to], counted on [from]'s wall clock in its
     * zone, by [unit] (null for the whole, or `months`, `days` or `seconds`), as Neo4j counts it (#255): null as [zonedAt].
     */
    open fun zonedBetween(from: String, to: String, unit: String?): String? = null

    /** The zoned text [text] without the offset it ends with. */
    fun unzoned(text: String) = replace(text, "'${regex(Temporal.OFFSET)}'", "''")

    companion object {
        /** 2^63, the double Java compares a double with where it is given `Long.MAX_VALUE`: a double past it, or below its negative, passes a Long. */
        internal const val TWO_TO_63 = "9223372036854775808"

        /**
         * The code of `1`: an ISO text whose first character's code is below it starts with `-` or `0`, as one with a year
         * BC does, so a store's [era] rewrites it ([bcOnly]), and reads any other, an ordinary date, as it is.
         */
        const val BC_BELOW = 49

        /** The longest value [bcOnly] tests: as long as the compiler writes a value where it is read, unbound. */
        const val GUARDED_UP_TO = 200

        /** A name of a value the compiler binds in a subquery, `sh2.v1`: see `SqlCypherCompiler.bound`. */
        private val BOUND = Regex("\\bsh[0-9]+[.]v")

        /**
         * The units a timestamp truncates to, as Cypher names them, from the longest. The week-based year starts on the
         * Monday of its first ISO week. A timestamp keeps microseconds alone, so cut to them it is the same.
         */
        val UNITS = listOf(
            "millennium", "century", "decade", "year", "weekYear", "quarter", "month", "week", "day", "hour", "minute", "second",
            "millisecond", "microsecond",
        )

        /**
         * The units of many years, and how many: as Neo4j counts them, the year less its years into the span, counted toward
         * zero as Java divides. So 2017's millennium starts in 2000, 1984's century in 1900, and -1234's millennium in -1000.
         */
        val YEARS_OF = mapOf("millennium" to 1000, "century" to 100, "decade" to 10)
    }
}
