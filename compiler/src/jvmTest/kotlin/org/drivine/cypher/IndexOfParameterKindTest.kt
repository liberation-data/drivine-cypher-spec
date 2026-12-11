package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * drivine4j#566, drivine-cypher-spec#54: a list index given as a parameter whose value is a list or a map, and a list given
 * as a parameter indexed by a parameter of another kind, compiled and gave null, or on SQLite an item, where Neo4j refuses
 * each when it plans the statement. The statement is compiled for each call, so each parameter's kind is its value's: each
 * SQL store refuses it as it compiles (refusals.yaml, "Index of another kind"). A float index of 1.0 is refused too, as
 * Neo4j refuses it, where Oracle and SQLite read item 1; YAML can't carry it to every library, so it is pinned here.
 */
class IndexOfParameterKindTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private fun refused(cypher: String, parameters: Map<String, Any?>): List<String> = compilers.map { compiler ->
        assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher $parameters") { compiler.compile(cypher, parameters) }.message!!
    }

    private val list = listOf(1L, 2L, 3L)

    @Test
    fun `a list or a map given as the index of a list is refused`() {
        refused("RETURN [1, 2, 3][\$i]", mapOf("i" to listOf(1L))).forEach { assertEquals("A list is indexed by an integer, not a list, as in Neo4j.", it) }
        refused("RETURN [1, 2, 3][\$i]", mapOf("i" to mapOf("a" to 1L))).forEach { assertEquals("A list is indexed by an integer, not a map, as in Neo4j.", it) }
    }

    @Test
    fun `a list given as a parameter is refused an index of another kind`() {
        val kinds = mapOf<Any, String>("1" to "a text", true to "a truth value", 1.7 to "a float", 1.0 to "a float", listOf(1L) to "a list", mapOf("a" to 1L) to "a map")
        kinds.forEach { (index, noun) ->
            refused("RETURN \$l[\$i]", mapOf("l" to list, "i" to index)).forEach { assertEquals("A list is indexed by an integer, not $noun, as in Neo4j.", it, "i: $index") }
        }
    }

    @Test
    fun `a list given as a parameter is read by an integer one`() {
        compilers.forEach { it.compile("RETURN \$l[\$i]", mapOf("l" to list, "i" to 1L)) }
    }

    /** Each index of another kind than an integer, by its value and the noun a refusal names it by. */
    private val others = mapOf<Any, String>("1" to "a text", true to "a truth value", 1.7 to "a float", 1.0 to "a float", listOf(1L) to "a list", mapOf("a" to 1L) to "a map")

    @Test
    fun `a node's property is refused an index that is no integer nor text`() {
        mapOf<Any, String>(true to "a truth value", listOf(1L) to "a list", mapOf("a" to 1L) to "a map").forEach { (index, noun) ->
            listOf("MATCH (n) RETURN n.tags[\$i]", "MATCH ()-[r]->() RETURN r.tags[\$i]").forEach { cypher ->
                refused(cypher, mapOf("i" to index)).forEach { assertEquals("A property is indexed by an integer, not $noun, as in Neo4j.", it, "$cypher, i: $index") }
            }
        }
        // A float the statement writes, as Neo4j types it when it plans the statement; one given fails as it runs (below).
        mapOf("1.7" to "a float", "1.0" to "a float", "true" to "a truth value", "[1]" to "a list", "{a: 1}" to "a map").forEach { (item, noun) ->
            refused("MATCH (n) UNWIND [$item] AS k RETURN n.tags[k]", emptyMap()).forEach {
                assertEquals("A property is indexed by an integer, not $noun, as in Neo4j.", it, item)
            }
        }
        compilers.forEach { compiler ->
            listOf(1L, 1.7).forEach { compiler.compile("MATCH (n) RETURN n.tags[\$i]", mapOf("i" to it)) }
            compiler.compile("MATCH (n) UNWIND [1] AS k RETURN n.tags[k]", emptyMap())
            // A value of open kind is read by such a key as it runs, and fails where both are there (drivine4j#698).
            listOf(true, listOf(1L)).forEach { compiler.compile("RETURN \$m.l[\$i]", mapOf("m" to mapOf("l" to list), "i" to it)) }
            compiler.compile("WITH \$e AS e, \$i AS i RETURN e[i]", mapOf("e" to null, "i" to true))
        }
    }

    @Test
    fun `a slice is refused a bound that is no number`() {
        others.filterValues { it != "a float" }.forEach { (bound, noun) ->
            listOf("RETURN [1, 2, 3][\$i..]", "RETURN \$l[..\$i]", "RETURN [1, 2, 3][\$i..\$j]").forEach { cypher ->
                refused(cypher, mapOf("l" to list, "i" to bound, "j" to 2L)).forEach { assertEquals("A list is sliced by integers, not $noun, as in Neo4j.", it, "$cypher, i: $bound") }
            }
        }
        compilers.forEach { it.compile("RETURN \$l[\$i..]", mapOf("l" to list, "i" to 1L)) }
    }

    /** What [cypher] gives on SQLite in memory: its first row's value, as JSON text, or `fails: <message>`. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?>): String = SqliteHost.connection().use { c ->
        runCatching {
            val compiled = SqliteCypherCompiler("g").compile(cypher, parameters)
            c.prepareStatement(compiled.sql).use { s ->
                // SQLite numbers each name it binds by where it first comes; one the statement doesn't read is left out.
                compiled.parameters.filterKeys { it in compiled.sql }.entries.sortedBy { compiled.sql.indexOf(it.key) }
                    .forEachIndexed { i, (_, v) -> s.setObject(i + 1, v) }
                s.executeQuery().use { r -> r.next(); r.getString(1) ?: "null" }
            }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    @Test
    fun `a float given as the index of a value only the row tells fails as it runs, where the value is there`() {
        listOf(1.7, 1.0).forEach { i ->
            listOf(list, mapOf("a" to 1L)).forEach { l ->
                val parameters = mapOf("m" to mapOf("l" to l), "i" to i)
                val given = sqlite("RETURN \$m.l[\$i]", parameters)
                assertTrue(given.startsWith("fails: "), "i: $i, l: $l gave $given: ${SqliteCypherCompiler("g").compile("RETURN \$m.l[\$i]", parameters).sql}")
            }
            assertEquals("null", sqlite("RETURN \$m.x[\$i]", mapOf("m" to mapOf("l" to list), "i" to i)), "i: $i")
        }
        assertEquals("2", sqlite("RETURN \$m.l[\$i]", mapOf("m" to mapOf("l" to list), "i" to 1L)))
    }

    @Test
    fun `a list of nodes or relationships is refused a truth value, a list or a map given as its index`() {
        // Neo4j refuses each when it plans the statement, over no rows too, as it refuses one a WITH carries (#487), where the SQL
        // stores compiled it (#649). A text given keeps its refusal as a list's property; a float given fails as it runs.
        mapOf(true to "a truth value", listOf(0L) to "a list", mapOf("a" to 0L) to "a map").forEach { (index, noun) ->
            listOf(
                "MATCH (n) WITH collect(n) AS l RETURN l[\$k]", "MATCH ()-[r]->() WITH collect(r) AS l RETURN l[\$k]",
                // A statement that writes, and the step of a reduce(), which Oracle compiles apart.
                "MATCH (n) WITH collect(n) AS l CREATE (:Z {v: l[\$k].name})", "MATCH (n) WITH collect(n) AS l RETURN reduce(a = 0, x IN [1] | a + size(keys(l[\$k])))",
            ).forEach { cypher ->
                refused(cypher, mapOf("k" to index)).forEach { assertEquals("A list is indexed by an integer, not $noun, as in Neo4j.", it, "$cypher, k: $index") }
            }
        }
        refused("MATCH (n) WITH collect(n) AS l RETURN l[\$k]", mapOf("k" to "a")).forEach { assertEquals("A list has no properties.", it) }
        listOf(0L, 0, 1.5, 1.0, null).forEach { k -> compilers.forEach { it.compile("MATCH (n) WITH collect(n) AS l RETURN l[\$k]", mapOf("k" to k)) } }
    }

    @Test
    fun `a list a WITH carries is refused an index of another kind, given or carried, but a float carried fails as it runs`() {
        // Neo4j keeps a parameter's type through a WITH, and refuses an index of another kind of a list so carried when it plans
        // the statement, over no rows too (#487), where a SQL store gave null, or failed as a row reached it. A float carried as
        // the index is the exception: Neo4j fails it as it runs, and over no rows not at all.
        others.keys.forEach { index ->
            listOf("WITH \$l AS l RETURN l[\$i]", "WITH \$l AS l, \$i AS i RETURN l[i]").forEach { cypher ->
                val parameters = mapOf("l" to list, "i" to index)
                if (index is Double && "\$i]" !in cypher) assertTrue(sqlite(cypher, parameters).startsWith("fails: "), "$cypher, i: $index")
                else compilers.forEach { compiler -> assertThrows<CompilerException>("$cypher, i: $index") { compiler.compile(cypher, parameters) } }
            }
        }
        assertEquals("2", sqlite("WITH \$l AS l, \$i AS i RETURN l[i]", mapOf("l" to list, "i" to 1L)))
        // A float carried as the index of a list the statement makes, which no kind refuses as it compiles: SQLite gave the item below it.
        listOf("WITH [1, 2, 3] AS l, \$i AS i RETURN l[i]", "WITH \$i AS i RETURN [1, 2, 3][i]").forEach { cypher ->
            listOf(1.7, 1.0).forEach { i -> sqlite(cypher, mapOf("i" to i)).let { assertTrue(it.startsWith("fails: "), "$cypher, i: $i gave $it") } }
        }
        assertEquals("null", sqlite("WITH \$l AS l, \$i AS i RETURN l[i]", mapOf("l" to null, "i" to 1.7)))
        // An item of a list of maps, a map read with no test of its kind: SQLite gave null.
        assertTrue(sqlite("WITH [{a: 1}] AS l, \$i AS i RETURN l[0][i]", mapOf("i" to 0.0)).startsWith("fails: "))
        assertEquals("null", sqlite("WITH [{a: 1}, null] AS l, \$i AS i RETURN l[1][i]", mapOf("i" to 0.0)))
    }

    @Test
    fun `a key of a value of open kind compiles its subject once, at any depth`() {
        // The test of a float index read the subject before it read the key, and then again: each level of keys twice as
        // long as the one below it to compile (drivine4j#566).
        val cypher = "WITH \$m AS m RETURN m" + "['a']".repeat(24)
        val took = kotlin.time.measureTime { compilers.forEach { it.compile(cypher, mapOf("m" to emptyMap<String, Any>())) } }
        assertTrue(took.inWholeSeconds < 10, "$cypher took $took")
    }

    @Test
    fun `a key of a key of a value of open kind tested as it runs writes the value out once at each level`() {
        // The test of its kind wrote the subject out eight times, each level eight times the one below it: 180 MB at seven
        // levels, and none at eight (drivine4j#566). It is bound once where it is long.
        val cypher = "WITH \$m AS m RETURN m" + "[\$k]".repeat(12)
        compilers.forEach { compiler ->
            val sql = compiler.compile(cypher, mapOf("m" to emptyMap<String, Any>(), "k" to "a")).sql
            assertTrue(sql.length < 200_000, "${compiler::class.simpleName}: ${sql.length}")
            // So does a float a WITH carries as the index of the item of a list at such an index: 50 MB at eight levels.
            val floats = compiler.compile("WITH \$l AS l, \$i AS i RETURN l" + "[i]".repeat(12), mapOf("l" to list, "i" to 1.5)).sql
            assertTrue(floats.length < 200_000, "${compiler::class.simpleName}: ${floats.length}")
        }
        assertTrue(sqlite("WITH \$l AS l, \$i AS i RETURN l[i][i][i]", mapOf("l" to list, "i" to 1.5)).startsWith("fails: "))
        assertEquals("null", sqlite("WITH \$l AS l, \$i AS i RETURN l[i][i][i]", mapOf("l" to null, "i" to 1.5)))
        // A write's reduce() step tests each key as it runs, so it writes each level's value out once too: elsewhere a write
        // gathers its tests, and reads the key untested.
        // Oracle runs no reduce() in a write.
        val write = "WITH \$m AS m MATCH (n:T) SET n.v = reduce(a = null, x IN [1] | m" + "[\$k]".repeat(12) + ")"
        compilers.filter { it !is OracleCypherCompiler }.forEach { compiler ->
            val sql = compiler.compile(write, mapOf("m" to emptyMap<String, Any>(), "k" to "a")).sql
            assertTrue(sql.length < 200_000, "${compiler::class.simpleName}: ${sql.length}")
        }
        val parameters = { m: Any? -> mapOf("m" to mapOf("a" to m), "k" to "a") }
        val three = "WITH \$m AS m MATCH (n:T) SET n.v = reduce(a = null, x IN [1] | m[\$k][\$k][\$k])"
        SqliteStore().use { store ->
            store.run("CREATE (:T {v: 0})")
            store.run(three, parameters(mapOf("a" to mapOf("a" to 1L))))
            assertEquals("[1]", store.run("MATCH (n:T) RETURN n.v").replace(" ", ""))
            assertTrue(store.run(three, parameters(mapOf("a" to listOf(1L)))).startsWith("fails: "))
            assertEquals("[1]", store.run("MATCH (n:T) RETURN n.v").replace(" ", ""))
        }
    }

    @Test
    fun `a float given as the index of a value of open kind reads as null in a write, of a kind the store's operators take`() {
        // Gathered as a write's test, it read as a bare NULL, whose key Postgres reads by no operator (`NULL -> 'a'`): the
        // statement failed where the value is null, which Neo4j writes null for (drivine4j#566).
        val cypher = "MATCH (n:T) SET n.v = \$m.x[\$i].a"
        val parameters = mapOf("m" to mapOf("l" to list), "i" to 1.7)
        assertTrue("(NULL -" !in PostgresCypherCompiler("g").compile(cypher, parameters).sql)
        SqliteStore().use { store ->
            store.run("CREATE (:T {v: 1})")
            store.run(cypher, parameters)
            assertEquals("[null]", store.run("MATCH (n:T) RETURN n.v").replace(" ", ""))
            assertTrue(store.run("MATCH (n:T) SET n.v = \$m.l[\$i].a", parameters).startsWith("fails: "))
        }
    }
}
