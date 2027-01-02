package org.drivine.cypher.sql


/**
 * A kind of temporal value, as openCypher has them. On a SQL store a temporal value is the ISO 8601 text a
 * store keeps a moment as, and [pattern] tells the kind from the text: a regular expression both stores
 * read, written with capturing groups alone, for Oracle's take no other kind. Each store is given it as its
 * [TemporalSql.regex] spells it: SQLite's ends at `\z`, not `$`. A year is numbered as Neo4j
 * and ISO 8601 number it, astronomically: `0000` is 1 BC and `-0044` is 45 BC.
 */
enum class Temporal(val pattern: String, val zoned: Boolean = false) {
    DATE("^-?[0-9]{4}-[0-9]{2}-[0-9]{2}$"),
    LOCAL_TIME("^[0-9]{2}:[0-9]{2}(:[0-9]{2}([.][0-9]+)?)?$"),
    TIME("^[0-9]{2}:[0-9]{2}(:[0-9]{2}([.][0-9]+)?)?(Z|[+-][0-9]{2}:?[0-9]{2})$", zoned = true),
    LOCAL_DATE_TIME("^-?[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(:[0-9]{2}([.][0-9]+)?)?$"),
    DATE_TIME("^-?[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(:[0-9]{2}([.][0-9]+)?)?(Z|[+-][0-9]{2}:?[0-9]{2})$", zoned = true),

    /** `P1Y2M3W4DT5H6M7.5S`, each part optional and signed, or the whole negated: its parts are read by [DURATION_PARTS]. */
    DURATION("^(-?)P((-?[0-9.]+)Y)?((-?[0-9.]+)M)?((-?[0-9.]+)W)?((-?[0-9.]+)D)?(T((-?[0-9.]+)H)?((-?[0-9.]+)M)?((-?[0-9.]+)S)?)?$");

    /** [pattern], compiled once: a host function reads a value by it on each call. */
    val regex: Regex by lazy { Regex(pattern) }

    /** The name of the function that makes a value of this kind: `date`, `localdatetime`… */
    val function: String get() = name.lowercase().replace("_", "")

    /** Whether a value of this kind is a moment or a time of day, which a duration is added to. */
    val instant: Boolean get() = this != DURATION

    /**
     * Where this kind has a date, [pattern] for a text of it whose year is 1000 or later, which every store reads as ISO
     * 8601 writes it: no year BC, nor 0000, which Postgres and Oracle number otherwise. Null for a kind of no date.
     */
    val adPattern: String? get() = pattern.takeIf { it.startsWith(SIGNED_YEAR) }?.let {
        // Of a fraction to the microsecond too: one past it is read where the store's era function is, which refuses it
        // (drivine4j#421).
        "^[1-9][0-9]{3}" + it.removePrefix(SIGNED_YEAR).replace(FRACTION, MICROS_AT_MOST)
    }

