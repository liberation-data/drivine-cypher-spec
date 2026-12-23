package org.drivine.cypher.sql

import org.drivine.DrivineInternalApi
import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `=` of an integer and a whole float past 2^53 as Neo4j compares them: equal where the float, cast to a long, is the integer,
 * the cast saturating at 2^63, so Long max is the float 2^63 (drivine-cypher-spec#595). writes.yaml's "An integer and a whole
 * float past 2^53, equal as Neo4j finds them" and "Long max and the float 2^63, equal as Neo4j finds them" pin the answers on
 * each store; this pins where each store writes the exact comparison, and where it keeps the plain one it had.
 */
@OptIn(DrivineInternalApi::class)
class IntegerFloatPastExactEqualityTest {

    private fun sql(store: Store, cypher: String, parameters: Map<String, Any?> = emptyMap()): String =
        (CypherCompiler.compile(store, GraphOptions("g"), cypher, parameters) as Compiled).sql

    private fun postgres(cypher: String, parameters: Map<String, Any?> = emptyMap()) = sql(Store.POSTGRES, cypher, parameters)

    private fun oracle(cypher: String, parameters: Map<String, Any?> = emptyMap()) = sql(Store.ORACLE, cypher, parameters)

    /** Whether Postgres's [sql] compares a number by its exact integer (`exactJson`): the float 2^63's decimal is its mark. */
    private fun exact(sql: String) = sql.contains("= 9223372036854776000 THEN '9223372036854775807'::jsonb")

    private val twoTo60 = 1152921504606846976L

    @Test
    fun postgresComparesAValueThatMayBeAWholeNumberPast2To53ByItsExactInteger() {
        for (sql in listOf(
            postgres("MATCH (a:T), (b:T) WHERE a.k = b.k RETURN a"),
            postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to twoTo60)),
            postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to twoTo60.toDouble())),
            // A 32-bit Float is bound as its double, the same value (#687).
            postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to twoTo60.toFloat())),
            postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to 9223372036854775808.0f)),
            postgres("MATCH (n:T) WHERE n.k IN \$ks RETURN n", mapOf("ks" to listOf(twoTo60.toFloat()))),
            postgres("MATCH (n:T) WHERE n.k = 1152921504606846976 RETURN n"),
            postgres("MATCH (n:T) WHERE n.k = 1152921504606846976.0 RETURN n"),
            postgres("MATCH (n:T) WHERE n.k IN [1152921504606846976, 3] RETURN n"),
            postgres("MATCH (n:T) WHERE n.k IN \$ks RETURN n", mapOf("ks" to listOf(twoTo60))),
            postgres("MATCH (n:T) WHERE \$g IN n.list RETURN n", mapOf("g" to twoTo60)),
            postgres("MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m"),
        )) assertTrue(exact(sql), sql)
    }

    /**
     * `+` of a text and a 32-bit `Float` given writes the float's text as the statement's own, as for the `Double` of its value:
     * read from its JSON, the float 16777216 was written `16777216` beside a text, where Neo4j writes `1.6777216E7` (#687).
     */
    @Test
    fun aFloatGivenBesideATextIsWrittenAsTheDoubleOfItsValue() {
        for ((sql, text) in listOf(Store.POSTGRES, Store.ORACLE).flatMap { store ->
            listOf(16777216.0f to "'1.6777216E7'", 0.1f to "'0.10000000149011612'", twoTo60.toFloat() to "'1.152921504606847E18'").flatMap { (g, text) ->
                listOf(
                    sql(store, "RETURN 'x' + \$g", mapOf("g" to g)) to text,
                    sql(store, "RETURN \$g + 'x'", mapOf("g" to g)) to text,
                    sql(store, "RETURN 'x' + \$g", mapOf("g" to (g as Float).toDouble())) to text,
                )
            }
        }) assertTrue(sql.contains(text), sql)
        // NaN and the infinities are bound as texts, as a Double's are: written from the value bound.
        val nan = postgres("RETURN 'x' + \$g", mapOf("g" to Float.NaN))
        assertEquals(postgres("RETURN 'x' + \$g", mapOf("g" to Double.NaN)), nan)
    }

    /**
     * A 32-bit `Float` given is bound on each store as the `Double` of its value, as Neo4j's driver widens it: written as the
     * float's own text, the float 0.1 was bound as the double 0.1 on Postgres and SQLite, and the float 2^63 on SQLite as
     * 9223372000000000000, which finds no node keyed by Long max (#687). In a list, an array and a statement that writes too.
     */
    @Test
    fun aFloatGivenIsBoundAsTheDoubleOfItsValue() {
        fun bound(store: Store, cypher: String, g: Any) = (CypherCompiler.compile(store, GraphOptions("g"), cypher, mapOf("g" to g)) as Compiled).parameters
        for (store in Store.entries) for (f in listOf(0.1f, 9223372036854775808.0f, 16777217.0f, 1.0E-7f)) {
            for (cypher in listOf("MATCH (n:T {k: \$g}) RETURN n", "MATCH (n:T) WHERE n.k = \$g RETURN n", "CREATE (n:T {k: \$g})")) {
                assertEquals(bound(store, cypher, f.toDouble()), bound(store, cypher, f), "$store $cypher $f")
                assertEquals(bound(store, cypher, listOf(f.toDouble())), bound(store, cypher, listOf(f)), "$store $cypher [$f]")
            }
            val among = "MATCH (n:T) WHERE n.k IN \$g RETURN n"
            assertEquals(bound(store, among, listOf(f.toDouble())), bound(store, among, listOf(f)), "$store $among [$f]")
            assertEquals(bound(store, among, doubleArrayOf(f.toDouble())), bound(store, among, floatArrayOf(f)), "$store $among floatArrayOf($f)")
        }
    }

    /** Each test of the value's kind and spelling is a `CASE` before any cast: a text cast to `numeric` fails, and `AND` takes its sides in no order. */
    @Test
    fun postgresCastsNoValueToANumberBeforeItsKindIsTested() {
        val sql = postgres("MATCH (a:T), (b:T) WHERE a.k = b.k RETURN a")
        assertTrue(sql.contains("CASE WHEN jsonb_typeof((n1.props -> 'k')) = 'number' AND ((n1.props -> 'k') #>> '{}') !~ '^-?[0-9]+\$' THEN CASE WHEN abs(CAST((n1.props -> 'k') #>> '{}' AS numeric)) < 9007199254740992 THEN (n1.props -> 'k') "), sql)
        // Past 2^63 a float is equal to no integer, and -2^63 is Long min.
        assertTrue(sql.contains("WHEN abs(CAST((n1.props -> 'k') #>> '{}' AS numeric)) >= 9223372036854775808 THEN (n1.props -> 'k') ELSE to_jsonb(CAST(CAST(CAST((n1.props -> 'k') #>> '{}' AS numeric) AS float8) AS bigint)) END ELSE (n1.props -> 'k') END"), sql)
        assertTrue(sql.contains("= -9223372036854776000 THEN '-9223372036854775808'::jsonb"), sql)
    }

    /** Beside the property, the index of it answers one of the value's two spellings, `IN`, where its exact integer it doesn't. */
    @Test
    fun postgresLetsAPropertysIndexAnswerEitherSpelling() {
        val given = postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to twoTo60))
        assertTrue(given.contains("((n1.props -> 'k') IN (CAST(\$_cy_g AS jsonb), CASE WHEN jsonb_typeof(CAST(\$_cy_g AS jsonb)) = 'number' AND (CAST(\$_cy_g AS jsonb) #>> '{}') ~ '^-?[0-9]+\$' THEN "), given)
        val unwound = postgres("UNWIND \$ks AS k MATCH (n:T) WHERE n.k = k RETURN n", mapOf("ks" to listOf(1L)))
        assertTrue(unwound.contains("((n2.props -> 'k') IN (u1.item, CASE WHEN jsonb_typeof(u1.item) = 'number' AND (u1.item #>> '{}') ~ '^-?[0-9]+\$' THEN "), unwound)
        // A row's text is no number: its index test is the plain one (indexedEqualityOfAny's numbers).
        val text = postgres("UNWIND \$ks AS k MATCH (n:T) WHERE n.k = toString(k) RETURN n", mapOf("ks" to listOf(1L)))
        assertFalse(text.contains("(n2.props -> 'k') IN ("), text)
        assertFalse(exact(text), text)
    }

    /**
     * Beside the index's `IN`, the two exact integers equal, which Postgres joins two tables by, hashed or merged: of the `IN`
     * alone it could do neither, and `MATCH (a:T), (b:U) WHERE a.k = b.k` took 174 s over 10,000 nodes each, in a nested loop.
     */
    @Test
    fun postgresJoinsTwoPropertiesByTheirExactIntegers() {
        val sql = postgres("MATCH (a:T), (b:U) WHERE a.k = b.k RETURN count(*)")
        val conjunct = Regex("\\(\\(n1\\.props -> 'k'\\) IN \\(\\(n2\\.props -> 'k'\\), .*?\\) AND (CASE WHEN jsonb_typeof\\(\\(n1\\.props -> 'k'\\)\\) = 'number' .*?) = (CASE WHEN jsonb_typeof\\(\\(n2\\.props -> 'k'\\)\\) = 'number' .*?)\\) AND ", RegexOption.DOT_MATCHES_ALL)
        assertTrue(conjunct.containsMatchIn(sql), sql)
    }

    /** Where neither side can be a whole number past 2^53, `jsonb`'s own `=` is Cypher's, and is kept. */
    @Test
    fun postgresKeepsJsonEqualityWhereNoNumberPast2To53IsCompared() {
        for ((sql, plain) in listOf(
            postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to 5L)) to "(n1.props -> 'k') = CAST(\$_cy_g AS jsonb)",
            postgres("MATCH (n:T) WHERE n.k = 1 RETURN n") to "(n1.props -> 'k') = CAST('1' AS jsonb)",
            postgres("MATCH (n:T) WHERE n.k = 'x' RETURN n") to "(n1.props -> 'k') = CAST('\"x\"' AS jsonb)",
            postgres("MATCH (n:T) WHERE n.k IN [1, 3] RETURN n") to "i2.item = (n1.props -> 'k')",
            postgres("MATCH (n:T) WHERE n.k IN \$ks RETURN n", mapOf("ks" to listOf(1L))) to "i2.item = (n1.props -> 'k')",
            postgres("MATCH (n:T) WHERE \$g IN n.list RETURN n", mapOf("g" to 5L)) to "i2.item = CAST(\$_cy_g AS jsonb)",
            postgres("MATCH (a:T), (b:T) WHERE a.k = toString(b.k) RETURN a") to "((n1.props -> 'k') = ",
        )) {
            assertTrue(sql.contains(plain), sql)
            assertFalse(exact(sql), sql)
        }
    }

    @Test
    fun oracleTestsEitherIndexKeyOfLongMaxAndTheFloat2To63ForARowsValue() {
        val indexed = GraphOptions("g", indexedProperties = setOf("T" to "k"))
        fun compiled(cypher: String, ks: List<Any?> = listOf(Long.MAX_VALUE)) = when (val it = CypherCompiler.compile(Store.ORACLE, indexed, cypher, mapOf("ks" to ks))) {
            is Compiled -> it.sql
            else -> error("$cypher: $it")
        }
        // A row's value is known only as the statement runs: where it may be Long max or the float 2^63, its index test takes
        // the other key too (#603).
        val other = "WHEN '9223372036854775807' THEN 'd' || TO_CHAR(9223372036854775808D) WHEN 'd' || TO_CHAR(9223372036854775808D) THEN '9223372036854775807' END"
        // A pattern's properties, and a MATCH's own WHERE of the label its pattern names, are what an index is read for
        // (liberation-data/drivine-cypher-spec#917): a MERGE's lookup, in PL/SQL, reads none, and its comparison alone finds the two.
        for (indexed in listOf("UNWIND \$ks AS k MATCH (n:T {k: k}) RETURN n", "UNWIND \$ks AS k MATCH (n:T) WHERE n.k = k RETURN n")) {
            val sql = compiled(indexed)
            assertTrue(sql.contains(other), sql)
            assertTrue(sql.contains("== \"T\")') THEN CASE"), sql)
        }
        for (none in listOf("UNWIND \$ks AS k MERGE (n:T {k: k})")) {
            val read = compiled(none)
            assertFalse(read.contains("== \"T\")') THEN CASE"), read)
        }
        // A text the row holds is no number, and its index test takes its key alone.
        assertFalse(compiled("UNWIND ['a'] AS k WITH toString(k) AS k MATCH (n:T {k: k}) RETURN n").contains(other))
        // The float 2^63, or either beside other values.
        for (ks in listOf(listOf(9.223372036854775808E18), listOf(1L, Long.MAX_VALUE), listOf("a", 9.223372036854775808E18))) {
            assertTrue(compiled("UNWIND \$ks AS k MATCH (n:T {k: k}) RETURN n", ks).contains(other), "$ks")
        }
        // A value the statement works out as it runs may be either, and so may an item of a list it doesn't give.
        assertTrue(compiled("UNWIND \$ks AS k MATCH (n:T {k: k + 0}) RETURN n", listOf(1L)).contains(other))
        assertTrue(compiled("UNWIND range(1, 3) AS k MATCH (n:T {k: k}) RETURN n").contains(other))
        // Either, given as a float or written as a literal, read through a `WITH`, at a key of a map, or in a list (#676).
        for ((cypher, ks) in listOf(
            "UNWIND \$ks AS k MATCH (n:T {k: k}) RETURN n" to listOf(9.223372E18f),
            "UNWIND [1, 9223372036854775807.0] AS k MATCH (n:T {k: k}) RETURN n" to listOf(1L),
            "UNWIND [9223372036854775807] AS k MATCH (n:T {k: k}) RETURN n" to listOf(1L),
            "UNWIND \$ks AS k WITH k AS r MATCH (n:T {k: r}) RETURN n" to listOf(Long.MAX_VALUE),
            "UNWIND \$ks AS row WITH row MATCH (a:T {k: row.a.b}) MATCH (b:T {k: row.c}) RETURN a, b" to
                listOf(mapOf("a" to mapOf("b" to Long.MAX_VALUE), "c" to "x")),
            "UNWIND \$ks AS k MATCH (n:T {k: k}) RETURN n" to listOf(listOf(Long.MAX_VALUE)),
            // At a relationship's end, in an OPTIONAL MATCH, within a CALL that imports the row or unwinds its own list, and
            // from a UNION of a list without either and one with.
            "UNWIND \$ks AS k MATCH (a)-[:R]->(b:T {k: k}) RETURN b" to listOf(Long.MAX_VALUE),
            "UNWIND \$ks AS k OPTIONAL MATCH (b:T {k: k}) RETURN b" to listOf(Long.MAX_VALUE),
            "UNWIND \$ks AS k CALL { WITH k MATCH (n:T {k: k}) RETURN n } RETURN n" to listOf(Long.MAX_VALUE),
            "UNWIND [1] AS k CALL { UNWIND \$ks AS k MATCH (n:T {k: k}) RETURN n } RETURN n" to listOf(Long.MAX_VALUE),
            "CALL { UNWIND [1] AS k RETURN k UNION UNWIND \$ks AS k RETURN k } MATCH (n:T {k: k}) RETURN n" to listOf(Long.MAX_VALUE),
            "UNWIND [1] AS k UNWIND \$ks AS j WITH j AS k MATCH (n:T {k: k}) RETURN n" to listOf(Long.MAX_VALUE),
        )) {
            assertTrue(compiled(cypher, ks).contains(other), "$cypher $ks")
        }
    }

    /**
     * Where each item of a list the statement gives is known as it compiles to be no number whose index key isn't the one of
     * every number equal to it, a row's index test takes its own key alone: Oracle reads no index by a test of either of two
     * keys where a statement finds two nodes for each row, and joins every node of the label to the rows (#676).
     */
    @Test
    fun oracleTestsARowsOwnIndexKeyAloneWhereNoGivenItemIsLongMaxOrTheFloat2To63() {
        val indexed = GraphOptions("g", indexedProperties = setOf("T" to "k"))
        fun compiled(cypher: String, parameters: Map<String, Any?>) = when (val it = CypherCompiler.compile(Store.ORACLE, indexed, cypher, parameters)) {
            is Compiled -> it.sql
            else -> error("$cypher: $it")
        }
        val other = "WHEN '9223372036854775807' THEN 'd' || TO_CHAR(9223372036854775808D)"
        val rows = mapOf("rows" to listOf(mapOf("s" to "p1", "d" to 2L), mapOf("s" to 9.223372036854774E18, "d" to Long.MAX_VALUE - 1), mapOf("s" to "", "d" to true)))
        for (cypher in listOf(
            "UNWIND \$rows AS row MATCH (a:T {k: row.s}) RETURN a",
            "UNWIND \$rows AS row MATCH (a:T {k: row.s}) MATCH (b:T {k: row.d}) RETURN a, b",
            "UNWIND \$rows AS row WITH row AS r MATCH (a:T {k: r.s}) MATCH (b:T {k: r.d}) RETURN a, b",
            "UNWIND [1, 2.5, 'x'] AS k MATCH (a:T {k: k}) RETURN a",
        )) {
            val sql = compiled(cypher, rows)
            assertFalse(sql.contains(other), "$cypher\n$sql")
            assertTrue(sql.contains("== \"T\")') THEN CASE"), "$cypher\n$sql")
        }
        // Long max at one key leaves the other key's test alone.
        fun others(s: Any?, d: Any?) = Regex(Regex.escape(other)).findAll(
            compiled("UNWIND \$rows AS row MATCH (a:T {k: row.s}) MATCH (b:T {k: row.d}) RETURN a, b", mapOf("rows" to listOf(mapOf("s" to s, "d" to d)))),
        ).count()
        val one = others("p1", Long.MAX_VALUE)
        assertTrue(one > 0)
        assertEquals(2 * one, others(Long.MAX_VALUE, Long.MAX_VALUE))
    }

    /**
     * Where a label's property is indexed, a statement that finds a node by it (a MATCH, and a MERGE, which finds one before it
     * makes one) tests the index's key beside the comparison: not for Long max, whose key is not the float 2^63's, which Neo4j
     * finds equal to it, so a MERGE of the one would make a node beside the other's.
     */
    @Test
    fun oracleTestsNoIndexKeyOfLongMax() {
        val indexed = GraphOptions("g", indexedProperties = setOf("T" to "k"))
        fun compiled(cypher: String, g: Any) = (CypherCompiler.compile(Store.ORACLE, indexed, cypher, mapOf("g" to g)) as Compiled).sql
        for (cypher in listOf("MATCH (n:T {k: \$g}) RETURN n", "MERGE (n:T {k: \$g})", "MATCH (n:T) WHERE n.k = \$g RETURN n")) {
            val max = compiled(cypher, Long.MAX_VALUE)
            assertFalse(max.contains("_cyk_g"), max)
            // A write compares the two by their exact keys, which key the float 2^63 as Long max (exactOf).
            assertTrue(max.contains(", 'd' || TO_CHAR(9223372036854775808D)") || max.contains("THEN -1 ELSE 0 END"), max)
        }
        // Nor the float 2^63, which an index holds beside Long max by another key: the statement then reads no index (its hint).
        val float = compiled("MATCH (n:T {k: \$g}) RETURN n", 9223372036854775808.0)
        assertFalse(float.contains("OPT_PARAM"), float)
        assertTrue(compiled("MATCH (n:T {k: \$g}) RETURN n", twoTo60.toDouble()).contains("OPT_PARAM"))
        // The float 2^63 given as a 32-bit Float is the same value, and reads no index either (#687); any other Float keeps its test.
        for (cypher in listOf("MATCH (n:T {k: \$g}) RETURN n", "MERGE (n:T {k: \$g})", "MATCH (n:T) WHERE n.k = \$g RETURN n")) {
            val float32 = compiled(cypher, 9223372036854775808.0f)
            assertFalse(float32.contains("_cyk_g") || float32.contains("OPT_PARAM"), float32)
        }
        assertTrue(compiled("MATCH (n:T {k: \$g}) RETURN n", twoTo60.toFloat()).contains("OPT_PARAM"))
        assertTrue(compiled("MATCH (n:T {k: \$g}) RETURN n", 1.5f).contains("OPT_PARAM"))
        // Any other integer past 2^53 is the same key as the float of its value, where it has one, and keeps the index's test.
        assertTrue(compiled("MATCH (n:T {k: \$g}) RETURN n", twoTo60).contains("= \$_cyk_g"))
    }

    /** Oracle keys the float 2^63 as Long max is, -1, for `=` alone: Neo4j orders Long max first, though `=` finds the two equal. */
    @Test
    fun oracleKeysTheFloat2To63AsLongMaxForEqualityAlone() {
        val saturated = "= 9223372036854775808 THEN -1 ELSE 0 END"
        for (sql in listOf(
            oracle("MATCH (a:T), (b:T) WHERE a.k = b.k RETURN a"),
            oracle("MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m"),
        )) assertTrue(sql.contains(saturated), sql)
        val ordered = oracle("MATCH (a:T), (b:T) WHERE a.k < b.k RETURN a")
        assertFalse(ordered.contains("THEN -1"), ordered)
    }

    /** A value given that is Long max or the float 2^63 is equal to the other's index key too; any other has its own alone. */
    @Test
    fun oracleFindsLongMaxGivenByEitherKey() {
        val cypher = "MATCH (n:T) WHERE n.k = \$g RETURN n"
        val max = oracle(cypher, mapOf("g" to Long.MAX_VALUE))
        assertTrue(max.contains(", 'd' || TO_CHAR(9223372036854775808D)))"), max)
        val float = oracle(cypher, mapOf("g" to 9223372036854775808.0))
        assertTrue(float.contains(", '9223372036854775807'))"), float)
        for (g in listOf<Any>(twoTo60, twoTo60.toDouble(), Long.MIN_VALUE, -9223372036854775808.0)) {
            val sql = oracle(cypher, mapOf("g" to g))
            assertFalse(sql.contains("TO_CHAR(9223372036854775808D)") || sql.contains("'9223372036854775807'"), sql)
        }
    }
}
