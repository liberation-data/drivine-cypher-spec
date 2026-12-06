package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.oracle.Oracle
import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Oracle numbers a window's rows only in an order of its own: `ROW_NUMBER() OVER ()` is refused (ORA-30485). A `DISTINCT` kept
 * by its items' values, whose rows come in no order seen, numbers them as they come by `ROWNUM` (drivine-cypher-spec#547).
 */
class OracleRowNumberOrderTest {

    private val json = ObjectMapper()

    /** The spec's files, as the test's resources hold them. */
    private val spec = File(requireNotNull(javaClass.getResource("/cypher/queries.yaml")) { "No spec file cypher/queries.yaml" }.toURI()).parentFile

    @Test
    fun `no Oracle statement of the corpus numbers rows in a window with no order`() {
        val statements = Oracle.corpusRequests(spec).mapNotNull { request ->
            val read = runCatching { json.readTree(request) }.getOrNull()?.takeIf { it.isObject } ?: return@mapNotNull null
            if (read["store"]?.textValue() != "oracle" || !read.has("cypher")) return@mapNotNull null
            val sql = json.readTree(CompileJson.compile(request))["sql"]?.textValue() ?: return@mapNotNull null
            read["cypher"].textValue() to sql
        }
        assertTrue(statements.size > 1_000, "${statements.size} statements on Oracle")
        // Some are kept distinct by value, so the scan reads the path that numbers their rows.
        assertTrue(statements.count { (_, sql) -> Regex("""MIN\(q\d+\.rn\) AS o1""").containsMatchIn(sql) && "AS c1g1" in sql } > 10, "statements kept distinct by value")
        assertEquals(emptyList(), statements.filter { (_, sql) -> "ROW_NUMBER() OVER ()" in sql }.map { it.first }.take(20))
    }

    @Test
    fun `a DISTINCT kept by value in no order seen numbers its rows by ROWNUM`() {
        val compiler = OracleCypherCompiler("g")
        listOf(
            "MATCH (n:K) RETURN DISTINCT n.k",
            "UNWIND [1, 1, 2] AS i CALL (i) { MATCH (n:K) WHERE n.i = i WITH DISTINCT n.k AS k RETURN k } RETURN i, k",
            "MATCH (n:K) WITH DISTINCT n.k AS k SKIP 1 LIMIT 2 RETURN k",
            "MATCH (n:K) CALL (n) { RETURN n.k AS k UNION RETURN n.j AS k } WITH DISTINCT k RETURN count(*)",
            "MATCH (n:K) RETURN COUNT { MATCH (m:K) RETURN DISTINCT m.k }",
        ).forEach { cypher ->
            val sql = compiler.compile(cypher).sql
            assertTrue("AS c1g1" in sql, "$cypher\n$sql")
            assertTrue("ROW_NUMBER() OVER ()" !in sql && "ROWNUM AS rn" in sql, "$cypher\n$sql")
        }
    }
}
