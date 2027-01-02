package org.drivine.cypher.host.time

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number
import org.drivine.cypher.host.HostArgs
import org.drivine.cypher.host.HostResult
import org.drivine.cypher.host.SqlType
import org.drivine.cypher.store.SqliteFunctions
import org.drivine.cypher.store.SqliteTimestamps
import org.drivine.cypher.time.CommonZones

/**
 * The body of SQLite's `drivine_zone`: a time zone by name, as Neo4j reads it, through [CommonZones], the IANA database
 * Neo4j's JVM holds (liberation-data/drivine-cypher-spec#255). Compiled SQL calls `at`, `in` and `between`, each worked out of
 * two primitives, the zone's offset at an instant and the instant of a wall clock in the zone, which `offset` and `utc` give
 * on their own, as `id` and `check` give a zone's id and test an offset, for a host's checks (`host.yaml`). Compiled SQL calls `id`
 * too, to tell a time zone read as the statement runs that is no zone from one by name (liberation-data/drivine-cypher-spec#1044):
 * it never fails, of any text.
 *
 * - `id(name)`: the zone's id, as the database writes it, read in any case; a link is its own id. Null where the database
 *   holds no such zone.
 * - `offset(zone, utc)`: the offset, in seconds, the zone is at the moment whose UTC wall clock is the timestamp `utc`.
 * - `utc(zone, local, preferred)`: the UTC wall clock of the moment whose wall clock in the zone is the timestamp `local`,
 *   as `java.time`'s `ZonedDateTime.ofLocal` resolves it, which Neo4j makes and moves a moment in a zone by. Of a wall clock
 *   the zone repeats, `preferred`, an offset in seconds or null, where it is one the wall clock has, else the earlier moment;
 *   of one the zone skips, the wall clock read at the offset before the change, so that its wall clock comes out moved
 *   forward by the gap. A `preferred` the wall clock can't have is passed over, as a moment moved by a day keeps its offset
 *   only where it can.
 * - `at(text, hint)`: the canonical text of the moment [text] writes in a zone by name, `…[Europe/Stockholm]`, with or without its
 *   offset, as a literal's is worked out ([org.drivine.cypher.sql.Temporals.canonical]): its wall clock resolved in the zone as
 *   `utc` resolves it, and an offset it writes checked as `check` checks it. With `hint`, an offset's text, the wall clock is at
 *   it where the zone has it then, as a moment truncated or laid over keeps its offset where it can.
 * - `in(text, zone)`: the canonical text of the moment [text], a moment's text with its offset and maybe a zone, at the same
 *   instant in the zone [zone], as Neo4j moves a moment into another zone (`datetime({datetime: x, timezone: 'Europe/Stockholm'})`).
 * - `between(from, to, unit)`: the duration between the moments [from], in a zone by name, and [to], as Neo4j counts it,
 *   as `ZonedDateTime.until` does: [to] moved into [from]'s zone, the whole months between their wall clocks, then the whole
 *   days, each added to [from] in its zone, then the seconds and nanoseconds between the instants. [unit] null for all of
 *   them, or `months`, `days` or `seconds` alone, as `duration.inMonths`, `inDays` and `inSeconds` count them.
 * - `check(zone, local, offset)`: `offset` where the wall clock `local` has it in the zone; else it fails, as Neo4j fails a
 *   text that writes an offset the zone doesn't have then (`2020-06-01T12:00+05:00[Europe/Stockholm]`, 22003).
 *
 * Null where any argument after the operation but `preferred`, `hint` and `unit` is null. A timestamp is read and written as `drivine_temporal`
 * reads and writes one ([SqliteTimestamps]); a zone that isn't an id the database holds fails, naming it.
 */
internal object HostZone {

