package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/**
 * liberation-data/drivine-cypher-spec#632: a function of numbers, `abs()`, `round()`, `sqrt()` and the rest, of a value Neo4j
 * types as no number when it plans the statement, through a variable, a `CASE`, an `UNWIND`, a function or an operator,
 * compiled on the SQL stores and gave null, where Neo4j refuses it (22N27), in a read as in a write, of no row too. Each SQL
 * store refuses it as it compiles (refusals.yaml's "A function of numbers given a value Neo4j types as no number"). Each
 * statement here was run on Neo4j 2026.10 over an empty match, so no row was read: those refused here it refused, and those
 * compiled here it ran. #607 refuses a value written or given whole ([NumberFunctionOfKindTest]).
 */
class NumberFunctionOfPlannedTypeTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private val parameters = mapOf(
        "s" to "a", "l" to listOf(1L), "ls" to listOf("a"), "i" to 3L, "m" to mapOf("k" to "a"), "f" to true,
        "d" to java.time.LocalDate.of(2020, 1, 1), "lm" to listOf(mapOf("k" to 1L)),
    )

    private fun refused(cypher: String): String = compilers.map { compiler ->
        assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message!!
    }.distinct().single()

    private fun assertRefused(message: String, vararg cyphers: String) =
        cyphers.forEach { assertEquals(message, refused("MATCH (n:Nothing) $it"), it) }

    private fun compiles(vararg cyphers: String) = cyphers.forEach { cypher -> compilers.forEach { it.compile("MATCH (n:Nothing) $cypher", parameters) } }

    @Test
    fun `a variable a WITH, an UNWIND, a CALL or a comprehension binds keeps its type`() {
        assertRefused(
            "abs() takes a number, not a text, as in Neo4j.",
            "WITH 'a' AS s RETURN abs(s)", "WITH \$s AS s RETURN abs(s)", "WITH 'a' AS s WITH s AS t RETURN abs(t)",
            "WITH toUpper('a') AS s RETURN abs(s)", "WITH 'a' AS s, count(*) AS c RETURN abs(s)", "WITH 'a' AS s ORDER BY s RETURN abs(s)",
            "WITH 'a' AS s WITH * RETURN abs(s)", "WITH 'a' AS s WITH DISTINCT s RETURN abs(s)", "WITH 'a' AS s WITH s WHERE abs(s) > 0 RETURN s",
            "WITH 'a' AS s RETURN s ORDER BY abs(s)", "WITH 'a' AS s RETURN sum(abs(s))", "WITH {a: 'a'} AS m RETURN abs(m.a)",
            "CALL { RETURN 'a' AS s } RETURN abs(s)", "CALL { RETURN 'a' AS s UNION RETURN 'b' AS s } RETURN abs(s)",
            "WITH 'a' AS s CALL (s) { RETURN abs(s) AS v } RETURN v", "UNWIND ['a'] AS x RETURN abs(x)", "UNWIND [\$s] AS x RETURN abs(x)",
            "UNWIND \$ls AS x RETURN abs(x)", "WITH ['a'] AS l UNWIND l AS x RETURN abs(x)", "RETURN [x IN ['a'] | abs(x)]",
            "RETURN any(x IN ['a'] WHERE abs(x) > 0)", "FOREACH (x IN ['a'] | SET n.v = abs(x))", "WITH 'a' AS s SET n.v = abs(s)",
        )
        assertRefused("abs() takes a number, not a list, as in Neo4j.", "WITH [1] AS l RETURN abs(l)", "UNWIND [[1]] AS x RETURN abs(x)", "UNWIND [[1], ['a']] AS x RETURN abs(x)")
        assertRefused("abs() takes a number, not a date, as in Neo4j.", "WITH date() AS d RETURN abs(d)", "UNWIND [date()] AS x RETURN abs(x)")
        assertRefused("abs() takes a number, not a map, as in Neo4j.", "UNWIND [{a: 1}] AS x RETURN abs(x)")
        assertRefused("round() takes numbers, not a text, as in Neo4j.", "WITH 'a' AS s RETURN round(1.5, s)")
        assertRefused("atan2() takes numbers, not a text, as in Neo4j.", "WITH 'a' AS s RETURN atan2(1, s)")
    }

    @Test
    fun `a CASE or a coalesce() of values of one type, or of several none a number, is of them`() {
        assertRefused(
            "abs() takes a number, not a text, as in Neo4j.",
            "RETURN abs(CASE WHEN n.x THEN 'a' END)", "RETURN abs(CASE WHEN n.x THEN 'a' ELSE 'b' END)", "RETURN abs(CASE n.x WHEN 1 THEN 'a' END)",
            "RETURN abs(CASE WHEN n.x THEN \$s END)", "RETURN abs(coalesce('a', 'b'))", "SET n.v = abs(CASE WHEN n.x THEN 'a' END)",
        )
        assertRefused("round() takes a number, not a text, as in Neo4j.", "RETURN round(CASE WHEN n.x THEN 'a' END)")
        assertRefused("abs() takes a number, not a text or a truth value, as in Neo4j.", "RETURN abs(CASE WHEN n.x THEN 'a' ELSE true END)", "RETURN abs(coalesce('a', true))")
        assertRefused("abs() takes a number, not a list, as in Neo4j.", "RETURN abs(CASE WHEN n.x THEN [1] ELSE ['a'] END)")
        assertRefused("abs() takes a number, not a map, as in Neo4j.", "RETURN abs(CASE WHEN n.x THEN {a: 1} ELSE {b: 2} END)")
        assertRefused("abs() takes a number, not a date, as in Neo4j.", "RETURN abs(CASE WHEN n.x THEN date() ELSE date() END)")
    }

    @Test
    fun `an operator's value is of the type Neo4j gives it`() {
        assertRefused(
            "abs() takes a number, not a text, as in Neo4j.",
            "RETURN abs(\$s + 'b')", "RETURN abs(\$i + 'a')", "RETURN abs(true + 'a')", "RETURN abs('a' + date())", "RETURN abs(-\$s)",
            "RETURN abs(-'a')",
        )
        assertRefused("sqrt() takes a number, not a text, as in Neo4j.", "RETURN sqrt(\$s + 'b')")
        assertRefused(
            "abs() takes a number, not a text or a list, as in Neo4j.",
            "RETURN abs('a' + n.x)", "RETURN abs(n.x + 'a')", "RETURN abs(\$s + n.x)", "RETURN abs(n.x + 1 + 'a')", "WITH n, 'a' AS s RETURN abs(s + n.x)",
        )
        assertRefused(
            "abs() takes a number, not a list, as in Neo4j.",
            "RETURN abs([1] + [2])", "RETURN abs([1] + n.x)", "RETURN abs(n.x + [1])", "RETURN abs(\$l + 1)", "RETURN abs([1] + 'a')",
            "RETURN abs(\$ls + n.x)", "RETURN abs(-[1])",
        )
        assertRefused("abs() takes a number, not a date, as in Neo4j.", "RETURN abs(date() + duration('P1D'))", "RETURN abs(-date())")
        assertRefused("abs() takes a number, not a datetime, as in Neo4j.", "RETURN abs(datetime() - duration('P1D'))", "RETURN abs(datetime.truncate('day', datetime()) + duration('P1D'))")
        assertRefused(
            "abs() takes a number, not a duration, as in Neo4j.",
            "RETURN abs(duration('P1D') + duration('P1D'))", "RETURN abs(duration('P1D') * 2)", "RETURN abs(duration('P1D') * n.x)",
            "RETURN abs(duration.between(date(), date()) / 2)", "RETURN abs(duration('P1D') / n.x)", "RETURN abs(-duration('P1D'))",
        )
        assertRefused("abs() takes a number, not a date, a text or a list, as in Neo4j.", "RETURN abs(date() + n.x)")
        assertRefused("abs() takes a number, not a truth value, as in Neo4j.", "RETURN abs(\$f AND true)", "RETURN abs(n.x AND true)")
    }

    @Test
    fun `a function's value is of the type Neo4j gives it`() {
        assertRefused(
            "abs() takes a number, not a text, as in Neo4j.",
            "RETURN abs(toString(1))", "RETURN abs(toString(n.x))", "RETURN abs(toUpper(n.x))", "RETURN abs(lower('a'))", "RETURN abs(trim('a'))",
            "RETURN abs(btrim('a'))", "RETURN abs(substring('ab', 1))", "RETURN abs(left('ab', 1))", "RETURN abs(replace(n.x, 'a', 'b'))",
            "RETURN abs(reverse('a'))", "RETURN abs(normalize('a'))", "RETURN abs(valueType(1))", "RETURN abs(randomUUID())",
            "RETURN abs(elementId(n))", "RETURN abs(head(['a']))", "RETURN abs(last(['a']))", "RETURN abs(head(\$ls))", "RETURN abs(\$ls[0])",
            "RETURN abs(['a'][0])", "RETURN abs(['a', 'b'][0..1][0])", "RETURN abs(split('a', ',')[0])", "RETURN abs(keys({a: 1})[0])",
            "RETURN abs({a: {b: 'c'}}.a.b)", "RETURN abs([x IN [1] | 'a'][0])", "RETURN abs(head(collect('a')))", "RETURN abs(min('a'))",
            "RETURN abs(reduce(a = '', x IN [1] | a + 'b'))", "RETURN abs(reduce(a = '', x IN [1] | n.x))",
        )
        assertRefused("round() takes numbers, not a text, as in Neo4j.", "RETURN round(1.5, toString(1))")
        assertRefused(
            "abs() takes a number, not a list, as in Neo4j.",
            "RETURN abs(keys(n))", "RETURN abs(labels(n))", "RETURN abs(split('a', ','))", "RETURN abs(range(1, 2))", "RETURN abs(tail([1]))",
            "RETURN abs(tail(n.x))", "RETURN abs(['a'][0..1])", "RETURN abs([x IN [1] | 'a'])", "RETURN abs([x IN [1] WHERE x > 0])",
            "RETURN abs([(n)-->(m) | m.x])", "RETURN abs(collect('a'))",
        )
        assertRefused("abs() takes a number, not a truth value, as in Neo4j.", "RETURN abs(toBoolean('true'))", "RETURN abs(isEmpty('a'))", "RETURN abs(EXISTS { MATCH (m) })")
        assertRefused("abs() takes a number, not a node, as in Neo4j.", "RETURN abs(head([n]))")
        assertRefused("abs() takes a number, not a map, as in Neo4j.", "RETURN abs(n {.a})")
        assertRefused("abs() takes a number, not a local time, as in Neo4j.", "RETURN abs(localtime())")
        assertRefused("abs() takes a number, not a duration, as in Neo4j.", "RETURN abs(duration.inDays(date(), date()))")
        assertRefused("abs() takes a number, not a date, as in Neo4j.", "RETURN abs(\$d)")
        // collect() keeps its value's type, a map's entries too, as a CASE of maps of one type does.
        assertRefused(
            "abs() takes a number, not a text, as in Neo4j.",
            "RETURN abs(collect({a: 'a'})[0].a)", "RETURN abs(CASE WHEN n.x THEN {a: 'a'} ELSE {a: 'a'} END.a)",
            "WITH {a: 'a'} AS m, count(*) AS c RETURN abs(m.a)", "WITH {a: 'a'} AS m RETURN abs(m['a'])",
            "RETURN abs([x IN [1] | {a: 'a'}][0].a)", "RETURN abs(reduce(a = {a: 'a'}, x IN [1] | a).a)", "RETURN abs([['a']][0][0])",
            "UNWIND [['a']] AS l RETURN abs(l[0])", "RETURN abs([x IN collect({a: 'a'}) | x][0].a)", "RETURN abs([x IN ['a'] WHERE true][0])",
            "RETURN abs(CASE WHEN n.x THEN {a: {b: 'x'}} END.a.b)", "RETURN abs(collect({a: {b: 'x'}})[0].a.b)",
        )
        assertRefused("abs() takes a number, not a list, as in Neo4j.", "RETURN abs(reverse([1]))", "MATCH p = ()-->() RETURN abs(relationships(p))")
        assertRefused("abs() takes a number, not a date, as in Neo4j.", "RETURN abs(duration('P1D') + date())")
        assertRefused("abs() takes a number, not a duration, as in Neo4j.", "RETURN abs(n.x * duration('P1D'))")
        assertRefused("abs() takes a number, not a truth value, as in Neo4j.", "WITH \$f AS b RETURN abs(b)", "RETURN abs(any(x IN [1] WHERE true))")
        assertRefused(
            "abs() takes a number, not a text, as in Neo4j.",
            "RETURN abs(rtrim('a'))", "RETURN abs(max('a'))", "WITH 'a' AS s CALL (*) { RETURN abs(s) AS v } RETURN v",
            "WITH 'a' AS s CALL { WITH s RETURN abs(s) AS v } RETURN v",
        )
        assertRefused("abs() takes a number, not a truth value, as in Neo4j.", "RETURN abs(toBooleanOrNull('true'))", "RETURN abs(isNaN(1))")
        assertRefused("abs() takes a number, not a datetime, a text or a list, as in Neo4j.", "RETURN abs(datetime() + n.x)")
        assertRefused("abs() takes a number, not a date, a text or a list, as in Neo4j.", "RETURN abs(n.x + date())")
        assertRefused("abs() takes a number, not a relationship, as in Neo4j.", "MATCH p = ()-->() RETURN abs(head(relationships(p)))")
        assertRefused("abs() takes a number, not a truth value or a text, as in Neo4j.", "RETURN abs(CASE WHEN n.x THEN true ELSE 'a' END)")
        assertRefused("abs() takes a number, not a date, as in Neo4j.", "RETURN abs(date.truncate('month', date()))")
    }

    @Test
    fun `a value Neo4j types as any value, or as one that may be a number, still compiles`() {
        compiles(
            "WITH n.x AS s RETURN abs(s)", "WITH 1 AS s RETURN abs(s)", "UNWIND \$l AS x RETURN abs(x)", "UNWIND ['a', 1] AS x RETURN abs(x)",
            "RETURN abs(CASE WHEN n.x THEN 'a' ELSE 1 END)", "RETURN abs(CASE WHEN n.x THEN 'a' ELSE null END)",
            "RETURN abs(CASE WHEN n.x THEN 'a' ELSE n.y END)", "RETURN abs(CASE WHEN n.x THEN 1 ELSE 2.5 END)", "RETURN abs(1 + n.x)",
            "RETURN abs(-n.x)", "RETURN abs(-\$i)", "RETURN abs(reduce(a = 0, x IN [1] | a + x))", "RETURN abs(coalesce('a', 1))",
            "RETURN abs(coalesce(n.x, 'a'))", "RETURN abs(coalesce('a', null))", "RETURN abs(coalesce(n.x, null, 'a'))",
            "CALL { RETURN 'a' AS s UNION RETURN 1 AS s } RETURN abs(s)", "RETURN abs(['a', 1][0])", "RETURN abs(date().year)",
            "RETURN abs(reverse(n.x))", "RETURN abs(range(1, 2)[0])", "RETURN abs(\$lm[0])", "RETURN abs(\$m.k)",
            "RETURN abs(COUNT { MATCH (m) })", "WITH 'a' AS s RETURN toInteger(s)", "WITH 'a' AS s RETURN toFloat(s)",
            // An item of a list written is a map of no type of its entries, and of no type where they are of several.
            "UNWIND [{a: 'x'}] AS r RETURN abs(r.a)", "RETURN abs([{a: 'x'}][0].a)", "WITH [{a: 'a'}] AS l RETURN abs(l[0].a)",
            "UNWIND ['a', true] AS x RETURN abs(x)", "RETURN abs(['a', true][0])", "RETURN abs([collect({a: 'a'})][0][0].a)",
            "RETURN abs({a: [{b: 'x'}]}.a[0].b)", "WITH {a: 'a'} AS m RETURN abs([m][0].a)", "RETURN abs(tail([{a: 'a'}])[0].a)",
            "RETURN abs([x IN [{a: 'a'}] WHERE true][0].a)",
            // A comprehension's item is of its projection, of any type here, not of its list's item.
            "RETURN abs([x IN ['a'] | n.x][0])", "RETURN abs([x IN [{a: 1}] | x.a][0])",
        )
        // A list given is of texts where each item is one, and else of items of any type.
        mapOf(
            "ld" to listOf(java.time.LocalDate.of(2020, 1, 1)), "lb" to listOf(true), "lmix" to listOf("a", true), "lnull" to listOf("a", null),
        ).forEach { (name, value) -> compilers.forEach { it.compile("UNWIND \$$name AS x RETURN abs(x)", mapOf(name to value)) } }
    }

    /**
     * Each measured on Neo4j 2026.10 as the others are. A variable bound again, by a comprehension, a
     * `reduce()`, an `UNWIND` or a `WITH`, is of what binds it now, not of the type it had; one a `CALL`'s brackets import keeps
     * its type after a `WITH` within; `NOT` and `IS NULL` give a truth value; and a text or a list added to a number stays one.
     */
    @Test
    fun `a variable bound again is of what binds it now, and one a CALL imports keeps its type past a WITH within`() {
        compiles(
            "WITH n, 'a' AS x RETURN [x IN n.l | abs(x)]", "WITH n, 'a' AS x RETURN any(x IN n.l WHERE abs(x) > 0)",
            "WITH n, 'a' AS x RETURN reduce(a = 0, x IN n.l | a + abs(x))", "WITH n, 'a' AS s WITH n UNWIND n.l AS s RETURN abs(s)",
            "WITH n, 'a' AS s WITH n, n.x AS s RETURN abs(s)",
        )
        assertRefused(
            "abs() takes a number, not a text, as in Neo4j.",
            "WITH 'a' AS s CALL (s) { WITH 1 AS x RETURN abs(s) AS v } RETURN v", "WITH n, 1 AS s WITH n, 'a' AS s RETURN abs(s)",
        )
        assertRefused("abs() takes a number, not a truth value, as in Neo4j.", "RETURN abs(NOT n.x)", "RETURN abs(n.x IS NULL)")
        assertRefused("abs() takes a number, not a text or a list, as in Neo4j.", "RETURN abs('a' + n.x + 1)")
    }
}
