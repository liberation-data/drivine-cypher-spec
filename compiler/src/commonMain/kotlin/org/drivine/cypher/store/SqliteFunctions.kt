package org.drivine.cypher.store

import org.drivine.DrivineInternalApi

/**
 * The functions Drivine registers on each connection to a SQLite store, which its statements call:
 * SQLite keeps no function of its own a statement could, and runs one written in the application's
 * language as readily as its own. Each is registered by [register], on a connection as it is opened
 * (see [SqliteDataSource]).
 *
 * - [WRITE] carries out a plan of steps: see [SqliteWriteFunction].
 * - [DELETE] deletes the nodes a statement selected, and counts them: see [SqliteDeleteFunction].
 * - [LOWER_COPIES] fills in the lowercased copies of a property, and counts the nodes it wrote: see
 *   [SqliteLowerCopiesFunction].
 * - [SIMILARITY] scores an embedding against a vector, each packed or a JSON array of numbers, and [VECTOR_PACK] packs one
 *   for SQLite's vector side table: the module's alone (`org.drivine.cypher.host.HostFunctions.similarity` and
 *   `vectorPack`, liberation-data/drivine-cypher-spec#834), so every host scores alike.
 * - [REGEXP_COUNT] counts the matches of a regular expression, and [REGEXP] is SQLite's `REGEXP`
 *   operator: see [SqliteRegexpCountFunction] and [SqliteRegexpFunction].
 * - [EPOCH] reads a moment as nanoseconds since the epoch: see [SqliteEpochFunction].
 *
 * Compiled Cypher calls the rest, for what Cypher does with its values, JSON text each, that SQLite does not:
 *
 * - [EQUAL], [CANONICAL] and [ADD] compare, group and add them: see [SqliteEqualFunction],
 *   [SqliteCanonicalFunction] and [SqliteAddFunction]. [VALUE_KEY] keys a list or a map as Cypher compares it, `[1]` as
 *   `[1.0]`, for SQL that groups by it: the module's alone (`org.drivine.cypher.host.HostFunctions.valueKey`).
 * - [SPLIT], [REVERSE] and [UUID] are Cypher's `split`, `reverse` and `randomUUID`: see [SqliteSplitFunction],
 *   [SqliteReverseFunction] and [SqliteUuidFunction].
 * - [TEXT] is SQLite's own `length`, `substr` and `replace` past a NUL (U+0000), where SQLite's own stop: compiled `size()`,
 *   `substring()`, `left()`, `right()` and `replace()` call it where a text holds one. The module's alone
 *   (`org.drivine.cypher.host.HostFunctions.text`, liberation-data/drivine-cypher-spec#927).
 * - [UPPER] is Cypher's `toUpper`, uppering a text as Java's `toUpperCase(Locale.ROOT)` does, as Neo4j's `toUpper()` does:
 *   the module's alone (`org.drivine.cypher.host.HostFunctions.upper`, liberation-data/drivine-cypher-spec#919).
 * - [MATH] and [ROUND] work out Cypher's functions of numbers, `exp`, `log`, `sin` …, and `round` by a mode, as
 *   Neo4j does: see [SqliteMathFunction] and [SqliteRoundFunction].
 * - [REGEX_GROUP] and [REGEX_REPLACE] read and replace what a regular expression matches: see
 *   [SqliteRegexGroupFunction] and [SqliteRegexReplaceFunction].
 * - [FLOAT_TEXT] writes a float as Java does, for `toString`, [SORT_KEY] orders a list as Cypher does, and [LIST_ORDER]
 *   compares two lists as Cypher does: see [SqliteFloatTextFunction], [SqliteSortKeyFunction] and [SqliteListOrderFunction].
 *   [LIST_TEXT] writes a list as `toString` does, `[1, a]`: the module's alone (`org.drivine.cypher.host.HostFunctions.listText`).
 *   [KEY_TEXT] writes a map's key as `toString` does, between backticks where it is no identifier: the module's alone
 *   (`org.drivine.cypher.host.HostFunctions.keyText`, liberation-data/drivine-cypher-spec#966).
 * - [TO_FLOAT] reads a text as `toFloat` does, Java's `Double.parseDouble` then a number Cypher writes: the module's alone
 *   (`org.drivine.cypher.host.HostFunctions.toFloat`, drivine4j#696).
 * - [TO_INTEGER] reads a decimal text as `toInteger` does, exactly, and fails one past a long's range: the module's alone
 *   (`org.drivine.cypher.host.HostFunctions.toInteger`, liberation-data/drivine-cypher-spec#668).
 * - [PERCENTILE] works out `percentileCont()` and `percentileDisc()` of a group's values, as Neo4j does: the module's alone
 *   (`org.drivine.cypher.host.HostFunctions.percentile`, liberation-data/drivine-cypher-spec#741).
 * - [LOWER] lowers a text as Java's `toLowerCase(Locale.ROOT)` does, as Neo4j's `toLower()` does, and as a full-text
 *   index's words are lowered: `toLower()` and a full-text search without an FTS5 index call it. The module's alone
 *   (`org.drivine.cypher.host.HostFunctions.lower`, liberation-data/drivine-cypher-spec#916), so a search scores alike
 *   with the index and without it on every host.
 * - [TRUNC], [TO_CHAR] and [TEMPORAL] work out temporal values: see [SqliteTruncFunction], [SqliteToCharFunction]
 *   and [SqliteTemporalFunction]. The module implements them in common code (`org.drivine.cypher.host.HostFunctions`),
 *   in the forms the compiler's SQL calls: `drivine_temporal`'s `add_time(timestamp, days, seconds, nanos)`, whole
 *   numbers each; `seconds_between(from, to)`, whole seconds, floored, and `nanos_between(from, to)`, the nanoseconds past
 *   them; `extract(timestamp, 'NANOSECOND_OF_MINUTE')`, where `SECOND` is no field; and `duration(field, number, …)`,
 *   a duration of a map's fields worked out exactly.
 * - `drivine_temporal_arithmetic` (`TemporalArithmeticFunction.HOST`) works out `+`, `-`, `*` and `/` of a temporal value
 *   read from the store, as Postgres and Oracle do by the function they keep: the module's alone
 *   (`org.drivine.cypher.host.HostFunctions.temporalArithmetic`, drivine4j#418).
 * - [HOST_VERSION_FUNCTION] gives [HOST_VERSION], the version of those forms, which a host checks once on each
 *   connection, as `org.drivine.cypher.host.HostCheck` words it.
 * - [CYPHER] carries out the procedure a statement that writes compiles to: see [SqliteCypherFunction].
 * - [FAIL] fails the statement with its text, where Neo4j fails on a value it reads: see [SqliteFailFunction].
 *
 * A function that reads only its arguments is registered as deterministic, so SQLite may index an
 * expression over it, but [FAIL], which each library registers as not deterministic: its effect is a failure, not a
 * value, and SQLite may work out a deterministic function of constant arguments once, ahead of the rows, where it is
 * called unconditionally. Called where only some rows reach it, as an FTS5 search's in a `COALESCE` where its figures are
 * gone (liberation-data/drivine-cypher-spec#834), it is reached only by them either way: so measured on SQLite 3.54.
 */