    fun zone(args: HostArgs, count: Int, result: HostResult) {
        val operation = if (count > 0) args.text(0) else null
        val required = when (operation) { "utc", "between" -> 3; "at" -> 2; else -> count }
        if ((1 until minOf(count, required)).any { args.isNull(it) }) return result.nullValue()
        fun arg(i: Int): String {
            if (i >= count) throw IllegalArgumentException("${SqliteFunctions.ZONE}('$operation', …) takes $i arguments after the operation, not ${count - 1}.")
            return args.text(i)!!
        }
        fun rules(i: Int): CommonZones.Rules = rulesOf(arg(i))
        fun clock(i: Int): LocalDateTime = try {
            JavaTime.parseDateTime(arg(i).replace(' ', 'T'))
        } catch (e: JavaParseException) {
            throw IllegalArgumentException("'${arg(i)}' is no timestamp: ${e.message}")
        }
        when (operation) {
            "id" -> CommonZones.id(arg(1))?.let { result.text(it) } ?: result.nullValue()
            "offset" -> result.long(rules(1).offsetAt(seconds(clock(2))).toLong())
            "utc" -> {
                val rules = rules(1)
                val local = clock(2)
                val preferred = if (count > 3 && !args.isNull(3)) seconds(args, 3) else null
                result.text(SqliteTimestamps.write(JavaTime.plus(local, -utcOffset(rules, seconds(local), preferred).toLong(), 0)))
            }
            "at" -> {
                // With a preferred offset, `hint`: the wall clock at it where the zone has it then, as `ZonedDateTime.ofLocal` keeps one.
                val hint = if (count > 2 && !args.isNull(2)) arg(2) else null
                val text = arg(1)
                val hinted = hint?.let { offset ->
                    val zone = text.substring(text.lastIndexOf('['))
                    try {
                        org.drivine.cypher.sql.Temporals.canonical(text.substringBeforeLast('[') + offset + zone, org.drivine.cypher.sql.Temporal.DATE_TIME)
                    } catch (e: org.drivine.cypher.time.CommonTime.TemporalException) {
                        null
                    }
                }
                result.text(hinted ?: org.drivine.cypher.sql.Temporals.canonical(text, org.drivine.cypher.sql.Temporal.DATE_TIME)
                    ?: throw IllegalArgumentException("'$text' is no moment in a time zone."))
            }
            "in" -> {
                val rules = rules(2)
                val utc = HostTemporal.utcOf(arg(1))
                val offset = rules.offsetAt(seconds(utc))
                // At the offset the zone has at that instant, which a wall clock the zone repeats needs to keep the instant: without it,
                // it was read as the earlier moment. An offset of seconds, local mean time, is left to be refused as a wall clock's is.
                val at = if (offset % 60 == 0) offsetText(offset) else ""
                result.text(org.drivine.cypher.sql.Temporals.canonical(
                    SqliteTimestamps.write(JavaTime.plus(utc, offset.toLong(), 0)).replace(' ', 'T') + nanosPast(arg(1)) + at + "[${arg(2)}]",
                    org.drivine.cypher.sql.Temporal.DATE_TIME,
                ) ?: throw IllegalArgumentException("'${arg(1)}' is no moment."))
            }
            "between" -> result.text(between(arg(1), arg(2), if (count > 3 && !args.isNull(3)) arg(3) else null))
            "check" -> {
                val offset = seconds(args, 3.also { arg(it) })
                if (offset !in rules(1).validOffsets(seconds(clock(2)))) {
                    throw IllegalArgumentException("The offset ${offsetText(offset)} is none the time zone ${arg(1)} has at that moment, as in Neo4j (22003, numeric value out of range).")
                }
                result.long(offset.toLong())
            }
            else -> throw IllegalArgumentException("${SqliteFunctions.ZONE} takes 'id', 'offset', 'utc', 'at', 'in', 'between' or 'check', not '$operation'.")
        }
    }

    /** The rules of the time zone [name], an id the database holds: else it fails, naming it. */
    fun rulesOf(name: String): CommonZones.Rules =
        CommonZones.rules(name) ?: throw IllegalArgumentException("'$name' is no time zone Drivine knows: the IANA database ${CommonZones.VERSION} holds none of that id.")

    /**
     * The wall clock [wall] resolved in [rules] as `ZonedDateTime.ofLocal` resolves it ([utcOffset]), at [preferred] where it
     * can be, one the zone skips moved forward by the gap; and the offset it is at.
     */
    fun resolved(rules: CommonZones.Rules, wall: LocalDateTime, preferred: Int?): Pair<LocalDateTime, Int> {
        val utc = seconds(wall) - utcOffset(rules, seconds(wall), preferred)
        val offset = rules.offsetAt(utc)
        return JavaTime.plus(wall, utc + offset - seconds(wall), 0) to offset
    }

    /**
     * The offset a wall clock at [local], seconds of the wall clock since 1970-01-01T00:00, is read at in [rules], as
     * `ZonedDateTime.ofLocal` reads it: [preferred] where it is one of its offsets, else the earlier; the offset before the
     * change where the zone skips it.
     */
    fun utcOffset(rules: CommonZones.Rules, local: Long, preferred: Int?): Int {
        val valid = rules.validOffsets(local)
        if (preferred != null && preferred in valid) return preferred
        return valid.firstOrNull() ?: rules.gapAt(local)?.before ?: rules.offsetAt(local)
    }

