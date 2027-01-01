package org.drivine.cypher

import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/**
 * On Postgres, `toInteger()` of a decimal text past a long's range fails the statement with Neo4j's words, the text trimmed
 * of the ASCII spaces its pattern allows, where `trunc` gave a number no long holds (liberation-data/drivine-cypher-spec#668).
 * Of a value the statement knows is no text, no such test is written. What each spelling gives on the store is the spec's
 * queries.yaml, "toInteger() of a decimal text, as Neo4j reads it".
 */
class PostgresTextIntegerTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = PostgresCypherCompiler("g").compile(cypher, parameters).sql

    @Test
    fun `a text that may be one fails past a long's range, trimmed of ASCII's spaces, and a known number is read as it was`() {
        for (read in listOf(sql("MATCH (n:A) RETURN toInteger(n.s)"), sql("RETURN toInteger(\$s)", mapOf("s" to "1.5")))) {
            assertContains(read, " > 9223372036854775807 OR ")
            assertContains(read, " < -9223372036854775808 THEN CAST(concat('22003>22N03;Neo.ClientError.Statement.TypeError|integer, ', btrim(")
            assertContains(read, ", E' \\t\\n\\x0b\\f\\r') || ', is too large') AS integer)")
        }
        assertFalse("is too large" in sql("RETURN toInteger(\$n)", mapOf("n" to 1.5)))
    }
}
