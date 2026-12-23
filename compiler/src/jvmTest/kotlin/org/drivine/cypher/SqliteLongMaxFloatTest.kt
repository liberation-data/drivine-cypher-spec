package org.drivine.cypher

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * liberation-data/drivine-cypher-spec#601: Neo4j finds Long max equal to the float 2^63, as it casts the float to a long to
 * compare it with a whole number past 2^53, and the cast saturates; SQLite, which compares an integer and a real exactly,
 * found them unequal, in its compiled `=` and its index's test as in `drivine_equal`. Each way a statement compares the
 * two, on real SQLite, with and without a range index: and no other number past 2^53 newly equal, and the two still ordered.
 * writes.yaml's "Long max and the float 2^63, equal as Neo4j finds them" runs the spec's steps against Neo4j and each store.
 */
class SqliteLongMaxFloatTest {

    private val max = Long.MAX_VALUE
    private val two63 = 9.223372036854775808E18

    /** A store with the nodes, by `i`: Long max and the float 2^63, Long min and the float -2^63, and others past 2^53. */
    private fun store(indexed: Boolean) = SqliteStore().also { s ->
        if (indexed) s.rangeIndex("CyWrite", "k")
        s.rows(
            "CREATE (:CyWrite {i: 1, k: \$min}), (:CyWrite {i: 2, k: \$minf}), (:CyWrite {i: 4, k: \$below}), (:CyWrite {i: 5, k: \$max}), " +
                "(:CyWrite {i: 6, k: \$maxf}), (:CyWrite {i: 7, k: \$odd}), (:CyWrite {i: 8, k: \$even}), (:CyWrite {i: 9, k: \$e19}), " +
                "(:CyWrite {i: 10, k: \$text})",
            mapOf(
                "min" to Long.MIN_VALUE, "minf" to -two63, "below" to max - 1, "max" to max, "maxf" to two63,
                "odd" to 9007199254740993L, "even" to 9007199254740992.0, "e19" to 1.0E19, "text" to "9223372036854775807",
            ),
        )
    }

    private fun each(check: (SqliteStore) -> Unit) = listOf(false, true).forEach { indexed ->
        store(indexed).use { runCatching { check(it) }.onFailure { e -> throw AssertionError("indexed: $indexed", e) } }
    }

    private fun SqliteStore.found(cypher: String, parameters: Map<String, Any?> = emptyMap()) = rows(cypher, parameters)

    @Test
    fun `two stored properties are equal in either order, by = and IN, and no others past 2^53 newly are`() = each { s ->
        listOf(
            "MATCH (a:CyWrite), (b:CyWrite) WHERE a.i < b.i AND a.k = b.k RETURN [a.i, b.i] ORDER BY a.i",
            "MATCH (a:CyWrite), (b:CyWrite) WHERE a.i > b.i AND a.k = b.k RETURN [b.i, a.i] ORDER BY b.i",
            "MATCH (a:CyWrite), (b:CyWrite) WHERE a.i < b.i AND a.k IN [b.k] RETURN [a.i, b.i] ORDER BY a.i",
            "MATCH (a:CyWrite), (b:CyWrite) WHERE a.i > b.i AND b.k IN [a.k] RETURN [b.i, a.i] ORDER BY b.i",
            "MATCH (a:CyWrite), (b:CyWrite {k: a.k}) WHERE a.i < b.i RETURN [a.i, b.i] ORDER BY a.i",
            "MATCH (a:CyWrite), (b:CyWrite {k: a.k}) WHERE a.i > b.i RETURN [b.i, a.i] ORDER BY b.i",
        ).forEach { cypher -> assertEquals(listOf("[1,2]", "[5,6]"), s.found(cypher), cypher) }
    }

    @Test
    fun `a parameter of each of the pair finds both, a pattern's, a WHERE's and an IN's, and MERGE makes none`() = each { s ->
        // The float 2^63 as a 32-bit Float too, which is bound as the double it is.
        listOf<Any>(max, two63, two63.toFloat()).forEach { g ->
            listOf(
                "MATCH (n:CyWrite {k: \$g}) RETURN n.i ORDER BY n.i",
                "MATCH (n:CyWrite) WHERE n.k = \$g RETURN n.i ORDER BY n.i",
                "MATCH (n:CyWrite) WHERE \$g = n.k RETURN n.i ORDER BY n.i",
                "MATCH (n:CyWrite) WHERE n.k IN [\$g] RETURN n.i ORDER BY n.i",
                "MATCH (n:CyWrite) WHERE n.k IN \$l RETURN n.i ORDER BY n.i",
                "UNWIND \$l AS k MATCH (n:CyWrite {k: k}) RETURN n.i ORDER BY n.i",
                "UNWIND \$rows AS row MATCH (n:CyWrite {k: row.k}) RETURN n.i ORDER BY n.i",
                "UNWIND \$l AS k MATCH (n:CyWrite) WHERE n.k = k RETURN n.i ORDER BY n.i",
                "MERGE (n:CyWrite {k: \$g}) RETURN n.i ORDER BY n.i",
                "UNWIND \$l AS k MERGE (n:CyWrite {k: k}) RETURN n.i ORDER BY n.i",
            ).forEach { cypher -> assertEquals(listOf("5", "6"), s.found(cypher, mapOf("g" to g, "l" to listOf(g), "rows" to listOf(mapOf("k" to g)))), "$cypher, g: $g") }
        }
        assertEquals(listOf("9"), s.found("MATCH (n:CyWrite) RETURN count(n)"))
    }