    companion object {
        /** A fraction of a second as [pattern] writes one, of any digits. */
        private const val FRACTION = "([.][0-9]+)?"

        /** A fraction of a second of six digits at most, or nine whose last three are 0: none past the microsecond. */
        private const val MICROS_AT_MOST = "([.]([0-9]{1,6}|[0-9]{6}0{1,3}))?"

        /** How [pattern] opens for a kind with a date: the year, its sign before 1 BC. */
        private const val SIGNED_YEAR = "^-?[0-9]{4}"

        /** The kinds of a moment or a time of day, the zoned before the local of each, as a text is told apart. */
        val instants = listOf(DATE_TIME, LOCAL_DATE_TIME, DATE, TIME, LOCAL_TIME)

        /**
         * The days of a duration, from its start: its sign, then years, months, weeks and days, in groups [DURATION_PARTS]
         * names, the sign aside. A duration is read in two patterns, its days and its time, for Oracle reads no group past the ninth.
         */
        const val DURATION_DAYS = "^(-?)P((-?[0-9.]+)Y)?((-?[0-9.]+)M)?((-?[0-9.]+)W)?((-?[0-9.]+)D)?"

        /** The time of a duration, to its end: hours, minutes and seconds, in groups [DURATION_PARTS] names. */
        const val DURATION_TIME = "T((-?[0-9.]+)H)?((-?[0-9.]+)M)?((-?[0-9.]+)S)?$"

        /** The pattern, [DURATION_DAYS] or [DURATION_TIME], and the group of it, that holds each part of a duration. */
        val DURATION_PARTS = mapOf(
            "years" to (DURATION_DAYS to 3), "months" to (DURATION_DAYS to 5), "weeks" to (DURATION_DAYS to 7),
            "days" to (DURATION_DAYS to 9), "hours" to (DURATION_TIME to 2), "minutes" to (DURATION_TIME to 4), "seconds" to (DURATION_TIME to 6),
        )

        /** The offset a zoned text ends with. */
        const val OFFSET = "(Z|[+-][0-9]{2}:?[0-9]{2})$"

        /**
         * [OFFSET] on a store that holds a moment in a time zone by name: the offset, its group 1, and after it the zone a moment
         * is in, where it is in one, `[Europe/Stockholm]`, its group 2 (liberation-data/drivine-cypher-spec#255).
         */
        const val ZONED_OFFSET = "(Z|[+-][0-9]{2}:?[0-9]{2})(\\x5B[A-Za-z0-9_/+-]+\\x5D)?$"

        /** [DATE_TIME]'s pattern on a store that holds a moment in a time zone by name: with the zone after its offset, where it has one (#255). */
        val ZONED_DATE_TIME: String = DATE_TIME.pattern.removeSuffix("$") + "(\\x5B[A-Za-z0-9_/+-]+\\x5D)?$"

        /** The time zone by name a moment's canonical text ends with, `[Europe/Stockholm]`: its id, group 1. */
        val ZONE_REGEX = Regex("\\[([A-Za-z0-9_/+-]+)\\]$")

        /**
         * A time zone's offset as Neo4j reads one: `±hh:mm`, two-digit hours and the colon, minutes 00-59, at most 18:00 either
         * way. Neo4j fails every other text that starts with a sign, `+0100`, `+01`, `+24:00` (22000>22N11), where the
         * stored text's [OFFSET] reads one without its colon too (liberation-data/drivine-cypher-spec#1045). Its groups capture,
         * as Oracle reads no group that doesn't.
         */
        const val ZONE_OFFSET = "[+-]((0[0-9]|1[0-7]):[0-5][0-9]|18:00)"

        /** [ZONE_OFFSET] with seconds, `±hh:mm:ss`, at most 18:00:00, which Neo4j reads too. */
        const val ZONE_OFFSET_SECONDS = "[+-]((0[0-9]|1[0-7]):[0-5][0-9]:[0-5][0-9]|18:00:00)"

        /** A time zone given as a text, the whole of it, that a value is made in as the store's text holds it: `Z` or [ZONE_OFFSET]. */
        const val ZONE = "^(Z|$ZONE_OFFSET)$"

        /** Neo4j's offset, with seconds or none ([ZONE_OFFSET], [ZONE_OFFSET_SECONDS]), the whole of a text. */
        val ZONE_OFFSET_REGEX = Regex("(?:$ZONE_OFFSET|$ZONE_OFFSET_SECONDS)")

        /**
         * A time zone Neo4j reads that no store's value is made in yet, the whole of a text: `z`, [ZONE_OFFSET_SECONDS], or
         * `UTC`, `GMT` or `UT` in any case, alone or before an offset Neo4j reads, with seconds or none (`utc+01:00`). Neo4j
         * fails `UTC+1`, `GMT+2` and every other prefix before an offset it doesn't read (22000>22N11). `UTC` and `GMT` alone are
         * zones by name [zoneForm] reads first ([ZoneForm.REGION]). Its groups capture, as Oracle reads no group that doesn't
         * (liberation-data/drivine-cypher-spec#1044).
         */
        const val ZONE_HELD_NOT_YET = "^(z|$ZONE_OFFSET_SECONDS|([Uu][Tt][Cc]|[Gg][Mm][Tt]|[Uu][Tt])($ZONE_OFFSET|$ZONE_OFFSET_SECONDS)?)$"

        /**
         * The shape of a time zone's name, the whole of a text: every id [org.drivine.cypher.time.CommonZones] holds has it, in
         * any case, a letter, then letters, digits, `_`, `+` and `-`, in parts parted by `/` (`Europe/Stockholm`, `Etc/GMT+1`,
         * `NZ-CHAT`). A store that holds no zone's name tests a zone read as the statement runs by this alone, so a text of it
         * that names no zone (`EST`, `abc/def`) is not held there, where Neo4j fails it (liberation-data/drivine-cypher-spec#1044).
         */
        const val ZONE_NAME_SHAPE = "^[A-Za-z][A-Za-z0-9_+-]+(/[A-Za-z][A-Za-z0-9_+-]*)*$"

        /**
         * `UTC`, `GMT` or `UT` in any case and a sign, the start of a text: no zone's name [org.drivine.cypher.time.CommonZones]
         * holds starts so, so a text that does and is no zone of [ZONE_HELD_NOT_YET] (`UTC+1`, `GMT+2`, `UTC+0`) is no zone, though
         * it has [ZONE_NAME_SHAPE] (liberation-data/drivine-cypher-spec#1044).
         */
        const val ZONE_PREFIX_SIGN = "^([Uu][Tt][Cc]?|[Gg][Mm][Tt])[+-]"

        private val ZONE_REGEX_WHOLE = Regex(ZONE)
        private val ZONE_HELD_NOT_YET_REGEX = Regex(ZONE_HELD_NOT_YET)

        /**
         * The form of the time-zone text [text], as Neo4j 2026.11.0 reads a zone: the rule measured for
         * liberation-data/drivine-cypher-spec#1044 on 177 texts and on each of the 604 zone ids [org.drivine.cypher.time.CommonZones]
         * holds, in its own case and in upper case. Neo4j reads a text as a time zone only where the whole of it is
         * - `Z` or `z`;
         * - an offset `±hh:mm` or `±hh:mm:ss`: two-digit hours and the colons, minutes and seconds 00-59, at most 18:00:00 either way;
         * - `UTC`, `GMT` or `UT` in any case, alone or followed by such an offset;
         * - a zone by name the module holds, in any case (`CommonZones.id(text) != null`).
         *
         * It fails every other text with 22000>22N11 (`SyntaxError`), `+01`, `+0100`, `UTC+1`, `GMT+2`, `EST`, `''`, a space
         * before or after included, and answers alike whether the zone is written, given as a parameter or read as the statement
         * runs. So one rule serves both: the compiler reads a zone written or given with it as the statement compiles (and the
         * code a refusal carries, #1047), and the test each store's SQL makes of a zone read as the statement runs mirrors it,
         * a form at a time (#1044). A pure function: no store, no SQL.
         *
         * [ZoneForm.REGION] is given whatever the store: a store that holds no moment in a zone by name
         * ([TemporalSql.zonesHeld]) takes it as [ZoneForm.HELD_NOT_YET]; the caller decides.
         */
        fun zoneForm(text: String): ZoneForm = when {
            ZONE_REGEX_WHOLE.matches(text) -> ZoneForm.OFFSET
            org.drivine.cypher.time.CommonZones.id(text) != null -> ZoneForm.REGION
            ZONE_HELD_NOT_YET_REGEX.matches(text) -> ZoneForm.HELD_NOT_YET
            else -> ZoneForm.NO_ZONE
        }

        /** [OFFSET], compiled once. */
        val OFFSET_REGEX = Regex(OFFSET)

        /** An offset of no hours and minutes, which is written `Z`. */
        val ZERO_OFFSET = Regex("^[+-]00:?00$")

        /** An offset written without its colon, `+0530`, whose hours and minutes are written `+05:30`. */
        val OFFSET_WITHOUT_COLON = Regex("^([+-][0-9]{2})([0-9]{2})$")

        /** The kind of a function that makes a temporal value, by its name in lower case: `date`, `datetime`… */
        fun ofFunction(name: String): Temporal? = when (name) {
            "date" -> DATE
            "localtime" -> LOCAL_TIME
            "time" -> TIME
            "localdatetime" -> LOCAL_DATE_TIME
            "datetime" -> DATE_TIME
            "duration" -> DURATION
            else -> null
        }

        /** The kind a parameter bound to [value] is, as drivine writes such a value: null for any other. */
        fun ofValue(value: Any?): Temporal? = when (value) {
            null -> null
            is org.drivine.cypher.json.TemporalValue -> value.kind
            else -> org.drivine.cypher.json.platformTemporal(value)
        }
    }
}

