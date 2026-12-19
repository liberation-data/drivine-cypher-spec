package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A chain of `WITH`s, each reading the two before it, compiles to a query each store works out in time linear in its length
 * (drivine-cypher-spec#854): merged into the query that reads it, a step's values were written out again at each read, and the
 * plan doubled at each step. A step whose value is read more than once is kept apart; an ordinary `WITH` is not.
 */
class ChainFenceTest {

    private fun chain(n: Int) = buildString {
        append("WITH rand() > 2 AS x, 0 AS a0, 1 AS a1")
        for (i in 2..n) append(" WITH x, ${(0 until i).joinToString(", ") { "a$it" }}, CASE WHEN x THEN a${i - 1} ELSE a${i - 2} END + $i AS a$i")
        append(" RETURN a$n AS v")
    }

    private fun lists(n: Int) = buildString {
        append("WITH rand() AS r, [1] AS a0, [2] AS a1")
        for (i in 2..n) append(" WITH r, ${(0 until i).joinToString(", ") { "a$it" }}, CASE WHEN r > 2 THEN a${i - 1} + a${i - 2} ELSE [$i] END AS a$i")
        append(" RETURN size(a$n) = 1 AS ok")
    }

    @Test
    fun `a chain of twelve WITHs each reading the two before it runs on SQLite in well under a second`() {
        val compiler = SqliteCypherCompiler("g")
        SqliteHost.connection().use { c ->
            for ((cypher, expected) in listOf(chain(12) to "42", lists(12) to "true")) {
                val sql = compiler.compile(cypher).sql
                val started = System.nanoTime()
                val value = c.createStatement().use { s -> s.executeQuery(sql).use { r -> r.next(); r.getString(1) } }
                val ms = (System.nanoTime() - started) / 1_000_000
                assertEquals(expected, value)
                assertTrue(ms < 1_000, "$ms ms")
            }
        }
    }

    @Test
    fun `each store keeps the chain's steps apart, and its SQL grows with the chain, not exponentially`() {
        listOf(PostgresCypherCompiler("g", null, listTextStored = true), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            val (eight, twelve) = listOf(8, 12).map { compiler.compile(chain(it)).sql }
            assertTrue(twelve.length < 2 * eight.length, "${compiler::class.simpleName}: ${eight.length}, then ${twelve.length}")
            assertFalse("/*chain" in twelve, twelve)
        }
    }

    /** The steps of [chain] after its first `WITH`, each also passing on [passed], deciding by [read]. */
    private fun steps(n: Int, passed: String = "", read: String = "x") = buildString {
        for (i in 2..n) append(" WITH $passed$read, ${(0 until i).joinToString(", ") { "a$it" }}, CASE WHEN $read > 2 THEN a${i - 1} ELSE a${i - 2} END + $i AS a$i")
    }

    private fun sqliteRows(cypher: String): List<String> {
        val sql = SqliteCypherCompiler("g").compile(cypher).sql
        return SqliteHost.connection().use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { r -> buildList { while (r.next()) add(r.getString(1)) } } } }
    }

    /** What each store's SQL holds where a query of it is kept apart ([org.drivine.cypher.sql.SqlCypherCompiler.chainFenced]). */
    private val fences = mapOf("PostgresCypherCompiler" to ") kept OFFSET 0", "OracleCypherCompiler" to "NO_MERGE */ * FROM (", "SqliteCypherCompiler" to "once AS MATERIALIZED")

    private fun compilers() = listOf(PostgresCypherCompiler("g", null, listTextStored = true), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    @Test
    fun `a string that holds a chain's marks is returned as it is written`() {
        val text = "/*chain1{*/q/*}chain1*/"
        val cypher = "WITH rand() > 2 AS x, 0 AS a0, 1 AS a1, '$text' AS s" + steps(5, "s, ") + " RETURN a5 AS v, s"
        compilers().forEach { compiler -> assertTrue("'\"$text\"'" in compiler.compile(cypher).sql, compiler::class.simpleName) }
        assertEquals(listOf("[9,\"$text\"]"), sqliteRows(cypher))
    }

    @Test
    fun `a chain of six steps beside a string or a parameter that holds a chain's marks is still kept apart on every store`() {
        val text = "/*chain1{*/q/*}chain1*/ /*chain1_1{*/ /*}chain2_"
        val cypher = "WITH rand() > 2 AS x, 0 AS a0, 1 AS a1, '$text' AS s" + steps(6, "s, ") + " RETURN a6 AS v, s"
        compilers().forEach { compiler ->
            val name = compiler::class.simpleName!!
            val plain = compiler.compile(chain(6)).sql
            listOf(compiler.compile(cypher).sql, compiler.compile(chain(6), mapOf("unread" to text)).sql).forEach { sql ->
                assertTrue(fences.getValue(name) in sql, "$name\n$sql")
                assertFalse("/*chain3_" in sql || "/*}chain3_" in sql, "$name\n$sql")
            }
            assertTrue("'\"$text\"'" in compiler.compile(cypher).sql, name)
            // The marks' word changes nothing in the SQL once they are taken out.
            assertEquals(plain, compiler.compile(chain(6), mapOf("unread" to text)).sql, name)
        }
        assertEquals(listOf("[12,\"$text\"]"), sqliteRows(cypher))
    }

    @Test
    fun `a column read is counted only where no word goes on before it`() {
        // A column `w5.c1` inside a string `'xw5.c1'` is no second read of it.
        val reads = (1..9).joinToString(" ") { "xw$it.c1" }
        val cypher = "UNWIND [1, 2] AS i WITH i + 1 AS a WITH a + 1 AS b WITH b RETURN b, '$reads' AS s"
        compilers().forEach { compiler ->
            val sql = compiler.compile(cypher).sql
            assertFalse(fences.getValue(compiler::class.simpleName!!) in sql, sql)
        }
    }

    @Test
    fun `a chain within a CALL or a subquery that reads the outer row is kept apart there, and gives each row its own answer`() {
        val head = "WITH o AS x, 0 AS a0, 1 AS a1"
        listOf(
            "UNWIND [1, 2, 3] AS o CALL (o) { $head${steps(6)} RETURN a6 AS v } RETURN o, v" to listOf("[1,12]", "[2,12]", "[3,21]"),
            "UNWIND [1, 2, 3] AS o CALL (o) { CALL (o) { $head${steps(6)} RETURN a6 } RETURN a6 AS v } RETURN o, v" to listOf("[1,12]", "[2,12]", "[3,21]"),
            "UNWIND [1, 2, 3] AS o RETURN o, COUNT { $head${steps(6)} WITH a6 WHERE a6 > o * 7 RETURN a6 } AS c" to listOf("[1,1]", "[2,0]", "[3,0]"),
            "UNWIND [1, 2, 3] AS o RETURN o, EXISTS { $head${steps(6)} WITH a6 WHERE a6 > 20 RETURN a6 } AS c" to listOf("[1,false]", "[2,false]", "[3,true]"),
        ).forEach { (cypher, rows) ->
            assertTrue("once AS MATERIALIZED" in SqliteCypherCompiler("g").compile(cypher).sql, cypher)
            assertEquals(rows, sqliteRows(cypher), cypher)
        }
    }

    @Test
    fun `a chain in a UNION, or before a write, leaves no mark`() {
        val chain6 = chain(6).replace(" RETURN a6 AS v", "")
        listOf(chain(5) + " UNION " + chain(5), chain(5) + " UNION ALL " + chain(6), "$chain6 CREATE (n:N {v: a6}) RETURN n.v AS v", "$chain6 FOREACH (i IN [a6, a5] | CREATE (:N {v: i})) RETURN a6 AS v").forEach { cypher ->
            compilers().forEach { compiler ->
                val sql = compiler.compile(cypher).sql
                assertFalse("/*chain" in sql || "/*}chain" in sql, "${compiler::class.simpleName}: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `a write with a chain compiles to the same SQL each time, so Postgres names its function for it alike`() {
        val cypher = "MATCH (n:P) WITH n, n.v AS x, 0 AS a0, 1 AS a1${steps(6, "n, ")} SET n.w = a6 RETURN n.w"
        compilers().forEach { compiler ->
            val first = compiler.compile(cypher).sql
            compiler.compile(chain(6))
            assertEquals(first, compiler.compile(cypher).sql, compiler::class.simpleName)
        }
    }

    @Test
    fun `a chain kept apart before a write on SQLite, whose steps hold their SQL as JSON text, sets, merges and deletes as merged`() {
        val head = "MATCH (n:P) WITH n, n.v AS x, 0 AS a0, 1 AS a1${steps(6, "n, ")}"
        listOf(
            "$head SET n.w = a6 RETURN n.v, n.w ORDER BY n.v" to listOf("[1,12]", "[2,12]", "[3,21]"),
            "$head MERGE (m:M {v: a6}) RETURN n.v, m.v ORDER BY n.v" to listOf("[1,12]", "[2,12]", "[3,21]"),
            "$head WITH n, a6 WHERE a6 > 20 DETACH DELETE n RETURN a6" to listOf("21"),
        ).forEach { (cypher, rows) ->
            assertTrue("once AS MATERIALIZED" in SqliteCypherCompiler("g").compile(cypher).sql, cypher)
            SqliteStore().use { store ->
                store.run("CREATE (:P {v: 1}), (:P {v: 3}), (:P {v: 2})")
                assertEquals(rows, store.table(cypher).map { it.singleOrNull() ?: it.joinToString(",", "[", "]") }, cypher)
            }
        }
    }

    @Test
    fun `a chain before a write too long to write in the statement on SQLite is kept apart in the steps it binds`() {
        // Each SET is a step of its own, under SQLite's limit; together they are over it, and the steps are bound.
        val sets = (1..4).joinToString(" ") { "SET n.b$it = '${"z".repeat(300_000)}'" }
        val cypher = "MATCH (n:P) WITH n, n.v AS x, 0 AS a0, 1 AS a1${steps(6, "n, ")} SET n.w = a6 $sets RETURN n.v, n.w ORDER BY n.v"
        val compiled = SqliteCypherCompiler("g").compile(cypher)
        val program = compiled.parameters[SqliteCypherCompiler.PROGRAM] as String
        assertTrue("once AS MATERIALIZED" in program)
        assertFalse("/*chain" in program || "/*chain" in compiled.sql)
        SqliteStore().use { store ->
            store.run("CREATE (:P {v: 1}), (:P {v: 3}), (:P {v: 2})")
            assertEquals(listOf("[1,12]", "[2,12]", "[3,21]"), store.table(cypher).map { it.singleOrNull() ?: it.joinToString(",", "[", "]") })
        }
    }

    @Test
    fun `a write on SQLite whose chain kept apart takes it past SQLite's limit binds its steps, where its marked text is within it`() {
        // Forty steps kept apart, each some 25 bytes longer than its marks: measured marked, a statement this near the limit was
        // written in, and SQLite refused it as too long.
        val cypher = { pad: Int -> "MATCH (n:P) WITH n, n.v AS x, 0 AS a0, 1 AS a1${steps(42, "n, ")} SET n.w = a42, n.b = '${"z".repeat(pad)}' RETURN n.w" }
        val most = SqliteCypherCompiler.MOST_STATEMENT_BYTES - SqliteCypherCompiler.HOST_ADDS
        val written = SqliteCypherCompiler("g").compile(cypher(0)).sql
        assertTrue("once AS MATERIALIZED" in written && SqliteCypherCompiler.PROGRAM !in written, "${written.length} chars")
        val pad = most - written.toByteArray().size
        val (at, past) = listOf(pad, pad + 1).map { SqliteCypherCompiler("g").compile(cypher(it)) }
        assertEquals(most, at.sql.toByteArray().size)
        assertFalse(SqliteCypherCompiler.PROGRAM in at.parameters)
        assertTrue(SqliteCypherCompiler.PROGRAM in past.parameters, "${past.sql.toByteArray().size} bytes written in")
        assertTrue("once AS MATERIALIZED" in past.parameters[SqliteCypherCompiler.PROGRAM] as String)
    }

    @Test
    fun `a chain kept apart gives the rows it gave merged, summed exactly, beside a node, a relationship and an optional match`() {
        val head = "UNWIND [1, 2, 3, 3] AS o WITH o AS x, 0 AS a0, 1 AS a1"
        listOf(
            // SQLite's exact sum (#843) of a step kept apart, of its distinct values, and within the chain.
            "$head${steps(6)} RETURN sum(a6) AS s, sum(DISTINCT a6) AS d" to listOf("[66,33]"),
            "UNWIND [9223372036854775807, 9223372036854775807, 1] AS o WITH o AS x, 0 AS a0, 1 AS a1${steps(6)} RETURN sum(a6), sum(DISTINCT a6)" to listOf("[54,33]"),
            "$head${steps(4)} WITH x, sum(a4) AS t, sum(DISTINCT a4) AS d WITH x, t, d, t + d AS b0, t * 2 AS b1 WITH x, b0, b1, " +
                "CASE WHEN x > 2 THEN b0 ELSE b1 END + 1 AS b2 WITH x, b0, b1, b2, b2 + b1 + b2 AS b3 RETURN x, b3 ORDER BY x" to listOf("[1,38]", "[2,38]", "[3,102]"),
            // A later step's ORDER BY, SKIP and LIMIT, and a WHERE on the deep step.
            "$head${steps(5)} WITH x, a4, a5, CASE WHEN x > 2 THEN a5 ELSE a4 END + 6 AS a6 WHERE a6 > 11 " +
                "WITH a5, a6 ORDER BY a6 + a5 DESC SKIP 1 LIMIT 2 WITH a6 + a5 AS z, a6 * a5 AS y RETURN z, y" to listOf("[36,315]", "[21,108]"),
            "MATCH (n:P) WITH n, n.v AS x, 0 AS a0, 1 AS a1${steps(6, "n, ")} RETURN n.v, n, a6 ORDER BY n.v" to
                listOf("[1,{\"v\":1},12]", "[2,{\"v\":2},12]", "[3,{\"v\":3},21]"),
            "MATCH (n:P)-[r:R]->() WITH r, n, r.w AS x, 0 AS a0, 1 AS a1${steps(6, "r, n, ")} RETURN n.v, r, type(r), a6 ORDER BY n.v" to
                listOf("[1,{\"w\":1},\"R\",12]", "[3,{\"w\":3},\"R\",21]"),
            "MATCH (n:P) WITH n, n.v AS x, 0 AS a0, 1 AS a1${steps(3, "n, ")} OPTIONAL MATCH (n)-[:R]->(m) WITH n, m, x, a0, a1, a2, a3" +
                "${steps(6, "n, m, ").substring(steps(3, "n, m, ").length)} RETURN n.v, m.v, a6 ORDER BY n.v" to
                listOf("[1,10,12]", "[2,null,12]", "[3,30,21]"),
        ).forEach { (cypher, rows) ->
            assertTrue("once AS MATERIALIZED" in SqliteCypherCompiler("g").compile(cypher).sql, cypher)
            SqliteStore().use { store ->
                store.run("CREATE (:P {v: 1})-[:R {w: 1}]->(:Q {v: 10}), (:P {v: 3})-[:R {w: 3}]->(:Q {v: 30}), (:P {v: 2})")
                assertEquals(rows, store.table(cypher).map { it.singleOrNull() ?: it.joinToString(",", "[", "]") }, cypher)
            }
        }
    }

    @Test
    fun `a chain's step that is distinct, skips or limits is read as it is, and kept apart by none`() {
        val cypher = { step: String -> "UNWIND [1, 2, 3] AS o WITH o + 1 AS a WITH a + 1 AS b $step WITH b, b + b AS c RETURN c + c AS d" }
        listOf("WITH DISTINCT b", "WITH b SKIP 0", "WITH b LIMIT 5").forEach { step ->
            compilers().forEach { compiler ->
                val sql = compiler.compile(cypher(step)).sql
                assertFalse(fences.getValue(compiler::class.simpleName!!) in sql, "${cypher(step)}\n$sql")
            }
            assertEquals(listOf("12", "16", "20"), sqliteRows(cypher(step)).sorted())
        }
        // Without them, the same step is kept apart.
        compilers().forEach { compiler -> assertTrue(fences.getValue(compiler::class.simpleName!!) in compiler.compile(cypher("WITH b")).sql) }
    }

    @Test
    fun `a step two deep whose column the next reads once is merged in as before`() {
        val once = "UNWIND [1, 2] AS i WITH i + 1 AS a WITH a + 1 AS b WITH b RETURN b"
        compilers().forEach { compiler ->
            val sql = compiler.compile(once).sql
            assertFalse("/*chain" in sql || fences.getValue(compiler::class.simpleName!!) in sql, sql)
        }
        assertEquals(listOf("3", "4"), sqliteRows(once))
    }

    @Test
    fun `an ordinary WITH, and a WITH that groups, are kept apart by none of it`() {
        val ordinary = listOf(
            "MATCH (n:P) WITH n, n.v + 1 AS y WHERE y > 500 RETURN y, y + 1",
            "MATCH (n:P) WITH n.v AS v WITH v, v + 1 AS w RETURN w, w * 2",
            "UNWIND [1, 2, 3] AS i WITH i % 2 AS k, sum(i) AS s WITH k, s * 2 AS t RETURN t, t + k",
        )
        val sqlite = SqliteCypherCompiler("g")
        ordinary.forEach { cypher -> assertFalse("once AS MATERIALIZED" in sqlite.compile(cypher).sql, cypher) }
    }
}
