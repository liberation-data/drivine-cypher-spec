package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A value that may be no list is read as a list of one on Postgres, whose `jsonb_array_elements` fails a statement for any other
 * (drivine-cypher-spec#457), and read once, as each read of it decompresses its row again. A list the statement makes or is given
 * is read as it is. writes.yaml pins the rows on each store.
 */
class SingleValueAsListTest {

    private val asList = "'[]'::jsonb ||"

    private fun sql(cypher: String, given: Map<String, Any?> = emptyMap()) = PostgresCypherCompiler("g").compile(cypher, given).sql

    @Test
    fun `a value of open kind is read as a list`() {
        for (cypher in listOf(
            "MATCH (n) WHERE 'x' IN n.v RETURN n.i",
            "MATCH (n) RETURN 'x' IN n.v",
            "MATCH (n) WITH n.v AS v RETURN 'x' IN v",
            "MATCH (n) RETURN any(x IN n.v WHERE x = 1), all(x IN n.v WHERE x = 1), none(x IN n.v WHERE x = 1), single(x IN n.v WHERE x = 1)",
            "MATCH (n) RETURN [x IN n.v | x]",
            "UNWIND ['x', ['x']] AS s RETURN 'x' IN s",
            "MATCH (n) WHERE NOT 'x' IN n.v RETURN n.i",
            "MATCH (n) WHERE n.i = 1 OR 'x' IN n.v RETURN n.i",
            "MATCH (n) RETURN null IN n.v, [1, null] IN n.v",
            "MATCH (n) RETURN [x IN n.v WHERE x = 1], {a: n} IN n.v",
        )) {
            val sql = sql(cypher)
            // Each read of a list's items but an UNWIND's own, which makes a list of one itself.
            val reads = sql.split("jsonb_array_elements(").drop(1)
            assertTrue(reads.any { it.startsWith(asList) }, "$cypher: $sql")
            assertFalse(reads.any { it.startsWith("(n") }, "$cypher: $sql")
            assertTrue(reads.all { it.startsWith(asList) || it.startsWith("CASE WHEN jsonb_typeof(") }, "$cypher: $sql")
        }
        val entry = sql("RETURN 'x' IN \$m.s", mapOf("m" to mapOf("s" to "x")))
        assertTrue("jsonb_array_elements($asList" in entry, entry)
        assertTrue("jsonb_typeof" !in sql("MATCH (n) WHERE 'x' IN n.v RETURN n.i"), "read once: ${sql("MATCH (n) WHERE 'x' IN n.v RETURN n.i")}")
    }

    @Test
    fun `a list of lists' item, which may be JSON's null, is read as a list where no CASE tests it`() {
        for (cypher in listOf(
            "UNWIND [['a'], null] AS s WITH s WHERE 'a' IN s RETURN s",
            "UNWIND [['a'], null] AS s WITH s WHERE NOT (s = [] OR 'a' IN s) OR 'a' IN s RETURN s",
            "RETURN [s IN [['a'], null] WHERE 'a' IN s]",
            "MATCH (n) WHERE 'a' IN [['a'], null][n.i] RETURN n.i",
            "MATCH (n) UNWIND [CASE WHEN n.i < 2 THEN ['a'] END] AS s WITH s WHERE 'a' IN s RETURN s",
        )) assertTrue("jsonb_array_elements($asList" in sql(cypher), "$cypher: ${sql(cypher)}")
        // One the SQL tests for null before it reads it is read as it is.
        val tested = sql("UNWIND [['a'], null] AS s RETURN 'a' IN s")
        assertFalse(asList in tested, tested)
    }

    @Test
    fun `a null is in no list that is JSON's null, though that is read as a list of null`() {
        for ((cypher, given) in listOf(
            "WITH null AS x, null AS s WHERE x IN s RETURN x" to emptyMap(),
            "MATCH (n) WHERE null IN null RETURN n.i" to emptyMap(),
            "MATCH (n) WHERE \$p IN \$q RETURN n.i" to mapOf("p" to null, "q" to null),
            "MATCH (n) WHERE null IN \$m.s RETURN n.i" to mapOf("m" to mapOf("s" to null)),
            "MATCH (n) WHERE \$m.x IN \$m.s RETURN n.i" to mapOf("m" to mapOf("x" to null, "s" to null)),
        )) sql(cypher, given).let { assertTrue(asList in it && " AND NOT COALESCE(jsonb_typeof(" in it, "$cypher: $it") }
        // A value that is there, or a property or an id, which is SQL's null where it is not, needs no test of it.
        for (cypher in listOf("MATCH (n) WHERE 'x' IN \$m.s RETURN n.i", "MATCH (n) WHERE id(n) IN \$m.s RETURN n.i", "MATCH (n) WHERE n.k IN \$m.s RETURN n.i", "MATCH (n) WHERE null IN n.v RETURN n.i")) {
            val sql = sql(cypher, mapOf("m" to mapOf("s" to null)))
            assertTrue(asList in sql && "jsonb_typeof" !in sql, "$cypher: $sql")
        }
    }

    @Test
    fun `Oracle, which reads JSON's null as a list of null, tests a value that may be null beside one`() {
        fun oracle(cypher: String, given: Map<String, Any?> = emptyMap()) = OracleCypherCompiler("g").compile(cypher, given).sql
        fun tested(sql: String) = " AND NOT NVL(" in sql
        val nulls = mapOf("p" to null, "q" to null, "m" to mapOf("x" to null, "s" to null))
        for (cypher in listOf(
            "WITH null AS x, null AS s WHERE x IN s RETURN x", "MATCH (n) WHERE null IN null RETURN n.i", "MATCH (n) WHERE \$p IN \$q RETURN n.i",
            "MATCH (n) WHERE null IN \$m.s RETURN n.i", "MATCH (n) WHERE \$m.x IN \$m.s RETURN n.i",
            "WITH null AS x, null AS s WHERE x IN s OR false RETURN 1", "WITH null AS x, null AS s RETURN [y IN [1] WHERE x IN s | y]", "WITH null AS d, null AS s WHERE date(d) IN s RETURN 1",
            "WITH \$q AS s WITH null AS x, s WHERE x IN s RETURN 1", "MATCH (n) WITH n, CASE WHEN n.k = 1 THEN ['a'] END AS s CREATE (:T) WITH n, s WHERE toLower(n.z) IN s RETURN 1",
        )) oracle(cypher, nulls).let { assertTrue(tested(it), "$cypher: $it") }
        // A value that is there, or is SQL's null where it is not, needs no test of it, nor one beside a list the statement makes or is given.
        val lists = mapOf("m" to mapOf("s" to null), "l" to listOf("a"), "x" to null)
        for (cypher in listOf(
            "MATCH (n) WHERE 'x' IN \$m.s RETURN n.i", "MATCH (n) WHERE id(n) IN \$m.s RETURN n.i", "MATCH (n) WHERE n.k IN \$m.s RETURN n.i",
            "MATCH (n) WHERE null IN n.v RETURN n.i", "MATCH (n) WHERE n.k IN \$l RETURN n.i", "MATCH (n) WHERE n.k IN ['a', 'b'] RETURN n.i", "MATCH (n) WHERE \$x IN \$l RETURN n.i",
            "MATCH (n) WITH collect(n.k) AS ks MATCH (m) WHERE toLower(m.k) IN ks RETURN m.i",
        )) oracle(cypher, lists).let { assertFalse(tested(it), "$cypher: $it") }
    }

    @Test
    fun `a list the statement makes or is given is read as it is`() {
        for ((cypher, given) in listOf(
            "MATCH (n) WHERE n.v IN ['a', n.w] RETURN n.i" to emptyMap(),
            "MATCH (n) WHERE n.v IN \$l RETURN n.i" to mapOf("l" to listOf("a", "b")),
            "MATCH (n) RETURN [x IN \$l | x], any(x IN \$l WHERE x = n.v)" to mapOf("l" to listOf("a", "b")),
            "MATCH (n) WITH collect(n.v) AS l RETURN 'x' IN l, [x IN l | x]" to emptyMap(),
            "MATCH (n) RETURN [x IN keys(n) | x]" to emptyMap(),
            "MATCH (n) WHERE 'x' IN keys(n) RETURN n.i" to emptyMap(),
            "MATCH (n) WITH collect(n) AS l MATCH (m) WHERE m IN l RETURN m.i" to emptyMap(),
        )) assertFalse(asList in sql(cypher, given), "$cypher: ${sql(cypher, given)}")
    }
}
