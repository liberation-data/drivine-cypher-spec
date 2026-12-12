package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#681: `+` of two maps puts them together as Neo4j does, where the SQL stores gave null:
 * the keys of both, the right side's value at a key both hold, a nested map replaced and not merged into, a key whose value is
 * null kept. Run on SQLite in memory; queries.yaml pins the same on each store. A node or a relationship beside a map is
 * refused, as Neo4j refuses it when it plans the statement. A `+` of sides the statement knows are no maps compiles as before.
 */
class MapPlusMapTest {
    private val seed = "CREATE (:T {a: 1, b: 7, vn: 3, vs: 'a'})"
    private val parameters = mapOf("m" to mapOf("a" to 1, "b" to 9), "n" to null)

    private fun <T> over(body: (SqliteStore) -> T): T = SqliteStore().use { store -> store.run(seed); body(store) }

    private fun run(cypher: String) = over { it.run(cypher, parameters).replace(" ", "") }

    @Test
    fun `two maps are put together as in Neo4j`() {
        assertEquals("""[[{"a":1,"b":2}]]""", run("RETURN [{a: 1} + {b: 2}]"))
        assertEquals("""[[{"a":1,"b":2}]]""", run("RETURN [{a: 1, b: 1} + {b: 2}]"))
        assertEquals("""[[{"a":null},{"a":null,"b":1}]]""", run("RETURN [{a: 1} + {a: null}, {a: null} + {b: 1}]"))
        assertEquals("""[[{"a":{"y":2}}]]""", run("RETURN [{a: {x: 1}} + {a: {y: 2}}]"))
        assertEquals("""[[{"a":1},{"a":1},{}]]""", run("RETURN [{} + {a: 1}, {a: 1} + {}, {} + {}]"))
        assertEquals("""[[{"b":5,"c":3,"a":2}]]""", run("RETURN [{b: 1, c: 3} + {a: 2, b: 5}]"))
        assertEquals("""[[{"a":true,"e":false,"b":"s","c":[1,2],"d":1.5}]]""", run("RETURN [{a: true, e: false} + {b: 's', c: [1, 2], d: 1.5}]"))
        assertEquals("[[null,null,null]]", run("RETURN [{a: 1} + null, null + {a: 1}, \$n + {a: 1}]"))
        assertEquals("""[[{"a":1,"b":2},{"b":9,"a":1}]]""", run("RETURN [\$m + {b: 2}, {b: 2} + \$m]"))
        assertEquals("""[[{"a":1,"b":2,"vn":3,"vs":"a"},{"c":3,"a":1}]]""", run("MATCH (n:T) RETURN [properties(n) + {b: 2}, {c: 3} + n{.a}]"))
        assertEquals("""[[{"a":1,"b":2}]]""", run("WITH {a: 1} AS x, {b: 2} AS y RETURN [x + y]"))
        assertEquals("""[[{"a":1},1],[1,{"a":1}]]""".let { "[$it]" }, run("RETURN [{a: 1} + [1], [1] + {a: 1}]"))
    }

    @Test
    fun `each kind of value a map holds is kept as it is`() {
        // json_each gives each value bare: a text that looks like JSON stays a text, NaN given stays tagged, numbers keep each digit.
        val given = mapOf("nan" to Double.NaN, "t" to "{\"a\":1}")
        assertEquals(
            """[[{"a":"[1]","b":"{\"a\":1}","c":"{\"a\":1}","d":{"${'$'}numberDouble":"NaN"},"a.b":1,"e":9007199254740993,"f":0.30000000000000004,"g":[1,{"h":false}],"it's":2}]]""",
            over { it.run("RETURN [{a: '[1]', b: '{\"a\":1}', c: \$t, d: \$nan} + {e: 9007199254740993, f: 0.30000000000000004, g: [1, {h: false}], `a.b`: 1, `it's`: 2}]", given).replace(" ", "") },
        )
        // A float given beside a map is refused, not mistaken for one (NaN on SQLite is a tagged object).
        for (cypher in listOf("RETURN {a: 1} + \$nan", "RETURN \$nan + {a: 1}")) assertTrue(over { it.run(cypher, given) }.startsWith("fails: + of a map takes a map or a list, not a float"), cypher)
        // A stored temporal value, a tagged map, is no map: null, as before.
        assertEquals("[[null,null]]", over { store -> store.run("MATCH (n:T) SET n.d = date('2024-01-01')"); store.run("MATCH (n:T) RETURN [{x: 1} + n.d, n.d + {x: 1}]") })
    }

