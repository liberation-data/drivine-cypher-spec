package org.drivine.cypher.host

import org.drivine.DrivineInternalApi
import org.drivine.cypher.host.regex.JavaPatterns
import org.drivine.cypher.host.regex.UnsupportedPatternException
import org.drivine.cypher.host.time.HostTemporal
import org.drivine.cypher.host.time.HostZone
import org.drivine.cypher.json.ArrayNode
import org.drivine.cypher.json.JsonNodeFactory
import org.drivine.cypher.number.DecimalRound
import org.drivine.cypher.number.DoubleText
import org.drivine.cypher.number.TextFloat
import org.drivine.cypher.number.TextInteger
import org.drivine.cypher.sql.FailCode
import org.drivine.cypher.sql.RoundingMode
import org.drivine.cypher.store.SqliteCypherValues
import org.drivine.cypher.store.SqliteFunctions
import org.drivine.cypher.text.MapKeyText

/**
 * The host functions of [SqliteFunctions] that the module implements, which each host registers on SQLite as they are:
 * the native library as a SQLite extension, a host on the JVM from its own registrations. They are ported from
 * drivine4j's (#108); the spec's host.yaml pins what each gives, and HostSpecTest checks each one here against its cases,
 * and lists those not yet ported. Those of JSON values read each argument as JSON text ([SqliteCypherValues.read]), and fail
 * the statement on a text that is no JSON: an empty one is no value. A failure of a statement Neo4j fails too, or one Neo4j
 * answers and this store can't, starts with its code (`<code>|<message>`, [FailCode]), as the compiled SQL's own failures do
 * (liberation-data/drivine-cypher-spec#1019), so a host finds it in SQLite's error whatever words it or the native library put
 * before it (`<function>: `); a failure of a call the compiled SQL never makes, an operation or a mode of no such name, has none.
 */
@DrivineInternalApi
object HostFunctions {

    /**
     * `drivine_float_text(real)`: the float as Java writes a double, as Cypher's `toString` gives it on a graph engine
     * (`2.0`, `1.0E7`, `0.3333333333333333`, an infinity as `Infinity`), where SQLite's own text of a real has 17
     * digits. Null of null; any other argument is read as SQLite reads it as a float.
     */
    val floatText = HostFunction(SqliteFunctions.FLOAT_TEXT, 1, deterministic = true) { args, _, result ->
        if (args.isNull(0)) result.nullValue() else result.text(DoubleText.of(args.double(0)))
    }

    /**
     * `drivine_equal(a, b)`: whether the JSON values are equal as Cypher compares them ([SqliteCypherValues.compare]), 1 or 0;
     * null where either is no value, as a comparison with null is, or where a null they hold makes the comparison null.
     */
    val equal = HostFunction(SqliteFunctions.EQUAL, 2, deterministic = true) { args, _, result ->
        val a = SqliteCypherValues.read(args.text(0))
        val b = SqliteCypherValues.read(args.text(1))
        when (if (a == null || b == null) null else SqliteCypherValues.compare(a, b)) {
            true -> result.int(1)
            false -> result.int(0)
            null -> result.nullValue()
        }
    }

    /**
     * `drivine_add(a, b)`: Cypher's `a + b` of the JSON values, as JSON text ([SqliteCypherValues.add]). A list takes a null
     * as an item, as `host.yaml` pins it, though the compiled SQL gives null for a list and a null without asking it, as Neo4j
     * does (drivine-cypher-spec#472); any other value added to null is null, as are two values Cypher does not add. Two
     * integers within a long's range whose sum is past it fail the statement by name, as Neo4j fails them (#822).
     */
    val add = HostFunction(SqliteFunctions.ADD, 2, deterministic = true) { args, _, result ->
        val a = SqliteCypherValues.read(args.text(0)) ?: SqliteCypherValues.NULL
        val b = SqliteCypherValues.read(args.text(1)) ?: SqliteCypherValues.NULL
        val sum = try {
            SqliteCypherValues.add(a, b)
        } catch (e: SqliteCypherValues.LongOverflow) {
            return@HostFunction result.error(FailCode.ARITHMETIC_OVERFLOW(e.message!!).text)
        }
        if (sum == null) result.nullValue() else result.text(SqliteCypherValues.write(sum))
    }