@DrivineInternalApi
object SqliteFunctions {

    const val WRITE = "drivine_write"
    const val DELETE = "drivine_delete"
    const val LOWER_COPIES = "drivine_lower_copies"
    const val SIMILARITY = "drivine_similarity"
    const val VECTOR_PACK = "drivine_vector_pack"
    const val REGEXP_COUNT = "drivine_regexp_count"
    const val LOWER = "drivine_lower"

    /**
     * `drivine_fts_words(text)`: the words of a text as a full-text index's FTS5 side table holds them, the module's
     * `FullTextSearch.words`, each word the lower-case hex of its UTF-8 (drivine-cypher-spec#834).
     */
    const val FTS_WORDS = "drivine_fts_words"
    const val EPOCH = "drivine_epoch"
    const val EQUAL = "drivine_equal"
    const val ADD = "drivine_add"
    const val CANONICAL = "drivine_canonical"
    const val VALUE_KEY = "drivine_value_key"
    const val CYPHER = "drivine_cypher"
    const val UPPER = "drivine_upper"
    const val TEXT = "drivine_text"
    const val SPLIT = "drivine_split"
    const val REVERSE = "drivine_reverse"
    const val UUID = "drivine_uuid"
    const val REGEX_GROUP = "drivine_regex_group"
    const val REGEX_REPLACE = "drivine_regexp_replace"
    const val TRUNC = "drivine_trunc"
    const val TO_CHAR = "drivine_to_char"
    const val TEMPORAL = "drivine_temporal"

    /** A time zone by name: its id, its offset at an instant, and the instant of a wall clock in it ([org.drivine.cypher.host.time.HostZone]). */
    const val ZONE = "drivine_zone"
    const val FLOAT_TEXT = "drivine_float_text"
    const val SORT_KEY = "drivine_sort_key"
    const val LIST_ORDER = "drivine_list_order"
    const val LIST_TEXT = "drivine_list_text"