    /** The argument [i], an offset in seconds, given as an integer or its text. */
    private fun seconds(args: HostArgs, i: Int): Int = if (args.type(i) == SqlType.INTEGER) args.long(i).toInt() else args.text(i)!!.toInt()

    /** `between`'s duration, the canonical text of it, of the moments [from], in a zone by name, and [to], by [unit]. */
    private fun between(from: String, to: String, unit: String?): String {
        val zone = org.drivine.cypher.sql.Temporal.ZONE_REGEX.find(from)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("'$from' is no moment in a time zone by name.")
        val rules = rulesOf(zone)
        val fromUtc = HostTemporal.utcOf(from)
        val toUtc = HostTemporal.utcOf(to)
        fun inZone(utc: LocalDateTime) = JavaTime.plus(utc, rules.offsetAt(seconds(utc)).toLong(), 0)
        val fromLocal = inZone(fromUtc)
        val toLocal = inZone(toUtc)
        fun instantsBetween(a: LocalDateTime, b: LocalDateTime) = JavaTime.between(a, b)
        fun duration(months: Long = 0, days: Long = 0, secondsAndNanos: Pair<Long, Long> = 0L to 0L) = org.drivine.cypher.sql.Temporals.durationOfFields(
            mapOf(
                "months" to com.ionspin.kotlin.bignum.decimal.BigDecimal.fromLong(months),
                "days" to com.ionspin.kotlin.bignum.decimal.BigDecimal.fromLong(days),
                "seconds" to com.ionspin.kotlin.bignum.decimal.BigDecimal.fromLong(secondsAndNanos.first),
                "nanoseconds" to com.ionspin.kotlin.bignum.decimal.BigDecimal.fromLong(secondsAndNanos.second),
            ),
        )
        return when (unit) {
            "seconds" -> duration(secondsAndNanos = instantsBetween(fromUtc, toUtc))
            "months" -> duration(months = JavaTime.monthsBetween(fromLocal, toLocal))
            "days" -> duration(days = daysUntil(fromLocal, toLocal))
            else -> {
                var offset = rules.offsetAt(seconds(fromUtc))
                fun resolved(wall: LocalDateTime): LocalDateTime = HostZone.resolved(rules, wall, offset).let { (moved, now) -> offset = now; moved }
                val months = JavaTime.monthsBetween(fromLocal, toLocal)
                val afterMonths = if (months == 0L) fromLocal else resolved(LocalDateTime(JavaTime.plusMonths(fromLocal.date, months), fromLocal.time))
                val days = daysUntil(afterMonths, toLocal)
                val afterDays = if (days == 0L) afterMonths else resolved(LocalDateTime(JavaTime.plusDays(afterMonths.date, days), afterMonths.time))
                duration(months, days, instantsBetween(JavaTime.plus(afterDays, -offset.toLong(), 0), toUtc))
            }
        }
    }

    /** The whole days from [from] to [to], as `LocalDateTime.until(to, DAYS)` counts them: a day not whole isn't counted. */
    private fun daysUntil(from: LocalDateTime, to: LocalDateTime): Long {
        fun day(c: LocalDateTime) = CommonZones.epochDay(c.year.toLong(), c.month.number, c.day)
        var end = day(to)
        val start = day(from)
        if (end > start && to.time < from.time) end -= 1 else if (end < start && to.time > from.time) end += 1
        return end - start
    }

    /**
     * The digits of [text]'s fraction of a second past the microsecond, which SQLite's timestamp doesn't keep: none where it has
     * none, so that a moment moved into another zone keeps its nanoseconds.
     */
    private fun nanosPast(text: String): String {
        val fraction = Regex("\\.([0-9]+)").find(text.substringAfter('T'))?.groupValues?.get(1) ?: return ""
        return if (fraction.length > 6) fraction.substring(6) else ""
    }

    /** Seconds of [clock] since 1970-01-01T00:00, its fraction left out. */
    fun seconds(clock: LocalDateTime): Long =
        CommonZones.epochDay(clock.year.toLong(), clock.month.number, clock.day) * 86400 + clock.hour * 3600 + clock.minute * 60 + clock.second

    /** [seconds] as an offset is written: `+hh:mm`, and `:ss` where it has seconds. */
    fun offsetText(seconds: Int): String {
        val sign = if (seconds < 0) "-" else "+"
        val a = kotlin.math.abs(seconds)
        fun two(n: Int) = n.toString().padStart(2, '0')
        return "$sign${two(a / 3600)}:${two(a / 60 % 60)}" + if (a % 60 != 0) ":${two(a % 60)}" else ""
    }
}