/**
 * The form of a time-zone text, as [Temporal.zoneForm] reads it by Neo4j's rule (liberation-data/drivine-cypher-spec#1044).
 * Every form but [NO_ZONE] is a zone Neo4j accepts.
 */
enum class ZoneForm {
    /** `Z` or an offset `±hh:mm`, at most 18:00: the offset a value is made in on every store ([Temporal.ZONE]). */
    OFFSET,

    /**
     * A zone Neo4j reads that no store's value is made in yet: `z`, an offset with seconds (`+01:30:45`, `+01:00:00`), or
     * `UTC`, `GMT` or `UT` in any case, alone or before an offset (`UT`, `utc+01:00`), where it is no zone by name
     * ([Temporal.ZONE_HELD_NOT_YET]). Written or given as the statement compiles, `z` and an offset whose seconds are none
     * are the offset they are (`Z`, `+01:00`); else refused as not held, never as no zone.
     */
    HELD_NOT_YET,

    /**
     * A zone by name the module holds, in any case (`Europe/Stockholm`, `europe/stockholm`, `UTC`, `GMT0`): a moment is made
     * in it where the store holds a moment in a zone by name ([TemporalSql.zonesHeld]); elsewhere the caller takes it as
     * [HELD_NOT_YET].
     */
    REGION,

    /** Any other text, which Neo4j fails with 22000>22N11 (`SyntaxError`): `+01`, `+0100`, `UTC+1`, `EST`, `a`, `''`. */
    NO_ZONE;

    /** Whether Neo4j reads a text of this form as a time zone. */
    val accepted: Boolean get() = this != NO_ZONE
}
