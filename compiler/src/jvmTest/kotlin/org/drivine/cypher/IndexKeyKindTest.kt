package org.drivine.cypher

import org.drivine.cypher.sql.FailCode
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

    /**
     * spec#487: Neo4j types a parameter by its value when it plans the statement, and keeps that type through a `WITH` and a
     * `CALL`'s `RETURN`, so it refuses an index of the other kind of one carried so, over no rows too. Postgres and SQLite gave
     * null in a statement that reads, where a `CALL` or a `reduce()` carried it.
     */
    @Test
    fun `a parameter a WITH or a CALL carries is indexed as its value's kind, as when it is read itself`() {
        val l = mapOf("l" to listOf(1, 2))
        listOf(
            "WITH \$l AS l RETURN l['a']" to l,
            "CALL { RETURN \$l AS l } RETURN l['a']" to l,
            "CALL () { RETURN \$l AS l } RETURN l['a']" to l,
            "WITH \$l AS l WITH l AS m RETURN m['a']" to l,
            "WITH \$l AS l RETURN l['a'] LIMIT 0" to l,
            "MATCH (n) WITH n, \$l AS l RETURN l['a']" to l,
            "WITH \$l AS l RETURN reduce(s = 0, x IN [1] | l['a'])" to l,
            "WITH \$l AS l RETURN [x IN [1] | l['a']]" to l,
            "WITH \$k AS k RETURN [1][k]" to mapOf("k" to "a"),
            "WITH \$m AS m RETURN m[0]" to mapOf("m" to mapOf("a" to 1)),
            "WITH \$s AS s RETURN s[0]" to mapOf("s" to "abc"),
            "WITH \$k AS k MATCH (n) RETURN n[k]" to mapOf("k" to 0),
            // A text key of a property, as `n.x[\$k]` is (#484).
            "WITH \$k AS k MATCH (n) RETURN n.x[k]" to mapOf("k" to "a"),
            // A truth value carried as the index of a property, as `n.x[\$k]` is (drivine4j#566).
            "WITH \$k AS k MATCH (n) RETURN n.x[k]" to mapOf("k" to true),
            // In a statement that writes, refused before it writes, where it failed as it ran.
            "CALL { RETURN \$l AS l } WITH l CREATE (:Z {v: l['a']})" to l,
            "WITH \$l AS l MATCH (n) SET n.z = l['a']" to l,
            "WITH \$l AS l MERGE (:Z {v: l['a']})" to l,
            "WITH \$l AS l MATCH (n) FOREACH (x IN [1] | SET n.z = l['a'])" to l,
            "WITH \$l AS l MATCH (n) WHERE l['a'] IS NULL DELETE n" to l,
            "MATCH (n) CREATE (:Z) WITH \$l AS l RETURN l['a']" to l,
            // A list of nodes, in the step of a reduce() too, where it was read as it ran.
            "MATCH (n) WITH collect(n) AS l, \$k AS k RETURN l[k]" to mapOf("k" to "a"),
            "MATCH (n) WITH collect(n) AS l, \$k AS k RETURN l[k]" to mapOf("k" to true),
            "MATCH (n) WITH collect(n) AS l, \$k AS k RETURN reduce(s = null, x IN [1] | l[k])" to mapOf("k" to "a"),
            // A node, or its property, in the step of a reduce(), which Oracle's function was given as JSON of no kind.
            "WITH \$k AS k MATCH (n) RETURN reduce(s = 0, x IN [1] | n.x[k])" to mapOf("k" to true),
            "WITH \$k AS k MATCH (n) RETURN reduce(s = 0, x IN [1] | n.x[k])" to mapOf("k" to "a"),
            "WITH \$k AS k MATCH (n) RETURN reduce(s = 0, x IN [1] | n[k])" to mapOf("k" to 0),
            "MATCH (n) RETURN reduce(s = 0, x IN [1] | n.x[\$k])" to mapOf("k" to true),
            "MATCH (n) WITH n, 0 AS k RETURN reduce(s = [], x IN [1] | [y IN [1] | n[k]])" to emptyMap(),
            "MATCH (n) RETURN reduce(s = 0, x IN [1] | n.x[\$k])" to mapOf("k" to "a"),
            "MATCH (n) WITH n, 0 AS k RETURN reduce(s = 0, x IN [1] | n[k])" to emptyMap(),
            // By the step's own item, of the kind of the list's items.
            "MATCH (n) RETURN reduce(s = 0, k IN [0] | s + n[k])" to emptyMap(),
            "MATCH (n) RETURN reduce(s = 0, x IN ['a'] | s + n.x[x])" to emptyMap(),
        ).forEach { (cypher, parameters) ->
            compilers.forEach { compiler ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message!!
                assertTrue(refused.contains(" is indexed ") || refused.contains(" is not a list or a map"), "$cypher: $refused")
            }
        }
        // Of the kind it is indexed by, or a list's item unwound from one, it is read as before.
        listOf(
            "WITH \$l AS l RETURN l[0]" to l,
            "WITH \$m AS m RETURN m['a']" to mapOf("m" to mapOf("a" to 1)),
            "UNWIND \$ls AS l RETURN l['a']" to mapOf("ls" to listOf(listOf(1))),
            "WITH \$k AS k MATCH (n) RETURN n[k]" to mapOf("k" to "a"),
            "WITH null AS k, \$l AS l RETURN l[k]" to l,
            // A float carried as an index is no refusal: Neo4j fails it as it runs, and over no rows not at all.
            "WITH \$f AS f RETURN [1, 2][f] LIMIT 0" to mapOf("f" to 1.5),
            "WITH \$k AS k MATCH (n) RETURN n.x[k]" to mapOf("k" to 1),
            "WITH \$k AS k MATCH (n) RETURN n.x[k]" to mapOf("k" to 1.5),
            // A name bound again, or a value only the row tells the kind of, keeps no kind of the parameter.
            "WITH \$l AS l WITH {a: 1} AS l RETURN l['a']" to l,
            "WITH \$l AS l RETURN [l IN [{a: 1}] | l['a']]" to l,
            "WITH coalesce(\$l, {a: 1}) AS x RETURN x['a']" to l,
            "CALL { RETURN \$l AS x UNION RETURN \$m AS x } RETURN x['a']" to l + ("m" to mapOf("a" to 1)),
            "WITH \$l AS l RETURN l['a']" to mapOf("l" to null),
            "MATCH (n) WITH collect(n) AS l, \$k AS k RETURN l[k], reduce(s = null, x IN [1] | l[k])" to mapOf("k" to 0),
            "MATCH (n) WITH collect(n) AS l, \$k AS k RETURN l[k]" to mapOf("k" to 1.5),
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = null, k IN [0] | l[k])" to emptyMap(),
            "WITH \$k AS k MATCH (n) RETURN reduce(s = 0, x IN [1] | n.x[k] + size(n['a']))" to mapOf("k" to 1.5),
            "MATCH (n) WITH n, 0 AS k RETURN reduce(s = 0, k IN ['a'] | n[k]), reduce(s = [], x IN [1] | [k IN ['a'] | n[k]])" to emptyMap(),
        ).forEach { (cypher, parameters) -> compilers.forEach { it.compile(cypher, parameters) } }
        // A list carried so is read as a list, with no test of its kind as it runs: from the end, past it, and null among its items.
        SqliteStore().use { store ->
            listOf(
                "WITH \$l AS l RETURN [l[-1], l[5], l[-5], l[0]]" to mapOf("l" to listOf(null, 2, 3)),
                "CALL { RETURN \$l AS l } RETURN [l[-1], l[1][0]]" to mapOf("l" to listOf(1, listOf(4))),
                "WITH \$l AS l RETURN l[0]" to mapOf("l" to null),
            ).zip(listOf("[[3,null,null,null]]", "[[[4],4]]", "[null]")).forEach { (case, expected) ->
                assertEquals(expected, store.run(case.first, case.second).replace(" ", ""), case.first)
            }
        }
    }

    /**
     * spec#487: a list of nodes read by a key in the step of a `reduce()` is refused on Oracle too, as Postgres and SQLite
     * refuse it, where Oracle's function, given the list as JSON, read it as a map.
     */
    @Test
    fun `a list of nodes read by a key in a reduce()'s step is refused on each store`() {
        listOf(
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = 0, x IN [1] | l.v)",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = 0, x IN [1, 2] | l['a'].v)",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = [], x IN [1] | [y IN [1] | l.v])",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = false, x IN [1] | any(y IN [1] WHERE l.v = y))",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = {}, x IN [1] | l {.v})",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = [], x IN [1] | [(a)-->(b) | l.v])",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = [], x IN [1] | [(a)-->(b) WHERE l.v = 1 | b])",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
                assertEquals("A list has no properties.", refused, cypher)
            }
        }
        // An item of it, and a variable of that name the step, a comprehension or a quantifier binds of its own, are read as before.
        listOf(
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = 0, x IN [1] | l[0].v)",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = 0, l IN [{v: 1}] | l.v)",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = [], x IN [1] | [l IN [{v: 1}] | l.v])",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = false, x IN [1] | any(l IN [{v: 1}] WHERE l.v = 1))",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = 0, x IN [1] | size(l) + l[0].v + head(l).v)",
            "MATCH (n) WITH collect(n) AS l RETURN reduce(s = [], x IN [1] | [(a)-->(b) | b.v + size(l)])",
        ).forEach { cypher -> compilers.forEach { it.compile(cypher) } }
    }

    /**
     * #646: Oracle's `reduce()` step, compiled once more over the row's own columns only to be refused as the other stores refuse
     * it, refuses a node used as a value of another kind there, and leaves nothing of that compile in the statement: no hint its
     * comparison of a node's property set, where the step reads the property from JSON, nor a name it took or bound a literal
     * by; a reduce() in the step is refused as one there, as the step's own compile refuses it.
     */
    @Test
    fun `Oracle's reduce() step is refused as the other stores refuse it, and its compile to see leaves nothing`() {
        listOf(
            "MATCH (n) RETURN reduce(s = 0, x IN [1] | s + toInteger(n))",
            "MATCH (n) RETURN reduce(s = false, x IN [1] | s OR n)",
        ).forEach { cypher ->
            val messages = compilers.map { compiler -> assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message }
            assertEquals(1, messages.distinct().size, "$cypher: $messages")
        }
        val compared = OracleCypherCompiler("g").compile("MATCH (n) RETURN reduce(s = 0, x IN [1] | CASE WHEN n.v > x THEN s + 1 ELSE s END)").sql
        assertFalse("NO_JSON_TABLE_TRANSFORM" in compared, compared)
        // The names the step's own compile binds its values by are those it took before it was compiled to see, not the next.
        val keyed = OracleCypherCompiler("g").compile("MATCH (n) RETURN reduce(s = [], x IN [1] | s + keys(n))").sql
        assertEquals(listOf(2, 3), Regex("\\bsh(\\d+)\\.").findAll(keyed).map { it.groupValues[1].toInt() }.distinct().sorted().toList(), keyed)
        // Nor the name it bound a long literal by, which the function writes as it is: the next literal takes the first.
        val literals = OracleCypherCompiler("g").compile(
            "RETURN reduce(s = 0, x IN [1] | s + size([${(1..17).joinToString(", ")}])) AS a, [${(21..37).joinToString(", ")}] AS b",
        )
        assertEquals(setOf("_cyl_0"), literals.parameters.keys, literals.sql)
        // A reduce() in the step is refused as one, not compiled on, where the refusal of the lists its own step compares was given.
        val nested = "RETURN reduce(s = 0, x IN [1] | s + reduce(acc = 0, y IN [[1]] | CASE WHEN [1] < y THEN 1 ELSE 0 END))"
        assertEquals(
            "reduce() does not run on Oracle in the step of a reduce(): its function calls no function of the query's from SQL.",
            assertThrows<CompilerException>(nested) { OracleCypherCompiler("g").compile(nested) }.message,
        )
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
            assertTrue(sql.contains("TO_NUMBER('${FailCode.TYPE_MISMATCH.code}|$numberKeyOfMap ' || DECODE("), sql)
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
        // An item an UNWIND gives is of no kind the statement knows, so its key is tested as it runs. A parameter a WITH carries
        // keeps its value's kind, and Neo4j refuses the key of the other kind when it plans the statement (#487).
        val read = "UNWIND [\$expr] AS expr UNWIND [\$idx] AS idx RETURN expr[idx]"
        val carried = "WITH \$expr AS expr, \$idx AS idx RETURN expr[idx]"
        mapOf<Any, String>(true to "truth value", listOf(0) to "list", mapOf("a" to 0) to "map").forEach { (key, noun) ->
            listOf(mapOf("name" to "Apa"), listOf(10, 20)).forEach { subject ->
                val parameters = mapOf("expr" to subject, "idx" to key)
                each(read, parameters) { sql -> assertTrue(keyOfNoKind in sql) }
                assertEquals("fails: [SQLITE_ERROR] SQL error or missing database (${FailCode.TYPE_MISMATCH.code}|$keyOfNoKind $noun)", sqlite(read, parameters), "$subject[$key]")
                compilers.forEach { compiler -> assertThrows<CompilerException>("$subject[$key]") { compiler.compile(carried, parameters) } }
            }
        }
        assertTrue(sqlite("UNWIND ['name', true] AS k WITH {name: 'Apa'} AS m, k RETURN m[k]").endsWith("$keyOfNoKind truth value)"))
        // A null subject or key is null, and a number or a text reads as before.
        listOf(mapOf("expr" to null, "idx" to true) to "null", mapOf("expr" to mapOf("name" to "Apa"), "idx" to null) to "null",
            mapOf("expr" to mapOf("name" to "Apa"), "idx" to "name") to "\"Apa\"", mapOf("expr" to listOf(7, 8), "idx" to 1) to "8",
        ).forEach { (parameters, rows) -> assertEquals(rows, sqlite(read, parameters), "$parameters"); assertEquals(rows, sqlite(carried, parameters), "$parameters") }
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
        // An UNWIND's item is of a kind left open; a parameter a WITH carries is refused it as Neo4j plans the statement (#487).
        val read = "UNWIND [\$expr] AS expr RETURN expr[%s]"
        val carried = "WITH \$expr AS expr RETURN expr[%s]"
        mapOf("true" to "truth value", "[0]" to "list", "{a: 0}" to "map").forEach { (key, noun) ->
            listOf(mapOf("name" to "Apa"), listOf(10, 20)).forEach { subject ->
                assertTrue(sqlite(read.format(key), mapOf("expr" to subject)).endsWith("$keyOfNoKind $noun)"), "$subject[$key]")
                compilers.forEach { compiler -> assertThrows<CompilerException>("$subject[$key]") { compiler.compile(carried.format(key), mapOf("expr" to subject)) } }
            }
            assertEquals("null", sqlite(read.format(key), mapOf("expr" to null)), "null[$key]")
            assertEquals("null", sqlite(carried.format(key), mapOf("expr" to null)), "null[$key]")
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
    fun `a text, a number or a truth value read by a number is read only where it is a list, on Postgres and Oracle`() {
        // #644: Postgres keeps a text, a number or a truth value as a list of one, and `->` of a number read it so, the value
        // itself, where SQLite gives null; Oracle's lax path read it so too, by an index the row tells and by head() and last().
        val reads = listOf(
            "UNWIND [0, 1] AS i WITH ['ab', [5, 6]] AS l, i RETURN l[i][0]",
            "UNWIND ['ab', [5, 6]] AS x RETURN x[0]",
            "UNWIND ['ab', [5, 6]] AS x RETURN head(x)",
            "UNWIND ['ab', [5, 6]] AS x RETURN last(x)",
        )
        val postgres = PostgresCypherCompiler("g")
        reads.forEach { cypher -> postgres.compile(cypher).sql.let { assertTrue(Regex("""jsonb_typeof\(([^()]+)\) = 'array' THEN \(\1 -> """).containsMatchIn(it), "$cypher: $it") } }
        // The read's own guard, of a name the value is bound to: the UNWIND's of the list written tests its kind too.
        val oracle = OracleCypherCompiler("g")
        reads.forEach { cypher -> oracle.compile(cypher).sql.let { assertTrue(Regex("""JSON_VALUE\([^()' ]+, '\$\.type\(\)'\) = 'array' THEN""").containsMatchIn(it), "$cypher: $it") } }
        // A list the statement makes is read with no test.
        postgres.compile("WITH [5, 6] AS l RETURN l[0]").sql.let { assertFalse("jsonb_typeof" in it, it) }
    }

    @Test
    fun `an item taken out of another value is read by a number only where it is a list`() {
        // #644: a comparison reads an item's identity, which is read as the item is; Oracle's lax `$[0]` of a map gave the map's.
        val postgres = PostgresCypherCompiler("g")
        fun guarded(sql: String) = Regex("""jsonb_typeof\(([^()]+)\) = 'array' THEN \(\1 -> """).findAll(sql).count()
        val oracle = OracleCypherCompiler("g")
        fun oracleGuarded(sql: String) = Regex("""JSON_VALUE\(([^()' ]+), '\$\.type\(\)'\) = 'array' THEN """).findAll(sql).count()
        // The item, guarded, which holds the node's token in its one text (liberation-data/drivine-cypher-spec#931): no identity is read
        // beside it. The read of `l`, a list, isn't guarded.
        listOf("0", "i").forEach { at ->
            val cypher = "MATCH (n:Person) UNWIND [0, 1] AS i WITH [{`0`: n}, [n]] AS l, i, n RETURN l[i][$at] = n"
            postgres.compile(cypher).sql.let { assertEquals(1, guarded(it), "$cypher: $it") }
            oracle.compile(cypher).sql.let { assertEquals(1, oracleGuarded(it), "$cypher: $it") }
        }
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
