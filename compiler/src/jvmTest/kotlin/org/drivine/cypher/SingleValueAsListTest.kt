package org.drivine.cypher

import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A value that may be no list is read as a list of one on Postgres, whose `jsonb_array_elements` fails a statement for any other
 * (drivine-cypher-spec#457), and read once, as each read of it decompresses its row again. A list the statement makes or is given
 * is read as it is. writes.yaml pins the rows on each store.
 */
class SingleValueAsListTest {

    private val asList = "'[]'::jsonb ||"

    private fun sql(cypher: String, given: Map<String, Any?> = emptyMap()) = PostgresCypherCompiler("g").compile(cypher, given).sql

    @Test
    fun `a value of open kind is read as a list`() {
        for (cypher in listOf(
            "MATCH (n) WHERE 'x' IN n.v RETURN n.i",
            "MATCH (n) RETURN 'x' IN n.v",
            "MATCH (n) WITH n.v AS v RETURN 'x' IN v",
            "MATCH (n) RETURN any(x IN n.v WHERE x = 1), all(x IN n.v WHERE x = 1), none(x IN n.v WHERE x = 1), single(x IN n.v WHERE x = 1)",
            "MATCH (n) RETURN [x IN n.v | x]",
            "UNWIND ['x', ['x']] AS s RETURN 'x' IN s",
        )) {
            val sql = sql(cypher)
            // Each read of a list's items but an UNWIND's own, which makes a list of one itself.
            val reads = sql.split("jsonb_array_elements(").drop(1)
            assertTrue(reads.any { it.startsWith(asList) }, "$cypher: $sql")
            assertFalse(reads.any { it.startsWith("(n") }, "$cypher: $sql")
        }
        assertTrue("jsonb_typeof" !in sql("MATCH (n) WHERE 'x' IN n.v RETURN n.i"), "read once: ${sql("MATCH (n) WHERE 'x' IN n.v RETURN n.i")}")
    }

    @Test
    fun `a list the statement makes or is given is read as it is`() {
        for ((cypher, given) in listOf(
            "MATCH (n) WHERE n.v IN ['a', n.w] RETURN n.i" to emptyMap(),
            "MATCH (n) WHERE n.v IN \$l RETURN n.i" to mapOf("l" to listOf("a", "b")),
            "MATCH (n) RETURN [x IN \$l | x], any(x IN \$l WHERE x = n.v)" to mapOf("l" to listOf("a", "b")),
            "MATCH (n) WITH collect(n.v) AS l RETURN 'x' IN l, [x IN l | x]" to emptyMap(),
            "MATCH (n) RETURN [x IN keys(n) | x]" to emptyMap(),
        )) assertFalse(asList in sql(cypher, given), "$cypher: ${sql(cypher, given)}")
    }
}
