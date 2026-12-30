package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A range over a node's property is read from its SQLite range index, and ordered by it where the condition fixes the
 * property's kind, so keyset paging reads a page, not the label (liberation-data/drivine-cypher-spec#917); and each answer
 * is the one a scan gives: writes.yaml's "Ranges and orders of a property of every kind", with the index and without.
 */
class IndexedRangeTest {

    private val cases = ObjectMapper(YAMLFactory()).readTree(File("../writes.yaml"))["cases"]
    private val json = ObjectMapper()

    /** writes.yaml's case of [name]. */
    private fun case(name: String) = cases.first { it["name"].asText() == name }

    /** The [case]'s steps on [store], each step's rows as JSON, as the store gives them. */
    private fun rows(store: SqliteStore, case: com.fasterxml.jackson.databind.JsonNode): List<String> = case["steps"].map { step ->
        val parameters = step["parameters"]?.let { json.convertValue(it, Map::class.java) as Map<String, Any?> } ?: emptyMap()
        store.rows(step["cypher"].asText(), parameters).toString()
    }

    private fun expected(case: com.fasterxml.jackson.databind.JsonNode): List<String> = case["steps"].map { step -> step["rows"].map { json.writeValueAsString(it) }.toString() }

    @Test
    fun `each step gives Neo4j's rows, with the range index and without it`() {
        for (name in listOf("Ranges and orders of a property of every kind", "Prefixes and lists of a property of every kind")) {
            val case = case(name)
            assertEquals(expected(case), SqliteStore().use { rows(it, case) }, "$name, without the index")
            assertEquals(expected(case), SqliteStore().use { it.rangeIndex("CyWrite", "k"); rows(it, case) }, "$name, with the index")
        }
    }

    /** SQLite's plan for [cypher] over 2,000 nodes of `Msg` with range indexes on `id` and `n`, its lines joined. */
    private fun plan(cypher: String, parameters: Map<String, Any?>): String = SqliteStore().use { store ->
        store.run("UNWIND range(1, 2000) AS i CREATE (:Msg {id: 'm' + toString(1000000 + i), n: i})")
        store.rangeIndex("Msg", "id")
        store.rangeIndex("Msg", "n")
        store.execute("ANALYZE")
        val compiled = SqliteCypherCompiler(SqliteStore.GRAPH).compile(cypher, parameters)
        store.select("EXPLAIN QUERY PLAN ${compiled.sql}", compiled.parameters).joinToString(" / ") { it.last().toString() }
    }