    /**
     * `drivine_canonical(json)`: the JSON text of the value, each map in it with its keys in order, so two maps of the same
     * entries are the same text, and group, and are kept once, as Postgres's `jsonb` keeps them. Null of null; JSON's null
     * as it is given.
     */
    val canonical = HostFunction(SqliteFunctions.CANONICAL, 1, deterministic = true) { args, _, result ->
        val text = args.text(0)
        val node = SqliteCypherValues.read(text)
        when {
            text == null -> result.nullValue()
            node == null -> result.text(text)
            else -> result.text(SqliteCypherValues.write(SqliteCypherValues.canonical(node)))
        }
    }

    /**
     * `drivine_value_key(json)`: a text two JSON values Cypher finds equal share and two it tells apart don't
     * ([SqliteCypherValues.valueKey]): [canonical]'s, each number in it written one way for its value, so `[1]` and `[1.0]`
     * group and are kept once, as in Neo4j (drivine-cypher-spec#315). Compiled SQL groups and compares by it, a list or a
     * map alone, and never gives it back. Null of null; JSON's null as it is given.
     */
    val valueKey = HostFunction(SqliteFunctions.VALUE_KEY, 1, deterministic = true) { args, _, result ->
        val text = args.text(0)
        val node = SqliteCypherValues.read(text)
        when {
            text == null -> result.nullValue()
            node == null -> result.text(text)
            else -> result.text(SqliteCypherValues.valueKey(node))
        }
    }

    /**
     * `drivine_sort_key(json)`: of a JSON list, a text that orders, as SQLite orders text, as Cypher orders lists
     * ([SqliteCypherValues.sortKey]). Null where the value is null; of a value that is no list, its JSON text as given.
     */
    val sortKey = HostFunction(SqliteFunctions.SORT_KEY, 1, deterministic = true) { args, _, result ->
        val text = args.text(0)
        val node = SqliteCypherValues.read(text)
        when {
            text == null || node == null -> result.nullValue()
            node is ArrayNode -> result.text(SqliteCypherValues.sortKey(node))
            else -> result.text(text)
        }
    }

    /**
     * `drivine_list_order(a, b)`: where the JSON list `a` comes beside the JSON list `b` as Cypher orders them in a
     * comparison ([SqliteCypherValues.order]), -1, 0 or 1; null where either is no list, or where the pair that decides is
     * not ordered.
     */
    val listOrder = HostFunction(SqliteFunctions.LIST_ORDER, 2, deterministic = true) { args, _, result ->
        val a = SqliteCypherValues.read(args.text(0))
        val b = SqliteCypherValues.read(args.text(1))
        val order = if (a is ArrayNode && b is ArrayNode) SqliteCypherValues.order(a, b) else null
        if (order == null) result.nullValue() else result.int(order)
    }

    /**
     * `drivine_list_text(json)`: the text of the JSON list as `toString()` writes it, item by item, as Neo4j writes a list,
     * `[1, a]` ([SqliteCypherValues.listText]), where SQLite gave its JSON text (drivine-cypher-spec#346), a map it holds as
     * `{a: 1}` (#301). A list or a map three deep fails the statement by name, as the compiler's SQL fails on the other stores.
     * Null where the value is null or no list.
     */
    val listText = HostFunction(SqliteFunctions.LIST_TEXT, 1, deterministic = true) { args, _, result ->
        val node = SqliteCypherValues.read(args.text(0))
        if (node !is ArrayNode) return@HostFunction result.nullValue()
        try {
            result.text(SqliteCypherValues.listText(node))
        } catch (e: SqliteCypherValues.ListTextHeld) {
            result.error(FailCode.DRIVINE_NOT_HELD(e.message!!).text)
        }
    }

