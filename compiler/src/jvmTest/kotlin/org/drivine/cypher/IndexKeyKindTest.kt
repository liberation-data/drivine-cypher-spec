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
 * drivine4j#698: a map, a node or a relationship read by a number key, or a list read by a text key, fails as Neo4j fails
 * it: when the statement is compiled where both kinds are known, a parameter's by its value, and as it runs otherwise,
 * where Oracle gave the whole map and Postgres and SQLite null. What each store gives is the spec's, in `queries.yaml`
 * ("A map, a node or a list read by a key of another kind"): this is what each store is given.
 */
class IndexKeyKindTest {

    /** SqlCypherCompiler.NUMBER_KEY_OF_MAP and TEXT_INDEX_OF_LIST, which its protected companion holds. */
    private val numberKeyOfMap = "A map, a node or a relationship is read by a text key, as in Neo4j, not a"
    private val textIndexOfList = "A list is indexed by an integer, as in Neo4j, not a"
    private val keyOfNoKind = "A list is indexed by an integer, and a map, a node or a relationship read by a text key, as in Neo4j, not a"

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private fun each(cypher: String, parameters: Map<String, Any?> = emptyMap(), check: (String) -> Unit) = compilers.forEach { compiler ->
        val sql = compiler.compile(cypher, parameters).sql
        runCatching { check(sql) }.onFailure { throw AssertionError("${compiler::class.simpleName}, $cypher: $sql", it) }
    }

    @Test
    fun `a node, a relationship or a map given read by a number, and a list given by a text, are refused`() {
        listOf(
            "MATCH (p:Person) RETURN p[\$k]" to mapOf("k" to 0),
            "MATCH (p:Person) WITH p, 0 AS k RETURN p[k]" to emptyMap(),
            "MATCH ()-[r]->() WITH r, 0 AS k RETURN r[k]" to emptyMap(),
            "RETURN \$m[0]" to mapOf("m" to mapOf("a" to 1)),
            "RETURN \$l[\$k]" to mapOf("l" to listOf(1), "k" to "a"),
        ).forEach { (cypher, parameters) ->
            compilers.forEach { compiler ->
                val refused = assertThrows<CompilerException>(cypher) { compiler.compile(cypher, parameters) }.message!!
                assertTrue(refused.contains(" is indexed by "), "$cypher: $refused")
            }
        }
    }

    @Test
    fun `a value of a kind left open is tested as it runs, for either key`() {
        each("MATCH (n) UNWIND [0, 'a'] AS k RETURN n.x[k]") { sql ->
            assertTrue(numberKeyOfMap in sql && textIndexOfList in sql)
        }
    }

    @Test
    fun `a value of a known kind is not tested, and fails only a key of the other kind, where it isn't null`() {
        // A node, a relationship and a map given are read as a map; a list split from a text as a list.
        listOf("MATCH (n) UNWIND [0, 'a'] AS k RETURN n[k]", "MATCH ()-[n]->() UNWIND [0, 'a'] AS k RETURN n[k]", "UNWIND [0, 'a'] AS k RETURN \$m[k]").forEach { cypher ->
            each(cypher, mapOf("m" to mapOf("a" to 1))) { sql ->
                assertFalse(textIndexOfList in sql)
                assertTrue(sql.indexOf("CASE WHEN NOT ") in 0 until sql.indexOf(numberKeyOfMap))
            }
        }
        listOf("WITH split(\$s, ',') AS l UNWIND [0, 'a'] AS k RETURN l[k]", "UNWIND [0, 'a'] AS k RETURN [10, 20][k]").forEach { cypher ->
            each(cypher, mapOf("s" to "a,b")) { sql ->
                assertFalse(numberKeyOfMap in sql)
                assertTrue(sql.indexOf("CASE WHEN NOT ") in 0 until sql.indexOf(textIndexOfList))
            }
        }
    }

    @Test
    fun `a list of nodes or relationships read by a key that may be no integer fails it, and by an integer is not tested`() {
        // spec#232: SQLite read the text as 0, and gave the list's first node; a float or a truth value it read as an integer.
        listOf(
            "MATCH (n:Person) WITH collect(n) AS l, 'a' AS k RETURN l[k]" to emptyMap(),
            "MATCH ()-[r]->() WITH collect(r) AS l, 'a' AS k RETURN l[k]" to emptyMap(),
            "MATCH (n:Person) WITH collect(n) AS l UNWIND ['a', 0] AS k RETURN l[k]" to emptyMap(),
            "MATCH (n:Person) WITH collect(n) AS l UNWIND [1.5, true] AS k RETURN l[k]" to emptyMap(),
            "MATCH (n:Person) WITH collect(n) AS l RETURN l[\$k]" to mapOf("k" to 1.5),
        ).forEach { (cypher, parameters) ->
            each(cypher, parameters) { sql ->
                assertTrue(textIndexOfList in sql)
                // The index is read where it is an integer or null, and fails otherwise, whatever its kind.
                assertTrue(sql.indexOf(" OR ") in 0 until sql.indexOf(textIndexOfList))
            }
        }
        listOf(
            "MATCH (n:Person) WITH collect(n) AS l RETURN l[0]",
            "MATCH (n:Person) WITH collect(n) AS l, 1 AS k RETURN l[k]",
            "MATCH (n:Person) WITH collect(n) AS l RETURN l[\$k]" to mapOf("k" to 1),
        ).forEach { case ->
            val (cypher, parameters) = case as? Pair<*, *> ?: (case to emptyMap<String, Any?>())
            @Suppress("UNCHECKED_CAST")
            each(cypher as String, parameters as Map<String, Any?>) { assertFalse(textIndexOfList in it) }
        }
    }

