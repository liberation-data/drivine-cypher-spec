package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/**
 * drivine-cypher-spec#607: a function of numbers, `abs()`, `sign()`, `round()`, `ceil()`, `floor()`, `sqrt()`, `exp()`, `log()`,
 * `log10()`, the trigonometric functions, `degrees()`, `radians()` and `haversin()`, given a value the statement knows to be of
 * another kind, compiled on the SQL stores and gave null, where Neo4j refuses it as it plans the statement, in a read as in a
 * write. Each SQL store refuses it as it compiles (refusals.yaml's "A function of numbers given a value of another kind the
 * statement knows"). A value of a kind left open, or null, is compiled as before.
 */
class NumberFunctionOfKindTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    /** The statements that read and that write [expression]. */
    private fun statements(expression: String) = listOf("RETURN $expression AS v", "CREATE (:T {v: $expression})")

    private fun refused(cypher: String, parameters: Map<String, Any?> = emptyMap()): List<String> = compilers.map { compiler ->
        assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message!!
    }

    private fun compiles(cypher: String, parameters: Map<String, Any?> = emptyMap()) = compilers.forEach { it.compile(cypher, parameters) }

    private fun assertRefused(expression: String, message: String, parameters: Map<String, Any?> = emptyMap()) =
        statements(expression).forEach { cypher -> refused(cypher, parameters).forEach { assertEquals(message, it, cypher) } }

    private val functions = listOf(
        "abs", "sign", "round", "ceil", "floor", "sqrt", "exp", "log", "log10", "sin", "cos", "tan", "cot", "asin", "acos", "atan", "degrees",
        "radians", "haversin",
    )

    @Test
    fun `each function refuses a text or a list or a truth value or a map written`() {
        val values = mapOf("'a'" to "a text", "[1]" to "a list", "true" to "a truth value", "{a: 1}" to "a map")
        functions.forEach { f -> values.forEach { (value, noun) -> assertRefused("$f($value)", "$f() takes a number, not $noun, as in Neo4j.") } }
        values.forEach { (value, noun) ->
            assertRefused("atan2($value, 1)", "atan2() takes numbers, not $noun, as in Neo4j.")
            assertRefused("atan2(1, $value)", "atan2() takes numbers, not $noun, as in Neo4j.")
        }
    }

    @Test
    fun `a value a parameter gives is refused by its kind`() {
        assertRefused("abs(\$p)", "abs() takes a number, not a text, as in Neo4j.", mapOf("p" to "a"))
        assertRefused("sqrt(\$p)", "sqrt() takes a number, not a list, as in Neo4j.", mapOf("p" to listOf(1L)))
        assertRefused("sign(\$p)", "sign() takes a number, not a truth value, as in Neo4j.", mapOf("p" to true))
        assertRefused("floor(\$p)", "floor() takes a number, not a map, as in Neo4j.", mapOf("p" to mapOf("a" to 1L)))
    }

    /** Neo4j types a parameter's key only as a row reads it: over no rows it gives none, and fails a row as it runs. */
    @Test
    fun `a value a parameter's key gives still compiles`() {
        statements("ceil(\$m.k)").forEach { compiles(it, mapOf("m" to mapOf("k" to "a"))) }
        compiles("MATCH (n:Nothing) RETURN abs(\$m.k)", mapOf("m" to mapOf("k" to "a")))
        statements("round(2.5, \$m.k)").forEach { compiles(it, mapOf("m" to mapOf("k" to listOf(1L)))) }
    }

    @Test
    fun `arithmetic of values given that is never null is refused by its kind`() {
        assertRefused("abs('a' + 'b')", "abs() takes a number, not a text, as in Neo4j.")
        assertRefused("exp('a' + 1)", "exp() takes a number, not a text, as in Neo4j.")
        assertRefused("log('a' + true)", "log() takes a number, not a text, as in Neo4j.")
    }

    @Test
    fun `round refuses a value or a precision of another kind and takes its mode`() {
        assertRefused("round('a')", "round() takes a number, not a text, as in Neo4j.")
        assertRefused("round('a', 0)", "round() takes numbers, not a text, as in Neo4j.")
        assertRefused("round(2.5, 'a')", "round() takes numbers, not a text, as in Neo4j.")
        assertRefused("round([1], 0, 'UP')", "round() takes numbers, not a list, as in Neo4j.")
        statements("round(2.5, 0, 'UP')").forEach { compiles(it) }
        statements("round(2.5, 1)").forEach { compiles(it) }
    }

    @Test
    fun `a temporal value a temporal function makes is refused`() {
        assertRefused("abs(date('2020-01-01'))", "abs() takes a number, not a date, as in Neo4j.")
        assertRefused("sign(duration('P1D'))", "sign() takes a number, not a duration, as in Neo4j.")
        assertRefused("floor(datetime.truncate('day', datetime('2020-01-01T10:00Z')))", "floor() takes a number, not a datetime, as in Neo4j.")
        assertRefused("ceil(localtime('12:00'))", "ceil() takes a number, not a local time, as in Neo4j.")
        assertRefused("sqrt(localdatetime.truncate('day', localdatetime('2020-01-01T10:00')))", "sqrt() takes a number, not a local datetime, as in Neo4j.")
        assertRefused("exp(time('12:00Z'))", "exp() takes a number, not a time, as in Neo4j.")
        assertRefused("log(duration.between(date('2020-01-01'), date('2020-02-01')))", "log() takes a number, not a duration, as in Neo4j.")
    }

    @Test
    fun `a node or a relationship or a path or a condition is refused`() {
        listOf("MATCH (n) RETURN abs(n)" to "a node", "MATCH (n) SET n.v = abs(n)" to "a node", "MATCH ()-[r]->() RETURN sqrt(r)" to "a relationship",
            "MATCH p = ()-->() RETURN abs(p)" to "a path", "MATCH (n) RETURN abs(collect(n))" to "a list", "MATCH (n) RETURN abs(n.x > 1)" to "a truth value",
            "MATCH (n) SET n.v = sign(n.x > 1)" to "a truth value",
            // A value of open kind beside a truth value written, which Neo4j types as a truth value (drivine-cypher-spec#555).
            "MATCH (n) RETURN abs(n.x AND true)" to "a truth value", "MATCH (n) WITH n.x OR false AS v RETURN abs(v)" to "a truth value",
        ).forEach { (cypher, noun) ->
            val name = cypher.substringAfter("RETURN ").substringAfter("= ").substringBefore('(')
            refused(cypher).forEach { assertEquals("$name() takes a number, not $noun, as in Neo4j.", it, cypher) }
        }
    }

    /** Neo4j refuses it as it plans the statement wherever it is written: in a clause, a comprehension, a subquery or a branch. */
    @Test
    fun `a value of another kind is refused in each clause and subquery`() {
        listOf(
            "MATCH (n) WHERE abs('a') > 1 RETURN n", "OPTIONAL MATCH (n) WHERE abs('a') > 1 RETURN n", "MATCH (n) RETURN n ORDER BY abs('a')",
            "MATCH (n) RETURN [(n)-->(m) | abs('a')]", "RETURN [x IN [1] | abs('a')]", "RETURN all(x IN [1] WHERE abs('a') > 0)",
            "MATCH (n) WHERE EXISTS { MATCH (n)-->(m) WHERE abs('a') > 1 } RETURN n", "MATCH (n) RETURN COUNT { MATCH (n)-->(m) WHERE abs('a') > 1 }",
            "CALL { RETURN abs('a') AS v } RETURN v", "RETURN 1 AS v UNION RETURN abs('a') AS v", "MERGE (:T {v: abs('a')})",
        ).forEach { cypher -> refused(cypher).forEach { assertEquals("abs() takes a number, not a text, as in Neo4j.", it, cypher) } }
    }

    @Test
    fun `a function of numbers given another refuses the inner one first`() {
        assertRefused("round(sqrt('a'))", "sqrt() takes a number, not a text, as in Neo4j.")
        assertRefused("abs(abs([1]))", "abs() takes a number, not a list, as in Neo4j.")
    }

    @Test
    fun `an aggregate of numbers still compiles`() {
        listOf("abs(sum(n.x))", "abs(count(*))", "sqrt(avg(n.x))", "round(max(n.x), 1)").forEach { compiles("MATCH (n) RETURN $it") }
    }

    @Test
    fun `a number or null or a value of a kind left open still compiles`() {
        listOf("abs(null)", "abs(1)", "abs(-2.5)", "abs(1 + 2)", "atan2(1, 2.5)", "sqrt(-1)", "abs(-\$p)").forEach { e -> statements(e).forEach { compiles(it, mapOf("p" to 3L)) } }
        statements("abs(\$p)").forEach { compiles(it, mapOf("p" to 3L)) }
        statements("abs(\$p)").forEach { compiles(it, mapOf("p" to 2.5)) }
        statements("abs(\$p)").forEach { compiles(it, mapOf("p" to null)) }
        statements("abs(coalesce(date('2020-01-01'), 1))").forEach { compiles(it) }
        // Neo4j refuses a CASE of texts as it plans the statement; the compiler leaves its kind open, so it still compiles here.
        listOf(
            "MATCH (n) RETURN abs(n.x)", "MATCH (n) SET n.v = abs(n.x)", "MATCH (n) RETURN abs(CASE WHEN n.x THEN 'a' END)",
            "MATCH (n) SET n.v = abs(CASE WHEN n.x THEN 'a' END)", "UNWIND \$l AS x RETURN abs(x)", "MATCH (n) RETURN round(n.x, 0, 'UP')",
        ).forEach { compiles(it, mapOf("l" to listOf(1L))) }
    }
}