    /**
     * With no `sqlite_stat1`, SQLite guesses a term's narrowing from the index's shape: a range's index test, a class and a
     * range over its key, it took to narrow more than four equalities a composite index answers, and read nearly every node of
     * the label for each account and span (liberation-data/drivine-cypher-spec#972). Marked as leaving out few rows, the
     * equalities' index is read, and a range alone is still read from its own.
     */
    @Test
    fun `a range beside equalities a composite index answers leaves the read to that index, with no statistics`() {
        SqliteStore().use { store ->
            store.run("UNWIND range(0, 5999) AS i CREATE (:Attachment {account: 'a' + toString(i % 5), timeSpan: i / 40, at: i})")
            store.rangeIndex("Attachment", "account", "timeSpan")
            store.rangeIndex("Attachment", "at")
            fun plan(cypher: String, parameters: Map<String, Any?>) = SqliteCypherCompiler(SqliteStore.GRAPH).compile(cypher, parameters)
                .let { compiled -> store.select("EXPLAIN QUERY PLAN ${compiled.sql}", compiled.parameters).joinToString(" / ") { it.last().toString() } }
            val both = "UNWIND \$accounts AS account UNWIND \$spans AS span MATCH (a:Attachment {account: account, timeSpan: span}) WHERE a.at >= \$since RETURN count(a)"
            val parameters = mapOf("accounts" to (0..4).map { "a$it" }, "spans" to (0..149).toList(), "since" to Long.MIN_VALUE)
            val plan = plan(both, parameters)
            assertTrue(Regex("USING INDEX g_ix2_AttachmentaccounttimeSpan\\w+ \\(<expr>=\\? AND <expr>=\\? AND <expr>=\\? AND <expr>=\\?\\)").containsMatchIn(plan), plan)
            assertEquals(listOf("6000"), store.rows(both, parameters))
            // An item read by a key so long its value is bound is compared beside the index, not within a subquery (#358).
            val long = "span" + "x".repeat(220)
            val bound = "UNWIND \$rows AS row MATCH (a:Attachment {account: row.account, timeSpan: row.$long}) WHERE a.at >= \$since RETURN count(a)"
            val rows = mapOf("rows" to (0..4).flatMap { a -> (0..149).map { s -> mapOf("account" to "a$a", long to s) } }, "since" to Long.MIN_VALUE)
            val boundPlan = plan(bound, rows)
            assertTrue(Regex("USING INDEX g_ix2_AttachmentaccounttimeSpan\\w+ \\(<expr>=\\? AND <expr>=\\? AND <expr>=\\? AND <expr>=\\?\\)").containsMatchIn(boundPlan), boundPlan)
            assertEquals(listOf("6000"), store.rows(bound, rows))
            val alone = plan("MATCH (a:Attachment) WHERE a.at >= \$since RETURN a.at ORDER BY a.at LIMIT 5", mapOf("since" to 5990))
            assertTrue(Regex("SEARCH \\w+ USING (COVERING )?INDEX g_ix2_Attachmentat\\w+ \\(<expr>=\\? AND <expr>>\\?\\)").containsMatchIn(alone), alone)
            assertFalse("TEMP B-TREE" in alone, alone)
        }
    }

    /**
     * The equality's index test takes the item's own key alone only where no item given is Long max or the float 2^63, which
     * Neo4j finds equal and SQLite keys apart: where one is, the test still takes in both, so the node holding the other is
     * found (liberation-data/drivine-cypher-spec#972).
     */
    @Test
    fun `a given list holding Long max or the float 2^63 still finds the node holding the other`() {
        // The timeSpan key's test of the item's key and its pair's.
        val PAIRED = "\$.\"timeSpan\"') IN ("
        SqliteStore().use { store ->
            store.run("CREATE (:Attachment {account: 'a', timeSpan: \$long, at: 1}), (:Attachment {account: 'b', timeSpan: \$float, at: 1})",
                mapOf("long" to Long.MAX_VALUE, "float" to 9.223372036854775807E18))
            store.rangeIndex("Attachment", "account", "timeSpan")
            store.rangeIndex("Attachment", "at")
            val cypher = "UNWIND \$spans AS span MATCH (a:Attachment {account: \$account, timeSpan: span}) WHERE a.at >= 0 RETURN a.account"
            for ((account, span) in listOf("a" to 9.223372036854775807E18, "b" to Long.MAX_VALUE)) {
                val parameters = mapOf("account" to account, "spans" to listOf(1, span))
                assertTrue(PAIRED in SqliteCypherCompiler(SqliteStore.GRAPH).compile(cypher, parameters).sql, "$span")
                assertEquals(listOf("\"$account\""), store.rows(cypher, parameters), "$span")
            }
            val plain = SqliteCypherCompiler(SqliteStore.GRAPH).compile(cypher, mapOf("account" to "a", "spans" to listOf(1, 2))).sql
            assertFalse(PAIRED in plain, plain)
            assertTrue("\$.\"timeSpan\"') = " in plain, plain)
        }
    }

