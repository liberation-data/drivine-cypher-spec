package org.drivine.cypher

import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Postgres, `toInteger()` of a number past a long's range is the long's end it is past, as Neo4j casts a float
 * (drivine-cypher-spec#698), and of null, or of a value it reads no number of, null. Postgres's `greatest` and `least` skip a
 * null, so a clamp by them gives a long's end for null: the clamp is a `CASE`, which keeps it. What each value gives on the
 * store is the spec's ("toInteger() of a float past a long's range").
 */
class PostgresToIntegerTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = PostgresCypherCompiler("g").compile(cypher, parameters).sql

    @Test
    fun `a number past a long's range is clamped by a CASE, which keeps a null, with or without NaN given`() {
        for ((cypher, parameters) in listOf(
            "MATCH (n:A) RETURN toInteger(n.x)" to emptyMap(),
            "RETURN toInteger(\$x)" to mapOf("x" to null),
            "MATCH (n:A) RETURN toInteger(n.x), \$d" to mapOf("d" to Double.NaN),
            "UNWIND [1.0e19, null] AS x RETURN count(toInteger(x))" to emptyMap(),
        )) {
            val sql = sql(cypher, parameters)
            assertFalse(Regex("""\b(greatest|least)\(""", RegexOption.IGNORE_CASE).containsMatchIn(sql), sql)
            assertTrue(Regex("""> ${Long.MAX_VALUE} THEN ${Long.MAX_VALUE} WHEN .+? < ${Long.MIN_VALUE} THEN ${Long.MIN_VALUE} ELSE trunc\(""").containsMatchIn(sql), sql)
        }
    }
}
