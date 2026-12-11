package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#665: `+` of a date or a duration read from the store and a truth value or a map, either
 * way round, gave null, where Neo4j fails it as it runs (22N01), so a SET removed the property. A statement that writes fails
 * it, and one that only reads gives null, as for any value only the row tells (#453). Run on SQLite in memory, through the
 * procedure a write compiles to; writes.yaml pins the same on each store.
 */
class TemporalPlusOfKindWriteTest {
    private val seed = "CREATE (:T {d: date('2020-01-02'), du: duration('P1D'), vb: true, s: 'a', z: 'kept'})"
    private val left = "MATCH (n:T) RETURN [toString(n.d), toString(n.du), n.vb, n.z]"
    private val kept = """[["2020-01-02","P1D",true,"kept"]]"""

    private fun <T> over(body: (SqliteStore) -> T): T = SqliteStore().use { store -> store.run(seed); body(store) }

    @Test
    fun `a write of a temporal value beside a truth value or a map fails, and leaves the node as it was`() {
        for (sum in listOf(
            "n.d + true", "true + n.d", "n.d + {a: 1}", "{a: 1} + n.d", "n.d + n.vb", "n.vb + n.d",
            "n.du + true", "false + n.du", "n.du + {a: 1}", "{a: 1} + n.du", "n.du + n.vb", "n.vb + n.du",
            "n.d + \$b", "\$m + n.du", "properties(n) + n.d", "n.du + properties(n)",
        )) {
            for (cypher in listOf("MATCH (n:T) SET n.z = $sum", "MATCH (n:T) WHERE ($sum) IS NULL DETACH DELETE n", "MATCH (n:T) SET n.z = [$sum]")) {
                over { store ->
                    val gave = store.run(cypher, mapOf("b" to false, "m" to mapOf("a" to 1)))
                    assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                    assertEquals(kept, store.run(left).replace(" ", ""), cypher)
                }
            }
        }
    }

    @Test
    fun `a write by another clause, or of a sum bound before it, fails too`() {
        for (cypher in listOf(
            "MATCH (n:T) CREATE (:X {v: n.d + true})", "MATCH (n:T) MERGE (:X {v: {a: 1} + n.du})", "MATCH (n:T) SET n += {z: n.d + true}",
            "MATCH (n:T) FOREACH (i IN [1] | SET n.z = n.vb + n.d)", "MATCH (n:T) WITH n, n.d + true AS v SET n.z = v",
            "MATCH (n:T) UNWIND [n.d] AS x SET n.z = x + true", "MATCH (n:T) WITH n, collect(n.du)[0] AS d SET n.z = d + {a: 1}",
            "MATCH (n:T) SET n.z = n.d + true + 'x'", "MATCH (n:T) SET n.z = (n.d + n.du) + true",
        )) {
            over { store ->
                val gave = store.run(cypher)
                assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                assertEquals(kept, store.run(left).replace(" ", ""), cypher)
                assertEquals("[0]", store.run("MATCH (x:X) RETURN count(x)"), cypher)
            }
        }
    }

    @Test
    fun `a row the conditions leave out fails nothing, and a read gives null`() {
        over { store ->
            assertEquals("[]", store.run("MATCH (n:T) WHERE n.vb = false SET n.z = n.d + true RETURN n.z").replace(" ", ""))
            assertEquals(kept, store.run(left).replace(" ", ""))
            assertEquals("[[null,null,null,null]]", store.run("MATCH (n:T) RETURN [n.d + true, {a: 1} + n.d, n.vb + n.du, n.du + {a: 1}]").replace(" ", ""))
        }
    }

    @Test
    fun `beside a duration, a list or null, + works as before`() {
        over { store ->
            assertEquals(
                "[[null,null,null]]",
                store.run("MATCH (n:T) SET n.z = n.missing + true, n.y = n.missing + {a: 1}, n.w = n.d + n.missing RETURN [n.z, n.y, n.w]").replace(" ", ""),
            )
            assertEquals(
                """[[["2020-01-03","P2D","atrue"],2,null]]""",
                store.run("MATCH (n:T) SET n.z = [toString(n.d + n.du), toString(n.du + n.du), n.s + n.vb], n.y = size(n.du + [1]), n.w = n.d + null RETURN [n.z, n.y, n.w]").replace(" ", ""),
            )
        }
    }

    @Test
    fun `on Oracle the kind beside a tag is tested by one DECODE, not an IN list, which ran out of PGA in a key grouped and sorted by`() {
        val sql = OracleCypherCompiler("g").compile(
            "MATCH (me:P)--(you:P) RETURN me.born + you.born, count(*) ORDER BY me.born + you.born + count(*)", emptyMap(),
        ).sql
        assertFalse("IN ('number', 'boolean', 'object')" in sql, sql)
        assertTrue("'number', 1, 'boolean', 1, 'object', 1, 0) = 1" in sql, sql)
    }
}
