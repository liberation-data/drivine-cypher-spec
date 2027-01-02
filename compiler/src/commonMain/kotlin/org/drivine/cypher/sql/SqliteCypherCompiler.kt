package org.drivine.cypher.sql

import org.drivine.cypher.store.ValueLayout
import org.drivine.cypher.CompilerException
import org.drivine.cypher.store.SqliteCypherValues
import org.drivine.cypher.store.StoreValues
import org.drivine.cypher.api.Store
import org.drivine.cypher.store.SqliteFunctions
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.json.CypherEncoder
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.store.Stamps
import org.drivine.cypher.store.schema.SqlText
import org.drivine.cypher.text.JavaText

/**
 * Compiles a Cypher statement to SQL over a graph's tables on SQLite: see [SqlCypherCompiler]. A statement it
 * compiles is read with its text values as JSON: the connection gives it `/* drivine:json */` to open with.
 *
 * - **A value** is JSON text, which SQLite's JSON functions read: SQLite has no JSON type, and a value that passes
 *   through a subquery is text again, so a value put into a list or a map is read as JSON there with `json(…)`.
 * - **What Cypher does with values** that SQLite's JSON does not, functions Drivine registers on each connection do
 *   (see [SqliteFunctions]): values compare as Cypher compares them, `1` equal to `1.0` and a map to a map of the
 *   same entries in any order, and lists and texts are added. A value orders by the SQL value `->>` reads of it.
 * - **Temporal values** are worked out by [SqliteTemporalSql].
 * - **A lateral query** (an `OPTIONAL MATCH`, a `CALL { … }`, a shortest path, a walk) is not one SQLite joins: its
 *   rows are gathered as a JSON list of maps in a subquery, which may read the row it is in, and that list is joined
 *   with `json_each`, whose argument may read the row too. Each column is read back out of the map.
 * - **A list of ids** is text, each id between commas (`,1,2,`), as on Oracle.
 * - **Sources are joined with `JOIN … ON TRUE`**, not `CROSS JOIN`, which SQLite takes as an order it must keep
 *   ([crossJoin]): a step's two nodes would be paired before its relationship was read. The one `CROSS JOIN` is the
 *   source after an `UNWIND`'s rows, or those a write left, that is read by them, so they are read first ([rowsJoin]).
 * - **A relationship of either direction** is joined with an OR across its two directions, which SQLite probes by
 *   index, not read both ways round as on Postgres and Oracle ([undirectedBothWays]).
 *
 * A statement that writes is a procedure, as on the other stores, which a function Drivine registers carries out:
 * see [procedure].
 *
 * An infinity is the number SQLite's JSON writes for one, `9.0e+999`, which it reads as the infinity. NaN SQLite's JSON holds as no
 * number, so a statement given one ([nonFinite]) writes it as `{"${'$'}numberDouble": "NaN"}` ([SqliteCypherValues.NAN]), which it
 * takes for a number ([typeOf]), equal to nothing and ordered with nothing; arithmetic over it gives it, as does arithmetic over an
 * infinity that gives NaN, and it is written as Java writes it. The rows give it back as NaN (see
 * [org.drivine.mapper.JdbcResultMapper]). A statement that writes refuses NaN, as the store would keep that map in its place, and
 * fails where it writes NaN it works out ([finite]).
 */
class SqliteCypherCompiler(graph: String, encoder: CypherEncoder?) : SqlCypherCompiler(graph, encoder) {

    override val searchStore = org.drivine.cypher.api.SearchStore.SQLITE

    // The constructor drivine4j's compiler had, kept so that what was compiled against it still links.
    constructor(graph: String) : this(graph, null)

    override fun literalJson(value: Any?) = literal(parameterText(value))

    /**
     * As JSON, NaN and the infinities as the class writes them: as the store layout holds a value ([StoreValues.text], which a
     * library's save writes too, but not widened: a list the statement stores is widened as it writes it, #377), where a
     * statement that writes refuses NaN first.
     */
    override fun parameterText(value: Any?): String = StoreValues.sqlite(value, encoder)

    /** NaN, which SQLite's JSON holds as no number: an infinity it holds, as the number it writes for one. */
    override fun refuseNonFiniteWrite(parameters: Map<String, Any?>) {
        parameters.values.firstNotNullOfOrNull { StoreValues.nonFiniteRefusal(Store.SQLITE, it, encoder) }?.let { throw CompilerException(it) }
    }

    /** Whether the JSON [json] is NaN, as a statement given one writes it: see the class. */
    private fun isNaN(json: String) = "(json_type($json) = 'object' AND json_extract($json, '\$.\"\$numberDouble\"') = 'NaN')"

    /** Only where the statement is given or works out NaN ([nonFinite]): SQLite's JSON holds none. */
    override fun nanOf(json: String) = if (nonFinite) isNaN(json) else null

    /** SQLite's JSON holds an infinity, given, worked out or stored, as a real past any double. */
    override fun infiniteOf(json: String) = "(json_type($json) = 'real' AND abs($json ->> '\$') > 1.7976931348623157e308)"

    /** SQLite's JSON holds an infinity, given, worked out or stored, whatever the statement is given: see [nonFiniteName]. */
    override val nonFiniteHeld get() = true

    /** NaN where the statement is given or works out one ([nanOf]), and an infinity, a real past any double, by its sign. */
    override fun nonFiniteName(json: String) = "CASE ${if (nonFinite) "WHEN ${isNaN(json)} THEN 'NaN' " else ""}" +
        "WHEN json_type($json) = 'real' AND abs($json ->> '\$') > 1.7976931348623157e308 THEN CASE WHEN ($json ->> '\$') > 0 THEN 'Infinity' ELSE '-Infinity' END END"

    /** Where the statement is given or works out NaN or an infinity ([nonFinite]): SQLite's JSON holds no NaN, whose write is refused. */
    override fun bareNaN(json: String) = if (!nonFinite) null else isNaN(json)

    /** Whether the JSON [json] is a number, an integer or a float: SQLite's `json_type` tells the two apart. */
    private fun isNumber(json: String) = "json_type($json) IN ('integer', 'real')"

    /**
     * The number [number], an `INTEGER` or a `REAL` as SQLite reads it, as a key: itself, but the float 2^63, which Neo4j finds
     * equal to the greatest long, 2^63 - 1, as it reads a float past a long's range as that long (liberation-data/drivine-cypher-spec#931):
     * the greatest long. SQLite compares an integer with a float exactly, so the two were kept apart. [number] is written
     * once, as a key of an expression is written out at each place it is grouped by: each caller tests it is a number first,
     * so it is never null, and `COALESCE` of `NULLIF` gives the same key as a `CASE` that read it twice (#255).
     */
    private fun numberKey(number: String) = "COALESCE(NULLIF($number, 9.2233720368547758E18), 9223372036854775807)"

    /**
     * A number by its value as SQLite reads it out of the JSON, `->>`, an `INTEGER` or a `REAL`, and any other value by its JSON
     * text: SQLite groups a value by its text, where `1` and `1.0`, and `0`, `0.0` and `-0.0`, are equal numbers, as in Neo4j,
     * and other stores, keep them (drivine-cypher-spec#309). SQLite compares an integer with a float exactly, so an integer
     * past 2^53 stays apart from the double nearest it. A list or a map is keyed by [SqliteFunctions.VALUE_KEY], each number
     * in it by its value, so `[1]` and `[1.0]` are one too ([keysContainers]). A `DISTINCT`, a `UNION` and `collect(DISTINCT …)`
     * key a number so too ([distinctByValue], [unionKeys], [distinctItems]; drivine-cypher-spec#315).
     */
    override fun groupedValue(json: String) =
        listOf("CASE WHEN ${isNumber(json)} THEN NULL ${keyedContainer(json)} ELSE $json END", "CASE WHEN ${isNumber(json)} THEN ${numberKey("$json ->> '\$'")} END")

    /** Lists and maps are keyed by [SqliteFunctions.VALUE_KEY], each number in them by its value: see [groupedValue]. */
    override val keysContainers = true

    /**
     * The `WHEN` of a `CASE` that keys the JSON [json], where it is a list or a map, by [SqliteFunctions.VALUE_KEY]: whose
     * text, each number in it written one way for its value, keeps `[1]` with `[1.0]`, where SQLite's JSON text kept them apart
     * (drivine-cypher-spec#315). A scalar is keyed as before, by SQL alone.
     */
    private fun keyedContainer(json: String, type: String = "json_type($json)") =
        "WHEN $type IN ('array', 'object') THEN ${SqliteFunctions.VALUE_KEY}($json)"

    /** SQLite's `SELECT DISTINCT` compares the JSON text, which kept `1` from `1.0`: so a number is kept distinct by its value. */
    override val distinctByValue = true

    /**
     * Each item that may be a number by its value ([groupedValue]), of a row of several the item at its place in the JSON list,
     * and the result else, by its text: so `RETURN 1 AS k UNION RETURN 1.0 AS k` gives one row, as in Neo4j (drivine-cypher-spec#315).
     * The result, then no key, is the group's first row's: SQLite reads a column that is no key beside the query's single min(),
     * the least place, from the row that gives it (sqlite.org/lang_select.html, "Bare columns in an aggregate query").
     */
    override fun unionKeys(result: String, items: Int, numbers: List<Boolean>, containers: List<Boolean>): List<String> = when {
        numbers.none { it } -> listOf(result)
        items == 1 -> groupedValue(result)
        else -> numbers.withIndex().flatMap { (i, number) -> (result + " -> '\$[$i]'").let { if (number) groupedValue(it) else listOf(it) } }
    }

    /**
     * As [groupedValue] keys it: the numbers by their values, counted apart from any other value, by its JSON text, a list or a
     * map by [SqliteFunctions.VALUE_KEY]. NaN, which a statement given one holds as a value of its own ([bareNaN]), is counted
     * each time, as before.
     */
    override fun distinctCount(json: String, counted: String): String {
        val nan = bareNaN(counted)
        val others = "CASE WHEN ${nan?.let { "$it OR " }.orEmpty()}${isNumber(json)} THEN NULL ${keyedContainer(json)} ELSE $counted END"
        return "(count(DISTINCT $others) + count(DISTINCT CASE WHEN ${isNumber(json)} THEN ${numberKey("$json ->> '\$'")} END)" +
            "${nan?.let { " + count(CASE WHEN $it THEN 1 END)" }.orEmpty()})"
    }

    override fun parameterJson(marker: String, text: String?) = marker

    override fun parameterCount(marker: String) = "CAST($marker AS INTEGER)"

    /** A map or a list the statement builds with its maps' keys in order, so two of the same entries group and are kept once as one. */
    override fun comparable(value: Value.Json) = if (value.ordered) "${SqliteFunctions.CANONICAL}(${value.sql})" else value.sql

    /** Null as SQL's null, where `json_quote` writes it as JSON's. */
    override fun scalar(sql: String) = "NULLIF(json_quote($sql), 'null')"

    /**
     * The vector as the library's similarity function reads it, its JSON array. Where it is null, not a list of numbers, of
     * another size than the index's, or of no length measured by cosine, the statement fails as it runs ([failure]).
     */
    override fun queryVector(json: String, index: org.drivine.schema.VectorIndexSpec): String {
        val name = index.effectiveName
        val noLength = if (index.similarity == org.drivine.schema.SimilarityFunction.COSINE) {
            "WHEN NOT EXISTS (SELECT 1 FROM json_each($json) e WHERE e.value <> 0) THEN ${failure(FailCode.VECTOR_VALUE("The index '$name' measures by cosine, which a vector of no length has none of:"), json)} "
        } else ""
        return "CASE WHEN ${isJsonNull(json)} THEN ${failure(FailCode.VECTOR_NULL("db.index.vector.queryNodes() takes its vector as a list of numbers, not"), "'null'")} " +
            "WHEN json_type($json) <> 'array' THEN ${failure(FailCode.VECTOR_TYPE("db.index.vector.queryNodes() takes its vector as a list of numbers, not"), json)} " +
            "WHEN EXISTS (SELECT 1 FROM json_each($json) e WHERE e.type NOT IN ('integer', 'real')) " +
            "THEN ${failure(FailCode.VECTOR_VALUE("db.index.vector.queryNodes() takes its vector as a list of numbers, not"), json)} " +
            "WHEN json_array_length($json) <> ${index.dimensions} THEN ${failure(FailCode.VECTOR_DIMENSIONS("The index '$name' is of vectors of ${index.dimensions} dimensions, and the query vector has"), "json_array_length($json)")} " +
            noLength + "ELSE $json END"
    }

    /** SQLite's `CASE` takes a value of any type in each branch. */
    override fun failed(failure: String) = failure

    /** SQLite has no failing expression of its own: Drivine's function fails with the text. */
    override fun carried(text: String, value: String) = "${SqliteFunctions.FAIL}(${literal("$text ")} || $value)"

    /**
     * SQLite's `+`, `-`, `*` and `/` of two integers give a float past a long's range, and of a float one too: so a float of two
     * integers fails ([longRanged]): integers as SQLite reads them, within a long's range, as `json_type` has a whole number
     * past it an integer too. A side written as 0, as a negation takes its operand from, is an integer.
     */
    override fun longRanged(result: String, a: String, b: String, integers: Boolean) = rangeTested(result) { r ->
        val sides = if (integers) emptyList() else listOf(a, b).distinct().filter { it != literalJson(0L) }
        "CASE WHEN typeof($r) = 'real'${sides.joinToString("") { " AND typeof($it ->> '$') = 'integer'" }} THEN ${failure(FailCode.ARITHMETIC_OVERFLOW(LONG_OVERFLOW), r)} ELSE $r END"
    }

    /** NaN, where the statement is given one, is a number: see the class. */
    override fun typeOf(json: String) = if (nonFinite) shared(json) { (x) -> "(CASE WHEN ${isNaN(x)} THEN 'number' ELSE ${kindOf(x)} END)" } else kindOf(json)

    /** The kind of the JSON [json], as [typeOf] names it, but for NaN. */
    private fun kindOf(json: String) =
        "(CASE json_type($json) WHEN 'integer' THEN 'number' WHEN 'real' THEN 'number' WHEN 'text' THEN 'string' WHEN 'true' THEN 'boolean' " +
            "WHEN 'false' THEN 'boolean' WHEN 'array' THEN 'array' WHEN 'object' THEN 'object' WHEN 'null' THEN 'null' END)"

    override fun isTruth(json: String) = "json_type($json) IN ('true', 'false')"

    override fun isJsonNull(json: String) = "COALESCE(json_type($json), 'null') = 'null'"

    override fun nullIfJsonNull(json: String) = "NULLIF($json, 'null')"

    override fun number(json: String) = shared(json) { (x) -> "CASE WHEN json_type($x) IN ('integer', 'real') THEN $x ->> '$' END" }

    /**
     * Where the statement is given or works out NaN ([nonFinite]), NaN is a number too, as [sum] gives it, which SQLite's JSON holds
     * as an object ([isNaN]). [isNaN] is null for an object with no such key, so it is read as false there: else a map would pass as
     * a number.
     */
    override fun notNumber(json: String) = shared(json) { (x) ->
        "(COALESCE(json_type($x), 'null') NOT IN ('null', 'integer', 'real')" + (if (nonFinite) " AND NOT COALESCE(${isNaN(x)}, FALSE)" else "") + ")"
    }

    override fun integral(json: String) = "(json_type($json) = 'integer')"

    override fun text(json: String) = shared(json) { (x) -> "CASE WHEN json_type($x) = 'text' THEN $x ->> '$' END" }

    override fun boolOf(json: String) = "(CASE json_type($json) WHEN 'true' THEN 1 WHEN 'false' THEN 0 END)"

    override fun boolJson(sql: String) = "(CASE ($sql) WHEN 1 THEN 'true' WHEN 0 THEN 'false' END)"

    override fun float(sql: String) = "($sql + 0.0)"

    /**
     * SQLite takes no more than 100 arguments to a function (#332): past them, the first 100 items are a `json_array`, and
     * the rest are appended to it in parts, each by a `json_insert` of as many as it takes.
     */
    override fun jsonArray(items: List<String>): String =
        items.drop(MOST_ARGUMENTS).chunked((MOST_ARGUMENTS - 1) / 2).fold("json_array(${items.take(MOST_ARGUMENTS).joinToString(", ") { "json($it)" }})") { list, part ->
            "json_insert($list, ${part.joinToString(", ") { "'$[#]', json($it)" }})"
        }

    override fun listSize(json: String) = "json_array_length($json)"

    /** NaN, an object here where the statement is given or works one out ([nonFinite]), is a number, and so null, not a map. */
    override fun conditionRead(json: String, maps: Boolean) = shared(json) { (x) ->
        val number = if (nonFinite) " AND NOT COALESCE(${isNaN(x)}, 0)" else ""
        "CASE json_type($x) WHEN 'true' THEN 1 WHEN 'false' THEN 0 WHEN 'array' THEN ${listSize(x)} > 0 " +
            (if (maps) "WHEN 'object' THEN CASE WHEN ${tagKind(x)} IS NULL$number THEN 1 END " else "") + "END"
    }

    override fun tagKind(json: String) = "($json ->> '\$.\"\$t\"')"

    /** Its keys in the order SQLite's store writes an object's, by their text, so a tag worked out is the same text as one stored. */
    override fun tagObject(entries: List<Pair<String, String>>) = jsonObject(entries.sortedBy { it.first })

    // The empty text written as char(), not '', which a tool that finds a regular expression's patterns in the SQL reads, beside
    // one, as a quote within a text (SqliteRegexpPatternsTest).
    override fun tagText(json: String) = "(($json ->> '\$.v') || COALESCE(${temporalSql.bracketed("($json ->> '\$.z')")}, char()))"

    // Read too where a tag has no key `s`, which a duration hasn't: no tag with its zone apart lacks its key.
    override fun inFlightText(json: String) = "($json ->> '\$.v')"

    override fun withZone(tag: String, zone: String) = shared(tag, zone) { (t, z) -> "CASE WHEN $z IS NULL THEN $t ELSE json_set($t, '\$.z', $z) END" }

    override fun tagKey(json: String) = "($json ->> '\$.s')"

    /** Past 50 entries, as for [jsonArray], the rest are set over the first 50 by [withEntries]. */
    override fun jsonObject(entries: List<Pair<String, String>>) =
        withEntries("json_object(${entries.take(MOST_ARGUMENTS / 2).joinToString(", ") { (key, value) -> "${literal(key)}, json($value)" }})", entries.drop(MOST_ARGUMENTS / 2))

    /** In parts, as for [jsonArray]: a `json_set` of as many entries as it takes, each set over the last. */
    override fun withEntries(json: String, entries: List<Pair<String, String>>) = setOver(json, entries.map { (key, value) -> key to "json($value)" })

    /** The map [json] with [entries] set over it, each value SQL as `json_set` takes it, in parts as [withEntries] sets them. */
    private fun setOver(json: String, entries: List<Pair<String, String>>) =
        entries.chunked((MOST_ARGUMENTS - 1) / 2).fold(json) { map, part ->
            "json_set($map, ${part.joinToString(", ") { (key, value) -> "${path(key)}, $value" }})"
        }

    override fun propertyOf(json: String, key: String) = "($json -> ${path(key)})"

    /** Counted from the end where negative, as SQLite's `->` counts an index. */
    override fun element(json: String, index: String) = "($json -> CAST($index ->> '$' AS INTEGER))"

    override fun keyed(json: String, key: String) = "($json -> ('$.' || json_quote(${escapedKey("($key ->> '$')")})))"

    /** The test a partial index over the label's nodes is made with: see [SqliteSql.hasLabel]. */
    override fun hasLabel(labels: String, label: String) = SqliteSql.holdsLabel(labels, label)

    /**
     * The property's text, as a range index or a uniqueness constraint reads it (see [SqliteSql.propertyText]), compared
     * with the value's: a string's text, or a truth value's JSON. A value [shared] would bind is bound beside the test, not
     * around it: the index's class and key are compared as a row with a subquery that gives the value's, which SQLite splits
     * into an equality of each and searches the index by (a row value compared by `=` is split into its
     * columns' equalities, https://sqlite.org/rowvalue.html). Bound around the test, the index's expressions were within a
     * subquery SQLite reads for each node, and each row scanned the label (liberation-data/drivine-cypher-spec#358).
     */
    override fun indexedEquality(property: String, value: String, of: IndexedProperty?): String? =
        SqlText.arrowRead(property)?.let { (props, path) ->
            val (held, key) = SqliteSql.indexClass(props, path) to SqliteSql.indexKey(props, path)
            if (binds(value)) "($held, $key) = ${sharedBound(value) { (x) -> "${SqliteSql.valueClass(x)}, ${SqliteSql.valueKey(x)}" }}"
            else "$held = ${SqliteSql.valueClass(value)} AND $key = ${SqliteSql.valueKey(value)}"
        }

    /**
     * The property's class and key compared as the range index over them is read: the class the given text's or number's
     * (`text` or `number`), and the key by [operator], so SQLite searches the index by the range rather than reading every node
     * of the label (liberation-data/drivine-cypher-spec#917). Within a class the key orders as Cypher does: a text by code
     * point, as SQLite's BINARY compares UTF-8, and a number by its value, an integer beside a real. A number's bound is taken
     * inclusive, so a key SQLite orders apart from its equal (Long max and the float 2^63) is never left out: the comparison
     * beside it decides each row.
     */
    override fun indexedRange(property: String, operator: String, value: String, given: Any): String? =
        SqlText.arrowRead(property)?.let { (props, path) ->
            val (kind, bound) = when (given) {
                is String -> "'text'" to operator
                is Number -> "'number'" to (if (operator.length == 1) "$operator=" else operator)
                else -> return null
            }
            val key = if (binds(value)) sharedBound(value) { (x) -> SqliteSql.valueKey(x) } else SqliteSql.valueKey(value)
            "${likely("${SqliteSql.indexClass(props, path)} = $kind")} AND ${likely("${SqliteSql.indexKey(props, path)} $bound $key")}"
        }

    /**
     * The property's class `text` and its key from the [prefix] up to the least text past every one that starts with it, its
     * last code point one higher ([prefixEnd]); with no upper end where there is none, as for the empty prefix, which every text
     * starts with. SQLite compares a key by its UTF-8 bytes, which order texts by code point (liberation-data/drivine-cypher-spec#917).
     * An upper end that holds a NUL is read from its JSON, as SQLite's tokenizer ends a text literal at a NUL and refuses the statement.
     */
    override fun indexedPrefix(property: String, value: String, prefix: String): String? =
        SqlText.arrowRead(property)?.let { (props, path) ->
            val key = SqliteSql.indexKey(props, path)
            val low = if (binds(value)) sharedBound(value) { (x) -> SqliteSql.valueKey(x) } else SqliteSql.valueKey(value)
            "${likely("${SqliteSql.indexClass(props, path)} = 'text'")} AND ${likely("$key >= $low")}" +
                (prefixEnd(prefix)?.let { " AND ${likely("$key < ${if ('\u0000' in it) "(${literalJson(it)} ->> '\$')" else literal(it)}")}" } ?: "")
        }

    /**
     * A range's or a prefix's index test, marked to SQLite as leaving out few rows: it holds wherever the comparison beside it
     * does, so it narrows no more than that, and SQLite, which with no `sqlite_stat1` guesses a term's narrowing from the
     * index's shape alone, would otherwise take a class and a range over its key to narrow more than the equalities another index
     * answers, and read nearly every node of the label for each row where those equalities read a few. So marked, a range with
     * no equality beside it is still read from its index, and where equalities beside it have an index, theirs is, unless
     * another index answers some of them with the range's property after them, which SQLite still takes to narrow more
     * (liberation-data/drivine-cypher-spec#972).
     */
    private fun likely(term: String): String = "likely($term)"

    /**
     * The least text past every one that starts with [prefix]: the prefix with its last code point one higher, or, where that
     * is U+10FFFF, the prefix before it so raised in turn; null where there is none, every code point of it U+10FFFF. Null too
     * where the point to raise is a lone surrogate, which a host writes to SQLite as one replacement for any of them, so that
     * one raised would be the same replacement and the range would hold nothing.
     */
    private fun prefixEnd(prefix: String): String? {
        val points = org.drivine.cypher.text.SearchText.codePoints(prefix).toMutableList()
        while (points.isNotEmpty()) {
            val last = points.removeAt(points.lastIndex)
            if (last in 0xD800..0xDFFF) return null
            if (last < 0x10FFFF) {
                points += if (last + 1 == 0xD800) 0xE000 else last + 1
                return buildString {
                    for (cp in points) if (cp < 0x10000) append(cp.toChar()) else (cp - 0x10000).let { append((0xD800 + (it shr 10)).toChar()).append((0xDC00 + (it and 0x3FF)).toChar()) }
                }
            }
        }
        return null
    }

    /**
     * The property's class and its key among those of the [list]'s items, where every item but a null, which nothing is equal
     * to, is of one class: a text's `text`, a number's `number` or a truth value's `boolean`, each item's key as `json_each`
     * reads it. SQLite answers `class = ? AND key IN (SELECT …)` from the index, where a row of the two compared with a
     * subquery, a `VALUES` list or an `OR` of a class each it answers by reading every node of the label (measured, SQLite
     * 3.53): so a list of more than one class has none. Long max and the float 2^63, which `=` finds equal, each bring the
     * other's key (liberation-data/drivine-cypher-spec#917, drivine-cypher-spec#601).
     */
    override fun indexedIn(property: String, list: String, items: List<Any?>, of: IndexedProperty?): String? {
        val classes = items.filterNotNull().map { if (it is String) "text" else if (it is Boolean) "boolean" else "number" }.toSet()
        val kind = classes.singleOrNull() ?: return null
        return SqlText.arrowRead(property)?.let { (props, path) ->
            val types = when (kind) { "text" -> "'text'"; "boolean" -> "'true', 'false'"; else -> "'integer', 'real'" }
            val paired = buildList {
                if (items.any { it is Long && paired(it) }) add(FLOAT_2_63)
                if (items.any { (it is Double || it is Float) && paired(it) }) add(LONG_MAX)
            }
            val keys = "SELECT j.value FROM json_each(${if (binds(list)) "(SELECT $list)" else list}) j WHERE j.type IN ($types)" +
                paired.joinToString("") { " UNION ALL SELECT $it" }
            "${SqliteSql.indexClass(props, path)} = '$kind' AND ${SqliteSql.indexKey(props, path)} IN ($keys)"
        }
    }

    /**
     * The range index's key alone: with its class fixed by the condition, SQLite reads `ORDER BY key` in the index's order,
     * where `ORDER BY class, key`, or the key with any term after it, it reads every node of the label and sorts them (measured,
     * SQLite 3.53).
     */
    override fun indexOrder(property: String): List<String>? =
        SqlText.arrowRead(property)?.let { (props, path) -> listOf(SqliteSql.indexKey(props, path)) }

    /** The property's class and key beside the kind's word and the value's key, a subquery of its own where it is long. */
    override fun indexedTagEquality(property: String, kind: Temporal, key: String, of: IndexedProperty?): String? =
        SqlText.arrowRead(property)?.let { (props, path) ->
            "${SqliteSql.indexClass(props, path)} = '${kind.function}' AND ${SqliteSql.indexKey(props, path)} = ${if (binds(key)) "(SELECT $key)" else key}"
        }

    /**
     * As [indexedEquality], for a value of any kind: its class and key are worked out as the index's are. A list's key is its
     * JSON text, which differs where its items don't (`[1.0,2.5]` and `[1,2.5]`, or a temporal item's tag written with its key
     * and without), so a list is let through by its class alone, to be compared as JSON (liberation-data/drivine-cypher-spec#354).
     * The key is tested as a range, from the value's key to itself, or for a list from the empty text to the empty blob, which
     * holds every text: SQLite reads the index by a range as by an equality, where an `OR` beside the key had it read every node
     * of the label for each row. Where the value is known to be no list or map ([scalar]) the key is compared as it is, and a
     * number's also with the one other number Neo4j finds equal to it ([pairedLow], [pairedHigh]), unless it is known to be
     * neither of the two ([paired] false), when its key alone is (drivine-cypher-spec#972).
     * A value [shared] would bind is bound beside each side of the test, in a subquery of its own, as in [indexedEquality]:
     * SQLite splits no row compared as a range, so the class and each end of the range are each read from the value apart.
     */
    override fun indexedEqualityOfAny(property: String, value: String, of: IndexedProperty?, scalar: Boolean, numbers: Boolean, paired: Boolean, containers: Boolean): String? {
        // A value known to be no list and no number, or neither number SQLite keys apart from its equal, is compared by its key alone.
        if (scalar && (!numbers || !paired)) return indexedEquality(property, value, of)
        return SqlText.arrowRead(property)?.let { (props, path) ->
            val held = SqliteSql.indexKey(props, path)
            val side: (String, (String) -> String) -> String = { x, read -> if (binds(x)) sharedBound(x) { (v) -> read(v) } else read(x) }
            // A number's range takes in the one other number Neo4j finds equal to it, if any: Long max's reaches up to the
            // float 2^63, and the float's down to Long max (drivine-cypher-spec#601). SQLite orders the two apart, with none between.
            // A value known to be no list is compared by its key's equality, IN the key and its pair's, which SQLite reads the index by.
            if (scalar) return@let "${SqliteSql.indexClass(props, path)} = ${side(value, SqliteSql::valueClass)} AND $held IN (${side(value, ::pairedLow)}, ${side(value, ::pairedHigh)})"
            val low: (String) -> String = { x -> "CASE WHEN json_type($x) = 'array' THEN '' ELSE ${if (numbers) pairedLow(x) else SqliteSql.valueKey(x)} END" }
            val high: (String) -> String = { x -> "CASE WHEN json_type($x) = 'array' THEN X'' ELSE ${if (numbers) pairedHigh(x) else SqliteSql.valueKey(x)} END" }
            "${SqliteSql.indexClass(props, path)} = ${side(value, SqliteSql::valueClass)} AND $held >= ${side(value, low)} AND $held <= ${side(value, high)}"
        }
    }

    /**
     * The low end of the range of index keys a value [x] of any kind is equal to ([indexedEqualityOfAny]): its key
     * ([SqliteSql.valueKey]), or Long max where it is the float 2^63, which Neo4j finds equal to Long max (drivine-cypher-spec#601).
     */
    private fun pairedLow(x: String) =
        "CASE WHEN json_type($x) = 'real' AND ($x ->> '$') = $FLOAT_2_63 THEN $LONG_MAX ELSE ${SqliteSql.valueKey(x)} END"

    /** The high end, as [pairedLow]: the float 2^63 where [x] is Long max, else its key. */
    private fun pairedHigh(x: String) =
        "CASE WHEN json_type($x) = 'integer' AND ($x ->> '$') = $LONG_MAX THEN $FLOAT_2_63 ELSE ${SqliteSql.valueKey(x)} END"

    /**
     * Not Long max or the float 2^63, which Neo4j finds equal, though their index keys differ: the index's test of the one key
     * would leave the other out of the answer (drivine-cypher-spec#601); the comparison finds both ([givenEquals]). So Postgres and
     * Oracle answer too, though Neo4j's own index finds only the one.
     */
    override fun indexHolds(given: Any) = !paired(given)

    /**
     * Whether [given] is Long max or the float 2^63, which Neo4j finds equal, as it casts the float to a long, which saturates. A
     * 32-bit `Float` as its double, which it is bound as (#687).
     */
    private fun paired(given: Any) = given == Long.MAX_VALUE || (given is Double || given is Float) && (given as Number).toDouble() == 9.223372036854775808E18

    /** SQLite compares an `INTEGER PRIMARY KEY` with a float by its value, so `5.0` reads the row whose key is `5`. */
    override fun keyValue(json: String) = shared(json) { (x) -> "(CASE WHEN json_type($x) IN ('integer', 'real') THEN $x ->> '\$' END)" }

    override fun elements(json: String, alias: String) = "json_each($json) AS $alias"

    /** `json_each` gives a string, a number or a truth value as the SQL value it is, and a list or a map as JSON. */
    override fun item(alias: String) =
        "(CASE $alias.type WHEN 'true' THEN 'true' WHEN 'false' THEN 'false' WHEN 'null' THEN 'null' WHEN 'array' THEN $alias.value " +
            "WHEN 'object' THEN $alias.value ELSE json_quote($alias.value) END)"

    override fun itemNo(alias: String) = "($alias.key + 1)"

    override fun mapEntries(json: String, alias: String) = "json_each($json) AS $alias"

    /** The module's `drivine_key_text` ([SqliteFunctions.KEY_TEXT]), by `MapKeyText`. */
    override fun mapKeyText(key: String) = "${SqliteFunctions.KEY_TEXT}($key)"

    /** `json_each` gives a value as [item] reads an item. */
    override fun entryValue(alias: String) = item(alias)

    override fun jsonEquals(x: String, y: String) = "${SqliteFunctions.EQUAL}($x, $y)"

    /** [SqliteFunctions.EQUAL] compares a value that holds a null as Cypher does, null where no item or entry differs. */
    override fun holdsNull(json: String): String? = null

    /** `json_each` gives each item of a list, and each entry of a map, with its JSON type. */
    override fun nullItem(json: String, entries: Boolean): String =
        shared(json) { (x) ->
            val held = "EXISTS (SELECT 1 FROM json_each(${if (entries) "ni.value" else x}) AS nj WHERE nj.type = 'null')"
            if (entries) "(json_type($x) = 'object' AND EXISTS (SELECT 1 FROM json_each($x) AS ni WHERE ni.type = 'array' AND $held))"
            else "(json_type($x) = 'array' AND $held)"
        }

    /**
     * As Postgres's: a value's type read once, [json]'s own or, of a map of properties, each entry's as `json_each` gives it,
     * so a text entry is never read as JSON.
     */
    override fun unstorableItem(json: String, entries: Boolean): String {
        // An item's value is JSON only where it is a map or a list: a text item's is its text, which no JSON function reads.
        fun item(type: String, x: String) = "CASE $type WHEN 'object' THEN CASE WHEN ${unstorableTag(x)} THEN 0 ELSE $UNSTORABLE_MAP END " +
            "WHEN 'array' THEN (SELECT CASE WHEN MAX(CASE ui.type WHEN 'array' THEN 1 WHEN 'object' THEN NOT (${unstorableTag("ui.value")}) ELSE 0 END) THEN $UNSTORABLE_NESTED " +
            "WHEN COUNT(DISTINCT CASE ui.type WHEN 'object' THEN CASE WHEN ${if (nonFinite) "COALESCE(${isNaN("ui.value")}, 0)" else "0"} THEN 'number' ELSE json_extract(ui.value, '\$.\"${ValueLayout.KIND}\"') END " +
            "WHEN 'integer' THEN 'number' WHEN 'real' THEN 'number' WHEN 'true' THEN 'boolean' WHEN 'false' THEN 'boolean' WHEN 'null' THEN NULL ELSE ui.type END) > 1 THEN $UNSTORABLE_MIXED ELSE 0 END " +
            "FROM json_each($x) ui) ELSE 0 END"
        return if (!entries) item("json_type($json)", json)
        else "CASE WHEN json_type($json) = 'object' THEN COALESCE((SELECT uc.c FROM (SELECT ${item("ue.type", "ue.value")} AS c FROM json_each($json) ue) uc WHERE uc.c > 0 LIMIT 1), 0) ELSE 0 END"
    }

    /**
     * Whether the JSON [x], a map, is a temporal value's tag ([unstorableItem]). NaN, held as a map ([isNaN]), is a number here,
     * so the write fails for it, as [finite] fails it.
     */
    private fun unstorableTag(x: String) = "COALESCE(json_extract($x, '\$.\"${ValueLayout.KIND}\"') IN ($tagWords) AND json_type($x, '\$.${ValueLayout.TEXT}') = 'text', 0)" +
        if (nonFinite) " OR COALESCE(${isNaN(x)}, 0)" else ""

    /**
     * A list's first item read by its path, as the JSON `json_extract` gives it where it is a map: a text item's is its text,
     * which no JSON function reads, so its type is read first. Of a map of properties, each value that is a list.
     */
    override fun mapFirstItem(json: String, entries: Boolean): String {
        fun first(x: String) = "CASE WHEN json_type($x, '\$[0]') = 'object' THEN NOT (${unstorableTag("json_extract($x, '\$[0]')")}) ELSE 0 END"
        return if (!entries) first(json)
        else "CASE WHEN json_type($json) = 'object' THEN EXISTS (SELECT 1 FROM json_each($json) mf WHERE CASE WHEN mf.type = 'array' THEN ${first("mf.value")} ELSE 0 END) ELSE 0 END"
    }

    /**
     * A list's numbers each a float, where they are all numbers and one is a float (`real`): a whole number made one by its text
     * with `.0`, and each other item its text as it was, read by its path. A map of properties has each of its values so.
     */
    override fun widenedNumbers(json: String, entries: Boolean, keys: Set<String>): String {
        fun list(x: String) = "CASE WHEN json_type($x) = 'array' AND NOT EXISTS (SELECT 1 FROM json_each($x) wn WHERE wn.type NOT IN ('integer', 'real')) " +
            "AND EXISTS (SELECT 1 FROM json_each($x) wf WHERE wf.type = 'real') " +
            "THEN (SELECT json_group_array(json(CASE wi.type WHEN 'integer' THEN wi.atom || '.0' ELSE $x -> wi.fullkey END)) " +
            "FROM (SELECT * FROM json_each($x) ORDER BY key) wi) ELSE $x END"
        return if (entries) "CASE WHEN json_type($json) = 'object' THEN (SELECT json_group_object(we.key, json(CASE WHEN we.type = 'array' " +
            "THEN ${list("($json -> we.fullkey)")} ELSE $json -> we.fullkey END)) FROM json_each($json) we) ELSE $json END"
        else list(json)
    }

    override fun nullsEqual(x: String, y: String, equals: (String, String) -> String) = equals(x, y)

    /** A text, a number or a truth value the statement gives is compared without the function that compares any two values. */
    override fun givenEquals(x: String, y: String, given: Any) = when (given) {
        is String -> shared(x, y) { (a, b) -> "(json_type($a) = 'text' AND ($a ->> '$') = ($b ->> '$'))" }
        // Long max and the float 2^63 each equal to the other as to itself, as Neo4j finds them ([paired]).
        is Number -> shared(x, y) { (a, b) ->
            if (paired(given)) "(json_type($a) IN ('integer', 'real') AND (($a ->> '$') = ($b ->> '$') OR ($a ->> '$') IN ($LONG_MAX, $FLOAT_2_63)))"
            else "(json_type($a) IN ('integer', 'real') AND ($a ->> '$') = ($b ->> '$'))"
        }
        is Boolean -> "(json_type($x) = json_type($y))"
        else -> jsonEquals(x, y)
    }

    /** NaN, where the statement is given one, is ordered with nothing: the comparison is false, as in Cypher. */
    override fun ordered(x: String, operator: String, y: String) =
        if (nonFinite) "(CASE WHEN ${isNaN(x)} OR ${isNaN(y)} THEN 0 ELSE (($x ->> '$') $operator ($y ->> '$')) END)"
        else "(($x ->> '$') $operator ($y ->> '$'))"

    /**
     * Where the statement is given NaN or an infinity, or may work one out, NaN where either number is NaN, or where an infinity
     * makes the result NaN, which SQLite gives as null: `∞ - ∞`, `∞ * 0`, `∞ / ∞`. A number divided by a float zero, which SQLite
     * gives as null too, is NaN for zero, and else the infinity of the dividend's sign, as in Java (#408), and so is a float, NaN
     * or an infinity divided by an integer zero, as Neo4j 2026.11.0 works one out as the statement runs (#899). An integer divided
     * by an integer zero fails ([byIntegerZero]), as on Neo4j, where SQLite gives null (drivine4j#554). The
     * result given is tested for a long's range ([longRanged]), and the one tested for null is not: there SQLite worked out
     * `abs()` of the sides first, and failed on the least long ("integer overflow"), which it may multiply by 1 (#822).
     */
    override fun arithmetic(a: String, b: String, operator: String, integers: Boolean, ranged: Boolean): String {
        if (!nonFinite) return super.arithmetic(a, b, operator, integers, ranged)
        return shared(a, b) { (x, y) ->
            val result = super.arithmetic(x, y, operator, integers, ranged = true)
            val given = if (ranged) result else super.arithmetic(x, y, operator, integers, ranged)
            val infinite = "(abs(${number(x)}) = $INFINITY OR abs(${number(y)}) = $INFINITY)" + if (operator == "/") " AND ${number(y)} <> 0" else ""
            val byZero = if (operator != "/") "" else "WHEN ${typeOf(x)} = 'number' AND ${number(y)} = 0 THEN CASE WHEN ${number(x)} > 0 THEN json_quote($INFINITY) " +
                "WHEN ${number(x)} < 0 THEN json_quote(-$INFINITY) ELSE $NAN_JSON END "
            "CASE ${if (operator == "/") byIntegerZero(x, y) else ""}WHEN ${typeOf(x)} = 'number' AND ${typeOf(y)} = 'number' AND (${isNaN(x)} OR ${isNaN(y)} OR ($result IS NULL AND $infinite)) " +
                "THEN $NAN_JSON ${byZero}ELSE $given END"
        }
    }

    /**
     * The `WHEN` of a `CASE` that fails the statement where the JSON integer [x] is divided or taken % by the JSON integer zero
     * [y], as Neo4j fails ("/ by zero"), where SQLite gives null (drivine4j#554). A float, NaN or an infinity by an integer zero
     * is as by a float zero, as Neo4j 2026.11.0 works it out (#899), where 2026.10.1 failed it: this passes it by.
     */
    private fun byIntegerZero(x: String, y: String) = "WHEN ${integral(x)} AND ${integral(y)} AND ${number(y)} = 0 THEN $BY_ZERO_FAILS "

    /**
     * Where the statement is given NaN or an infinity, or may work one out, NaN where either number is NaN, the first is an
     * infinity, or a number is taken by a float zero, or a float by an integer zero (#899), as in Java, which SQLite gives as null
     * (#408). An integer by an integer zero fails ([byIntegerZero]), as on Neo4j (drivine4j#554).
     */
    override fun remainder(a: String, b: String, integers: Boolean): String {
        if (!nonFinite) return super.remainder(a, b, integers)
        return shared(a, b) { (x, y) ->
            "CASE ${byIntegerZero(x, y)}WHEN ${typeOf(x)} = 'number' AND ${typeOf(y)} = 'number' AND (${isNaN(x)} OR ${isNaN(y)} OR abs(${number(x)}) = $INFINITY " +
                "OR ${number(y)} = 0) THEN $NAN_JSON ELSE ${super.remainder(x, y, integers)} END"
        }
    }

    /**
     * Where the statement is given NaN or an infinity, or may work one out, NaN where two finite numbers' power is, as Java's
     * `Math.pow` gives it for a negative base to an exponent not whole, `(-2.0) ^ 0.5`, which SQLite's `power` gives as null
     * (liberation-data/drivine-cypher-spec#811). Of NaN or an infinity, `powerKept` gives Java's before this is read.
     */
    override fun power(x: String, y: String): String {
        if (!nonFinite) return super.power(x, y)
        return shared(x, y) { (a, b) ->
            val result = super.power(a, b)
            "CASE WHEN ${typeOf(a)} = 'number' AND ${typeOf(b)} = 'number' AND $result IS NULL THEN $NAN_JSON ELSE $result END"
        }
    }

    /** In a statement that writes too: an infinity it works out is stored, and NaN fails ([finite]), as for one given. */
    override fun nonFiniteWorkedOut(writes: Boolean) = true

    /**
     * An infinity, which SQLite's JSON holds: NaN worked out of one read (`n.inf + n.negative`) is compiled for (drivine4j#668);
     * and NaN worked out of finite numbers, `(-2.0) ^ 0.5` or a product past a double's range taken from itself, which SQLite's
     * float math gives as null (liberation-data/drivine-cypher-spec#811).
     */
    override val infinitiesStored = true

    /**
     * NaN, where it holds both infinities, whatever the statement is given, as an infinity may be stored (#544); and where the
     * statement is given NaN or an infinity, or may work one out, where a number of the group is NaN. SQLite's own `sum` passes
     * NaN by, and gives null for `∞ + -∞`, which `COALESCE` would make 0.
     */
    override fun sum(json: String, distinct: String, rows: Boolean, kind: Value.Known?) =
        nanOfGroup(json, if (kind == Value.Known.FLOAT || distinct.isNotEmpty() && !rows) super.sum(json, distinct, rows, kind) else exactSum(json, distinct, kind == null))

    /**
     * A sum of integers exact, as Postgres and Oracle sum them: the integer where the total is within a long's range, and past
     * it the double nearest the total, where SQLite's own `sum` failed with "integer overflow" (drivine-cypher-spec#843).
     * Neo4j's is a double from the row where a long would overflow, so where the total comes back within the range its answer
     * follows the rows' order, which SQL keeps none of: see [passesLong].
     *
     * Each integer is split into its high 32 bits, `x >> 32`, an arithmetic shift, and its low, `x & 4294967295`, from 0 to
     * 2^32 - 1, a negative one's too: `x` is the one times 2^32 plus the other. Neither half's sum can overflow, short of 2^31
     * rows, where SQLite's `sum` of the low halves fails as before. The halves' sums are put together by [byHalves].
     *
     * Where a value may be a float ([floats]), a group that holds one is summed as before, by `total`, which sums as `sum` does
     * once it has met a float: SQLite works out every aggregate of the query, so its `sum` of integers alone would fail the
     * statement though the `CASE` passes it by. `DISTINCT` integers are split once each, as `json_group_array` gathers them;
     * `sum(DISTINCT …)` of a constant or a parameter is the value itself, summed as before. Of 1 and 1.0, which are equal,
     * `DISTINCT` keeps the first, as Neo4j and SQLite's own `sum` keep it, so a group is summed as floats where a float is among
     * the values it keeps, not merely among its rows: `sum(DISTINCT x)` of `[1, 1.0]` is 1, of `[1.0, 1]` 1.0. A float is told
     * by the value `->>` reads, not by its JSON's kind: a whole number past a long's range that the store holds is a JSON
     * integer that `->>` reads as a float, which split would be cut to a long's end.
     *
     * Each value is read as `->>` reads it, not tested as a number as [number] tests it, as the value is read four times: a
     * group with a value that is no number nor null fails as it is summed ([ofNumbers]) or is refused as the statement compiles,
     * and NaN is given in place of the sum ([nanOfGroup]), so what such a value adds to an aggregate here is never read.
     */
    private fun exactSum(json: String, distinct: String, floats: Boolean): String {
        val number = "($json ->> '$')"
        fun combined(x: String) = byHalves("sum($x >> 32)", "sum($x & 4294967295)")
        val kept = "json_each(json_group_array(DISTINCT $number)) d"
        val exact = if (distinct.isEmpty()) combined(number) else "(SELECT ${combined("d.value")} FROM $kept)"
        val integers = "COALESCE($exact, 0)"
        val float = if (distinct.isEmpty()) "max(typeof($number) = 'real')" else "(SELECT max(d.type = 'real') FROM $kept)"
        return scalar(if (!floats) integers else "CASE WHEN $float THEN total($distinct$number) ELSE $integers END")
    }

    override val sumRowsOfSubqueries = true

    /** NaN where [sum] is. */
    override fun avg(json: String, distinct: String) = nanOfGroup(json, super.avg(json, distinct))

    /**
     * By [SqliteFunctions.PERCENTILE], which orders, picks and interpolates as Neo4j does, in Kotlin's doubles, Java's, and tests the
     * values and the percentile itself, whether [tested] or not: SQLite has no ordered-set aggregate (drivine-cypher-spec#741).
     */
    override fun percentileOf(name: String, cont: Boolean, list: String, fraction: String, tested: Boolean) =
        "${SqliteFunctions.PERCENTILE}($list, $fraction, ${literal(name)})"

    /** [summed], of the JSON values [json] of a group, or NaN as [sum] gives it. */
    private fun nanOfGroup(json: String, summed: String) = "(CASE WHEN " + (if (nonFinite) "max(${isNaN(json)}) = 1 OR " else "") +
        "max(${number(json)}) = $INFINITY AND min(${number(json)}) = -$INFINITY THEN $NAN_JSON ELSE $summed END)"

    /** By [SqliteFunctions.LIST_ORDER], which walks the two as Cypher does. */
    override fun listOrder(x: String, y: String) = "${SqliteFunctions.LIST_ORDER}($x, $y)"

    /** A list as [SqliteFunctions.SORT_KEY] writes it, which orders as Cypher orders lists; any other value as the SQL value `->>` reads. */
    override fun sortKey(json: String) = shared(json) { (x) -> "CASE WHEN json_type($x) = 'array' THEN ${SqliteFunctions.SORT_KEY}($x) ELSE ${sortValue(x)} END" }

    /** A text by the SQL value `->>` reads, as [sortKey] reads any value but a temporal value's tag. */
    override fun textSortKey(json: String) = shared(json) { (x) -> "CASE WHEN json_type($x) = 'array' THEN ${SqliteFunctions.SORT_KEY}($x) ELSE ($x ->> '$') END" }

    /**
     * The SQL value the JSON [x] sorts by among values of its kind: a temporal value's tag by its sort key, a duration, which has
     * none, by its text; any other as `->>` reads it.
     */
    private fun sortValue(x: String) = "CASE WHEN ${tagKind(x)} IS NOT NULL THEN COALESCE(${tagKey(x)}, ${inFlightText(x)}) ELSE ($x ->> '$') END"

    /**
     * Where the kind comes, then the SQL value `->>` reads, which orders a number before a text, and a truth value, 1 or 0, among
     * the numbers. The first term is a text: the kind's rank, a list's `2!` followed by itself as [SqliteFunctions.SORT_KEY]
     * writes it, so a list is ordered by it, and a temporal value's tag's, `2~` and its kind's place followed by its sort key (a
     * duration's text), so the value's term reads no tag; the character after the `2` puts every list before every tag, whatever
     * text a library's [SqliteFunctions.SORT_KEY] writes; and null for null. The value is read once more, not twice, as [sortKey] reads
     * it, and each term is a value JSON holds, as a `CALL { … }` carries it out. NaN, where the statement is given it, is a
     * number, whose text the value is, which comes after every number.
     */
    override fun openSortKey(json: String) = shared(json) { (x) ->
        (if (nonFinite) "CASE WHEN ${isNaN(x)} THEN '5' ELSE " else "") + "CASE json_type($x) WHEN 'object' THEN ${tagRank(x, "'1'") { "'2~$it' || COALESCE(${tagKey(x)}, ${inFlightText(x)})" }} WHEN 'array' THEN '2!' || ${SqliteFunctions.SORT_KEY}($x) WHEN 'text' THEN '3' " +
            "WHEN 'true' THEN '4' WHEN 'false' THEN '4' WHEN 'integer' THEN '5' WHEN 'real' THEN '5' END" + if (nonFinite) " END" else ""
    }.let { rank -> listOf(rank, shared(json) { (x) -> "($x ->> '$')" }) }

    /** SQLite puts null first when ascending, and Cypher last. */
    override fun orderTerm(term: String, descending: Boolean) = if (descending) "$term DESC NULLS FIRST" else "$term NULLS LAST"

    /**
     * SQLite divides one whole number by another to a whole number, toward zero. By zero it gives null, so that fails, as on Neo4j
     * (drivine4j#554), where the statement may divide by zero ([nonFinite]): else each divisor is a number it is given, not zero.
     */
    override fun wholeQuotient(a: String, b: String) = if (!nonFinite) "($a / $b)" else shared(b) { (y) -> "CASE WHEN $y = 0 THEN $BY_ZERO_FAILS ELSE ($a / $y) END" }

    override fun aggregateList(value: String, order: String?) = "json_group_array(json($value)${order?.let { " ORDER BY $it" }.orEmpty()})"

    override fun aggregateMap(key: String, value: String) = "json_group_object($key, json($value))"

    override fun collect(value: String, order: String?) =
        "json_group_array(json($value)${order?.let { " ORDER BY $it" }.orEmpty()}) FILTER (WHERE $value IS NOT NULL)"

    override fun joinedTexts(text: String, order: String) = "group_concat($text, '' ORDER BY $order)"

    /**
     * Each item where it is first among those equal to it, and each that is NaN, which is equal to nothing ([bareNaN]). Where
     * an item may be a number ([numbers]), a number is grouped by its value as `json_each` reads it, an `INTEGER` or a `REAL`,
     * as [groupedValue] groups one, a list or a map by [SqliteFunctions.VALUE_KEY], so `[1]` is one with `[1.0]`, and any other
     * item by its canonical text: SQLite's text kept `1` apart from `1.0` (drivine-cypher-spec#315). The item, then no key, is
     * the group's first, read beside its single min(), as SQLite reads a column that is no key (sqlite.org/lang_select.html,
     * "Bare columns in an aggregate query").
     */
    override fun distinctItems(list: String, temporal: Boolean, numbers: Boolean, containers: Boolean): String {
        val number = "e.type IN ('integer', 'real')"
        val keys = if (!numbers) "${SqliteFunctions.CANONICAL}(${item("e")})"
        else "CASE WHEN $number THEN NULL ${keyedContainer("e.value", "e.type")} ELSE ${SqliteFunctions.CANONICAL}(${item("e")}) END, CASE WHEN $number THEN ${numberKey("e.value")} END"
        return "(SELECT json_group_array(json(d.item) ORDER BY d.first) FROM (SELECT min(${itemNo("e")}) AS first, ${item("e")} AS item " +
            "FROM ${elements(list, "e")} GROUP BY $keys" +
            "${bareNaN(item("e"))?.let { ", CASE WHEN $it THEN ${itemNo("e")} END" }.orEmpty()}) d)"
    }

    /** The first of the values in order, the nulls left out: SQLite's `min` and `max` order no JSON. */
    override fun extreme(value: String, min: Boolean, key: String?): String {
        val direction = if (min) "ASC" else "DESC"
        // A tag's sort key in its kind's rank, so a value of any other kind reads no tag (see [openSortKey]).
        val order = if (key != null) "${kindOrder(value)} $direction, $key $direction" else
            "CASE ${typeOf(value)} WHEN 'object' THEN ${tagRank(value, "'1'") { "'2~$it' || COALESCE(${tagKey(value)}, ${inFlightText(value)})" }} WHEN 'array' THEN '2' WHEN 'string' THEN '3' " +
                "WHEN 'boolean' THEN '4' WHEN 'number' THEN '5' END $direction, " +
                // A list by its items, as [sortKey] orders one, not as its text, which put [3] after [10] (drivine4j#271).
                "CASE WHEN ${typeOf(value)} = 'array' THEN ${SqliteFunctions.SORT_KEY}($value) ELSE ($value ->> '$') END $direction"
        return "(json_group_array(json($value) ORDER BY $order) FILTER (WHERE NOT ${isJsonNull(value)}) -> 0)"
    }

    override fun idTokens(ids: String, key: String) = shared(ids) { (x) ->
        "CASE WHEN $x IS NOT NULL THEN (SELECT json_group_array(CASE WHEN t.type = 'null' THEN json('null') ELSE json_object(${literal(key)}, t.value) END ORDER BY t.key) FROM json_each($x) t) END"
    }

    /**
     * [SqliteFunctions.ADD], which takes a null into a list as an item, as `host.yaml` pins it: a list and a null are null
     * here, as Neo4j adds them, `[1] + null` and `null + [1]` (drivine-cypher-spec#472). Where each may be a map ([maps]), two
     * maps are put together first ([mapsAdded], #681).
     */
    override fun add(a: String, b: String, given: Pair<Any?, Any?>, truths: Boolean, maps: Boolean, integers: Boolean, ranged: Boolean) =
        if (!maps) listsNulled(a, b) else {
            val merged: (List<String>) -> String = { (x, y) -> "CASE WHEN ${mapOf(x)} AND ${mapOf(y)} THEN ${mapsAdded(x, y)} ELSE ${listsNulled(x, y)} END" }
            // Bound whatever their length, where values are bound at all, so the aggregate a map holds is worked out first, as any
            // operation over an aggregate that binds is (`aggregatesFirst`): read in the merge's subqueries, it was a misuse of aggregate.
            if (bindsHere) sharedBound(a, b, body = merged) else shared(a, b, body = merged)
        }

    /** [a] `+` [b] by [SqliteFunctions.ADD], a list and a null null (#472): see [add]. */
    private fun listsNulled(a: String, b: String) =
        "CASE WHEN (json_type($a) = 'array' AND ${isJsonNull(b)}) OR (json_type($b) = 'array' AND ${isJsonNull(a)}) THEN NULL " +
            "ELSE ${SqliteFunctions.ADD}($a, $b) END"

    /** Whether the JSON [json] is a map: an object no tag of a temporal value, nor of NaN where the statement may meet one ([nonFinite]; [isNaN] is null of a map, not false). */
    private fun mapOf(json: String) = "(json_type($json) = 'object' AND ${tagKind(json)} IS NULL" +
        (if (nonFinite) " AND json_extract($json, '\$.\"\$numberDouble\"') IS NULL)" else ")")

    /**
     * The maps [a] and [b] put together as Neo4j's `+` puts them (#681): [a]'s keys in its order, each of [b]'s value where [b]
     * holds it, then [b]'s other keys in its order; a nested map replaced, not merged into, and a key whose value is null kept.
     * The host's `drivine_add` gives null there, and `json_patch` merges nested maps and drops a null: so it is compiled here,
     * and the host is as it was. `json_each` gives a truth value as 1 or 0 and a list or a map as its text: each is read back by
     * its kind.
     */
    private fun mapsAdded(a: String, b: String): String {
        val value = "CASE m.t WHEN 'true' THEN json('true') WHEN 'false' THEN json('false') WHEN 'null' THEN json('null') " +
            "WHEN 'object' THEN json(m.v) WHEN 'array' THEN json(m.v) ELSE m.v END"
        val left = "SELECT l.key AS k, CASE WHEN r.key IS NULL THEN l.value ELSE r.value END AS v, CASE WHEN r.key IS NULL THEN l.type ELSE r.type END AS t, " +
            "0 AS s, l.id AS o FROM json_each($a) l LEFT JOIN json_each($b) r ON r.key = l.key"
        val right = "SELECT r.key, r.value, r.type, 1, r.id FROM json_each($b) r WHERE r.key NOT IN (SELECT key FROM json_each($a))"
        return "(SELECT json_group_object(m.k, $value ORDER BY m.s, m.o) FROM ($left UNION ALL $right) m)"
    }

    /** `%` of two whole numbers, and of any other two `mod`, which keeps the fraction: SQLite's `%` takes whole numbers alone. */
    override fun modulo(a: String, b: String) = shared(a, b) { (x, y) -> "CASE WHEN typeof($x) = 'integer' AND typeof($y) = 'integer' THEN $x % $y ELSE mod($x, $y) END" }

    /**
     * By the texts' UTF-8 bytes, which start with another's where the text starts with it: SQLite's `length` and `substr` of a
     * text stop at a NUL (U+0000), which Neo4j reads as any other character, where of a blob they count every byte
     * (liberation-data/drivine-cypher-spec#927). `substr` of the empty blob is null, not the empty blob, so the empty text, which
     * every text starts with, is told by its length, and the bytes are compared by `IS`, which a null is not.
     */
    override fun startsWith(a: String, b: String) = shared(a, b) { (x, y) ->
        "CASE WHEN $x IS NOT NULL AND $y IS NOT NULL THEN (length(CAST($y AS BLOB)) = 0 OR substr(CAST($x AS BLOB), 1, length(CAST($y AS BLOB))) IS CAST($y AS BLOB)) END"
    }

    /** As [startsWith], by the texts' bytes from the end. */
    override fun endsWith(a: String, b: String) = shared(a, b) { (x, y) ->
        "CASE WHEN $x IS NOT NULL AND $y IS NOT NULL THEN (length(CAST($y AS BLOB)) = 0 OR substr(CAST($x AS BLOB), -length(CAST($y AS BLOB))) IS CAST($y AS BLOB)) END"
    }

    override fun containsText(a: String, b: String) = "(instr($a, $b) > 0)"

    override fun function(name: String, json: String): String? = when (name) {
        "keys" -> shared(json) { (x) -> keysOrFailure(x, typeOf(x), "(SELECT json_group_array(u.k ORDER BY u.k) FROM (SELECT ${unescapedKey("k.key")} AS k FROM json_each($x) k) u)") }
        "size" -> shared(json) { (x) ->
            "CASE json_type($x) WHEN 'array' THEN json_quote(json_array_length($x)) WHEN 'text' THEN json_quote(${shared("$x ->> '$'") { (t) -> nulGuarded(t, "length", "length($t)") }}) END"
        }
        "tolower" -> scalar("${SqliteFunctions.LOWER}(${text(json)})")
        "toupper" -> scalar("${SqliteFunctions.UPPER}(${text(json)})")
        "trim" -> scalar("trim(${text(json)}, $WHITESPACE)")
        // A string is itself; anything else is the text of its JSON.
        "tostring" -> shared(json) { (x) ->
            (if (nonFinite) "CASE WHEN ${isNaN(x)} THEN '\"NaN\"' ELSE " else "") +
            "CASE json_type($x) WHEN 'text' THEN $x WHEN 'null' THEN NULL WHEN 'real' THEN json_quote(${SqliteFunctions.FLOAT_TEXT}($x ->> '$')) ELSE json_quote('' || $x) END" + if (nonFinite) " END" else ""
        }
        // NaN, where the statement is given it, as Java casts it to a long, as Neo4j does: 0. An infinity is cast so already.
        // A text is read as Neo4j reads it: see [textInteger].
        "tointeger" -> shared(json) { (x) ->
            (if (nonFinite) "CASE WHEN ${isNaN(x)} THEN '0' ELSE " else "") +
            "CASE json_type($x) WHEN 'integer' THEN $x WHEN 'real' THEN json_quote(CAST($x ->> '$' AS INTEGER)) WHEN 'true' THEN '1' WHEN 'false' THEN '0' " +
                "WHEN 'text' THEN ${textInteger("($x ->> '$')")} END" +
                if (nonFinite) " END" else ""
        }
        // A text is read first as Java reads it, then as a number Cypher writes, as Neo4j reads it: see [textFloat].
        "tofloat" -> shared(json) { (x) ->
            (if (nonFinite) "CASE WHEN ${isNaN(x)} THEN $x ELSE " else "") +
            "CASE json_type($x) WHEN 'integer' THEN json_quote(CAST($x ->> '$' AS REAL)) WHEN 'real' THEN $x " +
                "WHEN 'text' THEN ${textFloat("($x ->> '$')")} END" + if (nonFinite) " END" else ""
        }
        "head" -> "($json -> 0)"
        "last" -> "($json -> -1)"
        // NaN, which SQLite's JSON holds apart from its numbers, is itself, as Neo4j gives it (liberation-data/drivine-cypher-spec#626).
        "abs" -> if (!nonFinite) absolute(json) else shared(json) { (x) -> "CASE WHEN ${isNaN(x)} THEN $x ELSE ${absolute(x)} END" }
        else -> null
    }

    /**
     * `abs()` of the JSON number [json], as JSON: of the least long, past a long's range, it fails by name, as the other stores
     * do, where SQLite failed with "integer overflow" (#822); but where the statement knows the result within it ([absRanged]).
     */
    private fun absolute(json: String) = scalar(
        if (absRanged) "abs(${number(json)})"
        else shared(json) { (x) -> "CASE WHEN json_type($x) = 'integer' AND ($x ->> '$') = ${Long.MIN_VALUE} THEN ${failure(FailCode.ARITHMETIC_OVERFLOW(LONG_OVERFLOW), "'9223372036854775808'")} ELSE abs(${number(x)}) END" },
    )

    /**
     * `toFloat` of the text [text], as JSON, as Neo4j reads it: as Java's `Double.parseDouble` does, on the text with the
     * characters up to a space taken off its ends, and else as a number written in Cypher, with Cypher's spaces around it.
     *
     * - **A decimal**, with ASCII's spaces around it, is read by SQLite's `CAST`, which skips those and no others: a text
     *   with any other space before it `CAST` reads as 0.0 (drivine4j#693), so it is no decimal here. Not one of more than 17
     *   digits ([LONG_DECIMAL_TEXT]), which `CAST` may round to the double beside Java's (#635): the host reads that.
     * - **A name of NaN or an infinity**, as Java writes it, is that float, where the statement may work one out (#545),
     *   with what Java takes off a text's ends around it ([JAVA_SPACE]), but no Unicode space, which leaves it no name.
     * - **Any other text** is read by the host's [SqliteFunctions.TO_FLOAT], which reads it as Neo4j does, a decimal with a
     *   type's letter, a hexadecimal float, and a number Cypher writes with a `_`, in hexadecimal or octal, or with Cypher's
     *   spaces and comments around it among them, and gives null for one it reads no number in (drivine4j#696).
     *
     * The decimal is matched first, so a text that is one is read as cheaply as before, with no call to the host: one of fewer
     * than 18 characters, which can hold no more than 17 digits, isn't matched against [LONG_DECIMAL_TEXT] too.
     */
    private fun textFloat(text: String) =
        "CASE WHEN $text REGEXP ${literal(DECIMAL_TEXT)} AND (length($text) < 18 OR NOT $text REGEXP ${literal(LONG_DECIMAL_TEXT)}) THEN json_quote(CAST(trim($text) AS REAL)) " +
            (if (nonFinite) "WHEN $text REGEXP ${literal(NAN_TEXT)} THEN $NAN_JSON WHEN $text REGEXP ${literal(INFINITY_TEXT)} THEN json_quote($INFINITY) " +
                "WHEN $text REGEXP ${literal(NEGATIVE_INFINITY_TEXT)} THEN json_quote(-$INFINITY) " else "") +
            "ELSE json(${SqliteFunctions.TO_FLOAT}($text)) END"

    /**
     * `toInteger` of the text [text], as JSON, as Neo4j reads it (liberation-data/drivine-cypher-spec#668):
     *
     * - **A whole number of 18 characters at most**, with ASCII's spaces around it ([WHOLE_TEXT]), is read by `CAST`, as
     *   itself: no such text is past a long's range.
     * - **A decimal of 15 characters at most, with no exponent** ([DECIMAL_TEXT]), is read by `CAST` as a double, cut: its
     *   digits, 14 at most, are below 2^53, so the double is no whole number its decimal isn't.
     * - **Any other whole number or decimal** is read by the host's [SqliteFunctions.TO_INTEGER], which cuts it exactly
     *   and fails the statement past a long's range, as Neo4j does, where the double `CAST` cut was a whole number off
     *   (`'9007199254740993.5'`, `'-0.99999999999999999999'`) and a text past a long's range was the long's end.
     * - **A number Cypher writes**, with Cypher's spaces around it ([CYPHER_NUMBER_TEXT]), is read by [cypherInteger].
     *
     * A whole number's length is tested before its pattern, so a long one is matched once, as a decimal.
     */
    private fun textInteger(text: String) =
        "CASE WHEN length($text) < 19 AND $text REGEXP ${literal(WHOLE_TEXT)} THEN json_quote(CAST($text AS INTEGER)) " +
            "WHEN $text REGEXP ${literal(DECIMAL_TEXT)} THEN CASE WHEN length($text) < 16 AND $text NOT GLOB '*[eE]*' " +
            "THEN json_quote(CAST(CAST(trim($text) AS REAL) AS INTEGER)) ELSE json(${SqliteFunctions.TO_INTEGER}($text)) END " +
            "WHEN $text REGEXP ${literal(CYPHER_NUMBER_TEXT)} THEN json_quote(${cypherInteger(text)}) END"

    /**
     * `toInteger` of the text [text], a number Cypher writes with Cypher's spaces around it ([CYPHER_NUMBER_TEXT]), as SQL:
     * a whole number as itself, and a float cut to a whole number, as a decimal is, once the spaces before it, which `CAST`
     * reads as 0, are taken off (drivine4j#693).
     */
    private fun cypherInteger(text: String) =
        "CASE WHEN $text GLOB '*[.eE]*' THEN CAST(CAST(ltrim($text, $CYPHER_SPACE_CHARS) AS REAL) AS INTEGER) ELSE CAST(ltrim($text, $CYPHER_SPACE_CHARS) AS INTEGER) END"

    override fun page(skip: String?, limit: String?) =
        if (skip == null && limit == null) emptyList() else listOf("LIMIT ${limit ?: "-1"}${skip?.let { " OFFSET $it" }.orEmpty()}")

    override fun ids(id: String) = "(',' || $id || ',')"

    override fun joinIds(lists: List<String>) = "(${lists.first()}${lists.drop(1).joinToString("") { " || substr($it, 2)" }})"

    override fun storeIds(json: String) = shared(json) { (ids) ->
        "CASE WHEN $ids IS NOT NULL THEN (SELECT ',' || COALESCE(group_concat(x.value, ',' ORDER BY x.key) || ',', '') FROM json_each($ids) x) END"
    }

    override val noIds = "','"

    override fun idIn(id: String, list: String) = "instr($list, ',' || $id || ',') > 0"

    override fun idsOverlap(a: String, b: String) = "EXISTS (SELECT 1 FROM ${idRows(a, "ov")} WHERE instr($b, ',' || ${rowId("ov")} || ',') > 0)"

    override fun idCount(list: String) = shared(list) { (l) -> "json_quote(length($l) - length(replace($l, ',', '')) - 1)" }

    override fun idRows(list: String, alias: String) = "json_each('[' || trim($list, ',') || ']') AS $alias"

    override fun rowId(alias: String) = "$alias.value"

    override fun rowOrd(alias: String) = "($alias.key + 1)"

    /**
     * A join SQLite may reorder: it reads `CROSS JOIN` as an order it must keep, so a step's two nodes would be scanned
     * pair by pair before its relationship was read (drivine4j#571). A `json_each` whose argument reads a source before
     * it is still read after that source, as its argument needs.
     */
    override fun crossJoin(source: String) = "JOIN $source ON TRUE"

    /**
     * The source after an `UNWIND`'s rows, or those a write left, joined with `CROSS JOIN`, so SQLite reads each row before
     * it. Joined as any other source, SQLite read the rows innermost, as a lookup by `json_each`'s argument looks cheap,
     * and scanned the nodes each `MATCH` after them reads around them: `UNWIND $rows AS row MATCH (a:Person {id: row.s})
     * MATCH (b:Person {id: row.d})` read nodes × nodes × rows, 78 s and 3 GB for 40 rows over 800 nodes (drivine#654),
     * where read row by row it took 0.09 s; the same `MATCH`es after a write of each row, 37 s against 0.08 s. Only the
     * source just after the rows is pinned so, and only where a condition reads both: SQLite then reads what follows after
     * them too, by its cost.
     */
    override fun rowsJoin(source: String) = "CROSS JOIN $source"

    /**
     * A relationship of either direction keeps its OR across the two directions here, which SQLite plans as a
     * `MULTI-INDEX OR`, probing the index on each end. Read both ways round, as on Postgres and Oracle (#570), SQLite
     * builds an index over all of it for each statement: at 20,000 nodes a walk from 20 of them took 59 ms, against
     * 9.5 ms with the OR, and a single step 66 ms against 30.
     */
    override val undirectedBothWays = false

    /**
     * A walk's step tests a relationship's one type as a range, `type BETWEEN 'T' AND 'T'`, which holds where `=` does.
     * SQLite plans a subquery in `json_each`'s argument, where a walk's rows are gathered ([lateral]), as one run many
     * times, and so built an automatic index for the step. It builds one only on columns tested with `=` or `IS`, and none
     * on an index's leftmost column, which `src` and `dst` are, so it keyed it on the type alone: each step read every
     * relationship of the type, and tested each against the ids the walk had taken, which grew cubically with a walk's
     * length (drivine4j#766). With no `=` to key one on, the step is read by the index on the end it is at and the type: a
     * walk of 2,000 hops along a chain took 69 ms, against 18.9 s, and a branching `*..6` 11 ms, against 1,780. That SQLite
     * keys no automatic index on a range is how its planner works (`termCanDriveIndex` in `where.c`), not a rule it
     * documents, so a library's test of the walk's plan is what notices it change.
     */
    override fun stepType(type: String, name: String) = "$type BETWEEN ${literal(name)} AND ${literal(name)}"

    /**
     * A JSON list of maps, a map for each row of [query], gathered in a subquery that may read the row it is in, and
     * joined as `json_each` gives its items: SQLite joins no lateral query. SQLite reads a `json_each` after the sources its
     * argument reads, so the plain join [crossJoin] gives keeps that order.
     */
    override fun lateral(query: String, name: String, optional: Boolean, columns: List<Pair<String, Boolean>>): String {
        val rows = gathered(query, name, columns)
        return if (optional) "LEFT JOIN $rows ON TRUE" else crossJoin(rows)
    }

    /**
     * The rows of [query], of the columns [columns], as `json_each` gives the JSON list of maps they are gathered in, named [name]:
     * see [lateral]. Past 50 columns, as for [jsonObject], the rest are set over the map of the first 50 (drivine4j#375).
     */
    private fun gathered(query: String, name: String, columns: List<Pair<String, Boolean>>): String {
        val entries = columns.map { (column, json) -> column to if (json) "json(q.$column)" else "q.$column" }
        val first = entries.take(MOST_ARGUMENTS / 2).joinToString(", ") { (column, value) -> "${literal(column)}, $value" }
        val map = setOver("json_object($first)", entries.drop(MOST_ARGUMENTS / 2))
        return "json_each((SELECT json_group_array($map) FROM (\n${indent(query)}\n) q)) AS $name"
    }

    /** JSON's null, which a column of SQL's null is in the map, as SQL's null again: a list of nodes that is null is not the list `[null]`. */
    override fun lateralColumn(name: String, column: String, json: Boolean) = if (json) "NULLIF($name.value -> '$.$column', 'null')" else "($name.value ->> '$.$column')"

    /**
     * A recursive query from the node walked from, which reads its row, its rows gathered as [lateral] gathers a query's:
     * each the node a walk reached, and the ids of the nodes and relationships it took to get there.
     */
    override fun walk(walk: Walk): Walked {
        val w = walk.step
        val (joins, reached, distinct) = steps(walk, "$w.nid")
        val eids = walk.hops.map { "${it.edge}.eid" }
        val conditions = eids.map { "instr($w.eids, ',' || $it || ',') = 0" } + distinct + listOfNotNull(walk.max?.let { "$w.depth < $it" }) + walk.conditions
        val text = listOf(
            "WITH RECURSIVE $w (nid, depth, nids, eids) AS (",
            "    SELECT ${walk.from}, 0, ',', ','",
            "    UNION ALL",
            // Walked backwards, each node it leaves goes first, so its nodes end with the one it started from.
            if (walk.backwards) "    SELECT ${reached.single()}, $w.depth + 1, ',' || $w.nid || $w.nids, ',' || ${eids.single()} || $w.eids"
            else "    SELECT ${reached.last()}, $w.depth + 1, $w.nids${reached.joinToString("") { " || $it || ','" }}, $w.eids${eids.joinToString("") { " || $it || ','" }}",
            "    FROM $w",
            joins.joinToString("\n") { "    $it" },
            "    WHERE ${conditions.joinToString(" AND ")}",
            ")",
            "SELECT nid, nids, eids FROM $w WHERE depth >= ${walk.min}",
        ).joinToString("\n")
        val name = walk.name
        val rows = gathered(text, name, listOf("nid" to false, "nids" to false, "eids" to false))
        return Walked(rows, "${lateralColumn(name, "nid", json = false)} = ${walk.to}", lateralColumn(name, "eids", json = false), lateralColumn(name, "nids", json = false))
    }

    override fun nodeJson(node: Value.Node) =
        "CASE WHEN ${node.nid} IS NOT NULL THEN CASE WHEN ${node.stamp} IS NULL THEN ${node.props} ELSE json_set(${node.props}, ${path(Stamps.PROPERTY)}, ${node.stamp}) END END"

    /** A recursive query, a row for each item taken, that reads the row it is in, as SQLite's may. */
    override fun reduce(
        name: String,
        initial: String,
        list: String,
        step: (accumulator: String, item: String) -> String,
        context: () -> String,
        contextStep: (accumulator: String, item: String, context: String) -> String,
    ): String = shared(list) { (items) ->
        val text = listOf(
            "WITH RECURSIVE $name (i, acc) AS (",
            "    SELECT 0, $initial",
            "    UNION ALL",
            "    SELECT $name.i + 1, ${step("$name.acc", "($items -> $name.i)")} FROM $name WHERE $name.i < json_array_length($items)",
            ")",
            "SELECT acc FROM $name ORDER BY i DESC LIMIT 1",
        ).joinToString("\n")
        "CASE WHEN json_type($items) = 'array' THEN (\n${indent(text)}\n) END"
    }

    /** A recursive query, a row for each number: SQLite's `generate_series` is an extension its build leaves out. */
    override fun range(from: String, to: String, step: String) = shared(from, to, step) { (first, last, by) ->
        val within = { g: String -> "CASE WHEN $by > 0 THEN $g <= CAST($last AS INTEGER) ELSE $g >= CAST($last AS INTEGER) END" }
        val text = listOf(
            "WITH RECURSIVE r (g, o) AS (",
            "    SELECT CAST($first AS INTEGER), 1",
            "    UNION ALL",
            "    SELECT r.g + CAST($by AS INTEGER), r.o + 1 FROM r WHERE ${within("r.g + CAST($by AS INTEGER)")}",
            ")",
            "SELECT json_group_array(r.g ORDER BY r.o) FROM r WHERE ${within("r.g")}",
        ).joinToString("\n")
        // A step of 0 would never end, and Cypher refuses it.
        "CASE WHEN CAST($by AS INTEGER) <> 0 THEN (\n${indent(text)}\n) END"
    }

    override val rowNumber = "ROW_NUMBER() OVER ()"

    override fun uuid() = "${SqliteFunctions.UUID}()"

    /** Of 53 of the bits of SQLite's random 64-bit integer, so the double is exact and never 1. */
    override fun random() = "((random() & 9007199254740991) / 9007199254740992.0)"

    /** Materialized, as SQLite otherwise flattens the query into the one that reads it, and makes a `randomUUID()` again for each read. */
    override fun once(query: String) = "WITH once AS MATERIALIZED (\n${indent(query)}\n)\nSELECT * FROM once"

    /**
     * Kept apart as [once] keeps a query: SQLite flattens a query in `FROM` into the one that reads it, writing each of its values
     * out again at each read, and keeps a `MATERIALIZED` one apart (drivine-cypher-spec#854). On one line: a write's steps hold
     * their SQL as JSON text in a literal ([procedure]), where a line break of its own broke the JSON.
     */
    override fun chainFenced(query: String) = "WITH once AS MATERIALIZED ($query) SELECT * FROM once"

    /**
     * A value worked out by temporal arithmetic inline is costly ([costly]), as on Oracle (drivine-cypher-spec#514): flattened into
     * the query that reads it, its SQL was written out again at each read of a `min()`'s kind tests and sort key, and SQLite took
     * 85 s to prepare `min()` of a moved moment filtered by a `WHERE`, once a moment's text and key read its zone too (#255).
     */
    override val marksInlineTemporalArithmetic get() = true

    /** Kept apart as [chainFenced] keeps a query, materialized: see [costly]. */
    override fun fenced(query: String) = chainFenced(query)

    /**
     * By Java's `Math`, as Neo4j works these out: see [org.drivine.backend.sqlite.SqliteMathFunction]. SQLite's own give
     * null where Neo4j gives NaN or negative infinity.
     */
    override fun math(name: String, numbers: List<String>) = "${SqliteFunctions.MATH}(${literal(name)}, ${numbers.joinToString(", ")})"

    /** In decimal, as Neo4j rounds: see [org.drivine.backend.sqlite.SqliteRoundFunction]. SQLite's numbers are binary, and 2.345 is below 2.345 there. */
    override fun roundTo(number: String, precision: String, mode: RoundingMode) = "${SqliteFunctions.ROUND}($number, $precision, ${literal(mode.name)})"

    /**
     * Half up, as Neo4j rounds by two arguments, by Drivine's function as a mode rounds: SQLite's `ROUND` keeps no more
     * than 15 places of a fraction, so 1.0E-100 to 120 places would be 0.
     */
    override fun roundPlaces(number: String, precision: String) = roundTo(number, precision, RoundingMode.HALF_UP)

    /** NaN is 0, as Neo4j gives it (liberation-data/drivine-cypher-spec#626): SQLite's JSON holds it apart from its numbers. */
    override fun signOfJson(json: String) =
        if (!nonFinite) super.signOfJson(json) else shared(json) { (x) -> "CASE WHEN ${isNaN(x)} THEN 0 ELSE ${super.signOfJson(x)} END" }

    /**
     * NaN rounded is NaN, as Neo4j gives it (liberation-data/drivine-cypher-spec#626), where a round of 0 by the same
     * precision and mode is no null: a null precision or mode gives null, and one out of range fails, as for any number.
     */
    override fun infinitiesKept(value: Value, json: () -> String, round: (Value) -> Value.Json): Value.Json =
        if (!nonFinite) round(value) else keptUnrounded(json(), round) { x -> isNaN(x) }

    /** Half toward +infinity, by Drivine's function as a mode rounds: half up above 0, half down below. */
    override fun roundWhole(number: String) = shared(number) { (n) ->
        "CASE WHEN $n < 0 THEN ${roundTo(n, "0", RoundingMode.HALF_DOWN)} ELSE ${roundTo(n, "0", RoundingMode.HALF_UP)} END"
    }

    override fun rightText(text: String, count: String) = shared(text, count) { (t, n) ->
        "CASE WHEN $t IS NULL OR $n IS NULL THEN NULL WHEN $n <= 0 THEN '' WHEN instr($t, char(0)) > 0 THEN ${SqliteFunctions.TEXT}('substr', $t, -$n) " +
            "WHEN $n >= length($t) THEN $t ELSE substr($t, -$n) END"
    }

    /**
     * SQLite's `SUBSTR`, which counts a text's characters to its first NUL (U+0000) alone, where Neo4j reads a NUL as any other
     * character: of a text that holds one, `drivine_text`'s, which counts past it (liberation-data/drivine-cypher-spec#927). With
     * a [length], only a NUL before the end of what is taken changes it, so only the bytes up to there are searched: four for
     * each character at most.
     */
    override fun substr(text: String, start: String, length: String?) = shared(text, start, *listOfNotNull(length).toTypedArray()) { args ->
        val (t, s) = args
        val n = args.getOrNull(2)
        val held = if (n == null) "instr($t, char(0)) > 0" else "instr(substr(CAST($t AS BLOB), 1, 4 * ($s + $n)), X'00') > 0"
        val each = listOfNotNull(t, s, n).joinToString(", ")
        "CASE WHEN $held THEN ${SqliteFunctions.TEXT}('substr', $each) ELSE substr($each) END"
    }

    /**
     * SQLite's `REPLACE`, which reads the text, what to replace and what with to their first NUL alone: where one holds a NUL,
     * `drivine_text`'s (liberation-data/drivine-cypher-spec#927).
     */
    override fun replaceText(text: String, search: String, replacement: String, searchBytes: Int?, replacementBytes: Int?) =
        shared(text, search, replacement) { (t, s, r) ->
            "CASE WHEN instr($t, char(0)) > 0 OR instr($s, char(0)) > 0 OR instr($r, char(0)) > 0 " +
                "THEN ${SqliteFunctions.TEXT}('replace', $t, $s, $r) ELSE REPLACE($t, $s, $r) END"
        }

    /** [native], SQLite's own [operation] of the SQL text [t], or `drivine_text`'s where [t] holds a NUL, which SQLite's own stops at. */
    private fun nulGuarded(t: String, operation: String, native: String) =
        "CASE WHEN instr($t, char(0)) > 0 THEN ${SqliteFunctions.TEXT}('$operation', $t) ELSE $native END"

    override val temporalSql = SqliteTemporalSql(sharedList)

    /** The host function of temporal arithmetic each library registers on its connections (HOST_VERSION 2): see [storedArithmetic]. */
    override fun storedArithmetic(operator: String, x: String, y: String) = "${TemporalArithmeticFunction.HOST}('$operator', $x, $y)"

    /**
     * A list's text, as `toString()` writes it, by the host function each library registers (`HostFunctions.listText`), which
     * writes it as the compiler's own text of a list does on the other stores: written out where it is read, it cost every
     * `toString()` of a property some 8,000 characters (drivine-cypher-spec#346).
     */
    override fun storedListText(x: String) = "${SqliteFunctions.LIST_TEXT}($x)"

    /** SQLite's own type of the JSON, which names a list as Cypher does: no need of [typeOf]'s renaming of the others. */
    override fun isArray(json: String) = "json_type($json) = 'array'"

    /**
     * A duration scaled by a number, by the host function too: SQLite's SQL wrote the scaled duration out in doubles, which left
     * a tail of a nanosecond or two in its seconds (`P1Y / 2.5` was `…16.800000002S`, drivine-cypher-spec#262), where the host
     * function scales it as Neo4j does, as Postgres and Oracle do (#254), and writes it exactly. The duration is given as its
     * tag, the number as SQL's, a whole number as an `INTEGER` and a float as a `REAL`, an infinity among them, and NaN, which
     * SQLite's JSON holds as no number, as its JSON ([nanOf]); null where either is.
     */
    override fun scaled(operator: String, duration: String, json: String): String {
        val number = if (nanOf(json) == null) number(json) else shared(json) { (x) -> "CASE WHEN ${nanOf(x)} THEN $x ELSE ${number(x)} END" }
        return "(${storedArithmetic(operator, tagged(Temporal.DURATION, duration).sql, number)} ->> '\$.v')"
    }

    /**
     * Two durations added or taken one from the other, by the host function too: SQLite's SQL adds their parts in doubles, which
     * lost a nanosecond beside seconds as many as ten thousand years of hours hold (`PT87660000H + PT0.000000001S` was
     * `PT87660000H`), where the host function adds them in decimals as Postgres and Oracle do (drivine-cypher-spec#275).
     */
    override fun summed(a: String, b: String, sign: Int) =
        "(${storedArithmetic(if (sign < 0) "-" else "+", tagged(Temporal.DURATION, a).sql, tagged(Temporal.DURATION, b).sql)} ->> '\$.v')"

    /**
     * The whole of the text matches, as `=~` asks: `REGEXP` finds a match anywhere. It ends at `\z`, the text's end,
     * where Java's `$` would match before a line break that ends the text too.
     */
    override fun matches(text: String, pattern: String) = "($text REGEXP (${literal(MATCHES_BEFORE)} || $pattern || ${literal(MATCHES_AFTER)}))"

    override fun holdsBackreference(text: String) = "($text REGEXP ${literal(Patterns.BACKREFERENCE)})"

    override fun split(text: String, separator: String) = "${SqliteFunctions.SPLIT}($text, $separator)"

    /** A null text is cut into no characters, and an empty one into itself, so the empty text is asked for first. */
    override fun spaced(text: String, replacement: String) = shared(text, replacement) { (t, r) ->
        scalar("CASE WHEN $t = '' THEN $r ELSE (SELECT $r || group_concat(cut.value || $r, '') FROM json_each(${characters(t)}) AS cut) END")
    }

    override fun reverseText(text: String) = "${SqliteFunctions.REVERSE}($text)"

    /**
     * The procedure's steps carried out one by one by the function Drivine registers on each connection, under a savepoint
     * of its own, so the statement is applied whole or not at all (see `SqliteCypherFunction`): SQLite has no procedural
     * language. The steps are given as JSON, each with its SQL, in which each variable of the procedure it reads is a
     * numbered parameter, `?1`, and the variables bound to them in turn. The rows it returns are JSON's, in a list.
     *
     * The steps are written into the statement, as a literal, unless that makes it longer than SQLite takes: then they are
     * bound, at [PROGRAM] (drivine4j#427). The function reads the same text either way.
     */
    override fun procedure(program: List<ProcedureStep>): String {
        val steps = CypherJson.writeValueAsString(mapOf("steps" to program.map(::step)), encoder = encoder)
        val c = "cy"
        fun called(steps: String) = "SELECT ${item(c)} AS result FROM json_each(${SqliteFunctions.CYPHER}($steps, \$${Parameters.OBJECT})) AS $c ORDER BY $c.key"
        val written = called(literal(steps))
        // Measured as it runs, its chains kept apart ([chainsFenced]): each kept apart is some 25 bytes longer than marked.
        if (JavaText.utf8(chainsFenced(written)).size <= MOST_STATEMENT_BYTES - HOST_ADDS) return written
        boundSteps = steps
        return called("\$$PROGRAM")
    }

    /** The steps [procedure] binds, where it binds them, which [finished] binds at [PROGRAM]. */
    private var boundSteps: String? = null

    override fun finished(compiled: CompiledCypher): CompiledCypher {
        val steps = boundSteps ?: return compiled
        boundSteps = null
        // The steps bound hold their chains' marks, as written ones do: kept apart here as there (drivine-cypher-spec#854).
        return compiled.copy(parameters = compiled.parameters + (PROGRAM to chainsFenced(steps)))
    }

    /** [step] as the function that carries it out reads it. */
    private fun step(step: ProcedureStep): Map<String, Any?> = when (step) {
        is ProcedureStep.Select -> sql("select", "SELECT ${step.expression}${step.from}") + ("variable" to step.variable)
        is ProcedureStep.Let -> sql("select", "SELECT ${step.expression}") + ("variable" to step.variable)
        is ProcedureStep.Loop -> sql("loop", step.query) + mapOf("record" to "${step.record}.item", "body" to step.body.map(::step))
        is ProcedureStep.If -> sql("if", "SELECT CASE WHEN ${step.condition} THEN 1 ELSE 0 END") + ("body" to step.body.map(::step))
        is ProcedureStep.Raise -> mapOf("op" to "raise", "message" to step.message)
        is ProcedureStep.Execute -> sql("execute", step.statement) + ("variable" to step.into)
        is ProcedureStep.Kept -> mapOf("op" to "kept", "variable" to step.list)
        is ProcedureStep.Keep -> sql("keep", "SELECT ${step.item}") + ("variable" to step.list)
        is ProcedureStep.Return -> sql("return", step.query)
    }

    /** The function keeps the rows in a list of its own, and binds it as the JSON list it is where a step reads it: see `SqliteCypherFunction`. */
    override fun keptRows(list: String) = list

    /** The step [op] of the SQL [sql], each variable it reads a numbered parameter, and the variables, in the parameters' order. */
    private fun sql(op: String, sql: String): Map<String, Any?> {
        val variables = mutableListOf<String>()
        val written = StringBuilder(sql.length)
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            when {
                // A literal or a quoted name is read past whole: a text may hold what reads as a variable.
                c == '\'' || c == '"' -> {
                    var end = i + 1
                    while (end < sql.length) {
                        if (sql[end] != c) end++ else if (end + 1 < sql.length && sql[end + 1] == c) end += 2 else break
                    }
                    written.append(sql, i, minOf(end + 1, sql.length))
                    i = end + 1
                }
                (c.isLetter() || c == '_') && (i == 0 || !(sql[i - 1].isLetterOrDigit() || sql[i - 1] == '_' || sql[i - 1] == '.')) -> {
                    var end = i
                    while (end < sql.length && (sql[end].isLetterOrDigit() || sql[end] == '_')) end++
                    var name = sql.substring(i, end)
                    if (name in RECORDS && sql.startsWith(".item", end) && (end + 5 >= sql.length || !(sql[end + 5].isLetterOrDigit() || sql[end + 5] == '_'))) {
                        name += ".item"
                        end += 5
                    }
                    if (name in VARIABLES || name in RECORDS.map { "$it.item" }) {
                        if (name !in variables) variables += name
                        written.append('?').append(variables.indexOf(name) + 1)
                    } else {
                        written.append(name)
                    }
                    i = end
                }
                else -> written.append(c).also { i++ }
            }
        }
        return mapOf("op" to op, "sql" to written.toString(), "variables" to variables)
    }

    override fun idOf(json: String, key: String?) = "CAST($json ->> ${key?.let(::path) ?: "'$'"} AS INTEGER)"

    override fun appended(list: String, item: String) = "json_insert($list, '$[#]', json($item))"

    /** A merge patch onto an empty map leaves out each entry whose value is null. */
    override fun stripNulls(json: String) = "json_patch('{}', ${finite(json)})"

    override fun merged(props: String, map: String) = "json_patch($props, ${finite(map)})"

    /**
     * The JSON map [json], which a statement writes, failing where it holds NaN: worked out from an infinity given or stored
     * (`${'$'}i - ${'$'}i`, `n.inf + n.negative`), it is the map the class writes for it, which the store would keep in its place.
     */
    private fun finite(json: String) = shared(json) { (x) ->
        "CASE WHEN instr($x, $NAN_JSON) > 0 THEN ${SqliteFunctions.FAIL}(${literal(FailCode.DRIVINE_NOT_HELD(NAN_WRITTEN).text)}) ELSE $x END"
    }

    override fun withoutLabel(labels: String, label: String) =
        "(SELECT json_group_array(l.value ORDER BY l.key) FROM json_each($labels) l WHERE l.value <> ${literal(label)})"

    /** The path of the key [key] of a map, as SQLite's JSON functions read one: a key of any characters, in quotes. */
    private fun path(key: String) = literal("$.${SqliteSql.quoted(key)}")

    internal companion object {
        /**
         * The total `high * 2^32 + low` of the integers [high] and [low], the sums of a group's high and low halves ([exactSum]),
         * low from 0: the integer where it is within a long's range, and past it the double nearest it, as Postgres and Oracle
         * give it. The low sum is split again, so the total is `k * 2^32 + r`, `r` from 0 to 2^32 - 1: within a long's range
         * where `k` is within an int's, and there worked out in integers, exactly. Past it, `k` is taken as `a + e`, `a` the
         * double nearest `k`, and the total as `a * 2^32 + (e * 2^32 + r)`: the product overflows, which SQLite works out in
         * doubles, exactly, as 2^32 is a power of two, and `e * 2^32 + r` is an integer within a double's precision, as `e` is
         * at most half an ulp of `a`; so adding them is one rounding, to the double nearest the total. `k * 2^32 + r` worked
         * out as it is rounds twice where `k` is past 2^53, a total past 2^85 (2^22 rows of a long's greatest): an ulp off.
         */
        internal fun byHalves(high: String, low: String): String {
            val k = "($high + ($low >> 32))"
            val a = "CAST(CAST($k AS REAL) AS INTEGER)"
            return "$a * 4294967296 + (($k - $a) * 4294967296 + ($low & 4294967295))"
        }

        /** Long max, as SQLite reads an integer. */
        private const val LONG_MAX = "9223372036854775807"

        /** The float 2^63, as SQLite reads a real: one past Long max, which Neo4j finds equal to it (drivine-cypher-spec#601). */
        private const val FLOAT_2_63 = "9.223372036854775808e18"

        /**
         * The most bytes of a statement SQLite takes, `SQLITE_LIMIT_SQL_LENGTH`, on a connection xerial's sqlite-jdbc opens
         * (3.53.2.1): it refuses a longer one with SQLITE_TOOBIG, "statement too long". The sqlite3 shell's and Python's take 1,000,000,000.
         */
        const val MOST_STATEMENT_BYTES = 1_000_000

        /**
         * The bytes a host may add to a statement before it runs it, which [procedure] leaves room for: drivine4j writes
         * `/* drivine:json */` and a line break before it, and `?` for each marker, 9 bytes more in all. SQLite counts the
         * bytes it is given, with no terminator, and refuses only past its limit.
         */
        const val HOST_ADDS = 1_000

        /** The marker a procedure's steps are bound at where they would make the statement too long: see [procedure]. */
        const val PROGRAM = "_cy_program"

        /** The variables of a procedure: see [SqlCypherCompiler.ROWS] and the rest. */
        val VARIABLES = setOf(PARAMS, ROWS, OUT, ROW, VALUE, ID, COUNT, FOUND) + (1..NESTING).flatMap { listOf("$SAVED$it", "$GATHERED$it", "$CALLER$it", "$RETURNED$it") }

        /** The records of a procedure's loops, whose `item` a step reads. */
        val RECORDS = setOf(RECORD, MATCHED)

        /**
         * ASCII's spaces, tab to CR and the space, the only ones SQLite's `CAST` to a number skips. Written out, as `\s` is
         * each host's: on drivine4j's, Unicode's spaces too (drivine4j#693).
         */
        const val ASCII_SPACE = """[\t\n\x0B\f\r ]"""

        /**
         * A decimal, with ASCII's spaces around it: a text SQLite's `CAST` reads as Java's `Double.parseDouble` does. Each of
         * these patterns ends at `\z`, the text's end, as [matches] does: Java's `$` matches before a line break that ends the
         * text too, and JavaScript's does not.
         */
        const val DECIMAL_TEXT = """^$ASCII_SPACE*[+-]?([0-9]+\.?[0-9]*|\.[0-9]+)([eE][+-]?[0-9]+)?$ASCII_SPACE*\z"""

        /**
         * A [DECIMAL_TEXT] of more than 17 digits: one SQLite's `CAST` may read as the double beside the one
         * Java's `Double.parseDouble` gives, as it rounds such a decimal wrongly near a halfway point between two doubles
         * (`1.00000000000000011102230246251565404236316680908203126` is 1.0 to it, 1.0000000000000002 to Java), where it reads
         * one of 17 or fewer as Java does (#635). Zeros before or after its digits count, so it may take in a decimal that
         * needs no more than `CAST`; the host reads that the same.
         */
        const val LONG_DECIMAL_TEXT = """^$ASCII_SPACE*[+-]?\.?([0-9]\.?){18}[0-9]*\.?[0-9]*([eE][+-]?[0-9]+)?$ASCII_SPACE*\z"""

        /** What [matches] puts around a pattern, so it matches the whole text, to its end: `^(?:` and `)\z`. */
        const val MATCHES_BEFORE = "^(?:"
        const val MATCHES_AFTER = ")\\z"

        /** A whole number, with ASCII's spaces around it, which `CAST` reads as itself, as Neo4j's `toInteger` does. */
        const val WHOLE_TEXT = """^$ASCII_SPACE*[+-]?[0-9]+$ASCII_SPACE*\z"""

        /** What Java's `String.trim` takes off a text's ends, U+0000 to the space, around a name of NaN or an infinity. */
        const val JAVA_SPACE = """[\x00-\x20]"""

        /** The names of NaN and the infinities, as [SqlCypherCompiler.NAN_NAME] and the others, with [JAVA_SPACE] around them. */
        val NAN_TEXT = javaName(NAN_NAME)
        val INFINITY_TEXT = javaName(INFINITY_NAME)
        val NEGATIVE_INFINITY_TEXT = javaName(NEGATIVE_INFINITY_NAME)

        private fun javaName(name: String) = name.replace("""\s""", JAVA_SPACE).removeSuffix("$") + """\z"""

        /** [CYPHER_SPACES] as SQL text, the characters `trim` takes off. */
        val CYPHER_SPACE_CHARS = "char(${CYPHER_SPACES.flatten().joinToString(", ")})"

        /** [cypherNumberText] ending in `\z`, which reads alike in each library's host, where `$` does not (drivine4j#693). */
        val CYPHER_NUMBER_TEXT = cypherNumberText("\\z")

        /** The characters `trim` takes off a text's ends, as Cypher's does: SQLite's own takes spaces alone. */
        const val WHITESPACE = "char(32, 9, 10, 11, 12, 13)"

        /** An infinity, as SQLite reads the number its JSON writes for one. */
        const val INFINITY = SqliteCypherValues.INFINITY

        /** Why an integer divided or taken % by an integer zero fails, in Neo4j's words: see [byIntegerZero]. */
        const val BY_ZERO = "/ by zero"

        /**
         * What fails the statement where an integer is divided or taken % by an integer zero, with Neo4j's code for it, as the
         * compiled SQL's other failures carry theirs ([FailCode], liberation-data/drivine-cypher-spec#1019): see [byIntegerZero].
         */
        val BY_ZERO_FAILS = "${SqliteFunctions.FAIL}(${literal(FailCode.DIVISION_BY_ZERO(BY_ZERO).text)})"

        /**
         * Why a statement that writes NaN it works out fails: see [finite]. Neo4j stores NaN, so the failure is this store's, with
         * Drivine's own code ([FailCode.DRIVINE_NOT_HELD]).
         */
        const val NAN_WRITTEN = "A statement that writes works out NaN, which SQLite's JSON holds as no number: it would store another value in its place."

        /** NaN, as a statement given it writes it, as SQL: see the class. */
        val NAN_JSON = literal(SqliteCypherValues.write(SqliteCypherValues.NAN))
    }
}
