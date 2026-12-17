package org.drivine.cypher

import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#671: `+` of a truth value or a map the statement makes, writes or is given, and a value
 * only the row tells, gave null where Neo4j fails it as it runs, so a SET removed the property. A statement that writes fails
 * it; one that only reads gives null (#453); a row the conditions leave out fails nothing (#455). Neo4j puts a truth value
 * together with a text or a list, and a map with a map or a list, which still are. Run on SQLite in memory, through the
 * procedure a write compiles to; writes.yaml pins the same on each store.
 */
class KnownBesideReadSumWriteTest {
    private val seed = "CREATE (:T {vb: true, vn: 3, vf: 1.5, vs: 'a', vl: [1, 2], d: date('2020-01-02'), z: 'kept'})"
    private val left = "MATCH (n:T) RETURN [n.vb, n.vn, n.z]"
    private val kept = """[[true,3,"kept"]]"""
    private val parameters = mapOf("q" to true, "m" to mapOf("a" to 1), "rows" to listOf(mapOf("x" to 3)), "dated" to listOf(mapOf("x" to LocalDate.of(2020, 1, 2))))

    private fun <T> over(body: (SqliteStore) -> T): T = SqliteStore().use { store -> store.run(seed); body(store) }

    private fun failsAndKeeps(cypher: String) = over { store ->
        val gave = store.run(cypher, parameters)
        assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
        assertEquals(kept, store.run(left).replace(" ", ""), cypher)
    }

    @Test
    fun `a write of a truth value or a map the statement makes beside a value of another kind the row tells fails`() {
        for (sum in listOf(
            "true + n.vn", "n.vn + true", "false + n.vf", "true + n.vb", "n.d + true", "\$q + n.vn", "n.vn + \$q",
            "\$m + n.vn", "n.vb + \$m", "{a: 1} + n.vs", "n.d + {a: 1}", "n.vn + {a: 1}", "(n.vn = 3) + n.vn",
        )) {
            failsAndKeeps("MATCH (n:T) SET n.z = $sum")
            failsAndKeeps("MATCH (n:T) WHERE ($sum) IS NULL DETACH DELETE n")
        }
        failsAndKeeps("UNWIND [{a: 1}] AS m MATCH (n:T) SET n.z = n.vb + m")
        failsAndKeeps("MATCH (n:T) WITH n, true AS b SET n.z = b + n.vn")
        failsAndKeeps("UNWIND \$rows AS r MATCH (n:T) SET n.z = true + r.x")
        // A temporal value given is no map.
        failsAndKeeps("UNWIND \$dated AS r MATCH (n:T) SET n.z = \$m + r.x")
        failsAndKeeps("MATCH (n:T) SET n.z = properties(n) + n.vn")
    }

    @Test
    fun `beside a text, a list, a map or null, and where it only reads, + is as before`() {
        over { store ->
            assertEquals(
                """[[["truea","atrue"],[true,1,2],[1,2,true],null,null]]""",
                store.run("MATCH (n:T) SET n.z = [true + n.vs, n.vs + true] RETURN [n.z, true + n.vl, n.vl + true, true + n.missing, n.missing + \$m]", parameters).replace(" ", ""),
            )
            assertEquals("""[[[1,2,{"a":1}],[{"a":1},1,2]]]""", store.run("MATCH (n:T) SET n.y = 1 RETURN [n.vl + \$m, \$m + n.vl]", parameters).replace(" ", ""))
            assertEquals("[[null,null,null]]", store.run("MATCH (n:T) RETURN [true + n.vn, \$m + n.vn, n.vb + \$m]", parameters).replace(" ", ""))
            // A null the row tells as JSON, an item of a list, is null too.
            assertEquals("[[null,null]]", store.run("MATCH (n:T) SET n.y = 1 RETURN [true + [n.missing][0], \$m + [n.missing][0]]", parameters).replace(" ", ""))
        }
        // A truth value or a map the statement makes that is null as it runs is null beside any value, as in Neo4j.
        over { store ->
            assertEquals(
                "[[null,null,null,null]]",
                store.run(
                    "MATCH (n:T) OPTIONAL MATCH (o:None) SET n.z = (n.missing = 1) + n.vn, n.y = (NOT n.missing) + n.vn, n.x = properties(o) + n.vn, n.w = o{.a} + n.vb " +
                        "RETURN [n.z, n.y, n.x, n.w]",
                ).replace(" ", ""),
            )
            // A parameter given null, and a map the statement makes that is null as it runs, are null beside any value.
            assertEquals(
                "[[null,null,null]]",
                store.run(
                    "MATCH (n:T) SET n.z = \$q + n.vn, n.y = n.vb + \$m, n.x = CASE WHEN n.vn > 5 THEN {a: 1} END + n.vb RETURN [n.z, n.y, n.x]",
                    mapOf("q" to null, "m" to null),
                ).replace(" ", ""),
            )
            assertEquals("""["trueb"]""", store.run("UNWIND \$rows AS r MATCH (n:T) SET n.z = true + r.x RETURN n.z", mapOf("rows" to listOf(mapOf("x" to "b")))).replace(" ", ""))
        }
        over { store ->
            assertEquals("[]", store.run("MATCH (n:T) WHERE n.vn = 4 SET n.z = true + n.vn RETURN n.z").replace(" ", ""))
            assertEquals(kept, store.run(left).replace(" ", ""))
        }
    }
}