    /**
     * `drivine_key_text(key)`: the map's key [key] as `toString()` writes it in a map's text, as Neo4j writes it ([MapKeyText]):
     * as it is where it is an identifier, else between backticks, a backtick doubled and a backslash written `\u005c`
     * (drivine-cypher-spec#966). Null of null.
     */
    val keyText = HostFunction(SqliteFunctions.KEY_TEXT, 1, deterministic = true) { args, _, result ->
        if (args.isNull(0)) result.nullValue() else result.text(MapKeyText.of(args.text(0)!!))
    }

    /**
     * `drivine_to_float(text)`: the text as Neo4j's `toFloat()` reads it ([TextFloat]), Java's `Double.parseDouble` then a number
     * Cypher writes, as a JSON number, an infinity as SQLite's JSON writes one ([SqliteCypherValues.INFINITY]); null where it
     * reads none, where the text is Java's name of NaN or an infinity, or where the argument is null (drivine4j#696). The compiler's SQL reads a plain decimal of 17 digits or fewer and Java's names of
     * NaN and the infinities itself, and calls this for any other text, so a text with a `_`, a hexadecimal or octal number,
     * a type's letter, or Cypher's spaces or comments around it is read as Neo4j reads it, where SQLite gave null, and a plain
     * decimal of more than 17 digits as Java rounds it, where SQLite's `CAST` may round it to the double beside (#635).
     */
    val toFloat = HostFunction(SqliteFunctions.TO_FLOAT, 1, deterministic = true) { args, _, result ->
        val text = args.text(0)
        val value = text?.let(TextFloat::of)
        // Java's names are the compiled SQL's to read, where the statement may work one out: here, as on Postgres, null.
        val name = text?.trim { it <= ' ' }?.trimStart('+', '-').let { it == "NaN" || it == "Infinity" }
        if (value == null || value.isNaN() || name) result.nullValue()
        else result.text(SqliteCypherValues.write(JsonNodeFactory.instance.numberNode(value)))
    }

    /**
     * `drivine_to_integer(text)`: a whole number or a decimal, with ASCII's spaces around it, as Neo4j's `toInteger()` reads
     * it ([TextInteger]), as a JSON integer: cut toward zero exactly, where SQLite's `CAST` cut the nearest double, a whole
     * number off past 2^53; past a long's ends it fails the statement, `integer, <text>, is too large`, as Neo4j does, with its
     * code and the error code it gives the site, `TypeError` ([FailCode.TO_INTEGER_RANGE]), where `CAST` gave the long's end
     * (liberation-data/drivine-cypher-spec#668). Null of null, and of a text that is no decimal.
     * The compiler's SQL `CAST`s a text too short to go wrong itself, and calls this for any other.
     */
    val toInteger = HostFunction(SqliteFunctions.TO_INTEGER, 1, deterministic = true) { args, _, result ->
        val value = try {
            args.text(0)?.let(TextInteger::of)
        } catch (e: TextInteger.TooLarge) {
            return@HostFunction result.error(FailCode.NUMBER_RANGE(e.message!!, FailCode.TO_INTEGER_RANGE).text)
        }
        if (value == null) result.nullValue() else result.text(value.toString())
    }

    /**
     * `drivine_percentile(list, percentile, name)`: `percentileCont()` or `percentileDisc()`, by its [name], of the JSON list of
     * a group's values at the percentile, a JSON number, as Neo4j works it out ([HostPercentile]), as JSON text: a value picked
     * as it is, an integer still one, and one interpolated a float. Null where the list holds no value but null. A value that is
     * no number, or a percentile that is null or out of [0, 1] beside a value, fails the statement, as in Neo4j
     * (liberation-data/drivine-cypher-spec#741, #782); a percentile of NaN picks the first value, as Neo4j does.
     */
    val percentile = HostFunction(SqliteFunctions.PERCENTILE, 3, deterministic = true) { args, _, result ->
        val list = SqliteCypherValues.read(args.text(0))
        val name = args.text(2) ?: "percentileCont"
        val value = try {
            HostPercentile.of(list as? ArrayNode, SqliteCypherValues.read(args.text(1)), name)
        } catch (e: HostPercentile.Refused) {
            return@HostFunction result.error(e.failure.text)
        }
        if (value == null) result.nullValue() else result.text(SqliteCypherValues.write(value))
    }