    /**
     * `IN` a list of no item but null finds nothing, so its index test is false and the store reads no node, on SQLite and on
     * Oracle, where it got no index test and read every node of the label to find none (drivine-cypher-spec#1025).
     */
    @Test
    @OptIn(org.drivine.DrivineInternalApi::class)
    fun `IN an empty list or one of nulls reads no node`() {
        val cypher = "MATCH (n:Msg) WHERE n.id IN \$l RETURN n.id"
        for (list in listOf(emptyList<Any?>(), listOf(null), listOf(null, null))) {
            val parameters = mapOf("l" to list)
            assertTrue("(0 AND " in SqliteCypherCompiler(SqliteStore.GRAPH).compile(cypher, parameters).sql, "$list")
            assertTrue("(1 = 0 AND " in org.drivine.cypher.sql.OracleCypherCompiler(SqliteStore.GRAPH).compile(cypher, parameters).sql, "$list")
            SqliteStore().use { store ->
                store.run("UNWIND range(1, 20) AS i CREATE (:Msg {id: 'm' + toString(i)})")
                assertEquals(emptyList(), store.rows(cypher, parameters), "$list")
            }
        }
        // Where a row is kept, or a value given, as Neo4j gives them: x IN [] is false, x IN [null] null.
        SqliteStore().use { store ->
            store.run("UNWIND range(1, 3) AS i CREATE (:Msg {id: 'm' + toString(i)})")
            store.rangeIndex("Msg", "id")
            for ((cypher, rows) in listOf(
                "OPTIONAL MATCH (n:Msg) WHERE n.id IN \$l RETURN n.id" to (listOf("null") to listOf("null")),
                "MATCH (n:Msg {id: 'm1'}) RETURN n.id IN \$l" to (listOf("false") to listOf("null")),
                "MATCH (n:Msg) WHERE none(x IN [1] WHERE n.id IN \$l) RETURN count(n)" to (listOf("3") to listOf("0")),
            )) {
                assertEquals(rows.first, store.rows(cypher, mapOf("l" to emptyList<Any?>())), "$cypher, []")
                assertEquals(rows.second, store.rows(cypher, mapOf("l" to listOf(null))), "$cypher, [null]")
            }
        }
        // A fragment's condition, as the object manager writes one, has the false test too.
        val node = mapOf("n" to org.drivine.cypher.sql.FragmentVariable.Node("n_", listOf("Msg")))
        assertTrue(SqliteCypherCompiler(SqliteStore.GRAPH).condition("n.id IN \$l", node, mapOf("l" to emptyList<Any?>())).terms.single().startsWith("(0 AND "))
        // Under NOT it is no conjunct the row must pass, so it has no index test, and every node is not in the list.
        assertFalse("(0 AND " in SqliteCypherCompiler(SqliteStore.GRAPH).compile("MATCH (n:Msg) WHERE NOT n.id IN \$l RETURN n.id", mapOf("l" to emptyList<Any?>())).sql)
    }

    @Test
    fun `a range is read from the index, and ordered by it where the condition fixes the property's kind`() {
        for ((cypher, parameters) in listOf(
            "MATCH (n:Msg) WHERE n.id > \$v RETURN n.id ORDER BY n.id LIMIT 500" to mapOf("v" to "m1001000"),
            "MATCH (n:Msg) WHERE \$v < n.id RETURN n ORDER BY n.id DESC LIMIT 5" to mapOf("v" to "m1001000"),
            "MATCH (n:Msg) WHERE n.n >= \$lo AND n.n < \$hi RETURN n.id ORDER BY n.n" to mapOf("lo" to 10, "hi" to 20),
            "MATCH (n:Msg) WHERE n.id STARTS WITH \$p RETURN n.id ORDER BY n.id LIMIT 5" to mapOf("p" to "m10010"),
            "MATCH (n:Msg) WHERE n.id > 'm1001000' RETURN n {.id} ORDER BY n.id SKIP 5 LIMIT 5" to emptyMap(),
            "MATCH (n:Msg) WHERE n.n > 5 AND n.id < \$v RETURN n.id ORDER BY n.id" to mapOf("v" to "m1000100"),
        )) {
            val plan = plan(cypher, parameters)
            assertTrue(Regex("SEARCH n1 USING INDEX g_ix2_Msg\\w+ \\(<expr>=\\? AND <expr>[<>]\\?").containsMatchIn(plan), "$cypher: $plan")
            assertFalse("TEMP B-TREE" in plan, "$cypher: $plan")
        }
    }