    /** `drivine_key_text(key)`: a map's key as `toString()` writes it in a map's text, between backticks where it is no identifier (drivine-cypher-spec#966). */
    const val KEY_TEXT = "drivine_key_text"
    const val TO_FLOAT = "drivine_to_float"
    const val TO_INTEGER = "drivine_to_integer"
    const val PERCENTILE = "drivine_percentile"
    const val MATH = "drivine_math"
    const val ROUND = "drivine_round"
    const val FAIL = "drivine_fail"
    const val REGEXP = "regexp"
    const val HOST_VERSION_FUNCTION = "drivine_host_version"

    /**
     * The write level this module's hosts write at, [org.drivine.cypher.store.marker.LayoutGate.WRITES]: a function each
     * registers and no older one does. A store's write floor ([org.drivine.cypher.store.ddl.SqliteDdl.raiseFloor]) calls it in a
     * trigger on every update, so a client that doesn't register it fails the update as SQLite prepares it ("no such function"),
     * and its reads go on (liberation-data/drivine-cypher-spec#255).
     */
    const val WRITES_FUNCTION = "drivine_writes_1"

    /**
     * The version of the host functions' contract: the forms of their arguments and results the compiler's SQL calls them
     * with, which the spec's host.yaml pins. A change to a function's form bumps it, in the same change as its host.yaml
     * steps, so a host that registers older functions fails on connecting, not mid-statement. 1 is the first a function
     * reports; functions with no [HOST_VERSION_FUNCTION] are drivine4j's older forms. 2 adds `drivine_temporal_arithmetic`
     * (drivine4j#418), which the compiler's SQL calls on SQLite. 3 adds `drivine_temporal`'s `duration`, a duration of a map's
     * fields worked out exactly, and fails a duration `drivine_temporal_arithmetic` works out past a Long's length (#498).
     * 4 adds `drivine_value_key`, which SQLite's grouping and comparison of rows by a list or a map call
     * (drivine-cypher-spec#315). 5 adds `drivine_list_text`, which `toString()` of a list of open kind calls, a property's
     * among them (drivine-cypher-spec#346). 6 adds `drivine_to_float`, which `toFloat()` of a text other than a plain decimal
     * or Java's name of NaN or an infinity calls (drivine4j#696). 7 adds `drivine_to_integer`, which `toInteger()` of a whole
     * number of 19 characters or more, or of a decimal of 16 or more or with an exponent, calls, cut exactly and failed past
     * a long's range (liberation-data/drivine-cypher-spec#668). 8 adds `drivine_percentile`, which `percentileCont()` and
     * `percentileDisc()` call (liberation-data/drivine-cypher-spec#741). 9 fails `drivine_add` of two integers whose sum is past a
     * long's range, which gave a number SQLite read as a float (liberation-data/drivine-cypher-spec#822). 10 adds
     * `drivine_fts_words`, the words a full-text index's FTS5 side table holds, which its catch-up before a search calls
     * (liberation-data/drivine-cypher-spec#834). 11 makes `drivine_lower` the module's, lowering as Java's
     * `toLowerCase(Locale.ROOT)` and Neo4j's `toLower()` do, where each library lowered by its own language's rules
     * (liberation-data/drivine-cypher-spec#916). 12 writes a map a list holds in `drivine_list_text`, `{a: 1}`, its keys
     * in the order of their code points, where it failed by name, and fails a list or a map three deep by its new name
     * (liberation-data/drivine-cypher-spec#899, #301), and fails `drivine_percentile` at a percentile of NaN beside a value,
     * and `drivine_temporal_arithmetic` of a duration scaled to a part of NaN, as Neo4j 2026.11.0 fails each, where 2026.10.1
     * picked the first value and made the part 0 (liberation-data/drivine-cypher-spec#899). 13 makes `drivine_upper` the
     * module's, uppering as Java's `toUpperCase(Locale.ROOT)` and Neo4j's `toUpper()` do, where each library uppered by its
     * own language's rules (liberation-data/drivine-cypher-spec#919).
     * 14 adds `drivine_text`, SQLite's own `length`, `substr` and `replace` past a NUL, which compiled `size()`, `substring()`,
     * `left()`, `right()` and `replace()` call where a text holds one (liberation-data/drivine-cypher-spec#927), makes
     * `drivine_similarity` the module's, its arithmetic pinned, reading a packed embedding as well as a JSON one, and adds
     * `drivine_vector_pack`, which packs one for SQLite's vector side table (liberation-data/drivine-cypher-spec#834), and adds `drivine_key_text`,
     * which a map's text writes each key by, between backticks where it is no identifier, as Neo4j writes it, and
     * `drivine_list_text` writes a map's keys so (liberation-data/drivine-cypher-spec#966). 15 adds `drivine_zone`, a time zone by name as Neo4j's
     * JVM reads it, of the IANA database it holds, and `drivine_writes_1`, the write level a store's write floor tests for
     * (liberation-data/drivine-cypher-spec#255).
     */
    const val HOST_VERSION = 15
}