    /**
     * `drivine_round(number, precision, mode)`: the number rounded to as many decimal places by the mode, in decimal, as
     * Neo4j's `round(value, precision, mode)` does ([DecimalRound]): 2.345 is halfway between 2.34 and 2.35, where SQLite's
     * binary arithmetic finds it just below. A float, as a REAL. Null where the number or the precision is. An infinity,
     * which SQLite stores and a decimal holds no value for, is itself. The mode is one of [RoundingMode]'s names, as the
     * compiler writes it; any other fails the statement.
     */
    val round = HostFunction(SqliteFunctions.ROUND, 3, deterministic = true) { args, _, result ->
        if (args.isNull(0) || args.isNull(1)) return@HostFunction result.nullValue()
        val text = args.text(2)
        val mode = RoundingMode.entries.firstOrNull { it.name == text }
            ?: return@HostFunction result.error("${SqliteFunctions.ROUND}: no rounding mode is named $text.")
        val places = args.long(1)
        if (args.type(0) == SqlType.INTEGER) return@HostFunction result.double(DecimalRound.of(args.long(0), places, mode))
        val number = args.double(0)
        result.double(if (number.isInfinite()) number else DecimalRound.of(number, places, mode))
    }

    /**
     * `regexp(pattern, text)`, which SQLite calls for its operator `text REGEXP pattern` (the pattern first): 1 where the
     * regular expression matches somewhere in the text, 0 where it matches nowhere; null where either is null, as a
     * comparison with null is. The pattern is Java's, as drivine4j reads it ([JavaPatterns]); it fails the statement where
     * Java refuses it, with Neo4j's code for an invalid regular expression and the error code Neo4j gives it,
     * `SemanticError` ([FailCode.REGEX_INVALID]), or where this platform can't match it as Java does (a construct named in
     * the message), with Drivine's own (liberation-data/drivine-cypher-spec#1019).
     */
    val regexp = HostFunction(SqliteFunctions.REGEXP, 2, deterministic = true) { args, _, result ->
        val pattern = args.text(0)
        val text = args.text(1)
        if (pattern == null || text == null) return@HostFunction result.nullValue()
        val compiled = try {
            JavaPatterns.of(pattern)
        } catch (e: UnsupportedPatternException) {
            // Java matches it, so Neo4j answers the statement: this platform can't, and fails it with Drivine's own code.
            return@HostFunction result.error(FailCode.DRIVINE_NOT_HELD(e.message!!).text)
        } catch (e: IllegalArgumentException) {
            // A pattern Java refuses, which Neo4j fails `=~` of with 22000>22N11 ("Invalid Regex: …") and the error code SemanticError.
            return@HostFunction result.error(FailCode.INVALID_VALUE("Invalid Regex: ${e.message ?: pattern}", FailCode.REGEX_INVALID).text)
        }
        result.int(if (compiled.find(text) != null) 1 else 0)
    }

    /**
     * `drivine_regex_group(text, pattern, group)`: the text the group of that number matches where the pattern first matches
     * in the text, as Postgres's `regexp_match` gives it (0 the whole match); null where it matches nowhere, or the group
     * takes no part or is past the pattern's groups, or the text or the pattern is null. A null group is 0, as SQLite reads
     * it as a whole number; a negative one fails the statement, as Java's `Matcher.group` refuses it.
     */
    val regexGroup = HostFunction(SqliteFunctions.REGEX_GROUP, 3, deterministic = true) { args, _, result ->
        val text = args.text(0)
        val pattern = args.text(1)
        if (text == null || pattern == null) return@HostFunction result.nullValue()
        val groups = JavaPatterns.of(pattern).find(text)
        val group = args.int(2)
        when {
            groups == null || group >= groups.size -> result.nullValue()
            group < 0 -> throw IndexOutOfBoundsException("No group $group")
            else -> groups[group]?.let { result.text(it) } ?: result.nullValue()
        }
    }

