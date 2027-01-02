package org.drivine.cypher

import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Postgres, the run-time test of a map of properties for a value whose first item is a map (drivine-cypher-spec#1057)
 * hands `jsonb_each` no value that is no map, which it fails on ("cannot call jsonb_each on a non-object"): SQL doesn't
 * promise that an `AND` stops at a false left side, so the value is guarded by a `CASE` inside the call, as the test for a
 * null item's is.
 */
class PostgresMapFirstGuardTest {

    @Test
    fun `a map of properties worked out as it runs reaches jsonb_each only through a CASE`() {
        val sql = PostgresCypherCompiler("g").compile("MATCH (n:P {id: 1}) WITH n, [{a: [[1]]}, 0][n.n - 1] AS m SET n += m").sql
        val mapFirst = Regex("""EXISTS \(SELECT 1 FROM jsonb_each\((.{0,400}?)\) mf WHERE""").findAll(sql).toList()
        assertTrue(mapFirst.isNotEmpty(), sql)
        for (call in mapFirst) assertTrue(call.groupValues[1].startsWith("CASE WHEN jsonb_typeof("), call.value)
        assertFalse(Regex("""= 'object' AND EXISTS \(SELECT 1 FROM jsonb_each\(""").containsMatchIn(sql), sql)
    }
}
