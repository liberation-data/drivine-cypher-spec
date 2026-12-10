package org.drivine.cypher

import org.drivine.cypher.sql.FragmentVariable
import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, `toFloat()` of a text reads it as Neo4j does, by [OracleCypherCompiler.textFloatFunction]: as Java's
 * `Double.parseDouble` reads it, and else as a number Cypher writes (drivine4j#696). The store keeps the function beside
 * the one that compares values that may hold a null, on the same flag; where it keeps neither, a query declares it, and a
 * statement that writes, which can't call one it declares, gives NaN or an infinity only by Java's names, matched with case
 * on the text with U+0000 to the space taken off its ends, and otherwise reads the text as `TO_BINARY_DOUBLE` reads it
 * (drivine4j#551). A plain decimal is read without the call. What each spelling gives is the spec's, in `queries.yaml`.
 */
class OracleTextFloatTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = OracleCypherCompiler("g").compile(cypher, parameters).sql

    /** Compiled for a store that keeps none of the graph's functions. */
    private fun unstored(cypher: String, parameters: Map<String, Any?> = emptyMap()) =
        OracleCypherCompiler("g", nullsEqualStored = false).compile(cypher, parameters).sql

    @Test
    fun `a text that is no plain decimal is read by the store's function, in a read and in a write, and the store is told`() {
        val compiler = OracleCypherCompiler("g")
        val read = compiler.compile("RETURN toFloat(\$s)", mapOf("s" to "1_000")).sql
        assertFalse(read.contains("FUNCTION"), read)
        assertTrue(read.contains("THEN CASE WHEN REGEXP_LIKE(JSON_VALUE(JSON(\$_cy_s), '\$'), '[0-9Nn]', 'c') THEN g_text_float(JSON_VALUE(JSON(\$_cy_s), '\$')) END"), read)
        assertTrue(compiler.callsStoredNullsEqual)
        val written = sql("CREATE (n:A {f: toFloat(\$s)}) RETURN n.f", mapOf("s" to "1_000"))
        assertTrue(written.contains("g_text_float("), written)
    }

    private val spaces = "UNISTR('${(0..0x20).joinToString("") { "\\" + it.toString(16).padStart(4, '0') }}')"

    @Test
    fun `where the store keeps no function, a text that is no plain decimal is read by the one the query declares, once`() {
        val sql = unstored("UNWIND \$ss AS s RETURN toFloat(s), toFloat(s + 'x')", mapOf("ss" to listOf("1_000")))
        assertTrue(sql.startsWith("WITH\nFUNCTION cy_text_float(cy_t VARCHAR2) RETURN BINARY_DOUBLE IS"), sql)
        assertEquals(1, Regex("FUNCTION cy_text_float").findAll(sql).count(), sql)
        assertEquals(2, Regex("THEN cy_text_float\\(").findAll(sql).count(), sql)
        // A plain decimal first, as TO_BINARY_DOUBLE reads it.
        assertTrue(sql.contains("'^[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?\\z', 'c') THEN CASE WHEN REGEXP_LIKE("), sql)
    }

    @Test
    fun `the function reads Java's names and forms, then Cypher's`() {
        val function = OracleCypherCompiler.textFloatFunction("f")
        assertTrue(function.startsWith("FUNCTION f(cy_t VARCHAR2) RETURN BINARY_DOUBLE IS\n    PRAGMA UDF;\n"), function)
        assertTrue(function.contains("j := LTRIM(RTRIM(cy_t, $spaces), $spaces);"), function)
        assertTrue(function.contains("'^[+-]?NaN\$', 'c') THEN RETURN BINARY_DOUBLE_NAN"), function)
        assertTrue(function.contains("'^\\+?Infinity\$', 'c') THEN RETURN BINARY_DOUBLE_INFINITY"), function)
        assertTrue(function.contains("IF j = '-Infinity' THEN RETURN -BINARY_DOUBLE_INFINITY"), function)
        assertTrue(function.contains("[fFdD]?\$', 'c') THEN RETURN TO_BINARY_DOUBLE(RTRIM(j, 'fFdD'))"), function)
        // Cypher's spaces take Unicode's in too.
        assertTrue(function.contains("\\0020\\0085\\00a0\\1680\\2000"), function)
        assertTrue(function.contains("0x(_?[0-9a-fA-F])+|0o(_?[0-7])+"), function)
        assertTrue(function.endsWith("    RETURN NULL;\nEND;"), function)
    }

    @Test
    fun `a number, and a stored text, are read as before where they are plain decimals`() {
        val stored = unstored("MATCH (n:A) RETURN toFloat(n.s)")
        assertTrue(stored.contains("= 'string' AND NOT REGEXP_LIKE(JSON_VALUE(n1.props, '\$.s')"), stored)
        assertTrue(stored.contains("ELSE TO_BINARY_DOUBLE(JSON_VALUE(n1.props, '\$.s') DEFAULT NULL ON CONVERSION ERROR) END)"), stored)
    }

    @Test
    fun `a fragment calls the store's function and says so, and where the store keeps none reads the text as before`() {
        val n = mapOf("n" to FragmentVariable.Node("n_"))
        val stored = OracleCypherCompiler("g")
        val term = stored.value("toFloat(n.s)", n).terms.single()
        assertTrue(term.contains("THEN g_text_float(JSON_VALUE(n_.props, '\$.s')) END"), term)
        assertTrue(stored.callsStoredNullsEqual)
        // A library's SQL declares no function: the fragment is not refused, and reads the text narrowly.
        val unstored = OracleCypherCompiler("g", nullsEqualStored = false)
        val narrow = unstored.value("toFloat(n.s)", n).terms.single()
        assertFalse(narrow.contains("text_float"), narrow)
        assertTrue(narrow.contains("INSTR(UPPER(JSON_VALUE(n_.props, '\$.s')), 'N') > 0"), narrow)
        assertFalse(unstored.callsStoredNullsEqual)
    }

    @Test
    fun `a reduce() step calls the store's function, and where the store keeps none reads the text as before`() {
        val cypher = "RETURN reduce(t = 0.0, s IN \$ss | t + toFloat(s))"
        val given = mapOf("ss" to listOf("1_000"))
        assertTrue(sql(cypher, given).contains("g_text_float("), sql(cypher, given))
        val narrow = unstored(cypher, given)
        assertFalse(narrow.contains("text_float"), narrow)
        assertTrue(narrow.contains("INSTR(UPPER("), narrow)
    }

    @Test
    fun `toFloat of toFloat compiles to a statement that grows with each, not exponentially`() {
        fun nested(times: Int) = "MATCH (n:A) RETURN " + "toFloat(".repeat(times) + "n.s" + ")".repeat(times)
        listOf(true, false).forEach { stored ->
            val (two, four) = listOf(2, 4).map { OracleCypherCompiler("g", nullsEqualStored = stored).compile(nested(it)).sql.length }
            assertTrue(four < 3 * two, "$two, then $four characters")
        }
    }

    @Test
    fun `in a statement that writes, on a store with no function, a text with an N in it is NaN or an infinity only by Java's names`() {
        val sql = unstored("CREATE (n:A {f: toFloat(\$s)}) RETURN n.f", mapOf("s" to "nan"))
        assertFalse(sql.contains("cy_text_float"), sql)
        val names = Regex("""'(\^\(\[\+-]\?NaN[^']*)', 'c'\) THEN """).find(sql)?.groupValues?.get(1)
        assertEquals("^([+-]?NaN|[+]?Infinity|-Infinity)\$", names, sql)
        // Oracle reads the pattern as Java's regex does: Java's names alone, each sign as Java takes it.
        val pattern = Regex(names!!)
        for (name in listOf("NaN", "+NaN", "-NaN", "Infinity", "+Infinity", "-Infinity")) assertTrue(pattern.matches(name), name)
        for (other in listOf("nan", "NAN", "inf", "Inf", "INF", "infinity", "INFINITY", "+inf", "-inf", "+-NaN", "Infinityx", "NaNd", "- Infinity")) {
            assertFalse(pattern.matches(other), other)
        }
        // Matched on the text with U+0000 to the space taken off its ends, which TO_BINARY_DOUBLE alone gave null for.
        assertTrue(sql.contains("REGEXP_LIKE(LTRIM(RTRIM("), sql)
        assertTrue(sql.contains("$spaces), $spaces), '^("), sql)
        assertTrue(sql.contains("INSTR(UPPER("), sql)
    }
}