    /**
     * `drivine_regexp_replace(text, pattern, replacement)`: the text with each match of the pattern replaced, the
     * replacement naming a group as Postgres's and Oracle's do, a backslash and a digit (`\1`), and anything else itself;
     * null where any is null. A match whose replacement names a group the pattern hasn't fails the statement, as Java's does.
     */
    val regexpReplace = HostFunction(SqliteFunctions.REGEX_REPLACE, 3, deterministic = true) { args, _, result ->
        val text = args.text(0)
        val pattern = args.text(1)
        val replacement = args.text(2)
        if (text == null || pattern == null || replacement == null) {
            result.nullValue()
        } else {
            result.text(JavaPatterns.of(pattern).replaceAll(text, JavaPatterns.javaReplacement(replacement)))
        }
    }

    /**
     * `drivine_temporal(operation, …)`: what compiled SQL works out of a timestamp, the text of a wall clock to the
     * microsecond, by its operation (`local`, `utc`, `extract`, `day_of_week`, `add_months`, `add_time`, `months_between`,
     * `seconds_between`, `nanos_between`, `truncate`), as java.time works it out: see [HostTemporal.temporal]. Null where
     * an argument after the operation is null. Any number of arguments, the operation's.
     */
    val temporal = HostFunction(SqliteFunctions.TEMPORAL, -1, deterministic = true) { args, count, result -> HostTemporal.temporal(args, count, result) }

    /** `drivine_zone(operation, …)`: a time zone by name, as Neo4j reads it (#255): see [HostZone.zone]. */
    val zone = HostFunction(SqliteFunctions.ZONE, -1, deterministic = true) { args, count, result -> HostZone.zone(args, count, result) }

    /**
     * `drivine_trunc(number)`: the number's fraction cut off, a whole number where one holds it, as Postgres's and Oracle's
     * `TRUNC` give it, where SQLite's own `trunc` gives a float: see [HostTemporal.trunc].
     */
    val trunc = HostFunction(SqliteFunctions.TRUNC, 1, deterministic = true) { args, _, result -> HostTemporal.trunc(args, result) }

    /**
     * `drivine_to_char(value, pattern)`: a timestamp or a number in a pattern of Postgres's and Oracle's `to_char`, those
     * compiled SQL writes temporal values with: see [HostTemporal.toChar].
     */
    val toChar = HostFunction(SqliteFunctions.TO_CHAR, 2, deterministic = true) { args, _, result -> HostTemporal.toChar(args, result) }

    /**
     * `drivine_host_version()`: [SqliteFunctions.HOST_VERSION], the version of the forms of these functions' arguments and
     * results, which a host checks once on each connection it registers them on: see [HostCheck].
     */
    val hostVersion = HostFunction(SqliteFunctions.HOST_VERSION_FUNCTION, 0, deterministic = true) { _, _, result ->
        result.long(SqliteFunctions.HOST_VERSION.toLong())
    }

    /** `drivine_writes_1()`: 1, the write level this module writes at, which a store's write floor tests a client for (#255). */
    val writes = HostFunction(SqliteFunctions.WRITES_FUNCTION, 0, deterministic = true) { _, _, result ->
        result.long(org.drivine.cypher.store.marker.LayoutGate.WRITES.toLong())
    }

    /**
     * `drivine_temporal_arithmetic(operator, x, y)`: `+`, `-`, `*` or `/` where a side is a tag of a temporal value read from the
     * store, as Postgres and Oracle work it out by the function they keep (drivine4j#418): see [HostTemporalArithmetic].
     */
    val temporalArithmetic = HostFunction(org.drivine.cypher.sql.TemporalArithmeticFunction.HOST, 3, deterministic = true) { args, count, result ->
        org.drivine.cypher.host.time.HostTemporalArithmetic.arithmetic(args, count, result)
    }