    @Test
    fun `a map that holds an aggregate is put together`() {
        // SQLite's merge reads each map in a subquery, which took the aggregate from its group: misuse of aggregate count().
        assertEquals("""[{"c":1,"b":1}]""", run("MATCH (n:T) RETURN {c: count(*)} + {b: 1}"))
        assertEquals("""[{"a":1,"b":9,"s":[1]}]""", run("MATCH (n:T) RETURN \$m + {s: collect(n.a)}"))
        assertEquals("""[{"c":1,"x":1}]""", run("MATCH (n:T) WITH {c: count(*)} + {x: 1} AS m RETURN m"))
    }

    @Test
    fun `a map put together in a write is written`() {
        over { store ->
            assertEquals("""[["a","b"]]""", store.run("MATCH (n:T) SET n.z = keys({b: 2} + \$m) RETURN n.z", parameters).replace(" ", ""))
            assertEquals("[[1,2,9]]", store.run("MATCH (n:T) WITH n, {b: 2} + \$m AS m SET n += m RETURN [n.a, n.vn - 1, n.b]", parameters).replace(" ", ""))
            assertEquals("""[["a","b","c","vn","vs","z"]]""", store.run("MATCH (n:T) WITH n, properties(n) + {c: 1} AS m SET n = m RETURN keys(n)").replace(" ", ""))
            // Where the merge was null, a CASE, a MERGE and a WHERE that chooses what a write deletes each took another way.
            assertEquals("""["gone"]""", store.run("MATCH (n:T) SET n.w = CASE WHEN ({a: 1} + {a: null}).a IS NULL THEN 'gone' ELSE 'kept' END RETURN n.w"))
            assertEquals("[2]", store.run("MERGE (u:U {k: ({a: 1} + {a: 2}).a}) RETURN u.k"))
            assertEquals("[1]", store.run("MATCH (n:T) WHERE ({a: n.a} + \$m).b = 9 DELETE n RETURN count(*)", parameters))
            assertEquals("[0]", store.run("MATCH (n:T) RETURN count(n)"))
        }
    }

    @Test
    fun `a map only the row tells is put together beside a map the statement knows, and beside another such is null`() {
        val maps = mapOf("ms" to listOf(mapOf("a" to 1), mapOf("b" to 2)))
        assertEquals("""[[{"z":0,"a":1},{"a":1,"z":0}]]""", over { it.run("UNWIND \$ms AS m WITH m LIMIT 1 RETURN [{z: 0} + m, m + {z: 0}]", maps) }.replace(" ", ""))
        // The limit README.md names: two maps whose kind only the row tells compile as a + of any two values (#681).
        assertEquals("[null]", over { it.run("RETURN reduce(acc = {z: 0}, m IN \$ms | acc + m)", maps) })
    }

    @Test
    fun `a node or a relationship beside a map is refused`() {
        for (cypher in listOf("MATCH (n:T) RETURN n + {b: 2}", "MATCH (n:T) RETURN {a: 1} + n", "MATCH ()-[r]->() RETURN r + {b: 2}")) {
            val compiled = runCatching { SqliteCypherCompiler("g").compile(cypher) }
            assertTrue(compiled.exceptionOrNull()?.message?.contains("takes a list, not a map") == true, "$cypher: $compiled")
        }
    }

    @Test
    fun `a sum the statement knows holds no map compiles as before`() {
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            for (cypher in listOf("RETURN 1 + 2", "MATCH (n) RETURN n.a + 1", "MATCH (n) RETURN n.a + 'x'", "MATCH (n) RETURN n.a + [1]")) {
                assertFalse(compiler.compile(cypher).sql.let { "|| " in it && "jsonb_typeof" in it && "'object'" in it || "MERGE '" in it || "json_group_object" in it }, "${compiler::class.simpleName}: $cypher")
            }
            assertTrue(compiler.compile("MATCH (n) RETURN properties(n) + n.b").sql.let { "MERGE '" in it || "json_group_object" in it || "'object' AND" in it }, "${compiler::class.simpleName}")
            // A + whose side is a sum of a number is no map, whatever the other side.
            assertFalse(compiler.compile("MATCH (n) RETURN n.a + 1 + {b: 1}").sql.let { "MERGE '" in it || "json_group_object" in it }, "${compiler::class.simpleName}")
            assertFalse(compiler.compile("MATCH (n) RETURN n.a + n.b").sql.let { "MERGE '" in it || "json_group_object" in it }, "${compiler::class.simpleName}")
        }
    }
}