    @Test
    fun `under OR or NOT, or with no condition, the order is not the index's, and a range under OR is not read from it`() {
        assertTrue("SCAN n1" in plan("MATCH (n:Msg) WHERE n.n > 5 OR n.id = 'x' RETURN n.id", emptyMap()))
        assertTrue("TEMP B-TREE FOR ORDER BY" in plan("MATCH (n:Msg) RETURN n.id ORDER BY n.id LIMIT 5", emptyMap()))
        assertTrue("TEMP B-TREE FOR ORDER BY" in plan("MATCH (n:Msg) WHERE NOT n.id > \$v RETURN n.id ORDER BY n.id LIMIT 5", mapOf("v" to "m")))
        // An OPTIONAL MATCH's condition fixes no kind of the rows it passes: one it finds nothing for has the property null.
        assertTrue("TEMP B-TREE FOR ORDER BY" in plan("MATCH (m:Msg {id: 'm1000001'}) OPTIONAL MATCH (n:Msg) WHERE n.id > \$v RETURN n.id ORDER BY n.id LIMIT 5", mapOf("v" to "m1001000")))
    }

    @Test
    fun `a range with a temporal value, a truth value or NaN given has no index test`() {
        for ((cypher, parameters) in listOf(
            "MATCH (n:Msg) WHERE n.n > \$d RETURN n.id" to mapOf("d" to mapOf("\$temporal" to "DATE", "text" to "2020-01-01")),
            "MATCH (n:Msg) WHERE n.n > date('2020-01-01') RETURN n.id" to emptyMap(),
            "MATCH (n:Msg) WHERE n.n > true RETURN n.id" to emptyMap(),
            "MATCH (n:Msg) WHERE n.n > \$x RETURN n.id" to mapOf("x" to Double.NaN),
        )) {
            val sql = SqliteCypherCompiler(SqliteStore.GRAPH).compile(cypher, parameters).sql
            assertFalse("= 'number'" in sql || "= 'text'" in sql, "$cypher: $sql")
        }
    }

    /** Each operator with the given value on its left keeps the rows it keeps on the right, flipped, at the bound too. */
    @Test
    fun `a range with the given value on the left is the flipped range`() {
        val create = "CREATE (:T {id: 'a', k: 'a'}), (:T {id: 'b', k: 'b'}), (:T {id: 'c', k: 'c'}), (:T {id: 'i1', k: 1}), (:T {id: 'i2', k: 2}), (:T {id: 'i3', k: 3})"
        for ((operator, flipped) in listOf("<" to ">", ">" to "<", "<=" to ">=", ">=" to "<=")) for (v in listOf("b", 2)) {
            val left = "MATCH (n:T) WHERE \$v $operator n.k RETURN n.id ORDER BY n.id"
            val right = "MATCH (n:T) WHERE n.k $flipped \$v RETURN n.id ORDER BY n.id"
            for (indexed in listOf(false, true)) SqliteStore().use { store ->
                store.run(create)
                if (indexed) store.rangeIndex("T", "k")
                assertEquals(store.run(right, mapOf("v" to v)), store.run(left, mapOf("v" to v)), "$left, v: $v, indexed: $indexed")
            }
        }
    }