    @Test
    fun `an item taken out of another value is read untested`() {
        each("MATCH (n) UNWIND [0, 'a'] AS k RETURN n.x[0..1][k]") { sql -> assertFalse(numberKeyOfMap in sql || textIndexOfList in sql) }
        // Only the item n.x[0] is tested, by its number.
        each("MATCH (n) UNWIND [0, 'a'] AS k RETURN n.x[0][k]") { sql ->
            assertFalse(textIndexOfList in sql)
            assertEquals(1, sql.split(numberKeyOfMap).size - 1)
        }
    }

    @Test
    fun `Oracle names the key's kind as the text it is, and reads every entry on the CLOB route`() {
        val oracle = OracleCypherCompiler("g")
        listOf("MATCH (n:Doc) UNWIND ['long', 0] AS k RETURN n.x[k]", "MATCH (n:Doc) WITH n {.*} AS m UNWIND ['long', 0] AS k RETURN m[k]").forEach { cypher ->
            val sql = oracle.compile(cypher).sql
            assertEquals(emptyList(), OracleReads.unsafe(sql).map { "${it.source} ${it.path}" }, sql)
            assertTrue(sql.contains("TO_NUMBER('$numberKeyOfMap ' || DECODE("), sql)
            assertFalse(sql.contains("'$numberKeyOfMap ' || TO_CHAR("), sql)
        }
    }

