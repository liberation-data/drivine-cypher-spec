package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A `DISTINCT` of arithmetic nested in arithmetic, where the statement may work out NaN, compiles on Postgres on every target.
 * Deciding whether to group the rows first by each key's text, the compiler compiled each key only to read its kind, and
 * compiled it with no value bound in a subquery, so each operation that reads its operands more than once, as a statement
 * that may work out NaN reads them, wrote them out again at each level: the JVM wrote that text and threw it away, and Wasm
 * failed the statement with "requested new array is too large", the text past the longest array it makes
 * (drivine-cypher-spec#835). The key is now compiled for its kind as the statement binds it ([SqlCypherCompiler]'s `kindOnly`).
 */
class DistinctNonFiniteKeyTest {

    @Test
    fun aDistinctOfNestedArithmeticThatMayBeNaNCompilesOnPostgres() {
        listOf(
            "MATCH (n) RETURN DISTINCT (-2.0 * n.x) ^ 0.5 AS k",
            // Nested again, the text past the longest string the JVM makes too (drivine-cypher-spec#833).
            "MATCH (n) RETURN DISTINCT (((-2.0 * n.x) ^ 0.5) ^ 0.5) ^ 0.5 AS k",
            "MATCH (n) RETURN DISTINCT (n.x * 1.0 / 0.0) * 2.0 AS k",
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i, (-2.0 * i) ^ 0.5 AS k RETURN i AS j, k } RETURN i, j, k",
            "UNWIND [1] AS i CALL (i) { CALL (i) { WITH DISTINCT i, (-2.0 * i) ^ 0.5 AS k RETURN i AS j, k } RETURN j, k } RETURN i, j, k",
        ).forEach { cypher ->
            val sql = PostgresCypherCompiler("g").compile(cypher, emptyMap()).sql
            assertTrue(sql.length < 60_000, "$cypher: ${sql.length} characters")
        }
    }
}
