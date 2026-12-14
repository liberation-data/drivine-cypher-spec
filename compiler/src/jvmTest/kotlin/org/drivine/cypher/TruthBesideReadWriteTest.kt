package org.drivine.cypher

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#669: `+` of a truth value and a number, both read from the store, gave null where Neo4j
 * fails it as it runs, so a SET removed the property; a truth value read beside a number the statement writes or gives was
 * tested already (#345, #493). A statement that writes fails it, one that only reads gives null (#453), and a row the
 * conditions leave out fails nothing (#455). Beside a text or a list, `+` puts a truth value together with it, as in Neo4j.
 * Run on SQLite in memory, through the procedure a write compiles to; writes.yaml pins the same on each store.
 */
class TruthBesideReadWriteTest {
    private val seed = "CREATE (:T {vb: true, vn: 3, vf: 1.5, vs: 'a', vl: [1, 2], ls: ['x'], d: date('2020-01-02'), z: 'kept'})"
    private val left = "MATCH (n:T) RETURN [n.vb, n.vn, n.z]"
    private val kept = """[[true,3,"kept"]]"""

    private fun <T> over(body: (SqliteStore) -> T): T = SqliteStore().use { store -> store.run(seed); body(store) }

    @Test
    fun `a write of a truth value read beside a number, a truth value or a temporal value read fails, and leaves the node`() {
        for (sum in listOf("n.vb + n.vn", "n.vn + n.vb", "n.vb + n.vf", "n.vb + n.vb", "n.vb + n.d", "n.d + n.vb", "n.vn - n.vb", "n.vb * n.vn")) {
            for (cypher in listOf("MATCH (n:T) SET n.z = $sum", "MATCH (n:T) WHERE ($sum) IS NULL DETACH DELETE n", "MATCH (n:T) SET n.z = [$sum]", "MATCH (n:T) WITH n, $sum AS s SET n.z = s")) {
                over { store ->
                    val gave = store.run(cypher)
                    assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                    assertEquals(kept, store.run(left).replace(" ", ""), cypher)
                }
            }
        }
    }

    @Test
    fun `a sum in a condition, a subquery or the RETURN of a statement that writes fails it too`() {
        // A statement that writes is tested throughout, not only where it writes: Neo4j fails each of these as the row runs.
        for (cypher in listOf(
            "MATCH (n:T) WHERE n.vb + n.vn > 0 SET n.z = 1",
            "MATCH (n:T) WHERE EXISTS { MATCH (m:T) WHERE m.vb + m.vn > 0 } SET n.z = 1",
            "MATCH (n:T) CALL { WITH n RETURN n.vb + n.vn AS s } SET n.z = s",
            "MATCH (n:T) CALL { WITH n SET n.z = n.vb + n.vn }",
            "MATCH (n:T) SET n.z = 1 RETURN n.vb + n.vn",
        )) {
            over { store ->
                val gave = store.run(cypher)
                assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                assertEquals(kept, store.run(left).replace(" ", ""), cypher)
            }
        }
    }

    @Test
    fun `a row the conditions leave out fails nothing, a read gives null, and a null side null`() {
        over { store ->
            assertEquals("[]", store.run("MATCH (n:T) WHERE n.vn = 4 SET n.z = n.vb + n.vn RETURN n.z").replace(" ", ""))
            assertEquals(kept, store.run(left).replace(" ", ""))
            assertEquals("[[null,null,null]]", store.run("MATCH (n:T) RETURN [n.vb + n.vn, n.vn + n.vb, n.vb + n.vb]").replace(" ", ""))
            // Beside null, null, as in Neo4j: the SET removes the property, and fails nothing.
            assertEquals("[[null,null]]", store.run("MATCH (n:T) SET n.z = n.vb + n.missing, n.y = n.missing + n.vb RETURN [n.z, n.y]").replace(" ", ""))
        }
    }

    @Test
    fun `beside a text or a list read, + puts a truth value together with it, as before`() {
        over { store ->
            assertEquals(
                """[[["truea","atrue"],[true,1,2],[1,2,true]]]""",
                store.run("MATCH (n:T) SET n.z = [n.vb + n.vs, n.vs + n.vb] RETURN [n.z, n.vb + n.vl, n.vl + n.vb]").replace(" ", ""),
            )
        }
    }

    @Test
    fun `a variable or an item the row tells is tested as a property is`() {
        // A value carried by WITH, bound by UNWIND, or an item of a list read: each is of a kind left open, as a property is.
        for (cypher in listOf(
            "MATCH (n:T) WITH n, n.vb AS b, n.vn AS c SET n.z = b + c",
            "UNWIND [true, 1] AS x MATCH (n:T) SET n.z = x + n.vn",
            "MATCH (n:T) SET n.z = n.vl[0] + n.vb",
            "MATCH (n:T) SET n.z = [x IN n.vl | x + n.vb]",
        )) {
            over { store ->
                val gave = store.run(cypher)
                assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                assertEquals(kept, store.run(left).replace(" ", ""), cypher)
            }
        }
        over { store ->
            assertEquals(
                """[[["truea","xtrue","truex"],4]]""",
                store.run(
                    "MATCH (n:T) WITH n, n.vb AS b, n.vs AS s SET n.z = [b + s, n.ls[0] + n.vb, n.vb + n.ls[0]], n.y = n.vl[0] + n.vn RETURN [n.z, n.y]",
                ).replace(" ", ""),
            )
        }
    }

    @Test
    fun `a MERGE, a FOREACH, rows given or a value collected is tested as a SET is`() {
        // A side the given rows hold is of a kind only the row tells too: a number fails, a text is put together with it.
        val rows = { x: Any -> mapOf("rows" to listOf(mapOf("x" to x))) }
        for ((cypher, parameters) in listOf(
            "MERGE (n:T {vn: 3}) ON MATCH SET n.z = n.vb + n.vn" to emptyMap(),
            "MERGE (n:T {vn: 9, vb: true}) ON CREATE SET n.z = n.vb + n.vn" to emptyMap(),
            "MATCH (n:T) FOREACH (x IN [n.vn] | SET n.z = n.vb + x)" to emptyMap(),
            "MATCH (n:T) WITH n, collect(n.vb)[0] AS b SET n.z = n.vn + b" to emptyMap(),
            "UNWIND \$rows AS r MATCH (n:T) SET n.z = n.vb + r.x" to rows(1),
            "UNWIND \$rows AS r MATCH (n:T) SET n.z = r.x + n.vb" to rows(true),
        )) {
            over { store ->
                val gave = store.run(cypher, parameters)
                assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                assertEquals(kept, store.run(left).replace(" ", ""), cypher)
                assertEquals("[1]", store.run("MATCH (n:T) RETURN count(*)"), cypher)
            }
        }
        over { store ->
            store.run("UNWIND \$rows AS r MATCH (n:T) SET n.z = n.vb + r.x", rows("s"))
            assertEquals("""[[true,3,"trues"]]""", store.run(left).replace(" ", ""))
        }
    }
}
