package org.drivine.cypher

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * liberation-data/drivine-cypher-spec#638: an `ORDER BY` of a bare name that a projection's alias reuses sorts by that alias,
 * as Neo4j sorts, where another item holds the variable of that name before it. Run on SQLite; each statement here gave
 * these rows on Neo4j 2026.11, and queries.yaml's "ORDER BY a name an alias reuses" pins some of them on every store.
 */
class OrderByAliasTest {

    private fun run(cypher: String) = SqliteStore().use { it.run(cypher, emptyMap()) }

    private val rows = "UNWIND [['2', 1], ['1', 2]] AS p WITH p[0] AS x, p[1] AS y "

    @Test
    fun `a bare name an alias reuses sorts by the alias`() {
        assertEquals("[[\"1\",2], [\"2\",1]]", run(rows + "RETURN x AS y, y AS f ORDER BY y"))
        assertEquals("[[\"2\",1], [\"1\",2]]", run(rows + "RETURN x AS y, y AS f ORDER BY y DESC"))
        assertEquals("[[\"1\",2], [\"2\",1]]", run(rows + "WITH x AS y, y AS f ORDER BY y RETURN y, f"))
        assertEquals("[[2,\"1\"], [1,\"2\"]]", run(rows + "RETURN y AS f, x AS y ORDER BY y"))
        assertEquals("[[\"1\",2]]", run(rows + "WITH x AS y, y AS f ORDER BY y LIMIT 1 RETURN y, f"))
        assertEquals("[[\"1\",2], [\"2\",1]]", run(rows + "RETURN x AS y, y AS f ORDER BY toInteger(y)"))
    }

    @Test
    fun `so does one of a DISTINCT or an aggregating projection`() {
        assertEquals("[[\"1\",2], [\"2\",1]]", run(rows + "RETURN DISTINCT x AS y, y AS f ORDER BY y"))
        assertEquals("[[\"1\",2], [\"2\",1]]", run(rows + "WITH DISTINCT x AS y, y AS f ORDER BY y RETURN y, f"))
        assertEquals("[[\"1\",2,1], [\"2\",1,1]]", run(rows + "RETURN x AS y, y AS f, count(*) AS c ORDER BY y"))
        assertEquals("[[\"1\",2,[2]], [\"2\",1,[1]]]", run(rows + "RETURN x AS y, y AS f, collect(y) AS c ORDER BY y"))
    }

    @Test
    fun `a term that is an item's expression reads that item, as before`() {
        assertEquals("[[\"2\",1.0], [\"1\",2.0]]", run(rows + "RETURN x AS y, toFloat(y) AS f ORDER BY toFloat(y)"))
        assertEquals("[\"1\", \"2\"]", run(rows + "RETURN x AS y ORDER BY toFloat(y)"))
        assertEquals("[\"1\", \"2\"]", run(rows + "RETURN x AS y ORDER BY y"))
        assertEquals("[[\"2\",1.0], [\"1\",2.0]]", run(rows + "WITH x AS y, toFloat(y) AS f ORDER BY toFloat(y) RETURN y, f"))
        assertEquals("[\"1\", \"2\"]", run(rows + "WITH x AS y ORDER BY toFloat(y) RETURN y"))
        assertEquals("[[\"1\",-2.0], [\"2\",-1.0]]", run(rows + "RETURN x AS y, -toFloat(y) AS f ORDER BY -toFloat(y)"))
        assertEquals("[\"2\", \"1\"]", run(rows + "RETURN x AS y ORDER BY -toFloat(y)"))
        assertEquals("[2, 1]", run(rows + "RETURN y AS f ORDER BY y DESC"))
        assertEquals("[[2,1], [1,1]]", run(rows + "RETURN y AS f, count(*) AS c ORDER BY y DESC"))
    }
}
