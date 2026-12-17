package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Where rows are grouped or kept distinct, an order term that reads an item as written inside a larger expression, `a.name + 'x'`
 * after `a.name AS n`, reads that item, the group's key or the DISTINCT's value, as Neo4j does. Oracle and SQLite read the term
 * over the items' columns alone, and refused it, "a is not defined", where Postgres, which groups by the text first, answered;
 * beside an item made anew, `ORDER BY u + a.name` after `randomUUID() AS u` too, and a node read by the variable it was,
 * `ORDER BY p.name` after `WITH p AS q, count(*) AS c`, on Postgres as well (drivine-cypher-spec#803).
 */
class GroupedOrderTermTest {

    private val uuid = mapOf("postgres" to Regex("""gen_random_uuid\("""), "oracle" to Regex("""\bUUID\(\)"""), "sqlite" to Regex("""drivine_uuid\("""))
    private val rand = mapOf("postgres" to Regex("""\brandom\(\)"""), "oracle" to Regex("""DBMS_RANDOM\.VALUE"""), "sqlite" to Regex("""\brandom\(\)"""))

    private fun compilers() = listOf("postgres" to PostgresCypherCompiler("g"), "oracle" to OracleCypherCompiler("g"), "sqlite" to SqliteCypherCompiler("g"))

    @Test
    fun `an order term that reads a grouped item as written is compiled as the term that reads it by its name`() {
        listOf(
            "MATCH (a:A) RETURN a.name AS n, count(*) AS c ORDER BY a.name + 'x'" to "MATCH (a:A) RETURN a.name AS n, count(*) AS c ORDER BY n + 'x'",
            "MATCH (a:A) RETURN a.name AS n, count(*) AS c ORDER BY toUpper(a.name) DESC" to "MATCH (a:A) RETURN a.name AS n, count(*) AS c ORDER BY toUpper(n) DESC",
            "MATCH (a:A) RETURN DISTINCT a.name AS n ORDER BY a.name + 'x'" to "MATCH (a:A) RETURN DISTINCT a.name AS n ORDER BY n + 'x'",
            "MATCH (a:A) WITH a.name AS n, count(*) AS c ORDER BY a.name + 'x' RETURN n, c" to "MATCH (a:A) WITH a.name AS n, count(*) AS c ORDER BY n + 'x' RETURN n, c",
            "MATCH (a:A) WITH DISTINCT a.name AS n ORDER BY toUpper(a.name) RETURN n" to "MATCH (a:A) WITH DISTINCT a.name AS n ORDER BY toUpper(n) RETURN n",
            // A node grouped or kept distinct under a name of its own, read by the variable it was: refused on Postgres too.
            "MATCH (p:Person) WITH p AS q, count(*) AS c ORDER BY p.name IS NOT NULL, q.name RETURN q.name" to "MATCH (p:Person) WITH p AS q, count(*) AS c ORDER BY q.name IS NOT NULL, q.name RETURN q.name",
            "MATCH (p:Person) WITH DISTINCT p AS q ORDER BY p.name IS NOT NULL, q.name RETURN q.name" to "MATCH (p:Person) WITH DISTINCT p AS q ORDER BY q.name IS NOT NULL, q.name RETURN q.name",
        ).forEach { (cypher, named) ->
            compilers().forEach { (store, compiler) ->
                assertEquals(compiler.compile(named, emptyMap()).sql, compiler.compile(cypher, emptyMap()).sql, "$store: $cypher")
            }
        }
    }

    @Test
    fun `an order term that reads what no item holds is still refused where rows are grouped or kept distinct`() {
        // As Neo4j refuses each: a part of no item, beside one that is an item or not, and a pattern over the key's variable.
        listOf(
            "MATCH (a:A) RETURN a.name AS n, count(*) AS c ORDER BY a.age",
            "MATCH (a:A) RETURN a.name AS n, count(*) AS c ORDER BY a.name + a.age",
            "MATCH (a:A) RETURN DISTINCT a.name AS n ORDER BY a.age",
            "MATCH (a:A) RETURN DISTINCT a.name AS n ORDER BY toUpper(a.name) + a.age",
            "MATCH (a:A) WITH a.name AS n, count(*) AS c ORDER BY a.age + 1 RETURN n",
            "MATCH (a:A) WITH a AS n, count(*) AS c ORDER BY a.name + toString((a)-->()) RETURN n",
        ).forEach { cypher ->
            compilers().forEach { (store, compiler) ->
                val refused = assertFailsWith<Exception>("$store: $cypher") { compiler.compile(cypher, emptyMap()) }.message.orEmpty()
                assertTrue(refused.startsWith("a is not defined"), "$store: $cypher: $refused")
            }
        }
    }

    @Test
    fun `an order term over an item made anew beside a grouped item as written makes the value once`() {
        // Each statement, and the calls it makes: one for each item that makes a value anew.
        listOf(
            "MATCH (a:A) RETURN randomUUID() AS u, a.name AS n, count(*) AS c ORDER BY u + a.name",
            "MATCH (a:A) RETURN randomUUID() AS u, a.name AS n, count(*) AS c ORDER BY randomUUID() + a.name",
            "MATCH (a:A) RETURN randomUUID() AS u, a.name AS n, count(*) AS c ORDER BY toUpper(u) + a.name DESC",
            "MATCH (a:A) RETURN DISTINCT randomUUID() AS u, a.name AS n ORDER BY u + a.name",
            "MATCH (a:A) RETURN DISTINCT randomUUID() AS u, a.name AS n ORDER BY randomUUID() + a.name",
            "MATCH (a:A) RETURN toUpper(randomUUID()) AS u, a.name AS n, count(*) AS c ORDER BY u + a.name",
            "MATCH (a:A) RETURN randomUUID() AS u, a AS n, count(*) AS c ORDER BY u + a.name",
            "MATCH (a:A) WITH randomUUID() AS u, a.name AS n, count(*) AS c ORDER BY u + a.name RETURN u, n, c",
            "MATCH (a:A) WITH DISTINCT randomUUID() AS u, a.name AS n ORDER BY u + a.name RETURN u, n",
            "MATCH (a:A) RETURN rand() AS r, a.name AS n, count(*) AS c ORDER BY toString(r) + a.name",
        ).forEach { cypher ->
            compilers().forEach { (store, compiler) ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                assertEquals(1, uuid.getValue(store).findAll(sql).count() + rand.getValue(store).findAll(sql).count(), "$store: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `rows grouped or kept distinct and sorted by a term over a grouped item as written come in that term's order`() {
        // A row of several items is a list of them.
        fun items(row: String) = ObjectMapper().readTree(row).let { node -> if (node.isArray) node.map { it.asText() } else listOf(node.asText()) }
        SqliteStore().use { store ->
            store.rows("UNWIND range(10, 40) AS i CREATE (:A {name: 'n' + toString(i)})", emptyMap())
            val names = (10..40).map { "n$it" }
            // Grouped by a UUID made for each row, each row is a group of its own, sorted by u + n: by u, as every UUID is 36 characters.
            listOf(
                "MATCH (a:A) RETURN randomUUID() AS u, a.name AS n, count(*) AS c ORDER BY u + a.name",
                "MATCH (a:A) RETURN randomUUID() AS u, a.name AS n, count(*) AS c ORDER BY randomUUID() + a.name",
                "MATCH (a:A) RETURN DISTINCT randomUUID() AS u, a.name AS n ORDER BY u + a.name",
                "MATCH (a:A) RETURN DISTINCT randomUUID() AS u, a.name AS n ORDER BY randomUUID() + a.name",
                "MATCH (a:A) WITH randomUUID() AS u, a.name AS n, count(*) AS c ORDER BY u + a.name RETURN u, n, c",
            ).forEach { cypher ->
                val rows = store.rows(cypher, emptyMap()).map(::items)
                val keys = rows.map { it[0] + it[1] }
                assertEquals(31, rows.size, "$cypher: $rows")
                assertEquals(keys.sorted(), keys, "$cypher: $rows")
                assertEquals(31, rows.map { it[0] }.toSet().size, "$cypher: $rows")
                assertEquals(names, rows.map { it[1] }.sorted(), "$cypher: $rows")
                if (rows[0].size > 2) assertEquals(List(31) { "1" }, rows.map { it[2] }, "$cypher: $rows")
            }
            // Two nodes of one name, one group of two.
            store.rows("CREATE (:A {name: 'n10'})", emptyMap())
            assertEquals(names.map { listOf(it, if (it == "n10") "2" else "1") }, store.rows("MATCH (a:A) RETURN a.name AS n, count(*) AS c ORDER BY a.name + 'x'", emptyMap()).map(::items))
            assertEquals(names.reversed(), store.rows("MATCH (a:A) RETURN a.name AS n, count(*) AS c ORDER BY 'x' + a.name DESC", emptyMap()).map { items(it)[0] })
            assertEquals(names.reversed(), store.rows("MATCH (a:A) RETURN DISTINCT a.name AS n ORDER BY a.name + 'x' DESC", emptyMap()).map { items(it)[0] })
            // queries.yaml's step, in a CALL { … } whose rows are gathered in their order.
            val step = "CALL () { MATCH (a:A) RETURN randomUUID() AS u, a.name AS n, count(*) AS c ORDER BY u + a.name } WITH collect(u + n) AS ks RETURN all(k IN range(1, size(ks) - 1) WHERE ks[k - 1] <= ks[k])"
            assertEquals(listOf("true"), store.rows(step, emptyMap()), step)
        }
    }
}
