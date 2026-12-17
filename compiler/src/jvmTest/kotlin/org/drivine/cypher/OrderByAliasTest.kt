package org.drivine.cypher

import org.drivine.cypher.sql.PostgresCypherCompiler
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

    /**
     * Where rows are compared, a store may group them first by each value's text (on Postgres, a DISTINCT or a grouping by
     * exact value, #683), which reads its order terms again over the groups: a bare name an alias reuses sorts by that alias
     * there too, as it would were the alias another name. Postgres's rows aren't run here: compared as compiled. Oracle and
     * SQLite sort such a term by a column of their own, worked out of the alias's value, so their SQL differs, not their order:
     * SQLite's rows are run above, and each store's are queries.yaml's, "ORDER BY a name an alias reuses".
     */
    @Test
    fun `a store that groups rows by their text first sorts by the alias too`() {
        val stores = listOf(PostgresCypherCompiler("g"))
        for ((projection, renamed) in listOf(
            "RETURN DISTINCT x AS y, y AS f" to "RETURN DISTINCT x AS z, y AS f",
            "RETURN DISTINCT y AS f, x AS y" to "RETURN DISTINCT y AS f, x AS z",
            "RETURN x AS y, y AS f, count(*) AS c" to "RETURN x AS z, y AS f, count(*) AS c",
            "RETURN x AS y, y AS f, sum(y) AS c" to "RETURN x AS z, y AS f, sum(y) AS c",
            "RETURN x AS y, y AS f, count(DISTINCT y) AS c" to "RETURN x AS z, y AS f, count(DISTINCT y) AS c",
        )) {
            val terms = listOf("y" to "z", "toInteger(y)" to "toInteger(z)", "y DESC" to "z DESC") +
                if (" AS c" !in projection) emptyList() else listOf("y, c" to "z, c", "c, y" to "c, z", "toInteger(y) + c" to "toInteger(z) + c")
            for (store in stores) {
                for ((alias, other) in terms) {
                    assertEquals(
                        store.compile(rows + "$renamed ORDER BY $other").sql,
                        store.compile(rows + "$projection ORDER BY $alias").sql,
                        "${store::class.simpleName}: $projection ORDER BY $alias",
                    )
                }
            }
        }
    }
}
