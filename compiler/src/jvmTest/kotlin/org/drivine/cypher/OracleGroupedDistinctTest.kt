package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * A `DISTINCT` kept by its items' values on Oracle is a `GROUP BY` of its items only where Oracle groups by each, and reads no
 * other column of its rows: no item holds a subquery (ORA-22818), and no order term reads more of the row than its items
 * (ORA-00979). Else its rows are numbered and grouped, each the first of its kind (drivine-cypher-spec#547).
 */
class OracleGroupedDistinctTest {

    private val compiler = OracleCypherCompiler("g")

    /** Each query of [sql] that groups: its select list, and its GROUP BY. */
    private fun grouped(sql: String): List<Pair<String, String>> {
        val lines = sql.lines()
        return lines.withIndex().filter { it.value.trim().startsWith("GROUP BY ") }.map { (at, groupBy) ->
            val indent = groupBy.indexOfFirst { it != ' ' }
            val head = (at downTo 0).first { lines[it].indexOfFirst { c -> c != ' ' } == indent && lines[it].trim().startsWith("SELECT ") }
            val from = (head..at).first { lines[it].indexOfFirst { c -> c != ' ' } == indent && lines[it].trim().startsWith("FROM ") }
            lines.subList(head, from).joinToString("\n") to groupBy
        }
    }

    @Test
    fun `no GROUP BY holds a subquery, and a grouping query reads no column of its rows but its keys and aggregates`() {
        listOf(
            "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN DISTINCT p.name, size(collect(DISTINCT m.title)) ORDER BY count(*)",
            "MATCH (p:Person)-[:ACTED_IN]->(m) WITH DISTINCT p, size(collect(DISTINCT m.title)) AS n ORDER BY p.born DESC RETURN p.name, n",
            "MATCH (n:CyContainsAgg) RETURN DISTINCT n.k AS k, n.t CONTAINS n.x AS c ORDER BY k",
            "MATCH (n:CyAgg) RETURN DISTINCT n.k AS k, toLower(max(n.first)) + toString(count(*)) AS t ORDER BY k",
            "MATCH (n:CyAgg) RETURN DISTINCT max(n.title) + ': ' + max(n.first) + ' ' + max(n.last)",
            "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN DISTINCT p.name AS n, collect(DISTINCT m.title) AS ts ORDER BY coalesce(ts[2], 'zz'), n SKIP 1 LIMIT 2",
            "MATCH (me:Person)--(you:Person) RETURN DISTINCT me.born + you.born AS s ORDER BY me.born + you.born + count(*)",
        ).forEach { cypher ->
            val sql = compiler.compile(cypher).sql
            for ((select, groupBy) in grouped(sql)) {
                assertTrue("(SELECT" !in groupBy, "$cypher\n$sql")
                // An order term's column reads a column of the rows only as a key of the group, or in an aggregate of it, as
                // `ORDER BY me.born + you.born + count(*)` read the key's column bare (ORA-00979).
                select.split(Regex(""",\s*\n""")).filter { Regex(""" AS s\d+$""").containsMatchIn(it.trim()) }.forEach { term ->
                    if ("KEEP (DENSE_RANK" in term || "count(" in term) return@forEach
                    Regex("""\b[wq]\d+\.\w+\b""").findAll(term).map { it.value }.toSet().forEach { column ->
                        assertTrue(column in groupBy, "$cypher: $column read beside a GROUP BY that holds it in no key\n$sql")
                    }
                }
            }
        }
    }

    @Test
    fun `a DISTINCT of values that may be numbers is a GROUP BY where it may be`() {
        val sql = compiler.compile("MATCH (n:K) RETURN DISTINCT n.k, n.j ORDER BY n.k").sql
        assertTrue("GROUP BY " in sql && "ROWNUM" !in sql && "ROW_NUMBER" !in sql, sql)
        // An order term over an aggregate worked out first: numbered and grouped, the term read of the first row.
        val numbered = compiler.compile("MATCH (me:Person)--(you:Person) RETURN DISTINCT me.born + you.born AS s ORDER BY me.born + you.born + count(*)").sql
        assertTrue(Regex("""MIN\((q\d+)\.s1\) KEEP \(DENSE_RANK FIRST ORDER BY \1\.rn\) AS s1""").containsMatchIn(numbered), numbered)
    }

    @Test
    fun `a DISTINCT that holds a parameter, which Oracle binds at each mention, numbers its rows, and a word that is no subquery does not`() {
        // Each mention of a parameter is a bind of its own, so the item in the select list is not the one grouped by
        // (ORA-00979): its rows are numbered and grouped, as a group's item holding one is worked out first (heldFirst).
        val held = compiler.compile("MATCH (n:K) RETURN DISTINCT n.k, \$p AS x", mapOf("p" to 1)).sql
        for ((_, groupBy) in grouped(held)) assertTrue("\$_cy_p" !in groupBy, held)
        // A property whose name holds SELECT is read by its path, no subquery: a GROUP BY of its items, its rows numbered none.
        val word = compiler.compile("MATCH (n:K) RETURN DISTINCT n.selected").sql
        assertTrue("ROWNUM" !in word && "ROW_NUMBER" !in word && "SELECT DISTINCT" !in word, word)
    }
}
