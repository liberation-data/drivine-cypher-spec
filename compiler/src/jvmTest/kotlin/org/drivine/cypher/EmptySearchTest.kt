package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * `split` by the empty text and `replace` of it have a form of their own (drivine4j#416), written only where the statement
 * doesn't give a text that isn't empty, so one that gives its separator, or what to replace, costs what it did.
 */
class EmptySearchTest {

    private val stores = listOf(OracleCypherCompiler("g") to "REGEXP_REPLACE(", PostgresCypherCompiler("g") to "array_to_string(", SqliteCypherCompiler("g") to "group_concat(cut.")

    private fun check(cypher: String, written: Boolean, parameters: Map<String, Any?> = mapOf("t" to "ab", "s" to "b", "e" to "")) =
        stores.forEach { (compiler, form) ->
            val sql = compiler.compile(cypher, parameters).sql
            assertTrue(sql.contains(form) == written, sql)
        }

    @Test
    fun `replace of a text the statement gives is written as it was`() {
        check("MATCH (n:N) RETURN replace(n.t, 'a', 'b')", written = false)
        check("MATCH (n:N) RETURN replace(n.t, \$s, n.r)", written = false)
    }

    @Test
    fun `replace of the empty text, or of one the statement doesn't give, has the empty text's form`() {
        check("MATCH (n:N) RETURN replace(n.t, '', 'b')", written = true)
        check("MATCH (n:N) RETURN replace(n.t, \$e, 'b')", written = true)
        check("MATCH (n:N) RETURN replace(n.t, n.s, 'b')", written = true)
    }

    @Test
    fun `on Postgres and SQLite, replace of the empty text given asks nothing as it runs`() {
        for ((compiler, _) in stores.drop(1)) {
            val sql = compiler.compile("MATCH (n:N) RETURN replace(n.t, '', 'b')", emptyMap()).sql
            assertTrue(!Regex("REPLACE\\(", RegexOption.IGNORE_CASE).containsMatchIn(sql.replace("JSON_REPLACE(", "")), sql)
        }
    }

    @Test
    fun `on Oracle, split has the empty text's form only where the statement doesn't give a separator, and last`() {
        val oracle = OracleCypherCompiler("g")
        fun sql(cypher: String) = oracle.compile(cypher, mapOf("s" to ",", "e" to "")).sql
        for (given in listOf("','", "\$s")) assertTrue(!sql("MATCH (n:N) RETURN split(n.t, $given)").contains("REGEXP_REPLACE("))
        for (open in listOf("''", "\$e", "n.s")) {
            val sql = sql("MATCH (n:N) RETURN split(n.t, $open)")
            assertTrue(sql.indexOf("REGEXP_REPLACE(") > sql.lastIndexOf("JSON('[\"\"]')"), sql)
            // The text's JSON, read by its own path, and not its CLOB, which gives a character past U+FFFF as two U+FFFD.
            assertTrue(sql.contains("JSON_QUERY(n1.props, '\$.t' RETURNING CLOB ASCII)"), sql)
        }
    }
}