    /**
     * A property pinned by a range and then written, or read past a `WITH`, a `CALL` or a `UNION`, is ordered as Cypher orders
     * it, the index's order taken only where the rows still hold one class: each step's rows with the range index and without.
     */
    @Test
    fun `an order after a write, a WITH or a UNION is Cypher's`() {
        val create = "CREATE (:T {id: 'i1', k: 1}), (:T {id: 'i2', k: 2}), (:T {id: 'f15', k: 1.5}), (:T {id: 'sa', k: 'a'}), (:T {id: 'sB', k: 'B'}), " +
            "(:T {id: 'sb', k: 'b'}), (:T {id: 't', k: true}), (:T {id: 'd', k: date('2024-01-01')}), (:T {id: 'none'})"
        for ((cypher, rows) in listOf(
            // A text, then a number, then null, as Cypher orders values of each kind.
            "MATCH (n:T) WHERE n.k > '' SET n.k = CASE n.id WHEN 'sa' THEN 5 WHEN 'sb' THEN null ELSE n.k END RETURN n.id ORDER BY n.k" to "[\"sB\", \"sa\", \"sb\"]",
            "MATCH (n:T) WHERE n.k > 1 SET n.k = toString(n.k) RETURN n.id ORDER BY n.k" to "[\"f15\", \"i2\"]",
            "MATCH (n:T) WHERE n.k > 'a' WITH n WHERE n.id <> 'sb' RETURN n.id ORDER BY n.k" to "[]",
            "MATCH (n:T) WHERE n.k > 'B' WITH n ORDER BY n.k DESC SKIP 1 LIMIT 1 RETURN n.id" to "[\"sa\"]",
            "CALL { MATCH (n:T) WHERE n.k > 'a' RETURN n UNION MATCH (n:T) WHERE n.k > 1 RETURN n } RETURN n.id ORDER BY n.k" to "[\"sb\", \"f15\", \"i2\"]",
        )) for (indexed in listOf(false, true)) SqliteStore().use { store ->
            store.run(create)
            if (indexed) store.rangeIndex("T", "k")
            assertEquals(rows, store.run(cypher), "$cypher, indexed: $indexed")
        }
    }

    /**
     * A stored infinity is a number the range index holds, so a range keeps it; and a range within a subquery, a comprehension,
     * a `CALL` or an `OPTIONAL MATCH` pins no kind of the outer rows, which are ordered as Cypher orders them.
     */
    @Test
    fun `a stored infinity is in a range, and a range within a subquery leaves the outer order Cypher's`() {
        val create = "CREATE (:T {id: 'i1', k: 1}), (:T {id: 'i2', k: 2}), (:T {id: 'f15', k: 1.5}), (:T {id: 'sa', k: 'a'}), (:T {id: 'sB', k: 'B'}), " +
            "(:T {id: 'sb', k: 'b'}), (:T {id: 't', k: true}), (:T {id: 'd', k: date('2024-01-01')}), (:T {id: 'none'}), (:T {id: 'inf', k: \$inf}), (:T {id: 'ninf', k: \$ninf})"
        val all = "[\"d\", \"sB\", \"sa\", \"sb\", \"t\", \"ninf\", \"i1\", \"f15\", \"i2\", \"inf\", \"none\"]"
        for ((cypher, rows) in listOf(
            "MATCH (n:T) WHERE n.k > 1 RETURN n.id ORDER BY n.k" to "[\"f15\", \"i2\", \"inf\"]",
            "MATCH (n:T) WHERE n.k < \$v RETURN n.id ORDER BY n.k DESC" to "[\"f15\", \"i1\", \"ninf\"]",
            "MATCH (n:T) WHERE COUNT { MATCH (n) WHERE n.k > 1 } >= 0 RETURN n.id ORDER BY n.k" to all,
            "MATCH (n:T) WHERE size([x IN [n] WHERE x.k > 1]) >= 0 RETURN n.id ORDER BY n.k" to all,
            "MATCH (n:T) CALL { WITH n MATCH (n) WHERE n.k > 1 RETURN count(*) AS c } RETURN n.id ORDER BY n.k" to all,
            "MATCH (n:T) OPTIONAL MATCH (n) WHERE n.k > 1 RETURN n.id ORDER BY n.k" to all,
        )) for (indexed in listOf(false, true)) SqliteStore().use { store ->
            store.rows(create, mapOf("inf" to Double.POSITIVE_INFINITY, "ninf" to Double.NEGATIVE_INFINITY))
            if (indexed) store.rangeIndex("T", "k")
            assertEquals(rows, store.run(cypher, mapOf("v" to 2)), "$cypher, indexed: $indexed")
        }
    }

