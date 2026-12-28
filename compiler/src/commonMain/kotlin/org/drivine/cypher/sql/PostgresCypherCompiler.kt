package org.drivine.cypher.sql

import org.drivine.cypher.store.ValueLayout
import org.drivine.DrivineInternalApi
import org.drivine.cypher.CompilerException
import org.drivine.cypher.ast.RelationshipPattern
import org.drivine.cypher.json.CypherEncoder
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.store.PostgresSql
import org.drivine.cypher.store.StoreValues
import org.drivine.cypher.api.Store
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.cypher.store.Stamps
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import org.drivine.cypher.json.sha256
import org.drivine.cypher.store.schema.SqlText

/**
 * Compiles a Cypher statement to SQL over a graph's tables on Postgres: see [SqlCypherCompiler].
 *
 * A value is `jsonb`, which compares, groups and orders as JSON. A map or a list the statement builds is
 * `json`, which keeps its keys in the order written, and is cast to `jsonb` where it is compared. A list
 * of ids is an array of `bigint`. A statement that writes carries its rows as `jsonb`, so a map carried
 * past a write has its keys in `jsonb`'s order.
 *
 * `jsonb` holds no NaN and no infinity. A statement given one ([nonFinite]) writes each as a number past any double's, which no
 * double is equal to: an infinity as [INFINITY], just past [INFINITE], and NaN as [NOT_A_NUMBER], past that.
 * So they are numbers, and order as Cypher orders them, NaN after the infinity; they are read as `numeric`'s NaN and infinities,
 * which arithmetic keeps, and a result that is one is written back so ([scalar]). NaN is equal to nothing and ordered with
 * nothing, and each is written as Java writes it ([asText]). The rows give each back as the double it is (see
 * [org.drivine.mapper.JdbcResultMapper]). A statement that writes refuses them, as the store would keep that number in their place.
 */
