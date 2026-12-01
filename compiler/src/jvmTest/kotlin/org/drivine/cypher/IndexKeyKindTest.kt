package org.drivine.cypher

import org.drivine.cypher.oracle.OracleReads
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A map, a node or a relationship read by a number key, or a list read by a key that is no integer, is refused as the statement
 * compiles where both kinds are known, a parameter's by its value (drivine4j#698). Where only the row tells, it is null: Neo4j
 * fails it, but only for a row its other conditions leave, and a SQL engine orders conditions as it likes, so a failure as the
 * statement runs failed statements Neo4j runs (drivine-cypher-spec#458). What each store gives is the spec's, in `queries.yaml`
 * and `writes.yaml`: this is what each store is given, and what SQLite gives in memory.
 */
class IndexKeyKindTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private fun each(cypher: String, parameters: Map<String, Any?> = emptyMap(), check: (String) -> Unit) = compilers.forEach { compiler ->
        val sql = compiler.compile(cypher, parameters).sql
        runCatching { check(sql) }.onFailure { throw AssertionError("${compiler::class.simpleName}, $cypher: $sql", it) }
    }

    private fun refused(cypher: String, parameters: Map<String, Any?> = emptyMap()) = compilers.forEach { compiler ->
        val message = assertThrows<CompilerException>(cypher) { compiler.compile(cypher, parameters) }.message!!
        assertTrue(message.contains(" is indexed by "), "$cypher: $message")
    }

    /** What [cypher] gives on SQLite in memory: its rows' first values as JSON text, or `fails` and the message. */
    private fun sqlite(cypher: String): String = SqliteHost.connection().use { c ->
        runCatching {
            c.createStatement().use { s ->
                s.executeQuery(SqliteCypherCompiler("g").compile(cypher).sql).use { r -> generateSequence { if (r.next()) r.getString(1) ?: "null" else null }.toList().toString() }
            }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    @Test
    fun `a node, a relationship or a map given read by a number, and a list given by a text, are refused`() {
        refused("MATCH (p:Person) RETURN p[\$k]", mapOf("k" to 0))
        refused("MATCH (p:Person) WITH p, 0 AS k RETURN p[k]")
        refused("MATCH ()-[r]->() WITH r, 0 AS k RETURN r[k]")
        refused("RETURN \$m[0]", mapOf("m" to mapOf("a" to 1)))
        refused("RETURN \$l[\$k]", mapOf("l" to listOf(1), "k" to "a"))
    }

    @Test
    fun `a parameter a WITH carries is of its value's kind, but for a float, which Neo4j fails only as a row is read`() {
        val carried = "WITH \$s AS s, \$k AS k RETURN s[k]"
        for (k in listOf(0, true, listOf(1), mapOf("a" to 1))) refused(carried, mapOf("s" to mapOf("a" to 1), "k" to k))
        for (k in listOf("a", true, listOf(1), mapOf("a" to 1))) {
            refused(carried, mapOf("s" to listOf(1), "k" to k))
            refused("WITH \$s AS s WITH s AS t, 1 AS one RETURN t[\$k]", mapOf("s" to listOf(1), "k" to k))
            refused("WITH \$s AS s, \$k AS k WITH * RETURN s[k]", mapOf("s" to listOf(1), "k" to k))
        }
        refused("WITH \$s AS x RETURN x.a, x[0]", mapOf("s" to mapOf("a" to 1)))
        refused("WITH \$s AS s MATCH (n:NoSuch) WITH s, count(n) AS c RETURN s[\$k]", mapOf("s" to mapOf("a" to 1), "k" to 0))
        refused("WITH \$k AS k MATCH (n:NoSuch) RETURN n[k]", mapOf("k" to 0))
        refused("WITH \$k AS k MATCH (n:NoSuch) WITH collect(n) AS l, k RETURN l[k]", mapOf("k" to "a"))
        // One carried that is no list or map isn't indexed, whatever the key.
        for (s in listOf(1, "a", true)) for (key in listOf("'a'", "0")) compilers.forEach { compiler ->
            val message = assertThrows<CompilerException> { compiler.compile("WITH \$s AS s RETURN s[$key]", mapOf("s" to s)) }.message!!
            assertTrue(message.endsWith(" is not a list or a map, and is indexed as one, as in Neo4j."), message)
        }
        // An item unwound from a parameter Neo4j types as it runs.
        each("UNWIND \$s AS x WITH x AS y RETURN y[0]", mapOf("s" to listOf(mapOf("a" to 1)))) {}
        each("UNWIND \$s AS x RETURN x[\$k]", mapOf("s" to listOf(listOf(1)), "k" to "a")) {}
        // A name taken again after a query is compiled to be measured is another variable's.
        val twice = "MATCH (n) RETURN COUNT { MATCH (q) WITH q.z AS x WHERE x[0] = 1 RETURN x } AS b, max(n.y) + COUNT { MATCH (q), (r), (s) WITH \$s AS x RETURN x } AS a"
        each(twice, mapOf("s" to mapOf("a" to 1))) {}
        for (k in listOf(1.5, null)) listOf(listOf(1), mapOf("a" to 1), null).forEach { s -> each(carried, mapOf("s" to s, "k" to k)) {} }
        // Nor one given directly, nor one it carries that is indexed.
        for (cypher in listOf("RETURN \$l[\$f]", "MATCH (n) RETURN n[\$f]", "MATCH (n) WITH collect(n) AS l MATCH (m:NoSuch) RETURN l[\$f]", "WITH \$f AS f MATCH (n) RETURN f[0], f[n.k]", "MATCH (n:NoSuch) RETURN \$f[0], \$f[n.k], \$f['a'], \$f[\$f]")) {
            each(cypher, mapOf("l" to listOf(1), "f" to 1.5)) {}
        }
        each(carried, mapOf("s" to listOf(1), "k" to 0)) {}
        each(carried, mapOf("s" to mapOf("a" to 1), "k" to "a")) {}
    }

    @Test
    fun `a list of nodes or relationships read by a key known to be no integer is refused, as Neo4j refuses it when it plans`() {
        for (key in listOf("'a'", "1.5", "true", "[1]", "{a: 1}")) {
            refused("MATCH (n:Person) WITH collect(n) AS l, $key AS k RETURN l[k]")
            refused("MATCH (n:Person) WITH collect(n) AS l UNWIND [$key] AS k RETURN l[k]")
            refused("MATCH ()-[r]->() WITH collect(r) AS l UNWIND [$key] AS k RETURN l[k]")
        }
        refused("MATCH (n:Person) WITH collect(n) AS l RETURN l[\$k]", mapOf("k" to "a"))
        listOf("MATCH (n:Person) WITH collect(n) AS l RETURN l[0]" to null, "MATCH (n:Person) WITH collect(n) AS l, 1 AS k RETURN l[k]" to null,
            "MATCH (n:Person) WITH collect(n) AS l RETURN l[\$k]" to 1, "MATCH (n:Person) WITH collect(n) AS l RETURN l[\$k]" to null,
            "MATCH (n:Person) WITH collect(n) AS l UNWIND ['a', 0] AS k RETURN l[k]" to null,
        ).forEach { (cypher, k) -> each(cypher, mapOf("k" to k)) {} }
    }

    @Test
    fun `no store's SQL of a key whose kind only the row tells can fail by name`() {
        for (cypher in listOf(
            "MATCH (n) UNWIND [0, 'a'] AS k RETURN n.x[k]",
            "MATCH (n) RETURN n.x[n.k], n.x[0]",
            "MATCH (n) UNWIND [0, 'a'] AS k RETURN n[k]",
            "MATCH ()-[n]->() UNWIND [0, 'a'] AS k RETURN n[k]",
            "MATCH (n) WHERE [1, 2, 3][n.k] = 1 AND {i: 1}[n.k] = 1 RETURN n",
            "WITH split(\$s, ',') AS l UNWIND [0, 'a'] AS k RETURN l[k]",
            "MATCH (n) WITH collect(n) AS l UNWIND ['a', 0] AS k RETURN l[k]",
            "MATCH (n) UNWIND [0, 'a'] AS k RETURN n.x[0][k], n.x[0..1][k]",
        )) each(cypher, mapOf("s" to "a,b")) { assertFalse("as in Neo4j" in it) }
    }

    @Test
    fun `Postgres reads a list at a number only the row tells by a path, and a value that may be a map by a tested cast`() {
        val postgres = PostgresCypherCompiler("g")
        for (cypher in listOf("MATCH (n) RETURN n.x[n.k]", "MATCH (n) WITH collect(n) AS l UNWIND [0, 'a'] AS k RETURN l[k]", "MATCH (n) RETURN n.x[\$big]", "UNWIND [0, 'a'] AS k RETURN [1, 2][k]")) {
            val sql = postgres.compile(cypher, mapOf("big" to 9999999999)).sql
            assertTrue("#> ARRAY[" in sql, "$cypher: $sql")
            assertFalse("AS int)" in sql || "{1,9}" in sql, "$cypher: $sql")
        }
        // An item taken out of another value is read untested: a map of the key '0' isn't read by it.
        for (cypher in listOf("MATCH (n) RETURN n.x[0][n.k]", "MATCH (n) RETURN n.x[0][\$big]")) {
            val sql = postgres.compile(cypher, mapOf("big" to 9999999999)).sql
            assertFalse("#> ARRAY[" in sql, "$cypher: $sql")
            assertTrue("{1,9}" in sql, "$cypher: $sql")
        }
        // An integer past an int, whatever reads it: a list of nodes, a list's identity, or a variable or a sum known to be an integer.
        for (cypher in listOf(
            "MATCH (n) WITH collect(n) AS l RETURN l[\$big]", "MATCH (n) WITH n, [n, 1] AS l RETURN l[\$big] = n", "MATCH (n) WITH n, [n, 1] AS l RETURN l[\$f] = n",
            "MATCH (n) WITH n, 9999999999 AS k RETURN n.x[k]", "MATCH (n) RETURN n.x[9999999999 + 1]",
        )) postgres.compile(cypher, mapOf("big" to 9999999999, "f" to 1.5)).sql.let { assertFalse("-> CAST(" in it, "$cypher: $it") }
        // A text of digits isn't read as the number of them.
        postgres.compile("MATCH (n) WITH collect(n) AS l MATCH (m) RETURN l[m.k]").sql.let { assertTrue("jsonb_typeof" in it.substringBefore("#> ARRAY[").takeLast(120), it) }
        // An integer given is tested by nothing.
        assertFalse("{1,9}" in postgres.compile("MATCH (n) RETURN n.x[1], n.x[\$k]", mapOf("k" to 1)).sql)
    }

    @Test
    fun `a key of another kind is null as the statement runs`() {
        for ((cypher, expected) in listOf(
            "UNWIND [0, 'a'] AS k WITH {a: 1} AS m, k RETURN m[k]" to "[null, 1]",
            "UNWIND ['a', 1] AS k WITH [10, 20] AS l, k RETURN l[k]" to "[null, 20]",
            "UNWIND [1.7, 1, true, [1], {a: 1}, null, -1] AS k RETURN [10, 20][k]" to "[null, 20, null, null, null, null, 20]",
            "UNWIND [{a: 1}, [5]] AS m RETURN m[0]" to "[null, 5]",
            "UNWIND [{a: 1}, [5]] AS m UNWIND [0, 'a'] AS k RETURN m[k]" to "[null, 1, 5, null]",
            "UNWIND [5, 'x', true, [7]] AS m RETURN m[0]" to "[null, null, null, 7]",
            "UNWIND [0, 1.0] AS k WITH k, [{`0`: 'z'}] AS l RETURN l[0][k]" to "[null, null]",
            "UNWIND [9999999999, -9999999999, 0] AS k RETURN [10, 20][k]" to "[null, null, 10]",
            "UNWIND [4294967296, -4294967295, 0] AS k RETURN [10, 20][k]" to "[null, null, 10]",
            "UNWIND [{k: 'l', i: 0}, {k: 't', i: 'z'}] AS m WITH m WHERE m.k IN ['l'] AND [1, 2][m.i] = 1 RETURN m.i" to "[0]",
        )) assertEquals(expected, sqlite(cypher), cypher)
    }

    @Test
    fun `Oracle reads every entry on the CLOB route`() {
        val oracle = OracleCypherCompiler("g")
        listOf("MATCH (n:Doc) UNWIND ['long', 0] AS k RETURN n.x[k]", "MATCH (n:Doc) WITH n {.*} AS m UNWIND ['long', 0] AS k RETURN m[k]").forEach { cypher ->
            val sql = oracle.compile(cypher).sql
            assertEquals(emptyList(), OracleReads.unsafe(sql).map { "${it.source} ${it.path}" }, sql)
        }
    }
}
