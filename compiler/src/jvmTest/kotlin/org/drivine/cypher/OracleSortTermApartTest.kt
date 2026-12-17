package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * On Oracle, a projection that carries a sort term of open-kind arithmetic, which calls the store's temporal arithmetic beside
 * the inline arithmetic of numbers, lists and texts, is kept apart from the query that sorts by it (`NO_MERGE`): merged, Oracle
 * wrote the term out again in each place the sort key reads it, and took about 1 GB of PGA to parse the statement, which failed
 * drivine4j's live suite with ORA-04036 (drivine-cypher-spec#774; README, "Oracle's PGA and a sort term merged").
 */
class OracleSortTermApartTest {

    private val compiler = OracleCypherCompiler("g")

    private val apart = "SELECT /*+ NO_MERGE */ * FROM ("

    /** Each query of [sql] kept apart so, that carries a sort term (`… AS s1`): what the hint's parentheses hold. */
    private fun sortsKeptApart(sql: String): List<String> = generateSequence(sql.indexOf(apart)) { at -> sql.indexOf(apart, at + 1).takeIf { it >= 0 } }
        .takeWhile { it >= 0 }
        .map { at ->
            var depth = 1
            var end = at + apart.length
            while (depth > 0) { if (sql[end] == '(') depth++ else if (sql[end] == ')') depth--; end++ }
            sql.substring(at + apart.length, end - 1)
        }
        .filter { Regex("""(?m) AS s1,?$""").containsMatchIn(it) }
        .toList()

    @Test
    fun `a projection that carries a sort term of open-kind arithmetic is kept apart from the query that sorts`() {
        for (cypher in listOf(
            "MATCH (me:Person)--(you:Person) RETURN me.born + you.born, count(*) AS cnt ORDER BY me.born + you.born + count(*)",
            "MATCH (me:Person)--(you:Person) WITH me.born + you.born AS s, count(*) AS cnt ORDER BY me.born + you.born + count(*) RETURN s, cnt",
            "MATCH (p:Person) RETURN p.name ORDER BY p.born + 1",
            // An item so worked out, sorted by, is carried for the sort as the term is.
            "MATCH (p:Person) RETURN p.born + 1 AS b ORDER BY b",
        )) {
            val sql = compiler.compile(cypher).sql
            // The term, which calls the store's arithmetic, is worked out within the query kept apart, and sorted by of its column.
            val kept = sortsKeptApart(sql)
            assertEquals(1, kept.size, "$cypher\n$sql")
            assertTrue("g_temporal_arith(" in kept.single(), "$cypher\n$sql")
            assertTrue(Regex("""ORDER BY DECODE\(JSON_VALUE\(p\d+\.s1, """).containsMatchIn(sql), "$cypher\n$sql")
        }
    }

    @Test
    fun `compiled with no stored temporal arithmetic, a projection that carries such a sort term is kept apart too`() {
        // It calls no function then, the temporal kinds failing by name as it runs, but the term is as long as it is beside one.
        // As the failure is written either way: read as a number, or by the store's function of failure (`failStored`).
        for (failStored in listOf(false, true)) {
            val unstored = OracleCypherCompiler("g", true, true, emptySet(), null, false, false, false, temporalArithmeticStored = false)
            unstored.failStored = failStored
            for (cypher in listOf(
                "MATCH (me:Person)--(you:Person) RETURN me.born + you.born, count(*) AS cnt ORDER BY me.born + you.born + count(*)",
                "MATCH (p:Person) RETURN p.name ORDER BY p.born + 1",
            )) {
                val sql = unstored.compile(cypher).sql
                assertTrue("g_temporal_arith(" !in sql && ("g_fail(" in sql) == failStored, "$cypher\n$sql")
                assertEquals(1, sortsKeptApart(sql).size, "$cypher\n$sql")
            }
        }
    }

    @Test
    fun `compiled with no stored temporal arithmetic, such a sort term is kept apart where binding its sides rewrote it`() {
        // A text beside it: the sides bound, a side's kind is read of a column bound beside it (`sh1.v3`), not as the arithmetic
        // was written, so the term holds none of that SQL as it was; the stored function's case is kept apart by its name.
        val unstored = OracleCypherCompiler("g", true, true, emptySet(), null, false, false, false, temporalArithmeticStored = false)
        for (cypher in listOf(
            "MATCH (:Person {name: 'Keanu'})-[r:KNOWS]->() WITH r MATCH (a)-[r]-(b) RETURN a.name + '-' + b.name AS s ORDER BY s",
            "MATCH ()-[r:ACTED_IN]->() WITH r MATCH (a)-[r {role: 'Trinity'}]->(m) RETURN a.name + ': ' + m.title AS s ORDER BY s",
        )) {
            assertEquals(1, sortsKeptApart(compiler.compile(cypher).sql).size, cypher)
            val sql = unstored.compile(cypher).sql
            assertEquals(1, sortsKeptApart(sql).size, "$cypher\n$sql")
        }
    }

    @Test
    fun `the sort and the page are of the query kept apart, after it`() {
        for (cypher in listOf(
            "MATCH (me:Person)--(you:Person) RETURN me.born, you.born ORDER BY me.born + you.born SKIP 1 LIMIT 2",
            "MATCH (me:Person)--(you:Person) RETURN me.born + you.born, count(*) AS cnt ORDER BY me.born + you.born + count(*) SKIP 1 LIMIT 2",
        )) {
            val sql = compiler.compile(cypher).sql
            val kept = sortsKeptApart(sql).single()
            assertTrue("ORDER BY" !in kept && "OFFSET" !in kept && "FETCH" !in kept, "$cypher\n$sql")
            assertTrue(Regex("""\) p\d+\nORDER BY [^\n]*p\d+\.s1[^\n]*\nOFFSET 1 ROWS\nFETCH NEXT 2 ROWS ONLY$""").containsMatchIn(sql), "$cypher\n$sql")
        }
    }

    @Test
    fun `each projection in a subquery or a union that carries such a sort term is kept apart`() {
        for ((cypher, projections) in listOf(
            "MATCH (p:Person) RETURN p.name ORDER BY p.born + 1 UNION MATCH (p:Person) RETURN p.name ORDER BY p.born + 2" to 2,
            "MATCH (p:Person) WHERE EXISTS { MATCH (p)--(q:Person) WITH q ORDER BY q.born + p.born LIMIT 1 RETURN q } RETURN p.name" to 1,
            "MATCH (p:Person) WITH p ORDER BY p.born + 1 LIMIT 2 RETURN p.name ORDER BY p.born - 1" to 2,
        )) {
            val sql = compiler.compile(cypher).sql
            assertEquals(projections, sortsKeptApart(sql).size, "$cypher\n$sql")
        }
        // A CALL's query, kept apart as any is, holds the projection kept apart within it.
        val called = compiler.compile("MATCH (p:Person) CALL (p) { RETURN p.born + 1 AS b ORDER BY b LIMIT 1 } RETURN p.name, b ORDER BY b + p.born").sql
        assertTrue(sortsKeptApart(called).size >= 2, called)
    }

    @Test
    fun `a sort term of no open-kind arithmetic is sorted by over the projection as before`() {
        for (cypher in listOf(
            "MATCH (p:Person) RETURN p.name ORDER BY toLower(p.name)",
            "MATCH (p:Person) RETURN p.name, count(*) AS c ORDER BY c",
        )) {
            val sql = compiler.compile(cypher).sql
            assertEquals(emptyList(), sortsKeptApart(sql), "$cypher\n$sql")
        }
    }
}