    @Test
    fun `each of the pair given is unequal to neither, by not-equals, NOT and a CASE, and to every other value`() = each { s ->
        listOf(max, two63).forEach { g ->
            listOf(
                "MATCH (n:CyWrite) WHERE n.k <> \$g RETURN n.i ORDER BY n.i",
                "MATCH (n:CyWrite) WHERE NOT n.k = \$g RETURN n.i ORDER BY n.i",
                "MATCH (n:CyWrite) WITH n, CASE n.k WHEN \$g THEN 0 ELSE 1 END AS c WHERE c = 1 RETURN n.i ORDER BY n.i",
            ).forEach { cypher -> assertEquals(listOf("1", "2", "4", "7", "8", "9", "10"), s.found(cypher, mapOf("g" to g)), "$cypher, g: $g") }
        }
    }

    @Test
    fun `a row unwound, a value written and a collected list find both`() = each { s ->
        listOf(
            "UNWIND [9223372036854775807] AS k MATCH (n:CyWrite {k: k}) RETURN n.i ORDER BY n.i",
            "UNWIND [9223372036854775808.0] AS k MATCH (n:CyWrite {k: k}) RETURN n.i ORDER BY n.i",
            "UNWIND [9223372036854775807, 'x'] AS k MATCH (n:CyWrite {k: k}) RETURN n.i ORDER BY n.i",
            "MATCH (n:CyWrite {k: 9223372036854775807}) RETURN n.i ORDER BY n.i",
            "MATCH (n:CyWrite) WHERE n.k IN [9223372036854775808.0] RETURN n.i ORDER BY n.i",
            "MATCH (x:CyWrite {i: 5}) MATCH (n:CyWrite {k: x.k}) RETURN n.i ORDER BY n.i",
            "MATCH (x:CyWrite {i: 6}) MATCH (n:CyWrite {k: x.k}) RETURN n.i ORDER BY n.i",
            "MATCH (x:CyWrite {i: 6}) WITH collect(x.k) AS ks MATCH (m:CyWrite) WHERE m.k IN ks RETURN m.i ORDER BY m.i",
            "MATCH (x:CyWrite {i: 5}) WITH collect(x.k) AS ks MATCH (m:CyWrite) WHERE m.k IN ks RETURN m.i ORDER BY m.i",
        ).forEach { cypher -> assertEquals(listOf("5", "6"), s.found(cypher), cypher) }
    }

    @Test
    fun `no other number past 2^53, nor the text of Long max, is found by either, and others find only themselves`() = each { s ->
        mapOf<Any, List<String>>(
            max - 1 to listOf("4"), 1.0E19 to listOf("9"), Long.MIN_VALUE to listOf("1", "2"), -two63 to listOf("1", "2"),
            9007199254740993L to listOf("7"), 9007199254740992.0 to listOf("8"), "9223372036854775807" to listOf("10"),
        ).forEach { (g, expected) ->
            listOf(
                "MATCH (n:CyWrite {k: \$g}) RETURN n.i ORDER BY n.i",
                "MATCH (n:CyWrite) WHERE n.k = \$g RETURN n.i ORDER BY n.i",
                "UNWIND \$l AS k MATCH (n:CyWrite {k: k}) RETURN n.i ORDER BY n.i",
            ).forEach { cypher -> assertEquals(expected, s.found(cypher, mapOf("g" to g, "l" to listOf(g))), "$cypher, g: $g") }
        }
        assertEquals(listOf("[1,2]", "[5,6]"), s.found("MATCH (a:CyWrite), (b:CyWrite) WHERE a.i < b.i AND a.k = b.k RETURN [a.i, b.i] ORDER BY a.i"))
    }

    @Test
    fun `Long max is still ordered before the float 2^63`() = each { s ->
        assertEquals(
            listOf("[true,false,true,false]"),
            s.found("MATCH (a:CyWrite {i: 5}), (b:CyWrite {i: 6}) RETURN [a.k < b.k, a.k > b.k, a.k <= b.k, a.k >= b.k AND a.k > b.k]"),
        )
        assertEquals(listOf("4", "5", "6", "9"), s.found("MATCH (n:CyWrite) WHERE n.k > \$g RETURN n.i ORDER BY n.k", mapOf("g" to 9007199254740993L)))
    }
}
