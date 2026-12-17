package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An order term that reads an item made anew, `randomUUID() AS u` or `rand() AS r`, by its name, beside what is none of the
 * items, sorts by the value the item gives, as Neo4j does: the item is made first, and the term reads its column. Worked out
 * of the item's expression, the term made the value again, and the rows came back sorted by values none of them is given
 * (drivine-cypher-spec#776).
 */
class AnewOrderTermTest {

    private val uuid = mapOf("postgres" to Regex("""gen_random_uuid\("""), "oracle" to Regex("""\bUUID\(\)"""), "sqlite" to Regex("""drivine_uuid\("""))
    private val rand = mapOf("postgres" to Regex("""\brandom\(\)"""), "oracle" to Regex("""DBMS_RANDOM\.VALUE"""), "sqlite" to Regex("""\brandom\(\)"""))

    private fun compilers() = listOf("postgres" to PostgresCypherCompiler("g"), "oracle" to OracleCypherCompiler("g"), "sqlite" to SqliteCypherCompiler("g"))

    @Test
    fun `an item made anew that an order term reads beside what is no item is made once for each row`() {
        // Each statement, and the calls it makes: one for each item that makes a value anew.
        listOf(
            "MATCH (a:A) RETURN toUpper(randomUUID()) AS id, randomUUID() AS u ORDER BY toUpper(u) + datetime(a.at).minute" to 2,
            "MATCH (a:A) RETURN toUpper(randomUUID()) AS id, randomUUID() AS u ORDER BY toUpper(u) + datetime(a.at).minute SKIP 1 LIMIT 5" to 2,
            "MATCH (a:A) RETURN randomUUID() AS u ORDER BY toUpper(u) + a.name" to 1,
            "MATCH (a:A) RETURN randomUUID() AS u ORDER BY u + a.name DESC, u" to 1,
            "MATCH (a:A) RETURN randomUUID() AS u ORDER BY COUNT { MATCH (x:A) WHERE x.name <= u } DESC, u" to 1,
            "MATCH (a:A)-[*]->(b) RETURN toUpper(randomUUID()) AS id, randomUUID() AS u ORDER BY toUpper(u) + datetime(b.at).minute" to 2,
            "MATCH (a:A) RETURN rand() AS r ORDER BY r + size(a.name)" to 1,
            // Made in a comprehension's body, beside a UUID made first for the row, and then the list made first whole: read
            // in the term, the comprehension made it again.
            "MATCH (a:A) RETURN [x IN range(1, 2) | randomUUID()] AS us ORDER BY us[0] + a.name" to 2,
            "MATCH (a:A) RETURN [x IN range(1, 2) | randomUUID()] AS us ORDER BY us[0]" to 2,
            "MATCH (a:A) RETURN randomUUID() + [x IN [1] | randomUUID()][0] AS u ORDER BY u + 'x'" to 3,
            // Beside an item whose UUID is made first, in the WITH before: carried past the list's own, not refused as not defined.
            "MATCH (a:A) RETURN toUpper(randomUUID()) AS id, [x IN range(1, 2) | randomUUID()] AS us ORDER BY us[0] + a.name" to 3,
            "MATCH (a:A) RETURN randomUUID() AS id, [x IN range(1, 2) | randomUUID()] AS us ORDER BY us[0] + a.name, id + a.name" to 3,
        ).forEach { (cypher, calls) ->
            compilers().forEach { (store, compiler) ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                val made = (if ("rand()" in cypher) rand else uuid).getValue(store)
                assertEquals(calls, made.findAll(sql).count(), "$store: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `rows sorted by a term over an item made anew come in the order of the values they are given`() {
        SqliteStore().use { store ->
            store.rows("UNWIND range(10, 40) AS i CREATE (:A {at: '2024-01-01T10:' + toString(i) + ':00Z', name: 'n' + toString(i)})", emptyMap())
            // Each term sorts as the item alone does: a UUID before text, a float plus the same whole number for each row.
            listOf(
                "MATCH (a:A) RETURN randomUUID() AS u ORDER BY u + a.name",
                "MATCH (a:A) RETURN randomUUID() AS u ORDER BY u + toString(datetime(a.at).minute)",
                "MATCH (a:A) RETURN randomUUID() AS u ORDER BY u + a.name SKIP 1 LIMIT 20",
                "MATCH (a:A) RETURN rand() AS r ORDER BY r + size(a.name)",
                "MATCH (a:A) RETURN rand() AS r ORDER BY r + size(a.name) SKIP 1 LIMIT 20",
                "MATCH (a:A) WITH randomUUID() AS u ORDER BY u + a.name RETURN u",
                "MATCH (a:A) RETURN randomUUID() AS u ORDER BY [u, a.name][0] + a.name",
                "MATCH (a:A) RETURN randomUUID() AS u ORDER BY CASE WHEN a.name IS NULL THEN '' ELSE u + a.name END",
                // A list of UUIDs, each of the same length, sorts as its first does.
                "MATCH (a:A) RETURN [x IN range(1, 2) | randomUUID()] AS us ORDER BY us[0] + a.name",
                "MATCH (a:A) RETURN [x IN range(1, 2) | randomUUID()] AS us ORDER BY us[0]",
                "MATCH (a:A) RETURN reduce(s = '', x IN [1] | s + randomUUID()) AS u ORDER BY u + a.name",
                "MATCH (a:A) RETURN [x IN range(1, 2) | randomUUID()] AS us, randomUUID() + 'x' AS id ORDER BY us[0] + a.name",
            ).forEach { cypher ->
                val rows = store.rows(cypher, emptyMap())
                val sorted = if ("rand()" in cypher) rows.map(String::toDouble).let { it == it.sorted() } else rows.let { it == it.sorted() }
                assertEquals(true, sorted && rows.size >= 20, "$cypher: $rows")
            }
        }
    }

    @Test
    fun `an item made first for a term that reads it is still made for each row where the rows are grouped or kept distinct`() {
        SqliteStore().use { store ->
            store.rows("UNWIND range(10, 40) AS i CREATE (:A {name: 'n' + toString(i)})", emptyMap())
            // Grouped by a UUID made for each row, each row is a group of its own; kept distinct, each row is kept.
            val grouped = store.rows("MATCH (a:A) RETURN count(*) AS c, randomUUID() AS u ORDER BY COUNT { MATCH (x:A) WHERE x.name <= u }", emptyMap())
            assertEquals(List(31) { "1" }, grouped.map { it.removePrefix("[").substringBefore(",") }, "$grouped")
            assertEquals(31, store.rows("MATCH (a:A) RETURN DISTINCT randomUUID() AS u ORDER BY COUNT { MATCH (x:A) WHERE x.name <= u }", emptyMap()).toSet().size)
            assertEquals(31, store.rows("MATCH (a:A) WITH DISTINCT randomUUID() AS u ORDER BY COUNT { MATCH (x:A) WHERE x.name <= u } RETURN u", emptyMap()).toSet().size)
        }
    }
}
