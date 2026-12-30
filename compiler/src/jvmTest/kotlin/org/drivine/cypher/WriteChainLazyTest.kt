package org.drivine.cypher

import org.drivine.cypher.json.CypherEncoder
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.LongNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.json.TextNode
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#1013: in a statement that writes, each value a gathered test of a kind reads is bound by a
 * query of its own, which the test of the value made of it reads by name, but a `CASE` and a `coalesce()` are lazy, as in Neo4j:
 * a branch the row doesn't take, and an argument of `coalesce()` after one that isn't null, is never worked out, in the test as
 * in the value written. Each branch here is a `round()` by a precision read from the row of a value that fails as the row reads
 * it, `toUpper()` of an item that is a node (#932), nested so that each level's test reads the one below it by name: the one the
 * row reaches fails, before anything is written, and the one it doesn't never does, on SQLite, where it runs. Beneath a side of
 * `AND` or `OR`, and in a list comprehension's body, which Neo4j works out for no row the other side decides and no item, no part
 * is bound so: a test read for every row would work it out there.
 */
class WriteChainLazyTest {

    /** `round()` by `n.k` of `toFloat(size(…))` of [x], [depth] times, each level's test of its precision reading the level below it. */
    private fun nested(x: String, depth: Int = 3): String = (1 until depth).fold("round(toFloat(size($x)), n.k)") { e, _ -> "round(toFloat(size(toString($e))), n.k)" }

    private val node = "toUpper([n, 'x'][0])"
    private val case = "MATCH (n:T) SET n.r = round(CASE WHEN n.c THEN ${nested(node)} ELSE ${nested("n.s")} END, n.k) RETURN n.r AS r"
    private val coalesce = "MATCH (n:T) SET n.r = round(coalesce(${nested("n.t")}, ${nested(node)}), n.k) RETURN n.r AS r"

    private fun given(node: String, statement: String): String = SqliteStore().use { store ->
        store.rows("CREATE (:T $node)")
        store.run(statement).let { it + " " + store.run("MATCH (n:T) RETURN n.r AS r") }
    }

    @Test
    fun `a CASE's branch the row doesn't take never fails, though its test is bound by its own query`() {
        assertEquals("[3.0] [3.0]", given("{c: false, s: 'abc', k: 1}", case))
        // The branch the row takes fails, as Neo4j fails it, and writes nothing.
        given("{c: true, s: 'abc', k: 1}", case).let { assertTrue(it.startsWith("fails: ") && "toUpper() takes a text, not a node" in it && it.endsWith(" [null]"), it) }
        // A test of a kind in the branch taken fails, before anything is written.
        given("{c: false, s: 'abc', k: 'x'}", case).let { assertTrue(it.startsWith("fails: ") && it.endsWith(" [null]"), it) }
    }

    @Test
    fun `an argument of coalesce() after one that isn't null never fails, though its test is bound by its own query`() {
        assertEquals("[3.0] [3.0]", given("{t: 'abc', k: 1}", coalesce))
        // Reached where the one before it is null, it fails, as Neo4j fails it, and writes nothing.
        given("{k: 1}", coalesce).let { assertTrue(it.startsWith("fails: ") && "toUpper() takes a text, not a node" in it && it.endsWith(" [null]"), it) }
    }

    @Test
    fun `a side of AND or OR the other decides, and a list comprehension's body over no item, never fail`() {
        // Each value fails of its own where it is worked out; Neo4j 2026.11.0 works out none of these, so nothing fails.
        val props = "{c: true, s: 'abc', k: 1, l: [1, 2]}"
        listOf(
            "NOT n.c AND size(toString(${nested(node)})) > 0" to "[false]",
            "size(toString(${nested(node)})) > 0 AND NOT n.c" to "[false]",
            "n.c OR size(toString(${nested(node)})) > 0" to "[true]",
            "size([x IN n.l[2..] | CASE WHEN n.c THEN ${nested(node)} END])" to "[0]",
            "size([x IN n.l WHERE x > 5 | coalesce(n.t, ${nested(node)})])" to "[0]",
            "size([x IN n.l[2..] WHERE ${nested(node)} > 0])" to "[0]",
        ).forEach { (value, rows) -> assertEquals("$rows $rows", given(props, "MATCH (n:T) SET n.r = $value RETURN n.r AS r"), value) }
        // Worked out, it fails, and writes nothing.
        listOf("n.c AND size(toString(${nested(node)})) > 0", "size([x IN n.l | CASE WHEN n.c THEN ${nested(node)} END])").forEach { value ->
            given(props, "MATCH (n:T) SET n.r = $value RETURN n.r AS r").let { assertTrue(it.startsWith("fails: ") && "toUpper() takes a text, not a node" in it && it.endsWith(" [null]"), it) }
        }
    }

    /** A value of a host's own class, which [encoder] writes as the map `{"$failed": 1}`, as a host's mapper would write its fields. */
    private class Keyed

    /** A value of a host's own class that holds a text that begins with `$`, written by [encoder] as one text and another tree. */
    private class Priced

    /** As a library's encoder writes an object of the application's: its tree and its text, each with the key as the object names it. */
    private val encoder = object : CypherEncoder {
        override fun tree(value: Any?) = when (value) {
            is Keyed -> ObjectNode().apply { set<JsonNode>("\$failed", LongNode(1)) }
            is Priced -> ObjectNode().apply { set<JsonNode>("price", TextNode("\$5")); set<JsonNode>("by", TextNode("tree")) }
            else -> null
        }
        override fun text(value: Any?) = when (value) {
            is Keyed -> "{\"\$failed\": 1}"
            is Priced -> "{\"price\":\"\$5\",\"by\":\"text\"}"
            else -> null
        }
    }

    @Test
    fun `a host's value that is a map keyed as a CASE's failed branch is a map there, as a user's is`() {
        // A CASE's result whose test holds is the map `{"$failed": 1}` in its query (`caseChained`), told from any value by that key,
        // which a user's map holds with another `$` before it: so is one a host's encoder writes, or it would be taken for a failed
        // branch and fail the statement, where Neo4j writes it.
        val statement = "MATCH (n:T) SET n.r = keys([CASE WHEN n.c THEN [\$d, round(n.f, n.k)][toInteger(round(n.f, n.k)) - 1] ELSE {a: toUpper(n.s)} END][toInteger(round(n.f, n.k)) - 1]) " +
            "RETURN [n.r, \$d.`\$failed`, keys(\$d)] AS r"
        SqliteStore(encoder = encoder).use { store ->
            store.rows("CREATE (:T {c: true, s: 'abc', f: 1.5, k: 1})")
            assertEquals("[[[\"\$failed\"],1,[\"\$failed\"]]]", store.run(statement, mapOf("d" to Keyed())))
        }
        // The branch the row takes, failing, still fails.
        SqliteStore(encoder = encoder).use { store ->
            store.rows("CREATE (:T {c: false, s: 1, f: 1.5, k: 1})")
            store.run(statement, mapOf("d" to Keyed())).let { assertTrue(it.startsWith("fails: "), it) }
        }
        // Each store binds the key with another `$` before it, from the encoder's tree, or its text, as a user's map's; a text that
        // only begins with `$` is no key, and the encoder's text of it is bound as it was.
        listOf(SqliteCypherCompiler("g", encoder), PostgresCypherCompiler("g", encoder), OracleCypherCompiler("g", nullsEqualStored = true, eraStored = true, indexedProperties = emptySet(), encoder = encoder)).forEach { compiler ->
            val bound = compiler.compile("RETURN \$d AS r", mapOf("d" to Keyed())).parameters.values.joinToString()
            assertTrue("\"\$\$failed\"" in bound && "\"\$failed\"" !in bound, "${compiler::class.simpleName}: $bound")
        }
        assertEquals("{\"price\":\"\$5\",\"by\":\"text\"}", SqliteCypherCompiler("g", encoder).compile("RETURN \$d AS r", mapOf("d" to Priced())).parameters.values.joinToString())
    }

    @Test
    fun `each store's test reads each level once`() {
        // Each level's test read the level below it whole, as before #1013: the statement grew with the square of its depth.
        listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            listOf("n.s", node).forEach { x ->
                val lengths = (2..5).map { depth -> compiler.compile("MATCH (n:T) SET n.r = round(CASE WHEN n.c THEN ${nested(x, depth)} END, n.k)").sql.length }
                val increments = lengths.zipWithNext { a, b -> b - a }
                assertTrue(increments.last() < increments.first() * 3 / 2 + 200, "${compiler::class.simpleName}: $x: $lengths")
            }
        }
    }

    @Test
    fun `each level joined by an operator, a map's key or a slice reads the one below it once, and so does a side of XOR`() {
        // The joins `chainedIn` binds that NestingSizeTest's connectors don't reach: a negation, an arithmetic operator, a key of a
        // map written and an item of a slice, each between two levels of round() by a precision read from the row. And beneath a
        // side of XOR, whose value needs both sides, so it stays in the chain, as a side of AND or OR doesn't.
        val joins = mapOf<String, (String) -> String>(
            "negation" to { e -> "-$e" },
            "plus" to { e -> "$e + n.z" },
            "key" to { e -> "{v: $e}.v" },
            "slice" to { e -> "[$e, 1][0..1][0]" },
        )
        listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            fun grows(name: String, statement: (Int) -> String) {
                val lengths = (2..5).map { depth -> compiler.compile(statement(depth)).sql.length }
                val increments = lengths.zipWithNext { a, b -> b - a }
                assertTrue(increments.last() < increments.first() * 11 / 10 + 200, "${compiler::class.simpleName}: $name: $lengths")
            }
            joins.forEach { (name, join) ->
                grows(name) { depth -> "MATCH (n:T) SET n.r = " + (2..depth).fold("round(n.x, n.k)") { e, _ -> "round(${join(e)}, n.k)" } }
            }
            grows("XOR") { depth -> "MATCH (n:T) SET n.r = n.c XOR ${nested("n.s", depth)} > 0" }
        }
    }
}
