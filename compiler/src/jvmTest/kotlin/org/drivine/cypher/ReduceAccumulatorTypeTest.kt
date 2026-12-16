package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#653: a `reduce()` whose expression gives a value of another type than its accumulator's
 * first value compiled on the SQL stores, where Neo4j refuses it when it plans the statement (22N27), in a read as in a write,
 * of no row too. Each SQL store refuses it as it compiles (refusals.yaml's "A reduce() whose expression is of another type
 * than its accumulator's first value"). Each statement here was run on Neo4j 2026.10 over an empty match, so no row was read:
 * those refused here it refused, and those compiled here it ran. The types are those #632 reads ([NumberFunctionOfPlannedTypeTest]).
 */
class ReduceAccumulatorTypeTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private val parameters = mapOf(
        "s" to "a", "l" to listOf(1L), "ls" to listOf("a"), "i" to 3L, "m" to mapOf("k" to "a"), "f" to true,
        "d" to java.time.LocalDate.of(2020, 1, 1),
    )

    private fun refused(cypher: String): String = compilers.map { compiler ->
        assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message!!
    }.distinct().single()

    private fun assertRefused(message: String, vararg cyphers: String) =
        cyphers.forEach { assertEquals(message, refused("MATCH (n:Nothing) $it"), it) }

    private fun compiles(vararg cyphers: String) = cyphers.forEach { cypher -> compilers.forEach { it.compile("MATCH (n:Nothing) $cypher", parameters) } }

    private fun message(first: String, step: String) = "reduce()'s expression is of its accumulator's first value's type, $first, not $step, as in Neo4j."

    @Test
    fun `an expression of another type than the accumulator's first value is refused`() {
        assertRefused(
            message("a number", "a text"),
            "RETURN reduce(a = 0, x IN [1] | a + 'b')", "RETURN reduce(a = 0, x IN [1] | 'b')", "RETURN reduce(a = 0, x IN [1] | a + x + 'b')",
            "RETURN reduce(a = 0, x IN [1] | toString(a))", "RETURN reduce(a = 0, x IN ['a'] | x)", "RETURN reduce(a = 0, x IN \$ls | x)",
            "RETURN reduce(a = 0, x IN [1] | \$s)", "WITH 'a' AS s RETURN reduce(a = 0, x IN [1] | s)", "UNWIND ['a'] AS y RETURN reduce(a = 0, x IN [1] | y)",
            "WITH 0 AS z RETURN reduce(a = z, x IN [1] | 'b')", "RETURN reduce(a = 0, x IN [1] | CASE WHEN x > 0 THEN 'a' END)",
            "RETURN reduce(a = 0, x IN [1] | coalesce('a', 'b'))", "RETURN reduce(a = 0, x IN [1] | reduce(b = 0, y IN [1] | 'c'))",
            "RETURN reduce(a = 0, x IN [1] | reduce(b = '', y IN [1] | b))", "SET n.v = reduce(a = 0, x IN [1] | 'b')",
            "RETURN [y IN [1] | reduce(a = 0, x IN [1] | 'b')]",
        )
        assertRefused(message("a text", "a number"), "RETURN reduce(a = '', x IN [1] | 1)", "RETURN reduce(a = \$s, x IN [1] | 1)", "RETURN reduce(a = CASE WHEN n.x THEN 'a' END, x IN [1] | 1)")
        // A number a function gives too (22N27, "Invalid input 'INTEGER' for accumulator. Expected to be STRING.", or
        // 'INTEGER | FLOAT' of abs(), over no rows and with EXPLAIN too, measured on Neo4j 2026.11).
        assertRefused(message("a text", "a number"), "RETURN reduce(a = '', x IN [1] | size('a'))", "RETURN reduce(a = '', x IN [1] | abs(x))")
        assertRefused(message("a number", "a truth value"), "RETURN reduce(a = 0, x IN [1] | x > 0)", "RETURN reduce(a = 0, x IN [1] | \$f)")
        assertRefused(message("a number", "a text or a truth value"), "RETURN reduce(a = 0, x IN [1] | CASE WHEN x > 0 THEN 'a' ELSE true END)")
        assertRefused(message("a text or a truth value", "a number"), "RETURN reduce(a = CASE WHEN n.x THEN 'a' ELSE true END, x IN [1] | 1)")
        assertRefused(message("a number", "a node"), "RETURN reduce(a = 0, x IN [1] | n)")
        assertRefused(message("a map", "a node"), "RETURN reduce(a = {k: 1}, x IN [1] | n)")
        assertRefused(message("a map", "a number"), "RETURN reduce(a = {k: 1}, x IN [1] | 1)")
        assertRefused(message("a map, a node or a relationship", "a number"), "RETURN reduce(a = \$m, x IN [1] | 1)")
        assertRefused(message("a number", "a point"), "RETURN reduce(a = 0, x IN [1] | point({x: 1, y: 2}))")
        assertRefused(message("a truth value", "a number"), "RETURN reduce(a = true, x IN [1] | 1)")
        assertRefused(message("a date", "a datetime"), "RETURN reduce(a = date(), x IN [1] | datetime())")
        assertRefused(message("a date", "a local datetime"), "RETURN reduce(a = date(), x IN [1] | localdatetime())")
        assertRefused(message("a date", "a number"), "RETURN reduce(a = date(), x IN [1] | 1)")
        assertRefused(message("a number", "a date"), "RETURN reduce(a = 0, x IN [1] | \$d)")
    }

    /**
     * Neo4j types each expression as it plans the statement, wherever the `reduce()` is written: it refused each of these on
     * 2026.10, some for the type mismatch the `reduce()`'s value of any type then makes (22NB1) before its accumulator.
     */
    @Test
    fun `a reduce() is refused wherever it is written`() {
        val bad = "reduce(a = 0, x IN [1] | 'b')"
        assertRefused(
            message("a number", "a text"),
            "WHERE $bad = 1 RETURN n", "RETURN n ORDER BY $bad", "WITH $bad AS r RETURN r", "RETURN {k: $bad}", "RETURN CASE WHEN $bad THEN 1 END",
            "RETURN all(y IN [1] WHERE $bad = 1)", "RETURN [(n)-->(m) | $bad]", "RETURN count($bad)", "CALL { RETURN $bad AS r } RETURN r",
            "RETURN reduce(a = $bad, x IN [1] | 1)", "RETURN reduce(a = 0, x IN [1] | a + $bad)",
        )
        assertRefused(message("a list of numbers", "a list of texts"), "UNWIND reduce(a = [0], x IN [1] | ['b']) AS r RETURN r", "RETURN reduce(a = 0, x IN reduce(b = [1], y IN [1] | ['c']) | 1)")
    }

    @Test
    fun `a list is told apart by the type of its items, where each is known`() {
        assertRefused(message("a number", "a list of numbers"), "RETURN reduce(a = 0, x IN [1] | [a])", "RETURN reduce(a = 0, x IN [1] | [1])")
        assertRefused(message("a number", "a list"), "RETURN reduce(a = 0, x IN [1] | \$l)")
        assertRefused(message("a number", "a list of local datetimes"), "RETURN reduce(a = 0, x IN [1] | [localdatetime()])")
        assertRefused(message("a list of numbers", "a list of texts"), "RETURN reduce(a = [1], x IN [1] | ['a'])")
        assertRefused(message("a list of numbers", "a text"), "RETURN reduce(a = [1], x IN [1] | 'a')")
        assertRefused(message("a list", "a text"), "RETURN reduce(a = [], x IN [1] | 'a')")
        assertRefused(message("a list of lists of numbers", "a list of lists of texts"), "RETURN reduce(a = [[1]], x IN [1] | [['a']])")
        assertRefused(message("a list of lists of numbers", "a list of texts"), "RETURN reduce(a = [[1]], x IN [1] | ['a'])")
        assertRefused(message("a list of nodes", "a list of numbers"), "RETURN reduce(a = [n], x IN [1] | [1])")
        // A list whose items may be of several types, none a number, is named by each.
        assertRefused(message("a number", "a list of texts or truth values"), "WITH collect(CASE WHEN n.x THEN 'a' ELSE true END) AS l RETURN reduce(a = 0, x IN [1] | l)")
    }

    @Test
    fun `the accumulator and the variable are of their types within the expression`() {
        assertRefused("abs() takes a number, not a text, as in Neo4j.", "RETURN reduce(a = '', x IN [1] | toString(abs(a)))", "RETURN reduce(a = 0, x IN ['a'] | a + abs(x))")
        compiles("RETURN reduce(a = 0, x IN [1] | a + abs(x))", "RETURN reduce(a = '', x IN [1] | a + x + 1)")
        // An accumulator of no known type hides an outer variable of its name, and so does a variable of a list's items of none.
        compiles("WITH n, 'x' AS a RETURN reduce(a = n.x, x IN [1] | abs(a))", "WITH n, 'x' AS x RETURN reduce(a = 0, x IN n.l | abs(x))")
    }

    @Test
    fun `an expression of the accumulator's type, or of a type Neo4j does not tell from it, still compiles`() {
        compiles(
            // A number for a number, integer or float, and a map for a map whatever its entries.
            "RETURN reduce(a = 0, x IN [1] | 1.5)", "RETURN reduce(a = 0.0, x IN [1] | 1)", "RETURN reduce(a = 1, x IN [1] | a * 1.5)",
            "RETURN reduce(a = 1.5, x IN [1] | a + x)", "RETURN reduce(a = 0, x IN [1] | \$i)", "RETURN reduce(a = 0, x IN [1] | size('a'))",
            "RETURN reduce(a = 0, x IN [1] | toInteger('1'))", "RETURN reduce(a = {}, x IN [1] | {k: x})", "RETURN reduce(a = {k: 1}, x IN [1] | {k: 'a'})",
            "RETURN reduce(a = '', x IN ['a'] | a + x)", "RETURN reduce(a = '', x IN [1] | a + x)", "RETURN reduce(a = '', x IN [1] | a + 1)",
            "RETURN reduce(a = true, x IN [1] | a AND x > 0)", "RETURN reduce(a = date(), x IN [1] | a + duration('P1D'))",
            "RETURN reduce(a = duration('P1D'), x IN [1] | a * 2)",
            // A step, or a first value, of any type: a property, a parameter's key, null; and a CASE of a number and a text beside a number (#715).
            "RETURN reduce(a = 0, x IN [1] | n.x)", "RETURN reduce(a = 0, x IN [1] | null)", "RETURN reduce(a = 0, x IN [1] | \$m.k)",
            "RETURN reduce(a = 0, x IN [1] | CASE WHEN x > 0 THEN 'a' ELSE 1 END)", "RETURN reduce(a = 0, x IN [1] | coalesce(n.x, 'b'))",
            "RETURN reduce(a = null, x IN [1] | 'b')", "RETURN reduce(a = n.x, x IN [1] | 'b')", "RETURN reduce(a = 0, x IN \$l | x)",
            // A union's member for the union.
            "RETURN reduce(a = CASE WHEN n.x THEN 'a' ELSE true END, x IN [1] | 'b')",
            // A list whose items' type is unknown, or of several, on either side, and a list given as a first value.
            "RETURN reduce(a = [], x IN [1] | a + x)", "RETURN reduce(a = [], x IN [1] | ['a'])", "RETURN reduce(a = [1], x IN [1] | [])",
            "RETURN reduce(a = [1], x IN [1] | a + 'b')", "RETURN reduce(a = [1], x IN ['a'] | a + [x])", "RETURN reduce(a = ['a'], x IN [1] | a + 1)",
            "RETURN reduce(a = [1], x IN [1] | [x, 'a'])", "RETURN reduce(a = [1], x IN [1] | [n.x])", "RETURN reduce(a = [[1]], x IN [1] | [[]])",
            "RETURN reduce(a = [{k: 'a'}], x IN [1] | [{k: 1}])", "RETURN reduce(a = \$l, x IN [1] | ['a'])", "RETURN reduce(a = \$ls, x IN [1] | [1])",
            "RETURN reduce(a = [n.x], x IN [1] | ['a'])", "RETURN reduce(a = '', x IN n.l | a + x)",
            // A union for a union, though they share no type.
            "RETURN reduce(a = CASE WHEN n.x THEN 'a' ELSE true END, x IN [1] | CASE WHEN n.y THEN [1] ELSE {k: 1} END)",
        )
    }

    /** Each measured on Neo4j 2026.10 as the others are. */
    @Test
    fun `a CASE of a number and a text is told from a list, as either`() {
        // Neo4j 2026.11 refuses each over no rows and with EXPLAIN too (22N27, "Invalid input 'ANY' for accumulator. Expected to
        // be LIST", "Invalid input 'LIST<INTEGER>' for accumulator. Expected to be INTEGER or STRING"), and runs either beside a
        // number (above), measured (#715).
        assertRefused(message("a list", "a text or a number"), "RETURN reduce(a = [], x IN [1] | CASE WHEN x > 0 THEN 'a' ELSE 1 END)")
        assertRefused(message("a list of numbers", "a number or a text"), "RETURN reduce(a = [0], x IN [1] | CASE WHEN n.x THEN 1 ELSE 'a' END)")
        assertRefused(message("a number or a text", "a list of numbers"), "RETURN reduce(a = CASE WHEN n.x THEN 1 ELSE 'a' END, x IN [1] | [x])")
        assertRefused(message("a list of numbers or texts", "a list of truth values"), "RETURN reduce(a = collect(CASE WHEN n.x THEN 1 ELSE 'a' END), x IN [1] | [true])")
    }

    @Test
    fun `a list or a map a parameter gives is loosely typed as a first value, carried by a WITH or a reduce() too`() {
        compiles(
            "WITH \$ls AS l RETURN reduce(a = l, x IN [1] | [1])", "WITH \$m AS m MATCH (n) RETURN reduce(a = m, x IN [1] | n)",
        )
        // Oracle runs no reduce() in a reduce()'s step, and refuses it for that, not for its accumulator.
        val nested = "MATCH (n:Nothing) RETURN reduce(a = [1], x IN [1] | reduce(b = \$ls, y IN [1] | b))"
        compilers.forEach { compiler ->
            if (compiler is OracleCypherCompiler) assertThrows<CompilerException> { compiler.compile(nested, parameters) }.message!!.let { assertTrue(it.startsWith("reduce() does not run on Oracle"), it) }
            else compiler.compile(nested, parameters)
        }
        assertRefused(message("a map, a node or a relationship", "a number"), "WITH \$m AS m RETURN reduce(a = m, x IN [1] | 1)")
        assertRefused(message("a number", "a list"), "WITH \$ls AS l RETURN reduce(a = 0, x IN [1] | l)")
        assertRefused(message("a number", "a text"), "WITH \$i AS i RETURN reduce(a = i, x IN [1] | 'b')", "RETURN reduce(a = 0, a IN ['x'] | a)")
        assertRefused(message("a number", "a text or a list"), "RETURN reduce(a = 0, x IN [1] | 'a' + n.x)")
        assertRefused(message("a list of texts or truth values", "a list of numbers"), "WITH collect(CASE WHEN n.x THEN 'a' ELSE true END) AS l RETURN reduce(a = l, x IN [1] | [1])")
        assertRefused(message("a node", "a relationship"), "MATCH (n)-[r]->() RETURN reduce(a = n, x IN [1] | r)")
        assertRefused("abs() takes a number, not a text, as in Neo4j.", "RETURN reduce(a = {k: 'x'}, x IN [] | {k: abs(a.k)})")
        // Through tail(), a slice, a CASE or a coalesce(), as an item of a list written, and as the expression too, but not a + of it.
        compiles(
            "RETURN reduce(a = tail(\$ls), x IN [1] | [1])", "RETURN reduce(a = \$ls[0..1], x IN [1] | [1])", "RETURN reduce(a = [\$ls], x IN [1] | [[1]])", "RETURN reduce(a = [[\$ls]], x IN [1] | [[[1]]])",
            "RETURN reduce(a = CASE WHEN n.x THEN ['a'] ELSE \$ls END, x IN [1] | [1])", "RETURN reduce(a = coalesce(\$ls, ['a']), x IN [1] | [1])",
            "RETURN reduce(a = [1], x IN [1] | \$ls)", "RETURN reduce(a = ['x'], x IN [1] | \$ls)", "RETURN reduce(a = n, x IN [1] | \$m)",
            "RETURN reduce(a = {k: 1}, x IN [1] | \$m)", "RETURN reduce(a = [n], x IN [1] | [\$m])",
            "RETURN reduce(a = 'x', x IN [1] | CASE WHEN n.y THEN 'a' ELSE true END)",
            "RETURN reduce(a = [1], x IN [1] | tail(\$ls))", "RETURN reduce(a = [1], x IN [1] | CASE WHEN n.x THEN \$ls END)",
            // A map given through a CASE or a coalesce(), beside a map written of other entries too.
            "RETURN reduce(a = CASE WHEN n.x THEN \$m END, x IN [1] | n)", "RETURN reduce(a = coalesce(\$m, {k: 1}), x IN [1] | n)",
            "RETURN reduce(a = CASE WHEN n.x THEN {k: 1} ELSE \$m END, x IN [1] | n)",
        )
        assertRefused(message("a list of texts", "a list of numbers"), "RETURN reduce(a = \$ls + ['b'], x IN [1] | [1])")
        compiles(
            "RETURN reduce(a = [1], x IN [1] | \$ls + \$ls)", "RETURN reduce(a = [\$ls, ['a']], x IN [1] | [[1]])",
            "UNWIND [1] AS y WITH collect(\$ls) AS c RETURN reduce(a = c, x IN [1] | [[1]])", "RETURN reduce(a = reverse(\$ls), x IN [1] | [1])",
            // A map for a node, though a node for a map is refused.
            "RETURN reduce(a = n, x IN [1] | {k: 1})",
        )
        assertRefused(message("a list", "a number"), "RETURN reduce(a = \$ls, x IN [1] | 1)")
        compiles("RETURN reduce(a = CASE WHEN n.x THEN \$m ELSE 'a' END, x IN [1] | n)", "MATCH ()-[r]->() RETURN reduce(a = r, x IN [1] | {k: 1})")
        assertRefused(message("a list of numbers", "a list of texts"), "RETURN reduce(a = [1], x IN [1] | \$ls + ['b'])")
        assertRefused(message("a node or a text", "a map"), "RETURN reduce(a = CASE WHEN n.x THEN n ELSE 'a' END, x IN [1] | {k: 1})")
        // A CALL's UNION of one, either first; a list of its items; and a node and a map as a list's items, either for the other.
        compiles(
            "CALL { RETURN \$ls AS x UNION RETURN ['a'] AS x } RETURN reduce(a = x, y IN [1] | [1])",
            "CALL { RETURN ['a'] AS x UNION RETURN \$ls AS x } RETURN reduce(a = x, y IN [1] | [1])",
            "RETURN reduce(a = [y IN \$ls | y], x IN [1] | [1])", "RETURN reduce(a = [y IN \$ls WHERE true], x IN [1] | [1])",
            "UNWIND \$ls AS y WITH collect(y) AS c RETURN reduce(a = c, x IN [1] | [1])",
            "RETURN reduce(a = [n], x IN [1] | [{k: 1}])", "RETURN reduce(a = [{k: 1}], x IN [1] | [n])",
            "MATCH ()-[r]->() RETURN reduce(a = [r], x IN [1] | [{k: 1}])", "MATCH ()-[r]->() RETURN reduce(a = [{k: 1}], x IN [1] | [r])",
        )
        assertRefused(message("a node", "a map or a text"), "RETURN reduce(a = n, x IN [1] | CASE WHEN n.x THEN {k: 1} ELSE 'a' END)")
        assertRefused(message("a list or a map", "a node"), "RETURN reduce(a = CASE WHEN n.x THEN \$ls ELSE {k: 1} END, x IN [1] | n)")
        compiles(
            "RETURN reduce(a = [\$m], x IN [1] | [1])", "RETURN reduce(a = [\$ls], x IN [1] | [1])", "RETURN reduce(a = [head(\$ls)], x IN [1] | [1])",
            "UNWIND \$ls AS y RETURN reduce(a = [1], x IN [1] | [y])",
        )
        // A list a comprehension makes of a list given's items worked on is of its own type.
        assertRefused(message("a list of texts", "a list of numbers"), "RETURN reduce(a = [y IN \$ls | y + 'a'], x IN [1] | [1])")
        assertRefused(message("a number", "a map, a node or a relationship"), "RETURN reduce(a = 0, x IN [1] | \$m)")
        // Within the expression, the accumulator is of its first value's own type.
        assertRefused("abs() takes a number, not a text, as in Neo4j.", "RETURN reduce(a = \$ls, x IN [1] | [toString(abs(a[0]))])")
        assertRefused("abs() takes a number, not a map, as in Neo4j.", "RETURN reduce(a = \$m, x IN [1] | {k: abs(a)})")
    }

    /** A list a parameter gives is of its items' type beside one written, in a `coalesce()`, a `UNION` or a `+`, as #632 types it. */
    @Test
    fun `a list a parameter gives is typed alike beside a list written elsewhere`() {
        assertRefused(
            "abs() takes a number, not a text, as in Neo4j.",
            "RETURN abs(coalesce(\$ls, ['a'])[0])", "CALL { RETURN \$ls AS x UNION RETURN ['a'] AS x } RETURN abs(x[0])",
            "WITH collect(\$ls) AS c RETURN abs((c + [['a']])[0][0])",
        )
    }
}