    /** What [cypher] gives on SQLite in memory: its first row's value as JSON text, or `fails: <message>`. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?> = emptyMap()): String = SqliteHost.connection().use { c ->
        runCatching {
            val compiled = SqliteCypherCompiler("g").compile(cypher, parameters)
            c.prepareStatement(compiled.sql).use { s ->
                // SQLite numbers a parameter by where the SQL first names it, not by the order the compiler lists them in.
                compiled.parameters.entries.sortedBy { Regex("\\$${Regex.escape(it.key)}\\b").find(compiled.sql)?.range?.first ?: Int.MAX_VALUE }
                    .forEachIndexed { i, (_, v) -> s.setObject(i + 1, v) }
                s.executeQuery().use { r -> r.next(); r.getString(1) ?: "null" }
            }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    @Test
    fun `a key that is neither a number nor a text fails as it runs, where neither side is null`() {
        val read = "WITH \$expr AS expr, \$idx AS idx RETURN expr[idx]"
        mapOf<Any, String>(true to "truth value", listOf(0) to "list", mapOf("a" to 0) to "map").forEach { (key, noun) ->
            listOf(mapOf("name" to "Apa"), listOf(10, 20)).forEach { subject ->
                val parameters = mapOf("expr" to subject, "idx" to key)
                each(read, parameters) { sql -> assertTrue(keyOfNoKind in sql) }
                assertEquals("fails: [SQLITE_ERROR] SQL error or missing database ($keyOfNoKind $noun)", sqlite(read, parameters), "$subject[$key]")
            }
        }
        assertTrue(sqlite("UNWIND ['name', true] AS k WITH {name: 'Apa'} AS m, k RETURN m[k]").endsWith("$keyOfNoKind truth value)"))
        // A null subject or key is null, and a number or a text reads as before.
        listOf(mapOf("expr" to null, "idx" to true) to "null", mapOf("expr" to mapOf("name" to "Apa"), "idx" to null) to "null",
            mapOf("expr" to mapOf("name" to "Apa"), "idx" to "name") to "\"Apa\"", mapOf("expr" to listOf(7, 8), "idx" to 1) to "8",
        ).forEach { (parameters, rows) -> assertEquals(rows, sqlite(read, parameters), "$parameters") }
    }

    @Test
    fun `a key of a kind the statement knows is not tested for another`() {
        each("MATCH (n) WITH n, 'a' AS k RETURN n[k]") { sql -> assertFalse(keyOfNoKind in sql) }
        each("MATCH (n) WITH n.x AS l, 0 AS k RETURN l[k]") { sql -> assertFalse(keyOfNoKind in sql) }
        // An item taken out of another value is read with no test of its kind, but its key's is tested: it reads the item once.
        each("MATCH (n) UNWIND [0, true] AS k RETURN n.x[0..1][k]") { sql -> assertEquals(1, sql.split(keyOfNoKind).size - 1) }
        assertTrue(sqlite("UNWIND [0, true] AS k WITH [[5, 6]] AS l, k RETURN l[0..1][k]").endsWith("$keyOfNoKind truth value)"))
    }

    @Test
    fun `a key written as a truth value, a list or a map fails a value of a kind left open as it runs`() {
        val read = "WITH \$expr AS expr RETURN expr[%s]"
        mapOf("true" to "truth value", "[0]" to "list", "{a: 0}" to "map").forEach { (key, noun) ->
            listOf(mapOf("name" to "Apa"), listOf(10, 20)).forEach { subject ->
                assertTrue(sqlite(read.format(key), mapOf("expr" to subject)).endsWith("$keyOfNoKind $noun)"), "$subject[$key]")
            }
            assertEquals("null", sqlite(read.format(key), mapOf("expr" to null)), "null[$key]")
        }
    }

    @Test
    fun `an item of a list given that may not be there is not refused`() {
        // Neo4j types a parameter as any value, so only a map that is there fails: an item past the end, or at a null, is null.
        val given = mapOf("l" to listOf(mapOf("a" to 1)), "i" to null)
        listOf("RETURN \$l[5][0]", "RETURN \$l[-2][0]", "RETURN \$l[\$i][0]").forEach { cypher ->
            assertEquals("null", sqlite(cypher, given), cypher)
        }
        // An index given reads the item at it, as an index written does.
        val mixed = mapOf("l" to listOf(mapOf("a" to 1), listOf(5)), "i" to 1)
        assertEquals("5", sqlite("RETURN \$l[\$i][0]", mixed))
        compilers.forEach { compiler -> assertThrows<CompilerException> { compiler.compile("RETURN \$l[\$i][0]", mixed + ("i" to 0)) } }
    }

    @Test
    fun `an item of a list of maps, nodes or lists is of that kind, and a key of the other kind is refused`() {
        listOf(
            "WITH [{a: 1}] AS l RETURN l[0][0]" to emptyMap(),
            "WITH [{a: 1}, {b: 2}] AS l UNWIND [0, 1] AS i RETURN l[i][0]" to emptyMap(),
            "MATCH (n:Person) WITH collect(n) AS l RETURN l[0][0]" to emptyMap(),
            "WITH [[1], [2]] AS l RETURN l[0]['a']" to emptyMap(),
            "RETURN \$l[0][\$k]" to mapOf("l" to listOf(mapOf("a" to 1)), "k" to 0),
            "RETURN \$l[0]['a']" to mapOf("l" to listOf(listOf(1), listOf(2))),
        ).forEach { (cypher, parameters) ->
            compilers.forEach { compiler ->
                val refused = assertThrows<CompilerException>(cypher) { compiler.compile(cypher, parameters) }.message!!
                assertTrue(refused.contains(" is indexed by "), "$cypher: $refused")
            }
        }
        // Of items of other kinds, only the row tells, and the item is read untested.
        each("UNWIND [0, 1] AS i WITH [{a: 1}, [5, 6]] AS l, i RETURN l[i][0]") { sql -> assertFalse(numberKeyOfMap in sql) }
        assertEquals("1", sqlite("WITH [{a: 1}] AS l RETURN l[0]['a']"))
        assertEquals("6", sqlite("WITH [[5, 6]] AS l RETURN l[0][1]"))
        // Of a list given, the item at the index given is of its own kind, whatever the others are.
        val mixed = mapOf("l" to listOf(mapOf("a" to 1), listOf(5)))
        compilers.forEach { compiler -> assertThrows<CompilerException> { compiler.compile("RETURN \$l[0][0]", mixed) } }
        assertEquals("5", sqlite("RETURN \$l[1][0]", mixed))
        // A temporal value given is no map.
        each("RETURN \$l[0][0]", mapOf("l" to listOf(mapOf("\$t" to "date", "v" to "2024-01-02")))) { sql -> assertFalse(numberKeyOfMap in sql) }
    }

    @Test
    fun `a negative index of a list given reads the item from the end`() {
        // `-1` is a negated literal: the item at -1 is the last, not the second.
        val mixed = mapOf("l" to listOf(mapOf("a" to 1), listOf(5), listOf(6)))
        assertEquals("6", sqlite("RETURN \$l[-1][0]", mixed))
        assertEquals("5", sqlite("RETURN \$l[-2][0]", mixed))
        compilers.forEach { compiler -> assertThrows<CompilerException> { compiler.compile("RETURN \$l[-3][0]", mixed) } }
    }
}
