package org.drivine.cypher

import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * On SQLite, `toInteger()` of a decimal text reads it as Neo4j does (liberation-data/drivine-cypher-spec#668): cut toward zero
 * exactly, where `CAST` cut the nearest double, and failed past a long's range, where `CAST` gave the long's end. A text
 * too short to go wrong is cast still; any other is read by the host's `drivine_to_integer`. What each spelling gives is the
 * spec's queries.yaml, "toInteger() of a decimal text, as Neo4j reads it".
 */
class SqliteTextIntegerTest {

    private fun sql(cypher: String) = SqliteCypherCompiler("g").compile(cypher).sql

    @Test
    fun `a text written in the statement is read exactly, and fails past a long`() = SqliteStore().use { store ->
        assertEquals(
            listOf("[1000,1500,123,-1,0,9007199254740993,1234567890,5,5,12,7,0,0,1,100,9223372036854775807,-9223372036854775808,9223372036854775807,0]"),
            store.rows(
                "RETURN [toInteger('1e3'), toInteger('1.5e3'), toInteger('12345e-2'), toInteger('-1.9'), toInteger('-0.99999999999999999999'), " +
                    "toInteger('9007199254740993.5'), toInteger('123456789012345678901234567890e-20'), toInteger('.5e1'), toInteger('5.'), " +
                    "toInteger('00000000000000000000000000012.7'), toInteger(' 7.9 '), toInteger('+.5'), toInteger('-0.5'), " +
                    "toInteger('00000000000000000000000000000000000001'), toInteger('1E2'), toInteger('9223372036854775807.0'), " +
                    "toInteger('-9223372036854775808.0'), toInteger('92233720368547758070e-1'), toInteger('1e-400')]",
            ),
        )
        assertEquals(listOf("[9223372036854775807,0,0]"), store.rows("RETURN [toInteger('1e999999999999'), toInteger('1e-999999999999'), toInteger('0e999999999999')]"))
        for (text in listOf("9223372036854775807.9", "9223372036854775807.00000000000000000001", "-9223372036854775809", "1e19", "-1e400", "4611686018427387905.5e1")) {
            assertContains(store.run("RETURN toInteger('$text')"), "integer, $text, is too large")
        }
        assertContains(store.run("RETURN toInteger('  9223372036854775808  ')"), "integer, 9223372036854775808, is too large")
    }

    @Test
    fun `a text given or stored is read alike`() = SqliteStore().use { store ->
        assertEquals(
            listOf("9007199254740993", "0", "1000", "9223372036854775807"),
            store.rows("UNWIND [\$a, \$b, \$c, \$d] AS s RETURN toInteger(s)", mapOf("a" to "9007199254740993.5", "b" to "-0.99999999999999999999", "c" to "1e3", "d" to "9223372036854775807.0")),
        )
        assertContains(store.run("RETURN toInteger(\$s)", mapOf("s" to "1e19")), "integer, 1e19, is too large")
        store.rows("CREATE (:T {a: '9007199254740993.5', b: '-0.99999999999999999999', big: '9223372036854775808', z: 'kept'})")
        assertEquals(listOf("[9007199254740993,0]"), store.rows("MATCH (n:T) RETURN [toInteger(n.a), toInteger(n.b)]"))
        assertContains(store.run("MATCH (n:T) RETURN toInteger(n.big)"), "integer, 9223372036854775808, is too large")
        assertContains(store.run("MATCH (n:T) SET n.z = toInteger(n.big)"), "integer, 9223372036854775808, is too large")
        assertEquals(listOf("\"kept\""), store.rows("MATCH (n:T) RETURN n.z"))
        assertEquals(listOf("9007199254740993"), store.rows("MATCH (n:T) SET n.z = toInteger(n.a) RETURN n.z"))
    }

    @Test
    fun `a text too short to go wrong is cast, at its boundaries, and a longer one or one with an exponent goes to the host`() = SqliteStore().use { store ->
        // 18 characters of a whole number, and 15 of a decimal with no exponent, are cast; one more, or an exponent, is the host's.
        assertEquals(
            listOf("[999999999999999999,-99999999999999999,9999999999999,-999999999999,99999999999999,9223372036854775807,-999999999999999999]"),
            store.rows(
                "RETURN [toInteger('999999999999999999'), toInteger('-99999999999999999'), toInteger('9999999999999.9'), toInteger('-999999999999.9'), toInteger('99999999999999.9'), " +
                    "toInteger('9223372036854775807'), toInteger('-999999999999999999')]",
            ),
        )
        assertContains(store.run("RETURN toInteger('9223372036854775808')"), "is too large")
        assertContains(store.run("RETURN toInteger('1e19')"), "is too large")
        val sql = sql("MATCH (n:A) RETURN toInteger(n.s)")
        val t = "((n1.props -> '\$.\"s\"') ->> '\$')"
        assertContains(sql, "WHEN length($t) < 19 AND $t REGEXP ")
        assertContains(sql, "CASE WHEN length($t) < 16 AND $t NOT GLOB '*[eE]*' THEN json_quote(CAST(CAST(trim($t) AS REAL) AS INTEGER)) ELSE json(drivine_to_integer($t)) END")
        // A whole number is matched once, a decimal twice, as before, and a number Cypher writes three times.
        assertEquals(3, Regex("REGEXP").findAll(sql).count(), sql)
    }
}