    @Test
    fun `IN a list given of one kind is read from the index, and one of two kinds, of a list or map, or under NOT, is not`() {
        val plan = plan("MATCH (n:Msg) WHERE n.id IN \$ids RETURN n.id", mapOf("ids" to listOf("m1000005", "m1000007", null)))
        assertTrue(Regex("SEARCH n1 USING INDEX g_ix2_Msgid\\w+ \\(<expr>=\\? AND <expr>=\\?\\)").containsMatchIn(plan), plan)
        assertTrue("SCAN n1" in plan("MATCH (n:Msg) WHERE n.id IN \$ids RETURN n.id", mapOf("ids" to listOf("m1000005", listOf(1)))))
        // A list of texts and numbers both: SQLite answers no test of two classes from the index.
        assertTrue("SCAN n1" in plan("MATCH (n:Msg) WHERE n.id IN \$ids RETURN n.id", mapOf("ids" to listOf("m1000005", 7))))
        assertTrue(Regex("SEARCH n1 USING INDEX g_ix2_Msgn\\w+").containsMatchIn(plan("MATCH (n:Msg) WHERE n.n IN \$ns RETURN n.id", mapOf("ns" to listOf(5, 7.0, 9223372036854775807L)))))
        assertTrue("SCAN n1" in plan("MATCH (n:Msg) WHERE NOT n.id IN \$ids RETURN n.id", mapOf("ids" to listOf("m1000005"))))
        assertTrue("SCAN n1" in plan("MATCH (n:Msg) WHERE NOT n.id STARTS WITH \$p RETURN n.id", mapOf("p" to "m1")))
    }

    /**
     * STARTS WITH and IN, read from the index, keep each row the comparison alone keeps (its test within `coalesce`, which has
     * no index test): a prefix with a NUL, which no SQL text literal holds, or ending in U+FFFF, U+D7FF or a lone surrogate, which
     * a host writes as one replacement for any; an integer and a float past 2^53, Long max and the float 2^63, which `=` finds
     * equal, 2^63 as a 32-bit float too, -0.0, a truth value, a list past the SQL's length.
     */
    @Test
    fun `STARTS WITH and IN read from the index keep each row the comparison keeps`() {
        val values = mapOf(
            "nul0" to "\u0000a", "nul1" to "a\u0000b", "affff" to "a\uFFFFx", "d7ff" to "\uD7FFx", "e000" to "\uE000", "lone" to "\uD800x", "lonec" to "\uDC00",
            "i53" to 9007199254740993L, "f53" to 9007199254740992.0, "big" to Long.MAX_VALUE, "bigf" to 9.223372036854775808E18, "z" to 0L, "nz" to -0.0, "t" to true, "f" to false, "i1" to 1L, "f15" to 1.5,
        )
        val create = "CREATE " + values.keys.joinToString(", ") { "(:T {id: '$it', k: \$$it})" }
        for ((operator, given) in listOf<Pair<String, Any>>(
            "STARTS WITH" to "\u0000a", "STARTS WITH" to "a\u0000", "STARTS WITH" to "a\uFFFF", "STARTS WITH" to "\uD7FF",
            "STARTS WITH" to "\uD800", "STARTS WITH" to "\uDBFF", "STARTS WITH" to "\uDC00", "STARTS WITH" to "\uDFFF",
            "IN" to listOf(9007199254740992.0), "IN" to listOf(9007199254740993L), "IN" to listOf(-0.0), "IN" to listOf(Long.MAX_VALUE), "IN" to listOf(9.223372036854775808E18), "IN" to listOf(9.223372E18f), "IN" to listOf(false, null),
            "IN" to listOf(1, 1.5), "IN" to listOf("\u0000a", "a\u0000b"), "IN" to (1..3000).map { "x$it" } + "a\uFFFFx",
        )) SqliteStore().use { store ->
            store.rows(create, values)
            store.rangeIndex("T", "k")
            val bare = store.run("MATCH (n:T) WHERE coalesce(n.k $operator \$v, false) RETURN n.id ORDER BY n.id", mapOf("v" to given))
            assertEquals(bare, store.run("MATCH (n:T) WHERE n.k $operator \$v RETURN n.id ORDER BY n.id", mapOf("v" to given)), "$operator $given")
        }
    }
}