class PostgresCypherCompiler(
    graph: String,
    encoder: CypherEncoder?,
    /**
     * Whether `toString()` of a list of open kind calls the graph's function that writes a list's text (`PostgresDdl.listText`,
     * layout 17), where it writes the text out where it is read, as the function's body does: false where left out
     * (drivine-cypher-spec#566). A `LANGUAGE sql` function Postgres can't inline is planned on every call, and its query costs
     * more than the default `jit_above_cost`, so on a server that JIT-compiles at the default each call is compiled, some 17 ms
     * a row: 17.7 s for 1,000 rows, where the text written out takes 0.3 s, 4.6 ms without JIT. Called only where a library's
     * probe (`PostgresFunctionProbes`) finds the function there and JIT not to fire on it, where it takes 23 ms.
     */
    private val listTextStored: Boolean,
) : SqlCypherCompiler(graph, encoder) {

    override val searchStore = org.drivine.cypher.api.SearchStore.POSTGRES

    // The constructor drivine4j's compiler had, kept so that what was compiled against it still links.
    constructor(graph: String) : this(graph, null)

    // The constructor with an encoder and without listTextStored, kept so that what was compiled against it still links.
    constructor(graph: String, encoder: CypherEncoder?) : this(graph, encoder, false)

    override fun literalJson(value: Any?) = "CAST(${literal(parameterText(value))} AS jsonb)"

    override fun parameterJson(marker: String, text: String?) = "CAST($marker AS jsonb)"

    /** A constant literal bound as a parameter is read as the `json` it compiles to, which keeps its keys' order. */
    override fun literalParameterJson(marker: String, text: String?) = "CAST($marker AS json)"

    /** A procedure reads its parameters, the literals it binds among them, from `jsonb`, which orders keys its own way. */
    override val procedureLiteralsOrdered = false

    /**
     * [value] as JSON text, as the store layout holds it ([StoreValues.text], which a library's save writes too, but not widened:
     * a list the statement stores is widened as it writes it, #377): each float
     * in it that is a whole number written out in full with a fraction, `10000000.0`, which `jsonb` keeps a float. NaN and
     * the infinities are the numbers that stand for them (see the class), which a statement that writes refuses first.
     */
    override fun parameterText(value: Any?): String = StoreValues.postgres(value, encoder)

    override fun parameterCount(marker: String) = "CAST($marker AS bigint)"

    override fun comparable(value: Value.Json) = if (value.ordered) "CAST(${value.sql} AS jsonb)" else value.sql

    override fun orderedJson(json: String) = "CAST($json AS json)"

    /**
     * Where the statement is given NaN or an infinity, a `numeric` or a `double precision` that is one, which `to_jsonb` writes as
     * a text, `"NaN"`, as the number that stands for it: see the class.
     */
    override fun scalar(sql: String) = if (!nonFinite) "to_jsonb($sql)" else shared(sql) { (s) ->
        "CASE WHEN pg_typeof($s) IN ('numeric'::regtype, 'double precision'::regtype) AND jsonb_typeof(to_jsonb($s)) = 'string' " +
            "THEN CASE to_jsonb($s) #>> '{}' WHEN 'NaN' THEN $NOT_A_NUMBER_JSON WHEN 'Infinity' THEN $INFINITY_JSON ELSE $NEGATIVE_INFINITY_JSON END " +
            "ELSE to_jsonb($s) END"
    }

    override fun typeOf(json: String) = "jsonb_typeof($json)"

    override fun isJsonNull(json: String) = "COALESCE(jsonb_typeof($json), 'null') = 'null'"

    override fun nullIfJsonNull(json: String) = "NULLIF($json, 'null'::jsonb)"

    /** Where the statement is given NaN or an infinity, a number past any double's is `numeric`'s NaN or infinity: see the class. */
    override fun number(json: String, taken: NumberTaken?) = shared(json) { (x) ->
        val read = "CAST($x #>> '{}' AS numeric)"
        // A value of another kind fails, where a function of numbers takes it and only the row tells its kind (#1010).
        val other = taken?.let { "WHEN ${numberOther(it, "jsonb_typeof($x)")} THEN CAST(${numberFailure(it, x)} AS numeric) " } ?: ""
        if (!nonFinite) "CASE WHEN jsonb_typeof($x) = 'number' THEN $read ${other}END"
        else "CASE WHEN jsonb_typeof($x) = 'number' THEN CASE WHEN $x = $NOT_A_NUMBER_JSON THEN 'NaN'::numeric " +
            "WHEN $x >= '$INFINITE'::jsonb THEN 'Infinity'::numeric WHEN $x <= '-$INFINITE'::jsonb THEN '-Infinity'::numeric ELSE $read END ${other}END"
    }

    /** By its JSON type alone: NaN and the infinities, as a statement given one writes them, are JSON numbers too ([number]). */
    override fun notNumber(json: String) = "COALESCE(jsonb_typeof($json), 'null') NOT IN ('null', 'number')"

    /** Whether the JSON [json] is NaN, as a statement given one writes it: see the class. */
    private fun isNaN(json: String) = "($json = $NOT_A_NUMBER_JSON)"

    /** Only where the statement is given or works out NaN or an infinity ([nonFinite]): Postgres's JSON holds none. */
    override fun nanOf(json: String) = if (nonFinite) isNaN(json) else null

    /** A number past any double's, which stands for an infinity, or for NaN, which [nanOf] reads first: see the class. */
    override fun infiniteOf(json: String) =
        if (nonFinite) "(jsonb_typeof($json) = 'number' AND ($json >= '$INFINITE'::jsonb OR $json <= '-$INFINITE'::jsonb))" else null

    /**
     * By `jsonb_typeof` once, where a value of another kind fails ([other]) or the number may stand for NaN or an infinity: only
     * where the statement is given or works one out ([nonFinite]), and of no property read from the store ([stored]), as `jsonb`
     * holds neither and a write given one is refused ([refuseNonFiniteWrite]) (#1004, measured). A number past a double's that a
     * write works out, `1e308 * 10`, is stored as the number it is, and as a count is past the range all the same. Else as
     * [nanOf] and [number] read it.
     */
    override fun wholeByKind(json: String, failing: (String) -> String, other: String?, stored: Boolean): String? {
        val finite = !nonFinite || stored
        if (other == null && !nonFinite) return null
        return shared(json) { (x) ->
            val whole = "TRUNC(CAST($x #>> '{}' AS numeric))"
            val numbers = if (finite) whole else "CASE WHEN ${isNaN(x)} THEN 0 WHEN $x >= '$INFINITE'::jsonb OR $x <= '-$INFINITE'::jsonb THEN ${failing(x)} ELSE $whole END"
            if (other == null) "CASE WHEN jsonb_typeof($x) = 'number' THEN $numbers END"
            else "CASE COALESCE(jsonb_typeof($x), 'null') WHEN 'number' THEN $numbers WHEN 'null' THEN NULL ELSE $other END"
        }
    }

    /** Only where the statement is given or works out NaN or an infinity ([nonFinite]): Postgres's JSON holds none. */
    override val nonFiniteHeld get() = nonFinite

    /** By the numbers that stand for NaN and the infinities (see the class), NaN's first, as it is past an infinity's. */
    override fun nonFiniteName(json: String) = "CASE WHEN ${isNaN(json)} THEN 'NaN' WHEN jsonb_typeof($json) = 'number' AND $json >= '$INFINITE'::jsonb " +
        "THEN 'Infinity' WHEN jsonb_typeof($json) = 'number' AND $json <= '-$INFINITE'::jsonb THEN '-Infinity' END"

    /** Whether the JSON [json] is or holds NaN, at any depth, as a statement given one writes it: see the class. */
    private fun holdsNaN(json: String) = "jsonb_path_exists($json, '\$.** ? (@ == \$n)', jsonb_build_object('n', $NOT_A_NUMBER_JSON))"

    /** Only where the statement is given or works out NaN or an infinity ([nonFinite]): Postgres's JSON holds no NaN. */
    override fun bareNaN(json: String) = if (nonFinite) isNaN(json) else null

    /** Postgres joins `x IN list` of a list read again as a semi-join, by its equality of JSON, which hashes alike what is equal. */
    override val rereadsOneRowLists get() = true

    /**
     * Equal as Cypher compares them: each as its [exactJson], equal as JSON, which compares the `numeric`s exactly; and where
     * the statement is given NaN or an infinity, holding no NaN, which is equal to nothing. Neither is known to be a list or a
     * map, as two properties aren't: a list or a map holding a number past 2^53 is compared as `jsonb`, by its stored decimals,
     * not walked ([containerEquals]), as walking it on every row cost more than the comparison (drivine-cypher-spec#596, #697).
     */
    override fun jsonEquals(x: String, y: String): String = exactEquals(x, y, scalar = scalarLiteral(x) || scalarLiteral(y), walk = false)

    /**
     * As [jsonEquals], where either is known to be a list or a map the statement makes or is given: each number in it past
     * 2^53, at any depth, by its exact value ([exactValue]), so `[2^60]` is equal to `[2^60.0]` (drivine-cypher-spec#596).
     */
    private fun containerEquals(x: String, y: String) = if (leaves) jsonEquals(x, y) else exactEquals(x, y, scalar = false, walk = true)

    /**
     * Whether [nullsEqual] is writing the comparison of two items it has reached, neither a list nor a map, which its walk
     * compares itself: [containerEquals] then compares them as [jsonEquals] does, a number past 2^53 by its exact value.
     */
    private var leaves = false

    /** As [jsonEquals], where one side is [scalar], known to be no list or map, and a list or a map is [walk]ed: see [spelledIn]. */
    private fun exactEquals(x: String, y: String, scalar: Boolean, walk: Boolean): String {
        // Beside a literal that is no whole number past 2^53, JSON's equality is Cypher's: no float is stored beside it as another number.
        if (!pastExactLiteral(x) || !pastExactLiteral(y)) return plainEquals(x, y)
        return shared(x, y) { (a, b) ->
            val exact = plainEquals(exactValue(a, walk), exactValue(b, walk), a)
            // A property's JSON is one of the other's two spellings wherever the two are equal: the index of it answers that, where
            // it answers no comparison of the property's exactJson ([spelledIn]).
            val (property, other) = (if (SqlText.arrowRead(a) != null) a to b else b to a).takeIf { SqlText.arrowRead(it.first) != null } ?: return@shared exact
            "(${spelledIn(property, other, scalar || !walk)} AND $exact)"
        }
    }

    /**
     * Whether [json] may be or hold a whole number past 2^53 ([exactJson]): any value but a literal ([literalJson]), or a list or
     * a map written of literals, that holds none. Beside such a value JSON's equality is Cypher's: a whole number past 2^53 in
     * the other is equal to nothing in it either way (drivine-cypher-spec#596).
     */
    private fun pastExactLiteral(json: String): Boolean {
        // A list or a map written of literals, `json_build_array(CAST('1' AS jsonb), …)`: nothing else in it but its literals and
        // its keys, each a quoted text. Read by hand, not by a regex: Java's takes a frame of its stack for each character a
        // repeated group matches, and a long text overflowed it.
        val outside = StringBuilder()
        var i = 0
        while (i < json.length) {
            if (json[i] != '\'') { outside.append(json[i++]); continue }
            val text = StringBuilder()
            var j = i + 1
            while (true) {
                if (j >= json.length) return true
                if (json[j] == '\'') { if (j + 1 < json.length && json[j + 1] == '\'') { text.append('\''); j += 2; continue } else break }
                text.append(json[j++])
            }
            i = j + 1
            if (outside.endsWith(LITERAL_START) && json.startsWith(LITERAL_END, i)) {
                outside.setLength(outside.length - LITERAL_START.length)
                i += LITERAL_END.length
                if (runCatching { CypherJson.readTree(text.toString()) }.getOrNull()?.let(::holdsPastExact) != false) return true
            }
        }
        return WRITTEN_CONTAINER.replace(outside, "").any { it.isLetterOrDigit() || it == '$' || it == '.' }
    }

    /** The text of the literal [json] ([literalJson]), its doubled quotes made single; null where it is no such literal. */
    private fun literalText(json: String): String? {
        if (!json.startsWith(LITERAL_START + "'") || !json.endsWith("'" + LITERAL_END)) return null
        val quoted = json.substring(LITERAL_START.length + 1, json.length - LITERAL_END.length - 1)
        // A quote alone inside would end the text before the literal does.
        return if (quoted.replace("''", "").contains('\'')) null else quoted.replace("''", "'")
    }

    /** Equal as JSON, and where the statement is given NaN or an infinity, [nan] holding none: see [jsonEquals]. */
    private fun plainEquals(x: String, y: String, nan: String = x) = if (!nonFinite) "$x = $y" else "($x = $y AND NOT ${holdsNaN(nan)})"

    /**
     * As [jsonEquals] where the value given is a whole number past 2^53, which a float may be stored beside as another
     * `numeric` ([exactJson]), or a list or a map that holds one, which is walked ([containerEquals]); as JSON beside any other,
     * which is equal to such a float only where JSON finds it so. Where the value given is or holds NaN or an infinity, no
     * other is equal to NaN as JSON.
     */
    override fun givenEquals(x: String, y: String, given: Any) = when {
        pastExactDoubles(given) -> (given is Iterable<*> || given is Map<*, *> || given is Array<*>).let { container -> exactEquals(x, y, scalar = !container, walk = container) }
        !nonFinite || !holdsNonFinite(given, encoder) -> super.givenEquals(x, y, given)
        else -> plainEquals(x, y)
    }

    /** As [givenEquals]: JSON's equality, unless [given] is a whole number past 2^53. */
    override fun givenMemberEquals(item: String, value: String, given: Any) = givenEquals(item, value, given)

    /** Two integers the statement makes are equal as JSON, which compares them exactly: neither is a float ([exactJson]). */
    override fun integerEquals(x: String, y: String, otherwise: () -> String) = "$x = $y"

    /**
     * Beside a list or a map the statement makes or is given, as [jsonEquals]: it may hold a whole number past 2^53, which `jsonb`
     * compares by its stored decimal (drivine-cypher-spec#596). Beside a text or a truth value as JSON ([numberlessScalarEquals]).
     */
    override fun numberlessEquals(x: String, y: String) = containerEquals(x, y)

    /** Beside a text or a truth value the statement makes or is given, as JSON: neither is a number ([exactJson]). */
    override fun numberlessScalarEquals(x: String, y: String) = plainEquals(x, y)

    /** As JSON, unless an item is a whole number past 2^53: see [givenEquals]. */
    override fun givenItemEquals(item: String, value: String, items: List<Any?>) =
        if (items.any(::pastExactDoubles)) jsonEquals(item, value) else plainEquals(item, value)

    /** As [containerEquals] where a list or a map in [given] holds a whole number past 2^53; else as [jsonEquals]. */
    override fun givenContainerItemEquals(item: String, value: String, given: org.drivine.cypher.json.JsonNode) =
        if (holdsPastExact(given)) containerEquals(item, value) else jsonEquals(item, value)

    /**
     * As JSON, unless an item is a whole number past 2^53 ([givenEquals]), or a list or a map that holds one, or whose items
     * aren't constants, and may ([containerEquals]).
     */
    override fun writtenItemEquals(item: String, value: String, items: List<Any?>) =
        when {
            items.any { it === UnknownItems || ((it is List<*> || it is Map<*, *>) && pastExactDoubles(it)) } -> containerEquals(item, value)
            items.any(::pastExactDoubles) -> jsonEquals(item, value)
            else -> plainEquals(item, value)
        }

    /**
     * The JSON [json] as Cypher compares it with `=`: a float that is a whole number past 2^53 as the integer it is, any other
     * value as it is. Postgres holds a float as its double's shortest decimal, `1152921504606847000.0` for 2^60, which is
     * 1152921504606846976: so the integer 2^60 was not equal to it, and the integer 1152921504606847000 was, where Neo4j finds
     * the first equal and the second not (drivine-cypher-spec#595). Neo4j compares an integer with a float past 2^53 as the
     * long it casts the float to, exactly, and the cast saturates at 2^63: the float 2^63, whose shortest decimal is
     * 9223372036854776000, is Long max, and -2^63 Long min; a float past them is equal to no integer, and stays itself. Below
     * 2^53 every whole float's decimal is the integer it is, and no other float is equal to an integer. A float is a number
     * with a point ([integral]); each test is a `CASE` of its own, as SQL takes an `AND`'s sides in no order, and a text cast
     * to a number fails.
     */
    private fun exactJson(json: String) = shared(json) { (x) ->
        val n = "CAST($x #>> '{}' AS numeric)"
        "CASE WHEN jsonb_typeof($x) = 'number' AND ($x #>> '{}') !~ '^-?[0-9]+$' THEN CASE WHEN abs($n) < $EXACT_DOUBLES THEN $x " +
            "WHEN $n = $FLOAT_2_63 THEN '$LONG_MAX'::jsonb WHEN $n = -$FLOAT_2_63 THEN '$LONG_MIN'::jsonb " +
            "WHEN abs($n) >= $TWO_TO_63 THEN $x ELSE to_jsonb(CAST(CAST($n AS float8) AS bigint)) END ELSE $x END"
    }

    /**
     * The JSON [json] as [exactJson] gives it, and a list or a map with each number in it, at any depth, so given: Postgres
     * compares lists and maps item by item as `jsonb`, by the stored decimals, so `[2^60]` was unequal to `[2^60.0]`
     * (drivine-cypher-spec#596). Each number in it past 2^53 is set in its place by a walk of the value ([exactWalk]). Only a
     * list or a map whose text has 16 digits in a row ([pastExactContainer]), as a number from 2^53 has, is walked; any other
     * compares as it is. Unless [walk], none is: the value as [exactJson] gives it ([jsonEquals]).
     */
    private fun exactValue(json: String, walk: Boolean = true) = if (!walk) exactJson(json) else shared(json) { (x) ->
        "CASE WHEN ${pastExactContainer(x)} THEN (${exactWalk(x)}) ELSE ${exactJson(x)} END"
    }

    /**
     * [exactValue]'s walk of the list or map [x]: a recursion over a stack of what is left to see, held as JSON, which sets each
     * number past 2^53 in its place in the value as it reaches it. A frame `[path, value]` is a value to see at its path (a
     * `text[]`, written as text); `[path, items, i, isMap]` is a list or a map's items, the next of them the `i`th. A map's
     * items are its `keyvalue()`.
     *
     * Each step is a function of one row, with no set-returning function: Postgres costs a walk by `jsonb_array_elements` and
     * `jsonb_each`, held in an expression, as if it read 100 rows from each at each step, and the estimate, over 10,000 rows,
     * took the plan past JIT's thresholds, whose compiling cost 0.2 to 0.8 s a statement that ran in 5 to 25 ms.
     */
    private fun exactWalk(x: String): String {
        val t = "ew.st -> -1"
        val step = "SELECT jsonb_array_length($t) AS n, $t ->> 0 AS p, $t -> 1 AS v, CAST($t ->> 2 AS int) AS i, CAST($t ->> 3 AS boolean) AS o"
        val past = "jsonb_typeof(ewt.v) = 'number' AND (ewt.v #>> '{}') !~ '^-?[0-9]+$' AND abs(CAST(ewt.v #>> '{}' AS numeric)) >= $EXACT_DOUBLES"
        val res = "CASE WHEN ewt.n = 2 AND $past THEN jsonb_set(ew.res, CAST(ewt.p AS text[]), ${exactJson("ewt.v")}) ELSE ew.res END"
        val key = "CASE WHEN ewt.o THEN ewt.v -> ewt.i ->> 'key' ELSE CAST(ewt.i AS text) END"
        val item = "CASE WHEN ewt.o THEN ewt.v -> ewt.i -> 'value' ELSE ewt.v -> ewt.i END"
        val next = "jsonb_build_array(jsonb_build_array(ewt.p, ewt.v, ewt.i + 1, ewt.o), jsonb_build_array(CAST(array_append(CAST(ewt.p AS text[]), $key) AS text), $item))"
        val st = "CASE WHEN ewt.n = 4 THEN CASE WHEN ewt.i < jsonb_array_length(ewt.v) THEN (ew.st - -1) || $next ELSE ew.st - -1 END " +
            "WHEN jsonb_typeof(ewt.v) = 'array' THEN (ew.st - -1) || jsonb_build_array(jsonb_build_array(ewt.p, ewt.v, 0, false)) " +
            "WHEN jsonb_typeof(ewt.v) = 'object' THEN (ew.st - -1) || jsonb_build_array(jsonb_build_array(ewt.p, jsonb_path_query_array(ewt.v, '$.keyvalue()'), 0, true)) " +
            "ELSE ew.st - -1 END"
        return "WITH RECURSIVE ew (res, st) AS (SELECT $x, jsonb_build_array(jsonb_build_array(CAST('{}' AS text), $x)) " +
            "UNION ALL SELECT $res, $st FROM ew, LATERAL ($step) ewt WHERE jsonb_array_length(ew.st) > 0) " +
            "SELECT ew.res FROM ew WHERE jsonb_array_length(ew.st) = 0"
    }

    /** Whether the JSON [json] is a list or a map whose text has 16 digits in a row, as a number from 2^53 has: see [exactValue]. */
    private fun pastExactContainer(json: String) =
        // 16 digits in a row, found with translate and strpos: a regex with a count (`[0-9]{16}`) is compiled again on each
        // connection, and took 0.2 to 0.8 s a statement where the rest took 5 to 25 ms.
        "(jsonb_typeof($json) IN ('array', 'object') AND strpos(translate(CAST($json AS text), '012345678', '999999999'), '$SIXTEEN_NINES') > 0)"

    /**
     * The other way the JSON [json] may be held beside an integer or a float Cypher finds equal to it: an integer past 2^53 as
     * the float it rounds to is written ([exactJson]), a float as [exactJson] gives it; any other value as it is. So an index
     * of the JSON finds both, `IN` the two.
     */
    private fun otherSpelling(json: String) = shared(json) { (x) ->
        val n = "CAST($x #>> '{}' AS numeric)"
        "CASE WHEN jsonb_typeof($x) = 'number' AND ($x #>> '{}') ~ '^-?[0-9]+$' THEN CASE WHEN abs($n) >= $EXACT_DOUBLES AND abs($n) <= $TWO_TO_63 " +
            "THEN to_jsonb(CAST(CAST(CAST($n AS float8) AS text) AS numeric)) ELSE $x END ELSE ${exactJson(x)} END"
    }

    override fun integral(json: String) = shared(json) { (x) -> "(jsonb_typeof($x) = 'number' AND ($x #>> '{}') ~ '^-?[0-9]+$')" }

    override fun text(json: String, taken: TextTaken?) = shared(json) { (x) ->
        "CASE WHEN jsonb_typeof($x) = 'string' THEN $x #>> '{}' ${taken?.let { "WHEN ${takenOther(it, "jsonb_typeof($x)")} THEN CAST(${takenFailure(it, x)} AS text) " } ?: ""}END"
    }

    /** Of the type `text`, which a function of any type, `to_jsonb` among them, takes as it takes a text read. */
    override fun textLiteralOf(text: String) = "CAST(${literal(text)} AS text)"

    override fun tagKind(json: String) = "($json ->> '\$t')"

    override fun tagText(json: String) = "($json ->> 'v')"

    override fun tagKey(json: String) = "($json ->> 's')"

    /** `jsonb`, as a stored value is: a tag the statement makes compares with one it reads with no cast. */
    override fun tagObject(entries: List<Pair<String, String>>) = "jsonb_build_object(${entries.joinToString(", ") { (key, value) -> "${literal(key)}, $value" }})"

    override fun boolOf(json: String) = shared(json) { (x) -> "CASE WHEN jsonb_typeof($x) = 'boolean' THEN CAST($x AS boolean) END" }

    /**
     * A `numeric` with a fraction, so a whole one is written `2.0`, as a graph engine writes a float, and stays one in arithmetic;
     * without the zeros its scale leaves after its digits (`trim_scale`), so `avg` of whole numbers is `1999.0`, not
     * `1999.0000000000000000`.
     */
    override fun float(sql: String) = "(trim_scale(CAST($sql AS numeric)) + 0.0)"

    /**
     * Integers summed as `numeric`, exactly, as Neo4j sums them as longs. Where any is a float, summed as doubles, as Neo4j
     * sums them, and written through `float8`'s text, which keeps the digits Java writes: `0.1` and `0.2` sum to
     * `0.30000000000000004`, where `numeric` gave `0.3` (#793). A float is told by the exact sum's scale, which a sum of any
     * float's `numeric` has. A sum of integers past a long's range is the double of their exact sum, as Neo4j's is (#339):
     * `sum(DISTINCT …)` of two longs that round to the same double keeps both. An integer past a double's precision summed
     * with a float is summed as a double, as Oracle sums it, where Neo4j sums the longs before the first float exactly, so
     * its sum depends on the order of the values. A number within a double's least, as only a `numeric` worked out past one
     * is, is summed as 0. A sum past a double's range fails, where Neo4j's is an infinity; so does one with a number past it,
     * as only a `numeric` worked out past one is.
     */
    override fun sum(json: String, distinct: String, rows: Boolean, kind: Value.Known?): String {
        val numbers = number(json)
        // Each number as a double, one within a double's least as 0, which `float8` reads, where it fails one past it.
        val double = "CAST(round($numbers, $DOUBLE_PLACES) AS float8)"
        // Both sums bound once, in a subquery of their own: an aggregate there of the outer query's values only is its group's.
        // One of no column, as of a constant or a parameter ([rows] false), would be the subquery's own, of its one row:
        // written in the query itself, each as often as it is read.
        val (sum, doubles) = if (rows) "sm.s" to "sm.d" else "sum($distinct$numbers)" to "sum($distinct$double)"
        // The doubles' sum where any is a float, else the exact one's double: `float8`, as the CASE takes it of the two.
        val float = "CASE WHEN scale($sum) > 0 THEN $doubles ELSE $sum END"
        val result = "CASE WHEN scale($sum) > 0 OR $sum NOT BETWEEN ${Long.MIN_VALUE} AND ${Long.MAX_VALUE} THEN ${scalar(float("CAST($float AS text)"))} " +
            "ELSE ${scalar("COALESCE($sum, 0)")} END"
        return if (!rows) result else "(SELECT $result FROM (SELECT sum($distinct$numbers) AS s, sum($distinct$double) AS d) sm)"
    }

    /**
     * A number as `float8`, from its `numeric`, which Postgres reads as the double nearest it, as Java's `(double)` of a long
     * is; NaN and the infinities, where the statement may hold them ([number]), as `float8`'s own, NaN ordered last. No
     * `numeric` is a negative zero, so Neo4j's -0.0 before 0.0 is none here (drivine4j#552).
     */
    override fun percentileDouble(json: String) = "CAST(${number(json)} AS double precision)"

    override fun percentileNaN(double: String) = "$double = 'NaN'::float8"

    /** Each product as IEEE's, where `float8`'s `*` fails one that rounds to 0 ([PercentileSql.interpolatedExactly]). */
    override fun percentileInterpolated(lo: String, hi: String, i: String) = PercentileSql.interpolatedExactly(lo, hi, i)

    override fun percentileSorted(item: String, order: String) = "COALESCE(jsonb_agg($item ORDER BY $order), '[]'::jsonb)"

    override fun percentileItem(list: String, place: String) = "($list -> CAST($place AS integer))"

    /** By its text, every digit the double holds, as [sum] writes a double, where `numeric` of a `float8` keeps 15. */
    override fun percentileFloat(double: String) = scalar(float("CAST($double AS text)"))

    /**
     * Of two integers, exactly, in `numeric`; where either is a float, in doubles, as Neo4j works it out ([inDoubles]): `0.1 * 3`
     * is `0.30000000000000004`, where `numeric` gave `0.3` (#793). A quotient is of a float, as an integer divided by an integer
     * is a whole number, worked out before this is reached: of two the statement makes integers ([integers]), never reached, so
     * written as before, with nothing bound. Where the statement may work NaN or an infinity out ([nonFinite]), a
     * number divided by a float zero is one, as in Java: NaN for zero or NaN, else the infinity of the dividend's sign, where
     * `numeric` fails (#408), and so is a float, NaN or an infinity divided by an integer zero, as Neo4j 2026.11.0 works one out
     * as the statement runs (#899). A float has a scale, an integer none, and NaN and the infinities a null one ([floatZero]): an
     * integer divided by an integer zero fails still, as on Neo4j.
     */
    override fun arithmetic(a: String, b: String, operator: String, integers: Boolean, ranged: Boolean) = when {
        operator != "/" -> scalar(inDoubles(a, b, operator, integers = integers, checked = !ranged))
        !nonFinite -> scalar(float(inDoubles(a, b, operator, floats = !integers, integers = integers)))
        else -> scalar(float(shared(number(a), number(b)) { (x, y) ->
            "CASE WHEN ${floatZero(x, y)} THEN CASE WHEN $x = 'NaN' OR $x = 0 THEN 'NaN'::numeric WHEN $x > 0 THEN 'Infinity'::numeric " +
                "WHEN $x < 0 THEN '-Infinity'::numeric END ELSE ${if (integers) "$x / $y" else inDoubles(x, y, "($x / $y)", ranged(a) to ranged(b)) { p, q -> "$p / $q" }} END"
        }))
    }

    /** Always a float, as Cypher's `^` is, and so in doubles ([inDoubles]): `2.0 ^ 0.5` is `1.4142135623730951`, where `numeric` gave `1.414213562373095` (#793). */
    override fun power(x: String, y: String) = scalar(float(shared(number(x), number(y)) { (a, b) ->
        inDoubles(a, b, "power($a, $b)", ranged(x) to ranged(y)) { p, q -> "power($p, $q)" }
    }))

    /**
     * `x [operator] y` of the JSON numbers [x] and [y], a `numeric`: exactly, of two integers ([integers] where the statement
     * makes both); and where either is a float ([floats], true where the caller knows one is), in doubles, as Neo4j works it
     * out ([inDoubles]). Where [checked], two integers past a long's range fail ([longRanged]).
     */
    private fun inDoubles(x: String, y: String, operator: String, floats: Boolean = false, integers: Boolean = false, checked: Boolean = false): String {
        val known = if (floats) true else if (integers) false else floatsKnown(x, y)
        // An integer zero written beside a + or a -, as a negation is compiled (`0 - x`): exact, a double's as a decimal's.
        val zero = operator in setOf("+", "-") && listOf(x, y).any { WRITTEN_NUMBER.matchEntire(it)?.groupValues?.get(1) == "0" }
        if (known == false || zero) return "(${number(x)} $operator ${number(y)})".let { if (checked) longRanged(it, x, y, known == false) else it }
        return shared(number(x), number(y)) { (a, b) ->
            inDoubles(a, b, "($a $operator $b)", ranged(x) to ranged(y), floatsTest(a, b, known), kept = { r -> if (checked) longRanged(r, x, y, false) else r }) { p, q -> "$p $operator $q" }
        }
    }

    /**
     * A float's `numeric` has a scale always ([float], and as the store layout writes one), and an integer's none: so a result of
     * no scale is of two integers, and fails past a long's range, where `numeric` went on past it (#822). Where the statement
     * makes both integers ([integers]), only the range is tested. NaN and the infinities have no scale to test. A side of no
     * scale past a long's range is a float whose fraction jsonb dropped, as it writes 1e20 (`host.yaml`): it fails nothing.
     */
    override fun longRanged(result: String, a: String, b: String, integers: Boolean) = rangeTested(result) { r ->
        val integral = if (integers) "" else "scale($r) = 0 AND " + listOf(a, b).distinct().joinToString("") { "${number(it)} BETWEEN $LONG_MIN AND $LONG_MAX AND " }
        "CASE WHEN $integral$r NOT BETWEEN $LONG_MIN AND $LONG_MAX THEN ${failure(LONG_OVERFLOW, r)} ELSE $r END"
    }

    /** Whether either of the JSON numbers [x] and [y] is a float, where the statement writes both, or one a float: else null. */
    private fun floatsKnown(x: String, y: String) = if (writtenIntegers(x, y)) false else if (writtenFloat(x) == true || writtenFloat(y) == true) true else null

    /**
     * The test that either of the `numeric`s [a] and [b], read from JSON numbers, is a float, as the statement runs: none where
     * it is [known]. A float's text has a point and an integer's none ([integral]), as its `numeric` has a scale or none.
     */
    private fun floatsTest(a: String, b: String, known: Boolean?) = if (known == true) null else "(scale($a) > 0 OR scale($b) > 0)"

    /**
     * `a % b` of the JSON numbers [a] and [b]: of two integers, exactly; where either is a float, as Java's `%` of doubles,
     * which is exact, the remainder of the doubles themselves: `0.3 % 0.1` is `0.09999999999999998`, where `numeric`'s, of the
     * decimals written, was `0` (#793). Worked out in `float8` as `|x| - q·|y|`, `q` the whole quotient: `q·|y|` as the double
     * nearest it and its error, by Dekker's product of the two split by Veltkamp's 2^27 + 1, each exact, so the remainder, which a
     * double holds, is exact; a quotient that `float8`'s division rounds to the next whole number is put right by `|y|`.
     * The remainder has [a]'s sign. Of two the statement makes integers ([integers]), as before. Only where the quotient is
     * below 2^53, so it is a whole double, and the sides within bounds no step passes ([REMAINDER_MOST], [REMAINDER_LEAST]): else,
     * where both are doubles other than 0 and an infinity, `numeric`'s `mod` of the doubles' exact values ([exactValue]): `1e300 % 1e-300`
     * is `4.891554850853602E-301`, as on Neo4j (#809); and else
     * as before ([modulo]), as of NaN, an infinity or a zero divisor.
     */
    override fun remainder(a: String, b: String, integers: Boolean): String {
        val known = floatsKnown(a, b)
        if (known == false || integers) return super.remainder(a, b, integers)
        return scalar(shared(number(a), number(b)) { (x, y) ->
            val test = listOfNotNull(
                floatsTest(x, y, known), "($x = 0 OR abs($x) BETWEEN $DOUBLE_LEAST AND $REMAINDER_MOST)",
                "abs($y) BETWEEN $REMAINDER_LEAST AND $REMAINDER_MOST",
                // A quotient of at least 1: `float8`'s division fails one that is 0 ("value out of range: underflow"), where the
                // remainder is the dividend, as the branches past these give it.
                "abs($x) BETWEEN abs($y) AND $EXACT_DOUBLES * abs($y)",
            ).joinToString(" AND ")
            shared(test) { (ok) ->
                val (t, d, m) = Triple("fm_t", "fm_d", "fm_m")
                fun split(v: String) = "($VELTKAMP * $v - ($VELTKAMP * $v - $v))"
                val error = "((($d.yh * $d.qh - $d.p) + $d.yh * ($d.q - $d.qh)) + ($d.y - $d.yh) * $d.qh) + ($d.y - $d.yh) * ($d.q - $d.qh)"
                val remainder = "(SELECT sign($m.x) * CASE WHEN $m.r < 0 THEN $m.r + $m.y WHEN $m.r >= $m.y THEN $m.r - $m.y ELSE $m.r END " +
                    "FROM (SELECT $d.s AS x, $d.y, (abs($d.s) - $d.p) - ($error) AS r " +
                    "FROM (SELECT $t.s, $t.y, $t.q, $t.q * $t.y AS p, ${split("$t.y")} AS yh, ${split("$t.q")} AS qh " +
                    "FROM (SELECT $t.s, $t.y, trunc(abs($t.s) / $t.y) AS q " +
                    "FROM (SELECT CAST(CASE WHEN $ok THEN $x END AS float8) AS s, abs(CAST(CASE WHEN $ok THEN $y END AS float8)) AS y) $t) $t) $d) $m)"
                // Past those bounds, a quotient past 2^53 among them, of the doubles' exact values, where both are doubles other
                // than 0, the least among them (#809).
                val wide = listOfNotNull(floatsTest(x, y, known), "abs($x) BETWEEN $UNDERFLOWS AND $OVERFLOWS", "abs($y) BETWEEN $UNDERFLOWS AND $OVERFLOWS").joinToString(" AND ")
                shared(wide) { (exactly) ->
                    fun double(n: String) = "abs(CAST(CASE WHEN $exactly THEN $n END AS float8))"
                    val exact = "(sign($x) * mod(${exactValue(double(x))}, ${exactValue(double(y))}))"
                    "CASE WHEN $ok THEN ${float("CAST($remainder AS text)")} WHEN $exactly THEN ${float("CAST(CAST($exact AS float8) AS text)")} ELSE ${modulo(x, y)} END"
                }
            }
        })
    }

    /**
     * The exact value of the positive double [v], a `float8`, the least below a double's normal range among them, as a
     * `numeric`, where a cast keeps 15 digits: its bits as a whole number, by [v] scaled by a power of two, in two halves, so
     * neither passes a double's range, each exact, and times 2 to its exponent less 52, as `5^k · 10^-k` where that is `2^-k`.
     * Its exponent by its logarithm, from the least double's, -1074, to the greatest's, 1023, put right where that rounds past a power of two.
     */
    private fun exactValue(v: String): String {
        val (e, f) = "ev_e" to "ev_f"
        val two = "CAST(2 AS float8)"
        return "(SELECT CAST(CAST($e.v * power($two, (52 - $e.e) / 2) * power($two, 52 - $e.e - (52 - $e.e) / 2) AS bigint) AS numeric) * " +
            "CASE WHEN $e.e >= 52 THEN power(CAST(2 AS numeric), $e.e - 52) " +
            "ELSE power(CAST(5 AS numeric), 52 - $e.e) * CAST('1e-' || (52 - $e.e) AS numeric) END " +
            "FROM (SELECT $f.v, $f.e + CASE WHEN $f.v / power($two, $f.e) >= 2 THEN 1 WHEN $f.e > -1074 AND $f.v / power($two, $f.e) < 1 THEN -1 ELSE 0 END AS e " +
            "FROM (SELECT $v AS v, LEAST(GREATEST(CAST(floor(ln($v) / ln(2)) AS integer), -1074), 1023) AS e) $f) $e)"
    }

    /**
     * [exact], a `numeric` of the `numeric`s [a] and [b]; where [floats] holds, or is null, [double] of them as `float8`, as Neo4j
     * works a float out, and written through its text, which holds the fewest digits that read back as that double, as Java
     * writes one: so a result, and what compares with it, sorts it or writes it, is Neo4j's to the last digit (#793). Only
     * where [exact] is 0 or within a double's normal range, and both are 0 or doubles up to its most, those below its normal range
     * among them, which `float8` holds and works with as Java does ([ranged]: not tested where a side is known to be): past it
     * `float8`'s operators fail ("value out of range"), where Java gives an infinity or 0.0, and [exact] is written as
     * [pastRange] gives it, and then as [kept] has it (a long's range tested, [longRanged]). NaN and the
     * infinities, which `numeric` holds where the statement may work one out, are past it too. Each side `float8` reads is
     * null unless the test holds, so Postgres, which works out what it can as it plans, a `CASE`'s branches too, works out
     * none past a double's range from sides the statement writes or gives.
     */
    private fun inDoubles(
        a: String, b: String, exact: String, ranged: Pair<Boolean, Boolean>, floats: String? = null, kept: (String) -> String = { it }, double: (String, String) -> String,
    ): String =
        shared(exact) { (r) ->
            fun inRange(n: String) = "($n = 0 OR abs($n) BETWEEN $DOUBLE_LEAST AND $DOUBLE_MOST)"
            // A side below a double's normal range is the double its text reads as, which `float8` holds (#809).
            fun sideInRange(n: String) = "($n = 0 OR abs($n) BETWEEN $UNDERFLOWS AND $DOUBLE_MOST)"
            val test = listOfNotNull(floats, sideInRange(a).takeUnless { ranged.first }, sideInRange(b).takeUnless { ranged.second }, inRange(r)).joinToString(" AND ")
            shared(test) { (ok) ->
                fun side(n: String) = "CAST(CASE WHEN $ok THEN $n END AS float8)"
                "CASE WHEN $ok THEN ${float("CAST(${double(side(a), side(b))} AS text)")} ELSE ${kept(pastRange(r))} END"
            }
        }

    /**
     * The `numeric` [r], worked out exactly past a double's normal range, as the double Java gives of it where the statement is
     * compiled to read NaN and the infinities ([nonFinite]), as one that reads a float it works out again is
     * ([SqlCypherCompiler.worksOutPastRange]): past [OVERFLOWS] an infinity of its sign, below [UNDERFLOWS] 0.0, and between them
     * the double nearest it, through `float8`, which holds the doubles below its normal range too, so that `x * 10 / 10` of
     * `1e308` is an infinity, and `x * x = 0.0` of `1e-200` true, as on Neo4j (#809). NaN and the infinities stay as they are.
     * Elsewhere [r] as it is, a number past a double's, which the rows give back as an infinity, or within its least, as 0.0.
     */
    private fun pastRange(r: String) = if (!nonFinite) r else shared("abs($r) BETWEEN $UNDERFLOWS AND $OVERFLOWS") { (double) ->
        // Null unless it is such a double, as [inDoubles]' sides are, so Postgres, which works out a CASE's branches as it plans
        // where they are constants, never casts one past a double's range.
        // One within a double's normal range, or 0, as it is: an integer, which no `float8` is to make a float of, reaches here
        // too, as [inDoubles] works integers out exactly.
        "CASE WHEN $r = 0 OR abs($r) BETWEEN $DOUBLE_LEAST AND $DOUBLE_MOST THEN $r " +
            "WHEN $double THEN ${float("CAST(CAST(CASE WHEN $double THEN $r END AS float8) AS text)")} WHEN abs($r) < $UNDERFLOWS THEN 0.0 " +
            "ELSE sign($r) * 'Infinity'::numeric END"
    }

    /**
     * Whether the JSON [json] is a number written in the statement that is 0 or within a double's normal range, as [inDoubles]
     * tests one: a number it can't tell so is tested as the statement runs.
     */
    private fun ranged(json: String) = WRITTEN_NUMBER.matchEntire(json)?.groupValues?.get(1)?.let { text ->
        val value = text.toDoubleOrNull() ?: return@let false
        if (value == 0.0) text.substringBefore('e').substringBefore('E').none { it in '1'..'9' }
        else kotlin.math.abs(value) in 1e-307..1e308
    } == true

    /** Whether the JSON [x] and [y] are both integers written in the statement, so [inDoubles] works them out exactly, as before. */
    private fun writtenIntegers(x: String, y: String) = writtenFloat(x) == false && writtenFloat(y) == false

    /** Whether the JSON [json] is a number written in the statement, and a float: null where it is no such number. */
    private fun writtenFloat(json: String): Boolean? = WRITTEN_NUMBER.matchEntire(json)?.let { it.groupValues[1].any { c -> c == '.' || c == 'e' || c == 'E' } }

    override fun jsonArray(items: List<String>) = spliced(items, MOST_ARGUMENTS) { "json_build_array(${it.joinToString(", ")})" }

    override fun jsonObject(entries: List<Pair<String, String>>) =
        spliced(entries, MOST_ARGUMENTS / 2) { part -> "json_build_object(${part.joinToString(", ") { (key, value) -> "${literal(key)}, $value" }})" }

    /**
     * What [build] writes of [items], where they are at most [most]; past them, as Postgres takes no more than 100 arguments
     * to a function (#332), what it writes of each part of them, spliced as text into the text one call would write of
     * them all: the first part without its closing bracket, the last without its opening one, and those between without
     * either, joined as `json_build_array` and `json_build_object` join their items. It stays `json`, so the keys of a map
     * keep their order, where `jsonb`'s `||` would sort them.
     */
    private fun <T> spliced(items: List<T>, most: Int, build: (List<T>) -> String): String {
        if (items.size <= most) return build(items)
        val parts = items.chunked(most)
        return parts.withIndex().joinToString(" || ', ' || ", "CAST(", " AS json)") { (i, part) ->
            val text = "CAST(${build(part)} AS text)"
            when (i) {
                0 -> "left($text, -1)"
                parts.lastIndex -> "right($text, -1)"
                else -> "right(left($text, -1), -1)"
            }
        }
    }

    override fun withEntries(json: String, entries: List<Pair<String, String>>) = "($json || CAST(${jsonObject(entries)} AS jsonb))"

    override fun propertyOf(json: String, key: String) = "($json -> ${literal(key)})"

    /**
     * A pattern's sources listed in its walk's order, `n1, e1, n2, e2, …`, not every node before the relationships: past
     * `join_collapse_limit` (8) relations Postgres keeps the order written, and a walk of four hops, nine relations, then had
     * its last node scanned whole beside the walk so far and hashed with it, a count spilling until the disk was full, where
     * three hops took 0.16 ms (#629). Listed so, the order Postgres keeps is the walk's, each node joined by its key once the
     * relationship that reaches it is.
     */
    override val joinsInWalkOrder = true

    override fun element(json: String, index: String) = "($json -> CAST($index #>> '{}' AS int))"

    /**
     * Read only where [json] is a list: Postgres keeps a JSON text, number or truth value as an array of one, and `->` of a
     * number reads it so, the value itself at 0 or -1, where the other SQL stores give null (#644). A map read so is null.
     */
    override fun untestedElement(json: String, index: String, items: Temporal?) = ofList(json) { element(it, index) }

    override fun keyed(json: String, key: String) = "$json -> ${escapedKey("($key #>> '{}')")}"

    /** The test a partial index over the label's nodes is made with: see [PostgresSql.holdsLabel]. */
    override fun hasLabel(labels: String, label: String) = PostgresSql.holdsLabel(labels, label, encoder)

    /**
     * A probe of the key for each row, which Postgres plans as a scan of the primary key's index whatever the table's
     * statistics say. As a plain join, a table whose statistics say it is empty while it still has pages, as an ANALYZE just
     * after a `DELETE` leaves it, was planned to compare each row with every row of a scan materialized, so a write over
     * 20,000 rows took 19 s where it takes under one (#644). A probe rescanned as a scan of the whole table is costed by
     * the table's pages, so the index is taken. `OFFSET 0` keeps the subquery from being pulled up into a plain join.
     */
    override fun keyJoin(table: String, row: String, key: String, id: String): String =
        lateral("SELECT * FROM $table $row WHERE $row.$key = $id OFFSET 0", row, optional = true, columns = emptyList())

    /**
     * A probe of the relationships of one end for each row, which Postgres plans as a scan of that end's index whatever the
     * table's statistics say. Joined plainly, a `MERGE`'s read of its pattern in a loop was planned, with the relationship
     * table analyzed while the loop's own rows were uncommitted (as an autovacuum or an autoanalyze landing mid-loop leaves
     * it: pages, no rows), as a scan of the whole of an index by the relationship's type alone, filtered for the row's node:
     * `MATCH (n) MERGE (n)-[:R]->(n)` took 18 s over 20,000 nodes where it takes 0.5 s (drivine4j#663, drivine#671). In the
     * probe the end's equality is the only condition an index can answer. `OFFSET 0` keeps the subquery from being pulled
     * up into a plain join.
     */
    override fun endProbe(rows: String, row: String, end: String, id: String): String =
        lateral("SELECT * FROM $rows $row WHERE $row.$end = $id OFFSET 0", row, optional = false, columns = emptyList())

    /**
     * None: a range index or a uniqueness constraint holds the property's JSON ([PostgresSql.indexed]), whose equality is the
     * compiler's own, `(props -> 'k') = $p`, which the index answers as it is.
     */
    override fun indexedEquality(property: String, value: String, of: IndexedProperty?): String? = null

    /**
     * The property's JSON, as its index holds it, equal to the [value]'s or, where it may be a number ([numbers]), to its [otherSpelling], `(props -> 'k') IN (x, …)`,
     * which the index answers for each row where a `CASE` around the comparison is not (#617): it holds wherever the comparison
     * does, as `jsonb`'s equality is the comparison's but for a whole number past 2^53 beside a float ([exactJson]), `1` equal
     * to `1.0` and `[1]` to `[1.0]`, and leaves the comparison to say where either is null.
     *
     * Where it may be a number, beside the `IN` the two [exactJson]s equal, which Postgres hashes or sorts to join two tables
     * by, as it did `=` of the two: of the `IN`, whose second side is worked out of the other row's value, it can do neither,
     * and `MATCH (a:T), (b:U) WHERE a.k = b.k` over 10,000 nodes each took 174 s in a nested loop, where it took 0.014 s
     * merged (drivine-cypher-spec#595). Not to be taken away as redundant: the `IN` is for the index, this for the join.
     */
    override fun indexedEqualityOfAny(property: String, value: String, of: IndexedProperty?, scalar: Boolean, numbers: Boolean, paired: Boolean, containers: Boolean): String? =
        SqlText.arrowRead(property)?.let {
            // A list or a map the statement makes that may hold a whole number past 2^53 is compared as a number is (#596).
            if (!numbers && !(containers && pastExactLiteral(value))) "$property = $value"
            else shared(value) { (v) -> "(${spelledIn(property, v, scalarLiteral(value) || !containers)} AND ${exactValue(property, containers)} = ${exactValue(v, containers)})" }
        }

    /**
     * The [property]'s JSON one of the [other]'s two spellings ([otherSpelling]), which its index answers; or, unless the other
     * is known to be a scalar, the property a list or a map that may hold a whole number past 2^53, which may hold several,
     * each spelt either way, and is left to the comparison (drivine-cypher-spec#596). Beside a scalar, the `IN` alone, which
     * an index answers.
     */
    private fun spelledIn(property: String, other: String, scalar: Boolean): String {
        val spelt = "$property IN ($other, ${otherSpelling(other)})"
        return if (scalar) spelt else "($spelt OR ${pastExactContainer(property)})"
    }

    /** Whether the JSON [json] is a literal ([literalJson]) that is no list or map. */
    private fun scalarLiteral(json: String): Boolean =
        literalText(json)?.let { runCatching { CypherJson.readTree(it) }.getOrNull() }?.let { !it.isArray && !it.isObject } == true

    /** The JSON [json]'s text, where it is a text: a property's read with `->>`, which costs less than `#>>`. */
    private fun textOf(json: String) = SqlText.arrowRead(json)?.let { (props, key) -> PostgresSql.propertyText(props, key) } ?: "($json #>> '{}')"

    /**
     * A whole number as the `bigint` the key is: a key compared with a `numeric` is cast to one, and read by no index. A number
     * that isn't whole, or is past a `bigint`, is no key. Each test is a `CASE` of its own, as SQL takes an `AND`'s sides in no
     * order, and a text cast to a number fails.
     */
    override fun keyValue(json: String) = shared(json) { (x) ->
        "(CASE WHEN jsonb_typeof($x) = 'number' THEN CASE WHEN ($x)::numeric = trunc(($x)::numeric) AND abs(($x)::numeric) <= 9223372036854775807 " +
            "THEN ($x)::numeric::bigint END END)"
    }

    override fun elements(json: String, alias: String) = "jsonb_array_elements($json) WITH ORDINALITY $alias (item, item_no)"

    override fun mapEntries(json: String, alias: String) = "jsonb_each($json) AS $alias (key, value)"

    /** The graph's `<graph>_key_text`, a SQL function Postgres inlines: see `PostgresDdl.keyText`. */
    override fun mapKeyText(key: String) = "$storedKeyText($key)"

    /** `jsonb_array_elements` fails for a value that is no list: a text, a number or a truth value is read as a list of it (#457). */
    override fun oneAsList(json: String) = shared(json) { (x) -> "CASE WHEN jsonb_typeof($x) IN ('string', 'number', 'boolean') THEN jsonb_build_array($x) ELSE $x END" }

    override fun itemAt(json: String, index: Int) = "($json -> $index)"

    override fun listSize(json: String) = "jsonb_array_length($json)"

    override fun conditionRead(json: String, maps: Boolean) = shared(json) { (x) ->
        "CASE jsonb_typeof($x) WHEN 'boolean' THEN CAST($x AS boolean) WHEN 'array' THEN ${listSize(x)} > 0 " +
            (if (maps) "WHEN 'object' THEN CASE WHEN ${tagKind(x)} IS NULL THEN TRUE END " else "") + "END"
    }

    override fun holdsNull(json: String) = "jsonb_path_exists($json, '$.** ? (@ == null)')"

    /** A list that holds JSON's null contains `[null]`, as `@>` reads it: a list held in it, or a map, does not. */
    override fun nullItem(json: String, entries: Boolean): String =
        if (entries) "EXISTS (SELECT 1 FROM jsonb_each(CASE WHEN jsonb_typeof($json) = 'object' THEN $json END) ni WHERE ${nullItem("ni.value", false)})"
        else shared(json) { (x) -> "(jsonb_typeof($x) = 'array' AND $x @> '[null]')" }

    /** PL/pgSQL works out an expression that reads no table without a query of its own. */
    override fun containerGuard(json: String) = "jsonb_typeof($json) IN ('array', 'object')"

    /**
     * A map is no tag where its kind isn't a tag's word or its text no text; a list's items read in one pass, its kinds counted
     * apart, whole and fractional numbers one, a tag by its kind. A map of properties has its first such value's number.
     */
    override fun unstorableItem(json: String, entries: Boolean): String {
        fun tag(x: String) = "COALESCE($x ->> '${ValueLayout.KIND}' IN ($tagWords) AND jsonb_typeof($x -> '${ValueLayout.TEXT}') = 'string', false)"
        fun item(x: String) = "CASE jsonb_typeof($x) WHEN 'object' THEN CASE WHEN ${tag(x)} THEN 0 ELSE $UNSTORABLE_MAP END " +
            "WHEN 'array' THEN (SELECT CASE WHEN bool_or(jsonb_typeof(ui) = 'array' OR jsonb_typeof(ui) = 'object' AND NOT ${tag("ui")}) THEN $UNSTORABLE_NESTED " +
            "WHEN COUNT(DISTINCT CASE jsonb_typeof(ui) WHEN 'object' THEN ui ->> '${ValueLayout.KIND}' WHEN 'null' THEN NULL ELSE jsonb_typeof(ui) END) > 1 THEN $UNSTORABLE_MIXED ELSE 0 END " +
            "FROM jsonb_array_elements($x) ui) ELSE 0 END"
        return if (!entries) item(json)
        else "CASE WHEN jsonb_typeof($json) = 'object' THEN COALESCE((SELECT uc.c FROM (SELECT ${item("ue.value")} AS c FROM jsonb_each($json) ue) uc WHERE uc.c > 0 LIMIT 1), 0) ELSE 0 END"
    }

    /**
     * A list's numbers each a float, where they are all numbers and one is a float: `jsonb` keeps a number's text, so a float
     * is one written with a fraction or an exponent (as [StoreValues.postgres] writes each), and a whole number is made one by
     * its text with `.0`, as a float that is a whole number is held. A map of properties has each of its values so.
     */
    override fun widenedNumbers(json: String, entries: Boolean, keys: Set<String>): String =
        if (entries) "CASE WHEN jsonb_typeof($json) = 'object' THEN (SELECT COALESCE(jsonb_object_agg(we.key, ${widenedNumbers("we.value", false, keys)}), '{}'::jsonb) FROM jsonb_each($json) we) ELSE $json END"
        else "CASE WHEN jsonb_typeof($json) = 'array' AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements($json) wn WHERE jsonb_typeof(wn) <> 'number') " +
            "AND EXISTS (SELECT 1 FROM jsonb_array_elements($json) wf WHERE CAST(wf AS text) ~ '[.eE]') " +
            "THEN (SELECT jsonb_agg(CASE WHEN CAST(wi.v AS text) ~ '[.eE]' THEN wi.v ELSE to_jsonb(CAST(CAST(wi.v AS text) || '.0' AS numeric)) END ORDER BY wi.n) " +
            "FROM jsonb_array_elements($json) WITH ORDINALITY wi (v, n)) ELSE $json END"

    /** [nullsEqual]'s comparison of two items, neither a list nor a map: see [leaves]. */
    private fun leaf(equals: (String, String) -> String): String {
        val outer = leaves
        leaves = true
        try { return equals("eqw.a", "eqw.b") } finally { leaves = outer }
    }

    /**
     * The pairs of [x]'s and [y]'s items, and of their items', at any depth, walked together: a list's by place, a map's by key, where
     * the two are lists or maps both. A place or a key that one has and the other has not pairs a value with SQL's null. Each
     * one's items and keys are arrays unnested, as [listKey]'s are, so the planner's estimate brings in no JIT.
     */
    override fun nullsEqual(x: String, y: String, equals: (String, String) -> String): String {
        fun entries(json: String, alias: String) =
            "SELECT CAST(${alias}e.n AS text) AS k, ${alias}e.v FROM unnest(ARRAY(SELECT jsonb_array_elements(CASE WHEN jsonb_typeof($json) = 'array' THEN $json END))) WITH ORDINALITY ${alias}e (v, n) " +
                "UNION ALL SELECT ${alias}o.key, $json -> ${alias}o.key FROM unnest(ARRAY(SELECT jsonb_object_keys(CASE WHEN jsonb_typeof($json) = 'object' THEN $json END))) ${alias}o (key)"
        val pair = "CASE WHEN eqw.a IS NULL OR eqw.b IS NULL THEN FALSE WHEN jsonb_typeof(eqw.a) = 'null' OR jsonb_typeof(eqw.b) = 'null' THEN NULL " +
            "WHEN jsonb_typeof(eqw.a) <> jsonb_typeof(eqw.b) THEN FALSE WHEN jsonb_typeof(eqw.a) IN ('array', 'object') THEN TRUE ELSE ${leaf(equals)} END"
        return "(WITH RECURSIVE eqw (a, b) AS (SELECT $x, $y UNION ALL " +
            "SELECT eqp.a, eqp.b FROM eqw CROSS JOIN LATERAL (SELECT eqa.v AS a, eqb.v AS b FROM (${entries("eqw.a", "eqa")}) eqa FULL JOIN (${entries("eqw.b", "eqb")}) eqb ON eqa.k = eqb.k) eqp " +
            "WHERE jsonb_typeof(eqw.a) = jsonb_typeof(eqw.b) AND jsonb_typeof(eqw.a) IN ('array', 'object')) " +
            "SELECT CASE WHEN bool_or(NOT eqt.v) THEN FALSE WHEN bool_or(eqt.v IS NULL) THEN NULL ELSE TRUE END FROM (SELECT $pair AS v FROM eqw) eqt)"
    }

    override fun aggregateList(value: String, order: String?) = "COALESCE(json_agg($value${order?.let { " ORDER BY $it" }.orEmpty()}), '[]'::json)"

    override fun aggregateMap(key: String, value: String) = "COALESCE(json_object_agg($key, $value), '{}'::json)"

    override fun collect(value: String, order: String?) =
        "COALESCE(json_agg($value${order?.let { " ORDER BY $it" }.orEmpty()}) FILTER (WHERE $value IS NOT NULL), '[]'::json)"

    override fun joinedTexts(text: String, order: String) = "string_agg($text, '' ORDER BY $order)"

    /**
     * A value that may be a number, or a list or a map that may hold one ([container]), by its [exactValue]: `jsonb` compares a
     * number by its stored decimal, so it kept the float 2^60, stored as `1152921504606847000.0`, apart from the integer 2^60 and
     * grouped it with the integer 1152921504606847000 (drivine-cypher-spec#683).
     */
    override fun groupedValue(json: String, container: Boolean): List<String> = listOf(exactValue(keyed(json), walk = container))

    /** The JSON [json] as `jsonb`, which a list collected is not (`json_agg`), and JSON's null as SQL's, as a group keys it. */
    private fun keyed(json: String) = nullIfJsonNull("CAST($json AS jsonb)")

    override fun groupedValue(json: String): List<String> = groupedValue(json, container = true)

    /** A list or a map the statement makes that may hold a number, by its [exactValue], as [groupedValue] keys one. */
    override fun groupedContainer(json: String): List<String> = groupedValue(json, container = true)

    /**
     * Such a value, read of its group: Postgres reads no column that is no key, so of any of its group's rows, each equal to it,
     * by `array_agg` in no order, which reads on Postgres 14 (`any_value` came in 16). The first row's, where one is seen, is
     * [firstRow]'s; a `DISTINCT`'s item's, the first of its kind, [firstOfKind]'s.
     */
    override fun groupedItem(json: String) = "(array_agg($json))[1]"

    /**
     * The value's `jsonb` text, a SQL text, not JSON: a key by [groupedValue] is worked out for each row in a subquery, which
     * takes the plan off parallel workers and past JIT's thresholds, so the rows are grouped by this first ([keyText]). Grouped
     * as it is, no JSON made of it for each row: on Postgres 17, a group of 500,000 rows took 1.06–1.21x as long as before by
     * it, 1.3–1.8x by its JSON (drivine-cypher-spec#683).
     */
    override fun keyText(json: String) = "CAST(${keyed(json)} AS text)"

    override fun keyOfText(text: String) = "CAST($text AS jsonb)"

    /** Lists and maps the statement makes are keyed by their numbers' values too ([groupedValue]). */
    override val keysContainers = true

    /** A `DISTINCT` of a value that may be a number keeps its rows distinct by its [exactValue], as a group does ([groupedValue]). */
    override val distinctByValue = true

    override val keepsFirstOfKind = true

    /**
     * The first row's value without sorting the group or gathering its values: the least of each row's number, padded to 20 digits
     * (a `bigint`'s 19 and a sign never needed, `ROW_NUMBER()` being positive), before its `jsonb` text, compared byte by byte
     * (`COLLATE "C"`), so the least is the first row's, by `min()`, which parallel workers combine. The text after the number is
     * read back as `jsonb`, which gives the value as it was: a number keeps its digits and scale, `1` as `1` and `1.0` as `1.0`. A
     * SQL `NULL` is the empty text, which no `jsonb` value's text is (an empty string's is `""`), and is read back as `NULL`, as
     * `min()` would pass over it. `(array_agg($json ORDER BY $first))[1]` gives the same, at 1.3 to 1.4 times the cost over a group
     * of 100,000 rows (drivine-cypher-spec#683).
     */
    override fun firstOfKind(json: String, first: String) =
        "CAST(NULLIF(substr(min(lpad(CAST($first AS text), 20, '0') || COALESCE(CAST($json AS text), '') COLLATE \"C\"), 21), '') AS jsonb)"

    override fun firstRow(value: String, first: String) = "(array_agg($value ORDER BY $first))[1]"

    /**
     * Of a row whose items may be numbers ([numbers]) or lists or maps that hold one ([containers]), each such item by its
     * [exactValue], of a row of several the item at its place, and any other item by its JSON (drivine-cypher-spec#683).
     */
    override fun unionKeys(result: String, items: Int, numbers: List<Boolean>, containers: List<Boolean>): List<String> {
        val keyed = (0 until items).map { numbers.getOrElse(it) { false } || containers.getOrElse(it) { false } }
        if (keyed.none { it }) return listOf(result)
        return (0 until items).map { i ->
            val item = if (items == 1) result else "($result -> $i)"
            if (keyed[i]) exactValue(item, walk = true) else item
        }
    }

    /** Of a group of rows its [unionKeys] find equal, the first row's, by its place [first], or where none is seen, any. */
    override fun unionResult(result: String, first: String?, numbers: List<Boolean>) = when {
        numbers.none { it } -> result
        first == null -> groupedItem(result)
        else -> firstRow(result, first)
    }

    /** A `UNION` whose items may be lists or maps that hold a number numbers its rows, and keeps each group's first as it is. */
    override fun unionNumbered(containers: List<Boolean>) = containers.any { it }

    /** `count(DISTINCT …)` of a value that may be a number, each counted once by its [exactValue] ([groupedValue]). */
    override fun distinctCount(json: String, counted: String): String = distinctCount(json, counted, container = true)

    override fun distinctCount(json: String, counted: String, container: Boolean): String {
        val exact = exactValue(counted, walk = container)
        // NaN, which a statement given one holds as a value of its own ([bareNaN]), is counted each time, as before.
        val nan = bareNaN(counted) ?: return "count(DISTINCT $exact)"
        return "(count(DISTINCT CASE WHEN $nan THEN NULL ELSE $exact END) + count(CASE WHEN $nan THEN 1 END))"
    }

    /** A list or a map, never NaN itself: by its [exactValue] alone. */
    override fun containerCount(json: String, counted: String): String = "count(DISTINCT ${exactValue(counted, walk = true)})"

    /**
     * Each item where it is first among those equal to it, and each that is NaN, which is equal to nothing ([bareNaN]): equal by
     * its [exactValue] where it may be a number, or a list or a map that holds one (drivine-cypher-spec#683).
     */
    override fun distinctItems(list: String, temporal: Boolean, numbers: Boolean, containers: Boolean): String {
        // Where [numbers], an item may be a list or a map too, as Postgres keys those by their numbers ([keysContainers]).
        val key = if (numbers || containers) exactValue("e.item", walk = true) else "e.item"
        val item = if (key == "e.item") "e.item" else firstRow("e.item", "e.item_no")
        return "(SELECT COALESCE(json_agg(d.item ORDER BY d.first), '[]'::json) FROM (SELECT min(e.item_no) AS first, $item AS item FROM ${elements(list, "e")} " +
            "GROUP BY $key${bareNaN("e.item")?.let { ", CASE WHEN $it THEN e.item_no END" }.orEmpty()}) d)"
    }

    /**
     * Postgres has no min or max of jsonb, which orders: the first of the values in order is the least. Texts are first ordered
     * by their code points ([codePointText]), as Cypher orders them, where `jsonb` orders them by the database's collation.
     */
    override fun extreme(value: String, min: Boolean, key: String?): String {
        val direction = if (min) "ASC" else "DESC"
        // Where the kind comes ([kindOrder], `2.1` … for a tag) and, in one text, a text by its code points and a temporal value's tag by
        // its sort key's bytes, a text of fixed width for each kind: so a value is ordered by one text compared, and a tag not as `jsonb`
        // compares objects of three keys, which took a third as long again over every moment of a label (#161). A duration, a number,
        // a truth value and a map are ordered then as `jsonb` orders them, and a list by its items ([flatListKey]).
        val ranked = if (key != null) null else shared(value) { (x) ->
            val tag = "CASE ${tagKind(x)} ${TAG_ORDER.withIndex().joinToString(" ") { (i, kind) -> "WHEN '${kind.function}' THEN '2.${i + 1}'" }} END"
            "(CASE jsonb_typeof($x) WHEN 'object' THEN COALESCE($tag || COALESCE(${tagKey(x)}, ''), '1') WHEN 'array' THEN '2' WHEN 'string' THEN '3' || ${textOf(x)} " +
                "WHEN 'boolean' THEN '4' WHEN 'number' THEN '5' END) COLLATE \"C\""
        }
        // A list among them by its items, as [sortKey] orders one (drivine4j#271).
        val within = if (ranked != null) shared(value) { (x) -> "CASE WHEN jsonb_typeof($x) = 'array' THEN CAST(${flatListKey(x)} AS jsonb) ELSE $x END" } else null
        val order = (if (ranked != null) listOf(ranked, within!!) else listOfNotNull(kindOrder(value), key)).joinToString(", ") { "$it $direction" }
        return "(array_agg($value ORDER BY $order) FILTER (WHERE COALESCE(jsonb_typeof($value), 'null') <> 'null'))[1]"
    }

    /**
     * The JSON [json]'s text, where it is one, by its code points, as Cypher compares texts: `jsonb`, and text of the database's
     * collation, compare them as the locale does (`'a' < 'B'`, and `'John Wick'` after `'Johnny Mnemonic'`). The `C` collation
     * compares a text's bytes in the database's encoding: in a UTF-8 database, as `initdb` and Postgres's images make one, they
     * order as its code points do; in another, as that encoding's bytes do. Null where [json] is not a text.
     */
    private fun codePointText(json: String) = "(CASE WHEN jsonb_typeof($json) = 'string' THEN ${textOf(json)} END) COLLATE \"C\""

    override fun bytewise(text: String) = "($text) COLLATE \"C\""

    /**
     * Texts by their code points ([codePointText]); values of any other kind as `jsonb` compares them. Where the statement is
     * given NaN or an infinity, NaN is ordered with nothing: the comparison is false, as in Cypher.
     */
    override fun ordered(x: String, operator: String, y: String) =
        "CASE WHEN jsonb_typeof($x) = 'string' THEN ${textOf(x)} COLLATE \"C\" $operator ${textOf(y)} " +
            (if (nonFinite) "WHEN ${isNaN(x)} OR ${isNaN(y)} THEN FALSE " else "") + "ELSE $x $operator $y END"

    /**
     * The pairs of [x]'s and [y]'s items, and of their items' where both are lists, at any depth, walked together by place, as
     * [nullsEqual] walks them, each with its place, a list of where it is in each list it is in. A place that one list has
     * and the other has not pairs an item with SQL's null: the list without it is the shorter. The pair first by place that is
     * not equal decides; none, the two are equal.
     */
    override fun listOrder(x: String, y: String): String {
        fun items(json: String, alias: String) = "SELECT ${alias}e.v, ${alias}e.n FROM unnest(ARRAY(SELECT jsonb_array_elements($json))) WITH ORDINALITY ${alias}e (v, n)"
        val kind = "jsonb_typeof(low.a)"
        // A pair with NaN in it, where the statement is given one, is not equal, nor ordered.
        val nan = if (nonFinite) " OR ${isNaN("low.a")} OR ${isNaN("low.b")}" else ""
        val unequal = "low.a IS NULL OR low.b IS NULL OR $kind <> jsonb_typeof(low.b) OR $kind = 'null' " +
            "OR $kind <> 'array' AND (low.a <> low.b OR $kind = 'object' AND ${holdsNull("low.a")})$nan"
        val order = "CASE WHEN low.a IS NULL THEN -1 WHEN low.b IS NULL THEN 1 WHEN $kind <> jsonb_typeof(low.b) OR $kind NOT IN ('number', 'string', 'boolean')$nan THEN NULL " +
            "WHEN ${ordered("low.a", "<", "low.b")} THEN -1 ELSE 1 END"
        return "(WITH RECURSIVE low (a, b, place) AS (SELECT $x, $y, CAST(ARRAY[] AS bigint[]) UNION ALL " +
            "SELECT lop.a, lop.b, low.place || lop.n FROM low CROSS JOIN LATERAL (SELECT loa.v AS a, lob.v AS b, COALESCE(loa.n, lob.n) AS n " +
            "FROM (${items("low.a", "loa")}) loa FULL JOIN (${items("low.b", "lob")}) lob ON loa.n = lob.n) lop " +
            "WHERE jsonb_typeof(low.a) = 'array' AND jsonb_typeof(low.b) = 'array') " +
            "SELECT CASE WHEN COUNT(*) = 0 THEN 0 ELSE MIN(los.o) END FROM (SELECT $order AS o FROM low WHERE $unequal ORDER BY low.place LIMIT 1) los)"
    }

    /**
     * A value as `jsonb` orders it, but a text after the other texts by its code points ([codePointText]): a row of the value, each
     * text in it the empty text, which comes where texts come among the other kinds, then its text by its code points, null for
     * any other kind. A row of nulls, a null's, comes after every other ascending, and before them descending, as null does.
     * A temporal value's tag is the object of its kind's rank ([tagRank]) and then its sort key (its text, a duration's), so
     * values of several temporal kinds sort by kind first, as Cypher sorts them: as its own object, `jsonb` compares a tag's
     * keys in its own order, its sort key `s` first, and so sorted by time alone, whatever its kind. A list is its items as
     * [flatListKey] writes them, as `jsonb` orders a list the shorter first (drivine4j#271).
     *
     * The kind is read once, by one `jsonb_typeof`, and the tag only of an object: a number or a truth value, the commonest
     * kinds sorted after texts, went through three tests before its own value, and a sort of 100,000 numbers to its first 100
     * took a fifth as long again as one of texts (#284). A map that is no tag is itself, as `jsonb` orders it.
     */
    override fun sortKey(json: String) = sortKey(json, ranked = false)

    /**
     * [sortKey] where the statement leaves the kind open (drivine4j#307): each value with where its kind comes, as [kindOrder]
     * ranks them, ahead of it, as the list `[rank, value]`, so values of several kinds sort as Cypher sorts them, a map, a list,
     * the temporal kinds, a text, a truth value, a number, where `jsonb` sorts a text first and a number before a truth value.
     * `jsonb` compares lists of one length item by item, so the rank decides first. In the one `CASE` over the kind that
     * [sortKey] reads already, and not a second order term: an extra test of the kind in an order of 100,000 rows to its first
     * 100 took a fifth as long again (#284). JSON's null is SQL's, ranked nowhere, so it ties with SQL's null still (#500).
     */
    override fun openSortKey(json: String) = listOf(sortKey(json, ranked = true))

    /**
     * A number the statement makes sorts as `jsonb` orders numbers, JSON's null as SQL's: no rank of its kind before it and no
     * test of its kind, which made an order by `CASE WHEN … THEN 1 ELSE 0 END` a fifth as long again (#379). The numbers that
     * stand for NaN and the infinities in a statement given one ([nonFinite]) are past any double's, so they sort as Cypher sorts
     * them: negative infinity before every other number, infinity after them, and NaN after that.
     */
    override fun numberSortKey(json: String) = nullIfJsonNull(json)

    /** [sortKey], each value with [ranked] the list of its kind's rank and itself: see [openSortKey]. */
    private fun sortKey(json: String, ranked: Boolean) = shared(json) { (x) ->
        fun rank(rank: String, value: String) = if (ranked) "jsonb_build_array($rank, $value)" else value
        val text = if (ranked) "'[3, \"\"]'::jsonb" else "'\"\"'::jsonb"
        // Ranked, a tag's rank is its kind's already, so only its sort key follows it.
        val tag = if (ranked) "jsonb_build_array(${tagRank(x, "0")}, COALESCE($x -> 's', $x -> 'v'))"
        else "jsonb_build_object('k', ${tagRank(x, "0") { "$it" }}, 's', COALESCE($x -> 's', $x -> 'v'))"
        "ROW(CASE jsonb_typeof($x) WHEN 'string' THEN $text " +
            "WHEN 'object' THEN CASE WHEN ${tagKind(x)} IS NOT NULL THEN $tag ELSE ${rank("1", x)} END " +
            "WHEN 'array' THEN ${rank("2", "CAST(${flatListKey(x)} AS jsonb)")} " +
            (if (ranked) "WHEN 'boolean' THEN jsonb_build_array(4, $x) WHEN 'number' THEN jsonb_build_array(5, $x) END" else "ELSE ${nullIfJsonNull(x)} END") +
            ", ${codePointText(x)})"
    }

    /**
     * A list whose kind the statement leaves open, as one read from a property, as `jsonb` that orders as Cypher orders lists:
     * as [listSortKey] writes it, each item where its kind comes, the item, and what follows it, read in one pass over its items,
     * not walked: a property's list holds no list, and the walk the planner costs at thousands a row. An item that is a list is
     * compared as `jsonb` compares it, the shorter first (drivine4j#271).
     *
     * A call of the store's function (`PostgresDdl.listKey`), whose body is [flatListKeyBody], and not that query written out:
     * the planner costs a subquery in a sort key on every row, though no row holds a list, and so brings in its JIT and gives up
     * a parallel plan, which made a sort of 100,000 rows to the first 100 four times as slow (drivine-cypher-spec#284). The
     * function's cost is declared low, and it is parallel safe.
     */
    private fun flatListKey(list: String) = "$storedListKey($list)"

    /** The store's function [flatListKey] calls. */
    private val storedListKey = PostgresDdl.listKeyName(graph)

    /**
     * A list's text, as `toString()` writes it, by the store's function (`PostgresDdl.listText`), whose body is the compiler's
     * own ([listTextBody]): written out where it is read, it cost every `toString()` of a property some 5,000 characters
     * (drivine-cypher-spec#346). Not in a statement given NaN or an infinity ([nonFinite]): the numbers that stand for them
     * there are the statement's, which the function, one for every statement, can't tell from numbers, so the text is written
     * out where it is read, which writes them as Java does. Only where the host says the function is there and JIT won't compile it ([listTextStored]).
     */
    override fun storedListText(x: String) = if (nonFinite || !listTextStored) null else "$storedListText($x)"

    /** The store's function [storedListText] calls. */
    private val storedListText = PostgresDdl.listTextName(graph)

    /** The store's function [mapKeyText] calls. */
    private val storedKeyText = PostgresDdl.keyTextName(graph)

    /** The store's function `toFloat()` reads a text that is no plain decimal by, as Neo4j reads it (`PostgresDdl.toFloat`, drivine4j#696). */
    private val storedToFloat = PostgresDdl.toFloatName(graph)

    /** The query [flatListKey]'s function gives, of the list [list]: its body, as `PostgresDdl.listKey` makes it. */
    internal fun flatListKeyBody(list: String) =
        "SELECT COALESCE(string_agg('[' || ${itemRank("fe.item")} || ', ' || CASE jsonb_typeof(fe.item) " +
            "WHEN 'string' THEN ${codePoints("(fe.item #>> '{}')")} ELSE CAST(fe.item AS text) END || ', ', '' ORDER BY fe.item_no), '') " +
            "|| '[]' || repeat(']', COUNT(*)::int) FROM jsonb_array_elements($list) WITH ORDINALITY fe (item, item_no)"

    /** A text as [sortKey] sorts it, by its code points: a value the statement makes a text is no tag, so none is read apart. */
    override fun textSortKey(json: String) = shared(json) { (x) ->
        "ROW(CASE WHEN jsonb_typeof($x) = 'string' THEN '\"\"'::jsonb ELSE ${nullIfJsonNull(x)} END, ${codePointText(x)})"
    }

    override fun add(a: String, b: String, given: Pair<Any?, Any?>, truths: Boolean, maps: Boolean, integers: Boolean, ranged: Boolean) =
        "CASE WHEN jsonb_typeof($a) = 'number' AND jsonb_typeof($b) = 'number' THEN ${scalar(
            if (integers || writtenIntegers(a, b)) "${number(a)} + ${number(b)}".let { if (ranged) it else longRanged(it, a, b, integers = true) }
            else inDoubles(a, b, "+", checked = !ranged),
        )} " +
            // Two maps: `||` of two objects is Neo4j's +, the keys of both, b's value at a key both hold, a null value kept (#681).
            (if (maps) "WHEN jsonb_typeof($a) = 'object' AND jsonb_typeof($b) = 'object' AND ${tagKind(a)} IS NULL AND ${tagKind(b)} IS NULL THEN $a || $b " else "") +
            "WHEN jsonb_typeof($a) = 'array' AND jsonb_typeof($b) = 'array' THEN $a || $b " +
            "WHEN jsonb_typeof($a) = 'array' AND jsonb_typeof($b) <> 'null' THEN $a || jsonb_build_array($b) " +
            "WHEN jsonb_typeof($b) = 'array' AND jsonb_typeof($a) <> 'null' THEN jsonb_build_array($a) || $b " +
            "WHEN ${textSummed("jsonb_typeof($a)", "jsonb_typeof($b)", truths)} THEN to_jsonb(${summedText(a, given)} || ${summedText(b, given.second to given.first)}) END"

    /** The side [json] of a `+` whose sides the statement gives as [given], this side first, as text: see [summedText]. */
    private fun summedText(json: String, given: Pair<Any?, Any?>) = summedText(json, given.first, given.second, { "($it #>> '{}')" }, ::asText)

    /**
     * The JSON [json], a text, a number or a truth value, as `toString` gives it: a float, a `numeric` with a fraction, without
     * the zeros `numeric`'s scale leaves after its digits (`trim_scale`), as Java writes a double: with no exponent from 10^-3 up
     * to 10^7, a point and a digit after it at least, `2.0`, and else as `1.0E7`, `1.2E-4`. A float worked out is a double's,
     * to the last digit ([inDoubles]): `0.1 * 3` is `0.30000000000000004`. NaN and the infinities,
     * where the statement is given one, by Java's names, alone and in a list or a map.
     */
    private fun asText(json: String) = shared(json) { (x) ->
        val exact = "trim_scale(CAST($x #>> '{}' AS numeric))"
        val nonFinite = if (!nonFinite) "" else "WHEN ${isNaN(x)} THEN 'NaN' WHEN jsonb_typeof($x) = 'number' AND $x >= '$INFINITE'::jsonb THEN 'Infinity' " +
            "WHEN jsonb_typeof($x) = 'number' AND $x <= '-$INFINITE'::jsonb THEN '-Infinity' "
        // A list or a map writes the number that stands for NaN or an infinity in it out in full: by Java's name instead.
        val text = if (!this.nonFinite) "$x #>> '{}'" else listOf(NEGATIVE_INFINITY_TEXT to "-Infinity", INFINITY_TEXT to "Infinity", NOT_A_NUMBER_TEXT to "NaN")
            .fold("$x #>> '{}'") { text, (standIn, name) -> "replace($text, '$standIn', '$name')" }
        "CASE ${nonFinite}WHEN jsonb_typeof($x) = 'number' AND NOT ${integral(x)} THEN ${shared(exact) { (n) -> floatText(n) }} ELSE $text END"
    }

    /** The `numeric` [n], a float without trailing zeros, as Java writes a double: see [asText]. */
    private fun floatText(n: String): String {
        // `to_char` writes 17 digits and the exponent, ` 1.0000000000000000e+07`: the digits without the zeros after them, a point and one at least.
        val scientific = "to_char($n, '9.9999999999999999EEEE')"
        val mantissa = "regexp_replace(rtrim(btrim(split_part($scientific, 'e', 1)), '0'), '\\.$', '.0')"
        return "CASE WHEN $n = 0 THEN '0.0' WHEN abs($n) >= 0.001 AND abs($n) < 10000000 THEN to_char($n, '$PLAIN_FLOAT') " +
            "ELSE $mantissa || 'E' || CAST(split_part($scientific, 'e', 2) AS int) END"
    }

    /**
     * A list as `jsonb` that Postgres orders as Cypher orders lists, item by item: each item, from the first, a list of three, of
     * where its kind comes ([itemRank]), the item (a text by its code points, as [codePoints] writes it), and what follows it so
     * written, the end an empty list. `jsonb` orders the
     * shorter of two lists first, and every list here but the last is of three. An item that is a list is followed by its own
     * items, at any depth, then by its end, which comes before any item. Any other value sorts as itself, as before. Only a
     * value the statement makes a list is walked so: the planner costs the walk at thousands a row, which brings in its JIT for a
     * sort of more than a few dozen rows. A list whose kind the statement leaves open is keyed by [flatListKey], which walks no
     * list it holds.
     */
    override fun listSortKey(json: String) = shared(json) { (x) ->
        "CASE WHEN jsonb_typeof($x) = 'array' THEN CAST(${listKey(x)} AS jsonb) ELSE ${nullIfJsonNull(x)} END"
    }

    /**
     * The list [list] as [sortKey] writes it, as text: its items and the items of each that is a list, all the way down, by
     * their places, each list held in it as its kind, then its items, then its end, ranked 0.
     */
    private fun listKey(list: String): String {
        // Each list's items as an array unnested: the planner takes an array it cannot see for 10 items, and a set-returning
        // function's for 100, which it multiplies through the walk, to a cost 150 times as high.
        fun items(json: String) = "unnest(ARRAY(SELECT jsonb_array_elements($json)))"
        val items = "SELECT ARRAY[ke.item_no] AS place, ke.item FROM ${items(list)} WITH ORDINALITY ke (item, item_no) " +
            "UNION ALL SELECT kn.place || kc.item_no, kc.item FROM kn, " +
            "${items("CASE WHEN jsonb_typeof(kn.item) = 'array' THEN kn.item ELSE '[]'::jsonb END")} WITH ORDINALITY kc (item, item_no)"
        val ends = "SELECT kn.place || CAST(jsonb_array_length(kn.item) + 1 AS bigint), 0, 'null' FROM kn WHERE jsonb_typeof(kn.item) = 'array'"
        val tokens = "SELECT kn.place, ${itemRank("kn.item")} AS rank, CASE jsonb_typeof(kn.item) WHEN 'array' THEN 'null' " +
            "WHEN 'string' THEN ${codePoints("(kn.item #>> '{}')")} ELSE CAST(kn.item AS text) END AS item FROM kn UNION ALL $ends"
        return "(WITH RECURSIVE kn (place, item) AS ($items) " +
            "SELECT COALESCE(string_agg('[' || kt.rank || ', ' || kt.item || ', ', '' ORDER BY kt.place), '') || '[]' || repeat(']', COUNT(*)::int) FROM ($tokens) kt)"
    }

    /**
     * The text [text] as JSON text that `jsonb` orders as Cypher orders texts, by their code points, where `jsonb` orders a text by
     * the database's collation: a list of a number and what follows it. The number is 0, a point, and the bits of the UTF-8 bytes
     * of the text's first [CODE_POINT_PREFIX] characters, which order as its code points do; a text that is the start of another
     * comes first, as the other's next byte has a bit set. What follows is an empty list, or one of the rest of the text, which
     * `jsonb` orders by the collation: past [CODE_POINT_PREFIX] characters, where a number would have more places than Postgres
     * holds. Of strings, not a subquery a character: the planner costs a subquery for each item, and so brings in its JIT for
     * the sort, and `jsonb` compares lists nested a character deep ten times slower.
     */
    private fun codePoints(text: String): String {
        val bits = "CAST(CAST('x' || encode(convert_to(left($text, $CODE_POINT_PREFIX), 'UTF8'), 'hex') AS varbit) AS text)"
        return "'[' || CASE WHEN $text = '' THEN '0' ELSE '0.' || $bits END || ', ' || " +
            "CASE WHEN length($text) > $CODE_POINT_PREFIX THEN '[' || CAST(to_jsonb(substr($text, ${CODE_POINT_PREFIX + 1})) AS text) || ']' ELSE '[]' END || ']'"
    }

    override fun idTokens(ids: String, key: String) = "CAST(regexp_replace(CAST($ids AS text), '(-?[0-9]+)', ${literal("{\"$key\": \\1}")}, 'g') AS jsonb)"

    /**
     * Where the statement may work NaN or an infinity out ([nonFinite]), NaN for a number by a float zero, and for a float, NaN or
     * an infinity by an integer zero, as in Java, where `numeric` fails (#408, #899): an integer by an integer zero fails still,
     * as on Neo4j. By an infinity, the number as a float, as in Java, where `numeric` keeps an integer's scale of 0 (drivine4j#555).
     */
    override fun modulo(a: String, b: String) = if (!nonFinite) "($a % $b)" else shared(a, b) { (x, y) ->
        "CASE WHEN $x IS NOT NULL AND ${floatZero(x, y)} THEN 'NaN'::numeric " +
            "WHEN $y IN ('Infinity'::numeric, '-Infinity'::numeric) THEN ${float("$x % $y")} ELSE $x % $y END"
    }

    /**
     * Whether the `numeric` [y] is a zero that [x] is divided or taken % by as by a float zero, as Java does: where either is a
     * float, which has a scale, NaN and the infinities among them, whose scale is null, and a float past a long's range whose
     * fraction jsonb dropped, as it writes 1e20 ([longRanged]); not where both are integers, of no scale, which fails as on
     * Neo4j (`/ by zero`), as `numeric`'s division does (drivine4j#687, #899). A branch of [arithmetic]'s and [modulo]'s CASE.
     */
    private fun floatZero(x: String, y: String) = "$y = 0 AND (scale($y) > 0 OR scale($x) IS DISTINCT FROM 0 OR $x NOT BETWEEN $LONG_MIN AND $LONG_MAX)"

    override fun startsWith(a: String, b: String) = "starts_with($a, $b)"

    override fun endsWith(a: String, b: String) = shared(b) { (x) -> "right($a, length($x)) = $x" }

    override fun containsText(a: String, b: String) = "strpos($a, $b) > 0"

    /**
     * The SQL text [t] uppered as Java's `toUpperCase(Locale.ROOT)` uppers it, as Neo4j's `toUpper()` does: Postgres's `upper`
     * maps each code point to one, as Java does but for the 102 Java uppers to several (`ß` to `SS`, a ligature to its
     * letters) and the small letters later than its tables ([LATER_SMALLS]), measured on every code point. A text that holds
     * one of those is uppered a character at a time, each by
     * [UPPERED_TO_SEVERAL] or by `upper`; any other, as before, by `upper` alone (liberation-data/drivine-cypher-spec#919).
     */
    private fun uppered(t: String) =
        "CASE WHEN $t ~ $SEVERAL_CLASS THEN (SELECT string_agg(COALESCE($UPPERED_TO_SEVERAL ->> s.c, upper(s.c)), '' ORDER BY s.i) " +
            "FROM regexp_split_to_table($t, '') WITH ORDINALITY s (c, i)) ELSE upper($t) END"

    override fun function(name: String, json: String): String? = when (name) {
        "keys" -> shared(json) { (x) ->
            keysOrFailure(x, "jsonb_typeof($x)", "(SELECT COALESCE(jsonb_agg(u.k ORDER BY u.k), '[]'::jsonb) FROM (SELECT ${unescapedKey("o.k")} AS k FROM jsonb_object_keys($x) o (k)) u)")
        }
        "size", "tolower", "toupper", "trim" -> textFunction(name, json, null)
        "tostring" -> "to_jsonb(${asText(json)})"
        // Of a value the statement may not know is a text, [function] with mayBeText reads one: see [toInteger].
        "tointeger" -> toInteger(json, texts = false)
        // A text that names NaN or an infinity, as Java reads it, is that float, where the statement may work one out (#545),
        // and one Cypher writes a number in is that number, with Cypher's spaces around it (drivine4j#692).
        "tofloat" -> toFloat(json, texts = true)
        // Of a list only: `->` of a number reads a text as a list of one, and gave the text itself (#644).
        "head" -> ofList(json) { "($it -> 0)" }
        "last" -> ofList(json) { "($it -> -1)" }
        // abs() of the least long is past a long's range (#822).
        "abs" -> scalar("abs(${number(json)})".let { if (absRanged) it else longRanged(it, json, json, integers = false) })
        else -> null
    }

    override fun takenFunction(name: String, json: String, taken: TextTaken) = textFunction(name, json, taken)

    /** `size`, `toLower`, `toUpper` or `trim` ([name]) of the JSON [json], read as [taken] says where it is given ([text]). */
    private fun textFunction(name: String, json: String, taken: TextTaken?): String? = when (name) {
        "size" -> if (taken == null) "CASE jsonb_typeof($json) WHEN 'array' THEN to_jsonb(jsonb_array_length($json)) WHEN 'string' THEN to_jsonb(length($json #>> '{}')) END"
        else shared(json) { (x) ->
            "CASE WHEN jsonb_typeof($x) = 'array' THEN to_jsonb(jsonb_array_length($x)) WHEN jsonb_typeof($x) = 'string' THEN to_jsonb(length($x #>> '{}')) " +
                "WHEN ${takenOther(taken, "jsonb_typeof($x)")} THEN to_jsonb(${takenFailure(taken, x)}) END"
        }
        "tolower" -> shared(text(json, taken)) { (t) -> "to_jsonb(${PostgresCasing.lower(t) { replaced, body -> shared(replaced) { (r) -> body(r) } }})" }
        "toupper" -> shared(text(json, taken)) { (t) -> "to_jsonb(${uppered(t)})" }
        "trim" -> "to_jsonb(btrim(${text(json, taken)}))"
        else -> null
    }

    override fun function(name: String, json: String, mayBeText: Boolean): String? = when (name) {
        "tofloat" -> toFloat(json, mayBeText)
        "tointeger" -> toInteger(json, mayBeText)
        else -> function(name, json)
    }

    /**
     * `toInteger` of the JSON [json], cut toward zero, a truth value 1 or 0. NaN and the infinities, where the statement is
     * given one, are as Java casts them to a long, as Neo4j does: 0, and the long's ends. Where it may be a text ([texts]),
     * a decimal past a long's range fails the statement, as Neo4j's does ([longOfText]); of a kind the statement knows,
     * a number is read as it was. A float past a long's range is the long's end it is past, as Java casts it, where trunc gave
     * the float's whole number, which no long holds ([longOf], liberation-data/drivine-cypher-spec#698).
     */
    private fun toInteger(json: String, texts: Boolean) = shared(numeric(json, truths = true, longs = texts)) { (n) ->
        if (!nonFinite) "to_jsonb(${longOf(n)})"
        else "to_jsonb(CASE $n WHEN 'NaN' THEN 0 WHEN 'Infinity' THEN ${Long.MAX_VALUE} WHEN '-Infinity' THEN ${Long.MIN_VALUE} ELSE ${longOf(n)} END)"
    }

    /**
     * The decimal text [text] as a `numeric`, which fails the statement where it is past a long's range, a fraction past
     * it too (`'9223372036854775807.5'`), as Neo4j's `toInteger` fails it, `integer, <text>, is too large`, where `trunc`
     * gave a number no long holds (liberation-data/drivine-cypher-spec#668), the text trimmed of the spaces [NUMERIC_TEXT]
     * allows around it, as Java's `trim` takes them off, where `btrim` alone takes the space. Its `CAST` is written where
     * it is read, as [shared] writes a short value, not bound in a subquery: one bound in an aggregate's argument made
     * `sum(toInteger(n.a))` project its argument first and test its kind as it ran, where a known number needs no test.
     */
    private fun longOfText(text: String) = shared("CAST($text AS numeric)") { (n) ->
        "CASE WHEN $n > $LONG_MAX OR $n < $LONG_MIN THEN ${failure("integer,", "btrim($text, E' \\t\\n\\x0b\\f\\r') || ', is too large'")} ELSE $n END"
    }

    /**
     * `toFloat` of the JSON [json]. Where it may be a text ([texts]), one that is no plain decimal is read by the store's
     * function ([storedToFloat]). Of a kind the statement knows to be no text, the function isn't named: Postgres finds a
     * function a statement names as it plans it, so on a store not yet ensured with it, a statement that names it fails,
     * whatever the row holds (drivine4j#696). A number past 2^53 is the double nearest it ([nearestDouble]).
     */
    private fun toFloat(json: String, texts: Boolean) = scalar(float(nearestDouble(if (!nonFinite) numeric(json, cypher = true, texts = texts) else shared(json) { (x) ->
        "CASE WHEN jsonb_typeof($x) = 'string' THEN CASE WHEN ($x #>> '{}') ~ ${literal(JAVA_NAN)} THEN 'NaN'::numeric " +
            "WHEN ($x #>> '{}') ~ ${literal(JAVA_INFINITY)} THEN 'Infinity'::numeric WHEN ($x #>> '{}') ~ ${literal(JAVA_NEGATIVE_INFINITY)} " +
            "THEN '-Infinity'::numeric ELSE ${numeric(x, cypher = true, texts = texts)} END ELSE ${numeric(x)} END"
    })))

    /**
     * The `numeric` [n], from 2^53, past which not every whole number is a double, up to [DOUBLE_MOST], as the double nearest
     * it, through `float8`'s text, as Java's `(double)` of a long and its `Double.parseDouble` give it: `toFloat(9007199254740993)`
     * is `9007199254740992.0`, as `9007199254740993 * 1.0`, worked out in doubles, is ([inDoubles], #793). `float8` reads [n]
     * only where the test holds, as [inDoubles] reads a side, so Postgres, working a constant out as it plans, reads none past it.
     */
    private fun nearestDouble(n: String) = shared(n) { (x) ->
        val test = "abs($x) BETWEEN $EXACT_DOUBLES AND $DOUBLE_MOST"
        "CASE WHEN $test THEN CAST(CAST(CAST(CASE WHEN $test THEN $x END AS float8) AS text) AS numeric) ELSE $x END"
    }

    /**
     * The `numeric` [n] cut to a whole number, and past a long's range the long's end it is past, as Java casts a float to a
     * long, as Neo4j's `toInteger()` does (drivine-cypher-spec#698). A `CASE`, not `greatest` and `least`, which skip a null
     * and so would give a long's end for null, for a text that writes no number and for any other value `toInteger` reads
     * as none. A text past a long's range never reaches it: it fails as it is read, as Neo4j fails it ([longOfText], #668).
     */
    private fun longOf(n: String) =
        "CASE WHEN $n > ${Long.MAX_VALUE} THEN ${Long.MAX_VALUE} WHEN $n < ${Long.MIN_VALUE} THEN ${Long.MIN_VALUE} ELSE trunc($n) END"

    /**
     * The JSON [json] as a `numeric`, where it is a number (as [number] reads it) or a text that writes one: null for any
     * other text, as Cypher converts it.
     *
     * - **A decimal**, with ASCII's spaces around it ([NUMERIC_TEXT]), is read by `CAST`, which skips those and no others.
     *   Postgres's `\s` takes Unicode's spaces too, which `CAST` fails on (drivine4j#692), so the pattern names ASCII's.
     * - **Any other text**, where [cypher] and [texts], as `toFloat` reads one, is read by the store's function ([storedToFloat]),
     *   which reads it as Neo4j does, Java's `Double.parseDouble` then a number Cypher writes, and gives the double's text, or
     *   null where it reads no number (drivine4j#696). Elsewhere any other text is null.
     *
     * Where [cypher], either is read as [textAsFloat] reads it. `toInteger`'s is not: Neo4j fails a text past a long's range,
     * and `numeric`'s failure is the nearer (drivine4j#694). Where [truths], true is 1 and false 0, as `toInteger` reads them.
     * Where [longs], a decimal past a long's range fails the statement, as `toInteger`'s does ([longOfText]).
     */
    private fun numeric(json: String, cypher: Boolean = false, truths: Boolean = false, texts: Boolean = true, longs: Boolean = false) = shared(json) { (x) ->
        val decimal = when {
            cypher -> textAsFloat("$x #>> '{}'")
            longs -> longOfText("$x #>> '{}'")
            else -> "CAST($x #>> '{}' AS numeric)"
        }
        "CASE WHEN jsonb_typeof($x) = 'number' THEN ${number(x)} WHEN ($x #>> '{}') ~ ${literal(NUMERIC_TEXT)} " +
            "THEN $decimal " +
            (if (cypher && texts) "WHEN jsonb_typeof($x) = 'string' THEN ${textAsFloat("$storedToFloat($x #>> '{}')")} " else "") +
            (if (truths) "WHEN jsonb_typeof($x) = 'boolean' THEN CASE WHEN $x = 'true'::jsonb THEN 1 ELSE 0 END " else "") +
            "END"
    }

    /**
     * The text [text], a number, as a `numeric` that reads as the double Neo4j's `toFloat` gives (drivine4j#692):
     * - its exponent held to [EXPONENT_BOUND] ([bounded]), past which `numeric` fails;
     * - from [DOUBLE_OVERFLOW], where Java rounds to an infinity (`'1.7976931348623159e308'`), the infinity: where the
     *   statement is compiled as one given NaN or an infinity, `numeric`'s, which [scalar] writes as the number that stands
     *   for it, so it is equal to one given; else [INFINITE], which reads as the infinity, where the number itself, `1e10000`
     *   written out, would be past the digits Drivine reads a JSON number in, and `'Infinity'::numeric` would be written as
     *   a text;
     * - up to [DOUBLE_UNDERFLOW], where Java rounds to 0.0 (`'2e-324'`), 0, so it is equal to 0.0;
     * - else rounded to [MOST_PLACES], past which a double has no digit, so it is written in few enough digits to be read.
     *
     * The number is bound once ([sharedBound]), however short, so its `regexp_replace` runs once a row.
     */
    private fun textAsFloat(text: String) = sharedBound("CAST(${bounded(text)} AS numeric)") { (n) ->
        val (infinity, negativeInfinity) = if (nonFinite) "'Infinity'::numeric" to "'-Infinity'::numeric" else INFINITE to "-$INFINITE"
        "CASE WHEN $n >= $DOUBLE_OVERFLOW THEN $infinity WHEN $n <= -$DOUBLE_OVERFLOW THEN $negativeInfinity " +
            "WHEN abs($n) <= $DOUBLE_UNDERFLOW THEN 0 ELSE round($n, $MOST_PLACES) END"
    }

    /**
     * The text [text], a number, with an exponent of more than [EXPONENT_BOUND] held to it: `numeric` fails past about
     * 10^131072 and 10^-16383, where a double is long since an infinity or 0.0, and so is the number held, which is read
     * so (`'1e5000000000'` is an infinity, as in Neo4j).
     */
    private fun bounded(text: String) = "regexp_replace($text, ${literal(LARGE_EXPONENT)}, ${literal("\\1$EXPONENT_BOUND")})"

    /** A statement that reads only: one that writes would store the number that stands for one, and fails as `numeric` does. */
    override fun nonFiniteWorkedOut(writes: Boolean) = !writes

    /** A float worked out past a double's range is read again as the infinity or 0.0 it is ([pastRange], #809). */
    override val pastRangeWorkedOut = true

    override fun refuseNonFiniteWrite(parameters: Map<String, Any?>) {
        parameters.values.firstNotNullOfOrNull { StoreValues.nonFiniteRefusal(Store.POSTGRES, it, encoder) }?.let { throw CompilerException(it) }
    }

    override fun page(skip: String?, limit: String?) = listOfNotNull(skip?.let { "OFFSET $it" }, limit?.let { "LIMIT $it" })

    override fun ids(id: String) = "ARRAY[$id]"

    override fun joinIds(lists: List<String>) = lists.joinToString(" || ", "(", ")")

    override fun storeIds(json: String) = shared(json) { (ids) ->
        "CASE WHEN $ids IS NOT NULL THEN ARRAY(SELECT CAST(x.id AS bigint) FROM jsonb_array_elements_text($ids) WITH ORDINALITY x (id, ord) ORDER BY x.ord) END"
    }

    override val noIds = "CAST(ARRAY[] AS bigint[])"

    override fun idIn(id: String, list: String) = "$id = ANY ($list)"

    override fun idsOverlap(a: String, b: String) = "$a && $b"

    override fun idCount(list: String) = "to_jsonb(cardinality($list))"

    override fun idRows(list: String, alias: String) = "unnest($list) WITH ORDINALITY $alias (id, ord)"

    /** A lateral recursive query from the node walked from, which reads its row. */
    override fun walk(walk: Walk): Walked {
        val w = walk.step
        val (joins, reached, distinct) = steps(walk, "$w.nid")
        val eids = walk.hops.map { "${it.edge}.eid" }
        val conditions = eids.map { "$it <> ALL ($w.eids)" } + distinct + listOfNotNull(walk.max?.let { "$w.depth < $it" }) + walk.conditions
        val text = listOf(
            "WITH RECURSIVE $w (nid, depth, nids, eids) AS (",
            "    SELECT ${walk.from}, 0, $noIds, $noIds",
            "    UNION ALL",
            // Walked backwards, each node it leaves goes first, so its nodes end with the one it started from.
            if (walk.backwards) "    SELECT ${reached.single()}, $w.depth + 1, $w.nid || $w.nids, ${eids.single()} || $w.eids"
            else "    SELECT ${reached.last()}, $w.depth + 1, $w.nids || ARRAY[${reached.joinToString(", ")}], $w.eids || ARRAY[${eids.joinToString(", ")}]",
            "    FROM $w",
            joins.joinToString("\n") { "    $it" },
            "    WHERE ${conditions.joinToString(" AND ")}",
            ")",
            "SELECT nid, nids, eids FROM $w WHERE depth >= ${walk.min}",
        ).joinToString("\n")
        return Walked("LATERAL (\n${indent(text)}\n) ${walk.name}", "${walk.name}.nid = ${walk.to}", "${walk.name}.eids", "${walk.name}.nids")
    }

    override fun nodeJson(node: Value.Node) =
        "CASE WHEN ${node.nid} IS NOT NULL THEN ${node.props} || jsonb_strip_nulls(jsonb_build_object(${literal(Stamps.PROPERTY)}, ${node.stamp})) END"

    /** A recursive query, a row for each item taken, that reads the row it is in, as Postgres's may. */
    override fun reduce(
        name: String,
        initial: String,
        list: String,
        step: (accumulator: String, item: String) -> String,
        context: () -> String,
        contextStep: (accumulator: String, item: String, context: String) -> String,
    ): String = shared(list) { (items) -> fold(name, initial, items, step) }

    private fun fold(name: String, initial: String, list: String, step: (accumulator: String, item: String) -> String): String {
        val text = listOf(
            "WITH RECURSIVE $name (i, acc) AS (",
            "    SELECT 0, CAST($initial AS jsonb)",
            "    UNION ALL",
            "    SELECT $name.i + 1, CAST(${step("$name.acc", "($list -> $name.i)")} AS jsonb) FROM $name WHERE $name.i < jsonb_array_length($list)",
            ")",
            "SELECT acc FROM $name ORDER BY i DESC LIMIT 1",
        ).joinToString("\n")
        return "CASE WHEN jsonb_typeof($list) = 'array' THEN (\n${indent(text)}\n) END"
    }

    override fun range(from: String, to: String, step: String) =
        "(SELECT COALESCE(jsonb_agg(g ORDER BY o), '[]'::jsonb) FROM generate_series(CAST($from AS bigint), CAST($to AS bigint), CAST($step AS bigint)) WITH ORDINALITY r (g, o))"

    override val rowNumber = "ROW_NUMBER() OVER ()"

    /**
     * Postgres pulls a subquery of no table up into the query that reads it, and writes each of its values out
     * again where it is read: values bound in one another so grow exponentially as it plans, and a duration added
     * to a date read from the store took the server's memory. `OFFSET 0` keeps the subquery apart.
     */
    override fun boundSelect(columns: String) = "SELECT $columns OFFSET 0"

    override val temporalSql = PostgresTemporalSql(sharedList, graph)

    /** The store's function of temporal arithmetic, which every store this layout makes keeps: see [storedArithmetic]. */
    private val storedArithmetic = TemporalArithmeticFunction.name(graph)

    override fun storedArithmetic(operator: String, x: String, y: String) = "$storedArithmetic('$operator', $x, $y)"

    /**
     * A `+` or `-` of temporal values is the store's function's call: inline, the planner costs its SQL high enough to compile it
     * with JIT, which took minutes and gigabytes over a thousand rows (drivine-cypher-spec#448). The call costs little to plan and
     * about as much to run, and makes nothing as the statement runs, so it is read in a transaction that only reads, and on a standby.
     */
    override val routesTemporalArithmetic get() = true

    override fun storedArithmeticCalled(sql: String) = "$storedArithmetic(" in sql

    override val elementsOfJsonNull get() = true

    /** Kept apart by `OFFSET 0`, which Postgres merges no subquery past, as [boundSelect] keeps its own. */
    override fun fenced(query: String) = "SELECT * FROM (\n${indent(query)}\n) kept OFFSET 0"

    /**
     * Flags the pattern opens with, `(?i)`, are put before the anchors, where Postgres reads them, after `p`: a dot
     * matches no line break, as Java's does, unless the pattern says `(?s)`. The anchors are `\A` and `\Z`, the text's
     * start and end, which `(?m)` leaves as they are: it lets the pattern's own `^` and `$` match at a line break.
     * Postgres's `s` and `m` each undo the other, so the two together end in `w`, which keeps both. Java's `\z`, the
     * text's end, is Postgres's `\Z`, which it has no `\z` for: an unescaped one is written so (#416). The pattern is held
     * between the anchors by a group that captures nothing, `(?:…)`, so its own groups keep their numbers, as a backreference
     * reads them (#236). Under `(?m)` each `^` of its own is written so that it matches no end of the text ([lineStarts]).
     */
    override fun matches(text: String, pattern: String) =
        "($text ~ regexp_replace(regexp_replace(${javaEnds(lineStarts(pattern))}, '^(\\(\\?([a-z]+)\\))?(.*)\$', '(?p\\2)\\\\A(?:\\3)\\\\Z'), " +
            "'^\\(\\?([a-z]*(s[a-z]*m|m[a-z]*s)[a-z]*)\\)', '(?\\1w)'))"

    /**
     * [pattern] with, where the flags it opens with have `m`, each `^` that anchors written `^(?!\Z)`: Java's `^` under
     * `(?m)` matches at no end of the text, so nowhere in the empty one, and Postgres's does (#227). A `^` that is escaped,
     * or in a character class, anchors nothing. A lookahead holds no group and no text, so nothing else of the match changes.
     * A pattern the statement gives that has no such `^` is left as it is. In one worked out as the statement runs, a negated
     * class that names no line break, as it is asked of it alone, is written to match one too, as [PatternWriter] writes a given one's (#504).
     */
    private fun lineStarts(pattern: String) =
        if (patternGiven?.let(Patterns::mayAnchorLines) == false) pattern else shared(pattern) { (p) ->
            val lines = "$p ~ '^\\(\\?[a-z]*m[a-z]*\\)'"
            val classes = "$p ~ '\\[\\^' AND $p !~ '^\\(\\?[a-z]*s[a-z]*\\)'"
            val (test, piece) = if (patternGiven != null) lines to "CASE WHEN m[1] = '^' THEN '^(?!\\Z)' ELSE m[1] END" else
                "($lines OR $classes)" to "CASE WHEN m[1] = '^' AND $lines THEN '^(?!\\Z)' WHEN m[1] LIKE '[^%' AND $classes AND chr(10) ~ m[1] THEN '(?:' || m[1] || '|\\n)' ELSE m[1] END"
            "CASE WHEN $test THEN (SELECT string_agg($piece, '' ORDER BY o) " +
                "FROM regexp_matches($p, CASE WHEN $p ~ '^\\(\\?[a-z]*x[a-z]*\\)' THEN ${literal("($TOKEN_X)")} ELSE ${literal("($TOKEN)")} END, 'g') WITH ORDINALITY x (m, o)) ELSE $p END"
        }

    /** [pattern] with each `\z` that no backslash escapes written `\Z`, Postgres's end of the text. */
    private fun javaEnds(pattern: String) = "regexp_replace($pattern, '(^|[^\\\\])((\\\\\\\\)*)\\\\z', '\\1\\2\\\\Z', 'g')"

    /**
     * `\b`, `\B`, `\v`, `\H` and `\V`, which Postgres reads as something else; `\x61b`, where it reads every digit, and `\0141`,
     * where it reads three; `\c` before what isn't `@` or a capital; half of a surrogate pair; `\Z` but at the end; and a class that holds another, but POSIX's, or an intersection: [PatternWriter].
     */
    override fun misreadComputed(text: String) = "$text ~ ${literal(Patterns.POSTGRES_MISREAD)}"

    override val patternDialect = PatternWriter.Dialect.POSTGRES

    override fun textOfMarker(marker: String) = "CAST($marker AS text)"

    override fun holdsBackreference(text: String) = "($text ~ ${literal(Patterns.BACKREFERENCE)})"

    /**
     * An empty separator cuts the text at each character, as Cypher's does: `string_to_array` does so for a null one.
     * The empty text is a list of itself, where `string_to_array` gives an empty one.
     */
    override fun split(text: String, separator: String) = shared(text, separator) { (t, s) ->
        "CASE WHEN $s IS NOT NULL THEN CASE WHEN $t = '' THEN jsonb_build_array($t) ELSE to_jsonb(string_to_array($t, NULLIF($s, ''))) END END"
    }

    /** A null separator cuts the text at each character, as in [split]. */
    override fun spaced(text: String, replacement: String) = shared(text, replacement) { (t, r) ->
        scalar("CASE WHEN $t = '' THEN $r ELSE $r || array_to_string(string_to_array($t, CAST(NULL AS text)), $r) || $r END")
    }

    override fun reverseText(text: String) = "reverse($text)"

    override fun uuid() = "CAST(gen_random_uuid() AS text)"

    /** Postgres's own, a `double precision` from 0 to 1, written back as the text of that double, as [math] writes one. */
    override fun random() = float("CAST(random() AS text)")

    /**
     * Worked out as a `double precision`, as Neo4j works it out as a Java double, and written back as the text of that
     * double: a cast to `numeric` would keep 15 of its digits. Postgres fails where Neo4j gives NaN or an infinity,
     * `ln(0)`, `sqrt(-1)`, `asin(2)`, `exp(1000)` and `1 / tan(0)` among them, but for an exponent too small for a double,
     * which Neo4j gives as 0.0, and Postgres would fail on as an underflow.
     */
    override fun math(name: String, numbers: List<String>): String {
        val doubles = numbers.map { "CAST($it AS double precision)" }
        val x = doubles[0]
        val result = when (name) {
            "exp" -> shared(x) { (d) -> "CASE WHEN $d < $EXP_UNDERFLOW THEN 0 ELSE exp($d) END" }
            "log" -> "ln($x)"
            "log10" -> "log($x)"
            "cot" -> "(1 / tan($x))"
            "haversin" -> "((1 - cos($x)) / 2)"
            // By the ratio Java multiplies by, where Postgres divides by its inverse: see [RADIANS_TO_DEGREES].
            "degrees" -> "($x * CAST($RADIANS_TO_DEGREES AS double precision))"
            "atan2" -> "atan2($x, ${doubles[1]})"
            else -> "$name($x)"
        }
        return float("CAST($result AS text)")
    }

    override fun rightText(text: String, count: String) = "right($text, $count)"

    /**
     * A function of the session's own, `pg_temp`, made for the procedure and called: Postgres runs a block
     * that returns rows or takes parameters no other way. It is named for its text, so a statement run
     * again replaces it with itself.
     */
    override fun procedure(program: List<ProcedureStep>): String {
        val nestedLoops = program.any(::plannedAsNestedLoops)
        val body = program.flatMap { step ->
            if (!plannedAsNestedLoops(step)) statements(listOf(step))
            else listOf(
                "$PLANNER := ARRAY[${JOIN_METHODS.joinToString { "current_setting('$it')" }}];",
                "PERFORM ${JOIN_METHODS.joinToString { "set_config('$it', 'off', true)" }};",
            ) + statements(listOf(step)) +
                "PERFORM ${JOIN_METHODS.withIndex().joinToString { (i, setting) -> "set_config('$setting', $PLANNER[${i + 1}], true)" }};"
        }
        val kept = keptLists(program)
        val text = (listOf(
            "#variable_conflict use_column",
            "DECLARE",
            "    $ROWS jsonb;",
            // An array, which array_append extends in place: see [keep].
            "    $OUT ${if (OUT in kept) "jsonb[]" else "jsonb"};",
            "    $ROW jsonb;",
            "    $VALUE jsonb;",
            "    $ID bigint;",
            "    $COUNT bigint;",
            "    $FOUND boolean;",
            "    $RECORD record;",
            "    $MATCHED record;",
        ) + (1..NESTING).flatMap { listOf("    $SAVED$it jsonb;", "    $GATHERED$it jsonb;", "    $CALLER$it jsonb;") } +
            kept.filter { it != OUT }.map { "    $it jsonb[];" } + listOfNotNull("    $PLANNER text[];".takeIf { nestedLoops }) + listOf(
            "BEGIN",
            indent(body.joinToString("\n")),
            "END",
        )).joinToString("\n")
        val digest = sha256(org.drivine.cypher.text.JavaText.utf8(text)).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        val function = "pg_temp.drivine_cypher_${digest.take(24)}"
        // The body is quoted with dollars, by a tag no text in it holds: a text of `$cy$` would end it early.
        val quote = (sequenceOf("\$cy\$") + generateSequence(1) { it + 1 }.map { "\$cy$it\$" }).first { it !in text }
        return "CREATE OR REPLACE FUNCTION $function($PARAMS jsonb) RETURNS SETOF json LANGUAGE plpgsql AS $quote\n$text\n$quote;\n" +
            "SELECT cy.result FROM $function(CAST(\$${Parameters.OBJECT} AS jsonb)) AS cy (result)"
    }

    /**
     * Whether [step], a step of the procedure outside any loop, is a loop whose statements for each row are planned as nested
     * loops over the tables' indexes: with [JOIN_METHODS] off while it runs, and as they were after it (#609).
     * Postgres plans a statement the loop runs for each row on its first runs, and may keep that plan for all the rows
     * after. Two of the loop's reads were planned to scan a whole table, so each row read all of it, and the loop took
     * time in step with the square of its rows:
     *
     * - A read of a table by its key, where the loop adds to the table: a `MERGE` reading its pattern, a `SET` of what the
     *   loop made, in an `ON CREATE`, a `CALL { … }` or a `FOREACH`. A table vacuumed while empty, as autovacuum leaves one,
     *   has statistics that say it holds nothing, and its plan from the first rows, a scan of the few rows there, was kept
     *   as the loop filled the table. `MATCH (n) MERGE (n)-[:R]->(n)` took 28.6 s over 20,000 nodes, and 0.4 s on a table
     *   never vacuumed, which Postgres takes to have ten pages.
     * - A read of the rows of a `CALL { … }` for one row, which `jsonb_array_elements` gives, joined to a table: Postgres
     *   takes such a list to hold 100 rows, and below some 20,000 nodes plans to hash a scan of the whole table. A
     *   `MATCH (n) CALL (n) { SET n.y = n.i RETURN n.i AS j } RETURN count(j)` took 17 s over 20,000 nodes just made, and
     *   0.6 s over the same nodes once a `SET` of each had grown the table past that. With seq scans and hash and merge
     *   joins off, a table analyzed while empty but not yet truncated, as an autoanalyze that runs just after a `DELETE`
     *   of every node leaves it, was taken to hold one row, and the read was planned to materialize a scan of the whole of
     *   its key's index and filter that for the row's node: 91 s over 20,000 nodes (#631, drivine-python#430).
     *   Materialization is off with them, so the index is read by the row's key.
     *
     * So planned, each read is by an index, and the loops take 0.4 s to 0.7 s over 20,000 rows. A loop with neither read is
     * planned as it was, and its procedure is the same text: `MATCH (n) SET n.x = 1` reads its nodes by their keys from a
     * table it adds nothing to. A loop outside all others reads only the procedure's own rows, no table, so the settings
     * change the plans of the statements it runs for each row alone. Set with `set_config(…, true)`, they are put back by no
     * exception block where the loop fails: the failure aborts the transaction, or the savepoint it is rolled back to, and
     * Postgres undoes the settings with it.
     *
     * A read for each row that no index answers is no faster for it: one that counted 20,000 nodes for each of 2,000 rows
     * took 1.2 s to 2.0 s either way, and one that joined 20,000 relationships to their nodes for each row 1.7 times as long.
     */
    private fun plannedAsNestedLoops(step: ProcedureStep): Boolean {
        if (step !is ProcedureStep.Loop) return false
        val statements = sqlOf(step.body)
        val tables = listOf(nodes, edges)
        fun inserts(statement: String, table: String) = statement.startsWith("INSERT INTO $table ")
        fun reads(statement: String, table: String) = !inserts(statement, table) && Regex("""\b${Regex.escape(table)}\b""").containsMatchIn(statement)
        val grown = tables.filter { table -> statements.any { inserts(it, table) } }
        return statements.any { statement -> tables.any { reads(statement, it) && (it in grown || JSON_LIST in statement) } }
    }

    /** The SQL of each step of [program], and of the steps in its loops and conditions. */
    private fun sqlOf(program: List<ProcedureStep>): List<String> = program.flatMap { step ->
        when (step) {
            is ProcedureStep.Select -> listOf("SELECT ${step.expression}${step.from}")
            is ProcedureStep.Loop -> listOf(step.query) + sqlOf(step.body)
            is ProcedureStep.If -> listOf(step.condition) + sqlOf(step.body)
            is ProcedureStep.Execute -> listOf(step.statement)
            is ProcedureStep.Return -> listOf(step.query)
            is ProcedureStep.Let, is ProcedureStep.Raise, is ProcedureStep.Kept, is ProcedureStep.Keep -> emptyList()
        }
    }

    override fun returnRows(query: String) = listOf("RETURN QUERY SELECT CAST(cy_q.result AS json) FROM (\n${indent(query)}\n) cy_q;")

    /**
     * Places past [MOST_PLACES] change no double, the least of which is near 4.9E-324, and Postgres's `numeric` overflows
     * on a precision as large as a billion: so a precision is held to them, as Neo4j gives the number back. A CASE, not
     * `LEAST`, which passes over a null where a null precision rounds to null.
     */
    override fun roundPlaces(number: String, precision: String) = super.roundPlaces(number, heldPlaces(precision))

    /** Where the statement is given NaN or an infinity, 0 for NaN, as Neo4j casts Java's signum of it: `numeric`'s `SIGN` gives NaN. */
    override fun signOf(number: String) =
        if (!nonFinite) super.signOf(number) else shared(number) { (n) -> "CASE WHEN $n = 'NaN' THEN 0 ELSE ${super.signOf(n)} END" }

    override fun roundTo(number: String, precision: String, mode: RoundingMode) = super.roundTo(number, heldPlaces(precision), mode)

    private fun heldPlaces(precision: String) = shared(precision) { (p) -> "CASE WHEN $p > $MOST_PLACES THEN $MOST_PLACES ELSE $p END" }

    /**
     * The vector as pgvector reads it, its text: `[1.0, 0.0, 0.0]` as JSON writes a list is a vector's text. Where it is null,
     * of another size than the index's, or of no length measured by cosine, the statement fails as it runs ([failure]); a
     * list of anything but numbers fails as pgvector reads it.
     */
    override fun queryVector(json: String, index: org.drivine.schema.VectorIndexSpec): String {
        val text = "CAST($json AS text)"
        val vector = "CAST($text AS vector)"
        val name = index.effectiveName
        val noLength = if (index.similarity == org.drivine.schema.SimilarityFunction.COSINE) {
            "WHEN vector_norm($vector) = 0 THEN CAST(${failure("The index '$name' measures by cosine, which a vector of no length has none of:", text)} AS text) "
        } else ""
        return "CASE WHEN ${isJsonNull(json)} THEN CAST(${failure("db.index.vector.queryNodes() takes its vector as a list of numbers, not", "'null'")} AS text) " +
            "WHEN vector_dims($vector) <> ${index.dimensions} THEN CAST(${failure("The index '$name' is of vectors of ${index.dimensions} dimensions, and the query vector has", "vector_dims($vector)")} AS text) " +
            noLength + "ELSE $text END"
    }

    override fun failed(failure: String) = "to_jsonb($failure)"

    /**
     * Whether a failure ([failure], [failureOf]) calls the function the store keeps beside the graph's tables,
     * [FailFunction.name], whose error's text is the message alone, in place of casting the message to a whole number:
     * `GraphOptions.failStored`, false where it is not set, as before (drivine-cypher-spec#400, #706). Set before [compile].
     */
    var failStored: Boolean = false

    /** The function [failStored] calls. */
    private val storedFail = FailFunction.name(graph)

    /**
     * A text that is no whole number, cast to one: Postgres fails with the text in its message. Joined by `concat`, which
     * is stable, not immutable, so the planner does not work out a failure of constants alone before any row, as it
     * works out an immutable `||` and cast in a branch of a CASE no row takes: `round(1.5, -2)` over no rows. With
     * [failStored], the text is given to the store's function, which fails with it alone, and is volatile, so Postgres works
     * it out only where a row takes its branch ([FailFunction.postgres]).
     */
    override fun failure(message: String, value: String) =
        if (failStored) "$storedFail(concat(${literal("$message ")}, $value))"
        else "CAST(concat(${literal("$message ")}, $value) AS integer)"

    /**
     * [failure] with an empty text read out of [of] beside it: `concat` keeps an `IF` or a `CASE` from working out a failure
     * of constants, but not the planner's estimate of a comparison, which works out a stable function of constants in each
     * branch of a `CASE` whose test it can't: a relationship's properties matched against `1 / n.i` failed every row, in a
     * `MERGE` and an `OPTIONAL MATCH`, where no truth value was read (drivine-cypher-spec#399). Read out of the row, it is not
     * a constant, so it is worked out only where a row takes its branch; it is no volatile function, which would keep the
     * comparison from an index. With [failStored], the store's function, which is volatile, is never worked out of constants,
     * so it is called as [failure] calls it, reading nothing of [of]. No comparison an index serves holds it: a value matched
     * against a property is read inside a subquery, `(SELECT … FROM (SELECT <value> … OFFSET 0) sh)`, which no index serves
     * either way, or out of an earlier `WITH`'s subquery, which Postgres then plans on its own rather than flattening it, as
     * it does a subquery whose columns call a volatile function, and whose column the comparison reads, as an index serves.
     */
    override fun failureOf(message: String, text: String, of: String) =
        if (failStored) "$storedFail(concat(${literal("$message ")}, $text))"
        else "CAST(concat(${literal("$message ")}, $text, left(CAST($of AS text), 0)) AS integer)"

    override fun raise(message: String) = "RAISE EXCEPTION USING MESSAGE = ${literal(message)};"

    override fun idOf(json: String, key: String?) = if (key != null) "CAST($json ->> ${literal(key)} AS bigint)" else "CAST($json #>> '{}' AS bigint)"

    override fun appended(list: String, item: String) = "($list || jsonb_build_array($item))"

    override fun emptyKept() = "'{}'"

    /**
     * PL/pgSQL extends a local array in place where it is assigned `array_append` of itself, so each row is a step that
     * does not grow with the rows kept: `||` on a `jsonb` list copied the list for each (#588). Not by `SELECT … INTO`,
     * which is a query, and passes the array as a copy.
     */
    override fun keep(list: String, item: String) = "$list := array_append($list, CAST($item AS jsonb));"

    override fun keptRows(list: String) = "to_jsonb($list)"

    override fun stripNulls(json: String) = "jsonb_strip_nulls(CAST($json AS jsonb))"

    override fun merged(props: String, map: String) = "jsonb_strip_nulls($props || CAST($map AS jsonb))"

    override fun withoutLabel(labels: String, label: String) = "($labels - ${literal(label)})"

    companion object {
        /** The code points of [UPPER_MAPPED], as a character class of Postgres's regular expressions (see [uppered]). */
        private val SEVERAL_CLASS by lazy { "'[" + UPPER_MAPPED.keys.joinToString("") + "]'" }

        /**
         * What [uppered] maps a character at a time: each code point Java uppers to several, and the small letters later than
         * Postgres's tables ([LATER_SMALLS]), each with what Java uppers it to.
         */
        private val UPPER_MAPPED: Map<String, String> by lazy {
            org.drivine.cypher.text.CommonUnicode.upperedToSeveral + LATER_SMALLS.associate { cp ->
                val one = org.drivine.cypher.text.CommonUnicode.codePointText(cp)
                one to org.drivine.cypher.text.SearchText.uppercase(one)
            }
        }

        /**
         * Small letters Unicode 16.0 gives an upper case, which Postgres's tables (17, as the test container runs it) don't:
         * Garay, U+1C8A, U+A7CD … Measured on every code point (liberation-data/drivine-cypher-spec#919). The capitals beside
         * them are [PostgresCasing]'s, which lowers them.
         */
        private val LATER_SMALLS = listOf(0x19B, 0x264, 0x1C8A, 0xA7CD, 0xA7DB) + (0x10D70..0x10D85)

        /** What Java uppers each of [SEVERAL_CLASS] to, as a JSON object (see [uppered], [UPPER_MAPPED]). */
        private val UPPERED_TO_SEVERAL by lazy {
            "'" + UPPER_MAPPED.entries.joinToString(",", "{", "}") { (from, to) ->
                "\"$from\":\"$to\""
            } + "'::jsonb"
        }

        /** Sixteen digits, as a number from 2^53 has, after [pastExactContainer]'s `translate` makes each digit a 9. */
        private const val SIXTEEN_NINES = "9999999999999999"

        /** The planner's settings a loop's statements for each row are planned with off: see [plannedAsNestedLoops]. */
        private val JOIN_METHODS = listOf("enable_seqscan", "enable_hashjoin", "enable_mergejoin", "enable_material")

        /** The procedure's variable that holds [JOIN_METHODS] as they were before a loop planned with them off. */
        private const val PLANNER = "cy_planner"

        /** How a query reads the rows of a JSON list: see [plannedAsNestedLoops]. */
        private const val JSON_LIST = "jsonb_array_elements("

        /**
         * The characters of a text in a list that [codePoints] orders by their code points: at most 4 bytes each, 32 bits, which
         * are 16,000 places, and Postgres holds 16,383 after a number's point.
         */
        private const val CODE_POINT_PREFIX = 500

        /** The most places `round()` rounds to: past them, a double, the least of which is near 4.9E-324, has no digit. */
        private const val MOST_PLACES = 400

        /** A text Postgres reads as a `numeric`, with the ASCII spaces around it that `CAST` skips: tab to CR, and the space. */
        private const val NUMERIC_TEXT = """^[\x09-\x0d ]*[+-]?([0-9]+\.?[0-9]*|\.[0-9]+)([eE][+-]?[0-9]+)?[\x09-\x0d ]*$"""

        /**
         * What Java's `String.trim` takes off a text's ends, U+0000 to the space, but U+0000, which Postgres's texts hold
         * none of: Postgres's `\s` takes Unicode's spaces too, which leave a name of NaN or an infinity no name.
         */
        private const val JAVA_SPACE = """[\x01-\x20]"""

        /** The names of NaN and the infinities, as [SqlCypherCompiler.NAN_NAME] and the others, with [JAVA_SPACE] around them. */
        private val JAVA_NAN = NAN_NAME.replace("""\s""", JAVA_SPACE)
        private val JAVA_INFINITY = INFINITY_NAME.replace("""\s""", JAVA_SPACE)
        private val JAVA_NEGATIVE_INFINITY = NEGATIVE_INFINITY_NAME.replace("""\s""", JAVA_SPACE)

        /**
         * A piece of a regular expression as Postgres reads it, one of which is every `^` that anchors, and none any other `^`:
         * an escape, `\cX`'s character with it, a character class, with what it names, `[:alpha:]`, `[.-.]` and `[=a=]`, and
         * its own escapes, or one character.
         */
        private const val TOKEN = """\\c.|\\.|\[\^?\]?(?:\[:[a-z]+:\]|\[\.\]?[^\]]*\.\]|\[=\]?[^\]]*=\]|\\c.|\\[^c]|[^\]\\])*\]|."""

        /** [TOKEN] under the flag `x`, where a `#` starts a comment, which a `[` in it opens no class in. */
        private const val TOKEN_X = "#[^\\n]*|$TOKEN"

        /** An exponent of [EXPONENT_BOUND] or more, its sign kept as its first group, 0s before it allowed. */
        internal const val LARGE_EXPONENT = """([eE][+-]?)0*[1-9][0-9]{4,}"""

        /** The exponent [bounded] holds a larger one to: past a double's range either way, and well within `numeric`'s. */
        internal const val EXPONENT_BOUND = 10000

        /**
         * Where a decimal rounds to an infinity as a double, half an ulp past the greatest, 2^1024 - 2^970
         * (1.797693134862315807937…e308), here a little past it, so a text between the two is read as the number it is.
         */
        private const val DOUBLE_OVERFLOW = "1.79769313486231580794e308"

        /**
         * Up to which a decimal rounds to 0.0 as a double, half the least, 2^-1075 (2.470328229206232720882…e-324), here a
         * little past it.
         */
        private const val DOUBLE_UNDERFLOW = "2.4703282292062327209e-324"

        /**
         * Below it, `exp` is nearer 0 than the least double, half of 2^-1074, and Java gives 0.0: ln(2^-1075) is
         * -745.13321910194120…, and this is the least double Java's `exp` gives more than 0.0 for.
         */
        private const val EXP_UNDERFLOW = "-745.1332191019411"

        /** What a literal as [literalJson] writes it begins and ends with, beside its quoted text. */
        private const val LITERAL_START = "CAST("
        private const val LITERAL_END = " AS jsonb)"

        /** What a list or a map written of literals is made by, beside its literals ([pastExactLiteral]). */
        private val WRITTEN_CONTAINER = Regex("\\b(?:CAST|AS|jsonb?|json_build_array|json_build_object|jsonb_build_array|jsonb_build_object)\\b")

        /** 2^53, from which a whole float may be stored as another number than it is ([exactJson]). */
        private const val EXACT_DOUBLES = 9_007_199_254_740_992L

        /**
         * The bounds within which [inDoubles] works a number out in `float8`: a little within a double's least normal number,
         * 2.2250738585072014e-308, and its most, 1.7976931348623157e308, so neither a result nor a side `float8` reads is past them.
         */
        private const val DOUBLE_LEAST = "1e-307"
        private const val DOUBLE_MOST = "1e308"

        /**
         * The least magnitude past the greatest double, to 17 digits, just within 2^1024 − 2^970, from which Java rounds to an
         * infinity: `float8` reads it as the greatest double, and one past it, which Java gives as that double within 10^-16 of it,
         * is an infinity here ([pastRange]).
         */
        private const val OVERFLOWS = "1.7976931348623158e308"

        /**
         * A magnitude just past 2^-1075, to 17 digits, to which Java rounds to 0: `float8` reads it as the least double, and one
         * below it, which Java gives as that double within 10^-16 of it, is 0.0 here, where `float8` would fail it ([pastRange]).
         */
        private const val UNDERFLOWS = "2.4703282292062328e-324"

        /**
         * The places [sum] rounds a number to before `float8` reads it: enough that each double, a subnormal too, reads as
         * itself, as its error, under 5e-325, is less than half a subnormal's step; and few enough that a number under 5e-325,
         * as `numeric` works one out past a double's least (`1e-200 * 1e-200`), is 0, which `float8` reads, where it fails one it
         * would round to 0 ("out of range"). One between, 5e-325 to half the least double, still fails: only a `numeric`
         * worked out past a double's least is one.
         */
        private const val DOUBLE_PLACES = 324

        /**
         * The bounds within which [remainder] works a float out in `float8`: a side past the most would pass a double's range
         * split ([VELTKAMP] times it); a divisor within the least would make a part of its product with the quotient no double.
         */
        private const val REMAINDER_MOST = "1e290"
        private const val REMAINDER_LEAST = "1e-290"

        /** Veltkamp's splitter, 2^27 + 1: a double times it, less that less the double, is its high 26 bits. */
        private const val VELTKAMP = "CAST(134217729 AS float8)"

        /** A JSON number as the statement writes it: its text. */
        private val WRITTEN_NUMBER = Regex("""CAST\('(-?[0-9]+(?:\.[0-9]+)?(?:[eE][-+]?[0-9]+)?)' AS jsonb\)""")

        /** 2^63, past a long's range. */
        private const val TWO_TO_63 = "9223372036854775808"

        /** The float 2^63 as Postgres holds it, its shortest decimal. */
        private const val FLOAT_2_63 = "9223372036854776000"

        /** Long max, the integer [exactJson] makes of the float 2^63. */
        private const val LONG_MAX = "9223372036854775807"

        /** Long min, the integer [exactJson] makes of the float -2^63. */
        private const val LONG_MIN = "-9223372036854775808"

        /** Where the numbers that stand for the infinities begin, past any double's, which is under 1.8e308: see the class. */
        private const val INFINITE = "1e309"

        /** The numbers that stand for NaN and the infinities, written as JSON: see the class. */
        private const val NOT_A_NUMBER_JSON = "to_jsonb(2e309 + 0.5)"
        private const val INFINITY_JSON = "to_jsonb(1e309 + 0.5)"
        private const val NEGATIVE_INFINITY_JSON = "to_jsonb(-1e309 - 0.5)"

        private val NOT_A_NUMBER: BigDecimal = BigDecimal.parseString("2e309").add(BigDecimal.parseString("0.5"))
        private val INFINITY: BigDecimal = BigDecimal.parseString(INFINITE).add(BigDecimal.parseString("0.5"))
        private val NEGATIVE_INFINITY: BigDecimal = INFINITY.negate()

        // Their texts, written out in full, once: bignum writes a number of 310 digits slowly, off the JVM 0.1 ms or more
        // a time, and a statement given NaN writes them for each value it turns into text.
        private val NOT_A_NUMBER_TEXT: String by lazy { NOT_A_NUMBER.toPlainString() }
        private val INFINITY_TEXT: String by lazy { INFINITY.toPlainString() }
        private val NEGATIVE_INFINITY_TEXT: String by lazy { NEGATIVE_INFINITY.toPlainString() }

        /** The text of the number [standIn] gives [value]. */
        internal fun standInText(value: Double): String = when {
            value.isNaN() -> NOT_A_NUMBER_TEXT
            value > 0 -> INFINITY_TEXT
            else -> NEGATIVE_INFINITY_TEXT
        }

        /**
         * SPIKE: `BigDecimal.valueOf(d).setScale(1).toPlainString()` from the double's JVM text, `1.0E7` → `10000000.0`, for a
         * whole double: the shortest decimal, written out in full with one place.
         */
        internal fun wholePlain(text: String): String {
            val negative = text.startsWith("-")
            val (mantissa, exponent) = text.removePrefix("-").split('E').let { it[0] to (it.getOrNull(1)?.toInt() ?: 0) }
            val (whole, fraction) = mantissa.split('.').let { it[0] to it.getOrElse(1) { "" } }
            val digits = whole + fraction
            val at = whole.length + exponent
            val integer = (if (at >= digits.length) digits + "0".repeat(at - digits.length) else digits.substring(0, maxOf(at, 0))).trimStart('0')
            return if (integer.isEmpty()) "0.0" else (if (negative) "-" else "") + integer + ".0"
        }

        /** The number a statement given [value], NaN or an infinity, writes for it: see the class. */
        internal fun standIn(value: Double): BigDecimal = when {
            value.isNaN() -> NOT_A_NUMBER
            value > 0 -> INFINITY
            else -> NEGATIVE_INFINITY
        }

        /**
         * The double the number [number] in the rows of a statement given NaN or an infinity is: NaN where it stands for it, as
         * [standIn] writes it, and an infinity where it is past any double's, as the number that stands for one is.
         */
        @DrivineInternalApi
        fun read(number: BigDecimal): Double = when {
            number.compareTo(NOT_A_NUMBER) == 0 -> Double.NaN
            number >= BigDecimal.parseString(INFINITE) -> Double.POSITIVE_INFINITY
            number <= BigDecimal.parseString(INFINITE).negate() -> Double.NEGATIVE_INFINITY
            else -> number.doubleValue(exactRequired = false)
        }
    }
}
