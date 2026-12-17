package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A stage that works a value out first, in a `WITH *` of its own, carries each UUID the statement made first by name, as the
 * star gives none: a projection beside it that reads one, `toUpper(randomUUID()) AS id`, was refused as not defined
 * (drivine-cypher-spec#768). Each statement compiles on every SQL store, makes one UUID for each row, in the query that reads
 * the rows, and gives only the columns it names. An aggregate's argument that calls randomUUID() is still refused, as in Neo4j.
 */
class MadeCarriedTest {

    private val uuid = mapOf("postgres" to Regex("""gen_random_uuid\("""), "oracle" to Regex("""\bUUID\("""), "sqlite" to Regex("""drivine_uuid\("""))

    private fun compilers() = listOf("postgres" to PostgresCypherCompiler("g"), "oracle" to OracleCypherCompiler("g"), "sqlite" to SqliteCypherCompiler("g"))

    /** That [cypher] compiles on each store to SQL that makes one UUID, in the query that reads the rows, and gives [names]. */
    private fun assertCarried(cypher: String, names: List<String>) {
        compilers().forEach { (store, compiler) ->
            val compiled = compiler.compile(cypher, emptyMap())
            val sql = compiled.sql
            // Not Oracle's key of a NaN, a UUID of its own in a GROUP BY, as NaN is equal to nothing.
            val lines = sql.lines().filterNot { it.trim().startsWith("GROUP BY ") }
            assertEquals(1, lines.sumOf { uuid.getValue(store).findAll(it).count() }, "$store: $cypher\n$sql")
            val made = lines.indexOfFirst { uuid.getValue(store).containsMatchIn(it) }
            // Made in the query that reads each node, beside no walk; beside one, in the query over the walk's rows.
            val from = lines.drop(made).first { it.trim().startsWith("FROM") }.trim()
            assertTrue(if ("-[*]->" in cypher) from == "FROM (" || from.startsWith("FROM g_node ") else from.startsWith("FROM g_node "), "$store: $cypher\n$sql")
            assertEquals(names, compiled.columns.map { it.name }, "$store: $cypher")
            // The rows' value is the items alone, none carried beside them.
            val first = sql.lines().first()
            assertEquals(names.size, Regex("""\b[a-z]+\d+\.c\d+\b""").findAll(first).map { it.value }.toSet().size, "$store: $cypher\n$sql")
        }
    }

    @Test
    fun `a term sorted by that is worked out first carries each UUID made first`() {
        // sortsFirst, beside a variable-length walk: the term, or a part of it, worked out in a WITH * of its own.
        assertCarried("MATCH (a:A)-[*]->(b) RETURN toUpper(randomUUID()) AS id ORDER BY datetime(b.at).minute", listOf("id"))
        assertCarried("MATCH (a:A)-[*]->(b) RETURN toUpper(randomUUID()) AS id, b.at AS at ORDER BY (datetime(b.at) + duration({minutes: b.m})).minute", listOf("id", "at"))
        assertCarried("MATCH (a:A)-[*]->(b) RETURN toUpper(randomUUID()) AS id, b.at AS at ORDER BY COUNT { MATCH (b)-->() } * datetime(b.at).minute", listOf("id", "at"))
        assertCarried("MATCH (a:A)-[*]->(b) WITH toUpper(randomUUID()) AS id, b ORDER BY datetime(b.at).minute RETURN id", listOf("id"))
    }

    @Test
    fun `in a CALL that makes a UUID, the UUID of each row it reads is carried past such a stage`() {
        // A CALL whose query holds a randomUUID() unwinds a UUID made for each row it reads first ("$seed row", madeAnew too):
        // past sharedFirst's and sortsFirst's WITH * in its query, it and the item's UUID are read still.
        listOf(
            "MATCH (a:A) CALL (a) { MATCH (a)-[*]->(b) RETURN toUpper(randomUUID()) AS u, count(datetime(b.at) + duration({minutes: b.m})) AS c } RETURN u, c" to listOf("u", "c") to 2,
            "MATCH (a:A) CALL (a) { MATCH (a)-[*]->(b) RETURN [y IN [1] | randomUUID()] AS u ORDER BY datetime(b.at).minute } RETURN a.v AS v, u" to listOf("v", "u") to 3,
        ).forEach { (statement, made) ->
            val (cypher, names) = statement
            compilers().forEach { (store, compiler) ->
                val compiled = compiler.compile(cypher, emptyMap())
                assertEquals(names, compiled.columns.map { it.name }, "$store: $cypher")
                // The row's UUID, made before the CALL, and the item's; in a comprehension's own expression, the one made for each
                // item there, read beside a UUID made first for the row of the CALL's query (seeded), as in Neo4j.
                val lines = compiled.sql.lines().filterNot { it.trim().startsWith("GROUP BY ") }
                assertEquals(made, lines.sumOf { uuid.getValue(store).findAll(it).count() }, "$store: $cypher\n${compiled.sql}")
            }
        }
    }

    @Test
    fun `an item made anew that a term sorted by reads, made first, carries each other UUID made first`() {
        // sortsFirst's item made anew, `randomUUID() AS u`, made first in a WITH * of its own, beside `toUpper(randomUUID())`.
        // Two UUIDs for each row, one for each item, as in Neo4j.
        compilers().forEach { (store, compiler) ->
            val cypher = "MATCH (a:A)-[*]->(b) RETURN toUpper(randomUUID()) AS id, randomUUID() AS u ORDER BY toUpper(u) + datetime(b.at).minute"
            val compiled = compiler.compile(cypher, emptyMap())
            val lines = compiled.sql.lines().filterNot { it.trim().startsWith("GROUP BY ") }
            assertEquals(2, lines.sumOf { uuid.getValue(store).findAll(it).count() }, "$store: $cypher\n${compiled.sql}")
            assertEquals(listOf("id", "u"), compiled.columns.map { it.name }, "$store: $cypher")
            assertEquals(2, Regex("""\b[a-z]+\d+\.c\d+\b""").findAll(compiled.sql.lines().first()).map { it.value }.toSet().size, "$store: $cypher\n${compiled.sql}")
        }
    }

    @Test
    fun `an aggregate's argument worked out first carries each UUID made first`() {
        // sharedFirst: an argument that binds a value or is costly, beside a key made of a UUID.
        assertCarried("MATCH (a:A) WITH a.v AS v, toUpper(randomUUID()) AS id, count(datetime(a.at) + duration({minutes: a.m})) AS c RETURN v, id, c", listOf("v", "id", "c"))
        assertCarried("MATCH (a:A) RETURN toUpper(randomUUID()) AS id, count(datetime(a.at) + duration({minutes: a.m})) AS c", listOf("id", "c"))
        assertCarried("MATCH (a:A) RETURN a.v AS v, toUpper(randomUUID()) AS id, max(datetime(a.at)) AS c", listOf("v", "id", "c"))
    }

    @Test
    fun `an aggregate's CASE holding a subquery worked out first carries each UUID made first`() {
        // casesFirst, on Oracle, which aggregates no CASE holding a subquery: worked out first in a WITH * of its own.
        val case = "CASE WHEN a.x > 1 THEN [a.w] ELSE [toString(COUNT { MATCH (a)-->() })] END"
        assertCarried("MATCH (a:A) RETURN a.v AS v, toUpper(randomUUID()) AS id, collect($case) AS c", listOf("v", "id", "c"))
        assertCarried("MATCH (a:A) RETURN toUpper(randomUUID()) AS id, collect($case) AS c", listOf("id", "c"))
        assertCarried("MATCH (a:A) WITH a.v AS v, toUpper(randomUUID()) AS id, count(CASE WHEN a.x > 1 THEN COUNT { MATCH (a)-->() } END) AS c RETURN v, id, c", listOf("v", "id", "c"))
    }

    @Test
    fun `an aggregate whose argument calls randomUUID() beside such a stage is still refused`() {
        listOf(
            "MATCH (a:A) RETURN a.v AS v, collect(randomUUID()) AS u, count(datetime(a.at) + duration({minutes: a.m})) AS c",
            "MATCH (a:A)-[*]->(b) RETURN collect(toUpper(randomUUID())) AS ids ORDER BY size(ids)",
            "MATCH (a:A) RETURN a.v AS v, collect(CASE WHEN a.x > 1 THEN [randomUUID()] ELSE [toString(COUNT { MATCH (a)-->() })] END) AS c",
        ).forEach { cypher ->
            compilers().forEach { (store, compiler) ->
                val error = assertFailsWith<Exception>("$store: $cypher") { compiler.compile(cypher, emptyMap()) }
                assertTrue("randomUUID() makes a value anew" in error.message.orEmpty(), "$store: $cypher\n${error.message}")
            }
        }
    }
}