    /**
     * `drivine_fts_words(text)`: the words a full-text index's FTS5 side table holds of a node's text, its indexed
     * properties' text joined as the search joins them ([org.drivine.cypher.api.FullTextSearch.words]): each word as a
     * query's term reads it, lower-cased, as the lower-case hex of its UTF-8, separated by spaces; the empty text of null
     * (liberation-data/drivine-cypher-spec#834).
     */
    @OptIn(org.drivine.DrivineInternalApi::class)
    val ftsWords = HostFunction(SqliteFunctions.FTS_WORDS, 1, deterministic = true) { args, _, result ->
        result.text(org.drivine.cypher.api.FullTextSearch.words(if (args.isNull(0)) null else args.text(0)))
    }

    /**
     * `drivine_lower(text)`: [text] lowered as Java's `toLowerCase(Locale.ROOT)` lowers it, as Neo4j's `toLower()` does, and
     * as [ftsWords] lowers a node's words, on every target ([org.drivine.cypher.text.SearchText.lowercase]); null of null.
     * Compiled `toLower()` calls it, a full-text search without an FTS5 index lowers each node's text by it, and a
     * uniqueness constraint's sample lowers keys by it (liberation-data/drivine-cypher-spec#916).
     */
    @OptIn(DrivineInternalApi::class)
    val lower = HostFunction(SqliteFunctions.LOWER, 1, deterministic = true) { args, _, result ->
        if (args.isNull(0)) result.nullValue() else result.text(org.drivine.cypher.text.SearchText.lowercase(args.text(0)!!))
    }

    /**
     * `drivine_upper(text)`: [text] uppered as Java's `toUpperCase(Locale.ROOT)` uppers it, as Neo4j's `toUpper()` does, on
     * every target ([org.drivine.cypher.text.SearchText.uppercase]): `ß` as `SS`, a ligature as its letters; null of null.
     * Compiled `toUpper()` calls it. Each library registered its own language's, which special-cased otherwise
     * (liberation-data/drivine-cypher-spec#919).
     */
    @OptIn(DrivineInternalApi::class)
    val upper = HostFunction(SqliteFunctions.UPPER, 1, deterministic = true) { args, _, result ->
        if (args.isNull(0)) result.nullValue() else result.text(org.drivine.cypher.text.SearchText.uppercase(args.text(0)!!))
    }

    /**
     * `drivine_text(operation, text, …)`: SQLite's own `length`, `substr` and `replace` of a text by its code points, past a
     * NUL, where SQLite's own stop: compiled `size()`, `substring()`, `left()`, `right()` and `replace()` call it where a
     * text holds a NUL (liberation-data/drivine-cypher-spec#927). See [HostText].
     */
    val text = HostFunction(SqliteFunctions.TEXT, -1, deterministic = true) { args, count, result -> HostText.text(args, count, result) }

    /**
     * `drivine_vector_pack(embedding, dimensions)`: a JSON array of numbers packed as SQLite's vector side table holds it,
     * which its catch-up writes (liberation-data/drivine-cypher-spec#834). See [HostVector.pack].
     */
    val vectorPack = HostFunction(SqliteFunctions.VECTOR_PACK, 2, deterministic = true) { args, _, result -> HostVector.pack(args, result) }

    /**
     * `drivine_similarity(embedding, vector, similarity)`: a vector search's score of an embedding against a vector, each
     * packed or a JSON array of numbers, worked out alike on every host. It was each library's own
     * (liberation-data/drivine-cypher-spec#834). See [HostVector.similarity].
     */
    val similarity = HostFunction(SqliteFunctions.SIMILARITY, 3, deterministic = true) { args, _, result -> HostVector.similarity(args, result) }

    /** Every host function the module implements, in the order each host registers them. */
    val all: List<HostFunction> = listOf(
        floatText, equal, add, canonical, valueKey, sortKey, listOrder, listText, keyText, toFloat, toInteger, percentile, round, regexp, regexGroup, regexpReplace, temporal, zone, temporalArithmetic, trunc, toChar, ftsWords, lower, upper, text, vectorPack, similarity, hostVersion, writes,
    )
}
