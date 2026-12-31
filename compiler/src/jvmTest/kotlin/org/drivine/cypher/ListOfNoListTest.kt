package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#688: a list comprehension, a quantifier or `reduce()` over a value Neo4j types as no
 * list when it plans the statement, a map the statement makes, `[x IN {a: n.vs} | x]` or `[x IN head([{a: n.vs}]) | x]`, a
 * node, a relationship, a map given, a number, a text, a truth value or a temporal value, compiled on the SQL stores, where
 * Neo4j refuses it (22NB1, "expected to be LIST but was 'MAP'", or 22N27 of a variable or a parameter), in a read as in a
 * write, with EXPLAIN too. Postgres failed with a raw SQL error, Oracle gave the map whole, SQLite its values, and a write of
 * it wrote. So did `head()`, `last()`, `tail()` and a slice of one, and IN a node, a relationship or a map Neo4j types as
 * one. Each SQL store refuses it as it compiles (refusals.yaml's "A list comprehension, a quantifier, reduce(), head(),
 * last(), tail() or a slice of a value that is no list"). Each statement here was run on Neo4j 2026.10: those refused here
 * it refused when it planned them, and those compiled here it ran.
 */
class ListOfNoListTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private val parameters = mapOf("m" to mapOf("a" to 1L), "l" to listOf(1L), "f" to 1.5, "i" to 1L)

    private fun refused(cypher: String): String = compilers.map { compiler ->
        assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message!!
    }.distinct().single()

    private fun assertRefused(message: String, vararg cyphers: String) = cyphers.forEach { assertEquals(message, refused(it), it) }

    private fun compiles(vararg cyphers: String) = cyphers.forEach { cypher -> compilers.forEach { it.compile(cypher, parameters) } }

    @Test
    fun `a list comprehension over a map the statement makes is refused`() {
        assertRefused(
            "A list comprehension takes a list, not a map, as in Neo4j.",
            "MATCH (n:T) RETURN [x IN {a: n.vs} | x] AS r",
            "MATCH (n:T) RETURN [x IN head([{a: n.vs}]) | x] AS r",
            "MATCH (n:T) RETURN [x IN head([{a: n.vs}]) WHERE true] AS r",
            "RETURN [x IN {a: 1} WHERE true | x] AS r",
            "RETURN [x IN {a: 1} | x] AS r",
            "MATCH (n:T) RETURN size([x IN head([{a: n.vs}]) | x]) AS r",
            "WITH {a: 1} AS m RETURN [x IN m | x] AS r",
            // properties() is a map, as Neo4j types it.
            "MATCH (n:T) RETURN [x IN properties(n) | x] AS r",
            "MATCH (n:T) RETURN [x IN properties(n) WHERE true] AS r",
            "MATCH (n:T)-[e]->() RETURN [x IN properties(e) | x] AS r",
            "RETURN [x IN properties({a: 1}) | x] AS r",
            // A map a WITH or an UNWIND binds keeps its type.
            "MATCH (n:T) WITH properties(n) AS m RETURN [x IN m | x] AS r",
            "MATCH (n:T) WITH n {.vs} AS m RETURN [x IN m | x] AS r",
            "UNWIND [{a: 1}] AS m RETURN [x IN m | x] AS r",
            // A CASE of a map alone is a map to Neo4j.
            "MATCH (n:T) RETURN [x IN CASE WHEN true THEN {a: 1} END | x] AS r",
        )
        // A coalesce() of a map and a node: Neo4j names it a map ("expected to be LIST but was 'MAP'").
        assertRefused("A list comprehension takes a list, not a map or a node, as in Neo4j.", "MATCH (n:T) RETURN [x IN coalesce({a: 1}, n) | x] AS r")
    }

    @Test
    fun `one over a map given as a parameter is refused, as Neo4j refuses it when it plans the statement`() {
        // Neo4j: 22N27, "Invalid input 'MAP' for parameter: m. Expected to be LIST.", with EXPLAIN too.
        assertRefused("A list comprehension takes a list, not a map, as in Neo4j.", "RETURN [x IN \$m | x] AS r")
        assertRefused("any() takes a list, not a map, as in Neo4j.", "RETURN any(x IN \$m WHERE true) AS r")
        assertRefused("reduce() takes a list, not a map, as in Neo4j.", "RETURN reduce(s = 0, x IN \$m | s + 1) AS r")
        assertRefused("head() takes a list, not a map, as in Neo4j.", "RETURN head(\$m) AS r")
        assertRefused("tail() takes a list, not a map, as in Neo4j.", "RETURN tail(\$m) AS r")
        assertRefused("A slice takes a list, not a map, as in Neo4j.", "RETURN \$m[0..1] AS r")
        // A WITH that carries it keeps its type: Neo4j refuses IN it too (22N27, "Invalid input 'MAP' for `x`").
        assertRefused("A list comprehension takes a list, not a map, as in Neo4j.", "WITH \$m AS x RETURN [y IN x | y] AS r")
        assertRefused("IN takes a list, not a map, as in Neo4j.", "WITH \$m AS x RETURN 1 IN x AS r")
    }

    @Test
    fun `one over a number, a text, a truth value or a temporal value is refused`() {
        assertRefused(
            "A list comprehension takes a list, not a number, as in Neo4j.",
            "RETURN [x IN 1 | x] AS r", "RETURN [x IN 1.5 | x] AS r",
        )
        assertRefused("any() takes a list, not a number, as in Neo4j.", "RETURN any(x IN 1 WHERE true) AS r")
        assertRefused("reduce() takes a list, not a number, as in Neo4j.", "RETURN reduce(s = 0, x IN 1 | s + 1) AS r")
        assertRefused("A list comprehension takes a list, not a text, as in Neo4j.", "RETURN [x IN 'abc' | x] AS r", "MATCH (n:T) RETURN [x IN toString(n.vn) | x] AS r")
        assertRefused("A list comprehension takes a list, not a truth value, as in Neo4j.", "RETURN [x IN true | x] AS r", "MATCH (n:T) RETURN [x IN n.vn > 1 | x] AS r")
        assertRefused("A list comprehension takes a list, not a date, as in Neo4j.", "RETURN [x IN date('2020-01-01') | x] AS r")
        assertRefused("A list comprehension takes a list, not a duration, as in Neo4j.", "RETURN [x IN duration('P1D') | x] AS r")
        assertRefused("A list comprehension takes a list, not a text or a truth value, as in Neo4j.", "MATCH (n:T) RETURN [x IN CASE WHEN n.vn = 3 THEN 'a' ELSE true END | x] AS r")
        assertRefused("head() takes a list, not a number, as in Neo4j.", "RETURN head(1) AS r")
        assertRefused("head() takes a list, not a text, as in Neo4j.", "RETURN head('abc') AS r")
        assertRefused("tail() takes a list, not a text, as in Neo4j.", "RETURN tail('abc') AS r")
        assertRefused("last() takes a list, not a truth value, as in Neo4j.", "RETURN last(true) AS r")
        assertRefused("A slice takes a list, not a number, as in Neo4j.", "RETURN 1[0..1] AS r")
        assertRefused("A slice takes a list, not a text, as in Neo4j.", "RETURN 'abc'[0..1] AS r")
        assertRefused("A slice takes a list, not a truth value, as in Neo4j.", "RETURN true[0..1] AS r")
    }

    @Test
    fun `head(), last(), tail() and a slice of a map are refused, and IN a node`() {
        assertRefused("head() takes a list, not a map, as in Neo4j.", "RETURN head({a: 1}) AS r")
        // Cypher takes a function's name in any case, and the refusal names it as written.
        assertRefused("HEAD() takes a list, not a map, as in Neo4j.", "RETURN HEAD({a: 1}) AS r")
        assertRefused("last() takes a list, not a map, as in Neo4j.", "RETURN last({a: 1}) AS r")
        assertRefused("tail() takes a list, not a map, as in Neo4j.", "RETURN tail({a: 1}) AS r")
        assertRefused("A slice takes a list, not a map, as in Neo4j.", "RETURN {a: 1}[0..1] AS r")
        assertRefused("IN takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN 1 IN n AS r")
        assertRefused("IN takes a list, not a map, as in Neo4j.", "RETURN 1 IN {a: 1} AS r", "RETURN 1 IN \$m AS r")
        assertRefused("head() takes a list, not a map, as in Neo4j.", "MATCH (n:T) RETURN head(head([{a: n.vs}])) AS r", "MATCH (n:T) RETURN head(properties(n)) AS r")
        assertRefused("tail() takes a list, not a map, as in Neo4j.", "MATCH (n:T) SET n.z = size(tail({a: n.vs})) RETURN n.z AS r")
    }

    @Test
    fun `head(), last(), tail(), a slice and IN of a node or a relationship are refused, and IN a map Neo4j types as one`() {
        assertRefused("head() takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN head(n) AS r")
        assertRefused("last() takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN last(n) AS r")
        assertRefused("tail() takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN tail(n) AS r")
        assertRefused("tail() takes a list, not a relationship, as in Neo4j.", "MATCH (n:T)-[e]->() RETURN tail(e) AS r")
        assertRefused("A slice takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN n[0..1] AS r")
        assertRefused("IN takes a list, not a relationship, as in Neo4j.", "MATCH (n:T)-[e]->() RETURN 1 IN e AS r")
        assertRefused("IN takes a list, not a map, as in Neo4j.", "MATCH (n:T) RETURN 1 IN properties(n) AS r", "RETURN 1 IN head([{a: 1}]) AS r")
    }

    @Test
    fun `IN a coalesce() or a CASE of values of no list is refused`() {
        // Neo4j: 22NB1, "expected to be LIST but was 'MAP'" or "'ANY'", with EXPLAIN too, where Postgres failed with a raw SQL
        // error and Oracle and SQLite gave false or true.
        assertRefused("IN takes a list, not a map or a node, as in Neo4j.", "MATCH (n:T) RETURN 1 IN coalesce({a: 1}, n) AS r")
        assertRefused("IN takes a list, not a node or a map, as in Neo4j.", "MATCH (n:T) RETURN 1 IN CASE WHEN n.vn > 1 THEN n ELSE {a: 1} END AS r")
        assertRefused("IN takes a list, not a text or a truth value, as in Neo4j.", "MATCH (n:T) RETURN 1 IN CASE WHEN n.vn > 1 THEN 'a' ELSE true END AS r")
        // One that may be a list, or of any value, as Neo4j runs it.
        compiles("MATCH (n:T) RETURN 1 IN coalesce(n.l, {a: 1}), 1 IN CASE WHEN n.vn > 1 THEN [1] ELSE 'a' END AS r")
    }

    @Test
    fun `one over max() or min() of a value of no list is refused, and of a list compiled`() {
        // Neo4j types max() and min() as their argument, and refuses each (22NB1), with EXPLAIN too.
        assertRefused("A list comprehension takes a list, not a map, as in Neo4j.", "RETURN [x IN max({a: 1}) | x] AS r")
        assertRefused("A list comprehension takes a list, not a number, as in Neo4j.", "RETURN [x IN min(1) | x] AS r")
        assertRefused("head() takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN head(max(n)) AS r", "MATCH (n:T) RETURN head(min(n)) AS r")
        assertRefused("tail() takes a list, not a text, as in Neo4j.", "RETURN tail(max('a')) AS r")
        assertRefused("IN takes a list, not a map, as in Neo4j.", "RETURN 1 IN max({a: 1}) AS r")
        assertRefused("IN takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN 1 IN max(n) AS r")
        compiles("RETURN [x IN max([1, 2]) | x] AS r", "MATCH (n:T) RETURN [x IN max(n.l) | x] AS r")
    }

    @Test
    fun `one over reduce() of a number's start, an item of a list of maps or nodes, a text's reverse() or a map's sum is refused`() {
        // Neo4j refuses each when it plans the statement, with EXPLAIN too: 22NB1, "expected to be LIST but was 'INTEGER'"
        // (a reduce() whose step adds a list to a number's start is refused itself, 22N27, before what's over it), 'MAP',
        // 'NODE' or 'STRING', or of a map's sum with a text "expected to be MAP or LIST but was 'STRING'".
        assertRefused("A list comprehension takes a list, not a number, as in Neo4j.", "RETURN [x IN reduce(s = 0, y IN [1] | s + y) | x] AS r")
        assertRefused(
            "reduce()'s expression is of its accumulator's first value's type, a number, not a list, as in Neo4j.",
            "RETURN [x IN reduce(s = 0, y IN [[1]] | s + y) | x] AS r",
            "RETURN head(reduce(s = 0, y IN [[1]] | s + y)) AS r",
        )
        assertRefused("A list comprehension takes a list, not a map, as in Neo4j.", "RETURN [x IN [{a: 1}][0] | x] AS r")
        assertRefused("A list comprehension takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN [x IN collect(n)[0] | x] AS r")
        assertRefused("IN takes a list, not a map, as in Neo4j.", "RETURN 1 IN [{a: 1}][0] AS r")
        assertRefused("A list comprehension takes a list, not a text, as in Neo4j.", "RETURN [x IN reverse('abc') | x] AS r")
        assertRefused(
            "A list comprehension takes a list, not a text, as in Neo4j.",
            "RETURN [x IN {a: 1} + 'a' | x] AS r",
            "MATCH (n:T) RETURN [x IN properties(n) + 'a' | x] AS r",
        )
        // Neo4j runs these.
        compiles("RETURN [x IN reduce(s = [], y IN [1] | s + y) | x], [x IN [[1]][0] | x], [x IN reverse([1, 2]) | x] AS r")
    }

    @Test
    fun `FOREACH over a value of no list is compiled, as Neo4j runs it`() {
        // Neo4j runs each, with EXPLAIN too, and the SQL stores wrote as it did (z = 1).
        compiles(
            "MATCH (n:T) FOREACH (x IN {a: 1} | SET n.z = 1) RETURN n.z AS r",
            "MATCH (n:T) FOREACH (x IN n | SET n.z = 1) RETURN n.z AS r",
            "MATCH (n:T) FOREACH (x IN 1 | SET n.z = 1) RETURN n.z AS r",
            "MATCH (n:T) FOREACH (x IN 'a' | SET n.z = 1) RETURN n.z AS r",
            "MATCH (n:T) FOREACH (x IN \$m | SET n.z = 1) RETURN n.z AS r",
            "MATCH (n:T) FOREACH (x IN properties(n) | SET n.z = 1) RETURN n.z AS r",
            "MATCH (n:T) FOREACH (x IN n.l | SET n.z = 1) RETURN n.z AS r",
            "MATCH (n:T) FOREACH (x IN [[1, 2]] | SET n.z = size([y IN x | y])) RETURN n.z AS r",
        )
        // FOREACH's variable keeps its items' type: Neo4j refuses a map's or a node's as a list (22N27 of `x`), with EXPLAIN too.
        assertRefused("A list comprehension takes a list, not a map, as in Neo4j.", "MATCH (n:T) FOREACH (x IN [{a: 1}] | SET n.z = size([y IN x | y])) RETURN n.z AS r")
        assertRefused("head() takes a list, not a node, as in Neo4j.", "MATCH (n:T) FOREACH (x IN [n] | SET n.z = head(x)) RETURN n.z AS r")
    }

    @Test
    fun `IN a temporal value is refused, as Neo4j refuses it when it plans the statement`() {
        // Neo4j: 22NB1, "expected to be LIST but was 'DATE'", or 22N27 of a variable, with EXPLAIN too.
        assertRefused("IN takes a list, not a date, as in Neo4j.", "RETURN 1 IN date() AS r", "WITH date() AS d RETURN 1 IN d AS r")
        assertRefused("IN takes a list, not a datetime, as in Neo4j.", "RETURN 1 IN datetime() AS r")
        assertRefused("IN takes a list, not a duration, as in Neo4j.", "RETURN 1 IN duration('P1D') AS r")
    }

    @Test
    fun `properties() is a map elsewhere too, as Neo4j types it`() {
        // Neo4j runs each, with EXPLAIN too.
        compiles(
            "MATCH (n:T) RETURN toString(properties(n)) AS r",
            "MATCH (n:T) RETURN properties(n).vs AS r",
            "MATCH (n:T) RETURN keys(properties(n)) AS r",
            "MATCH (n:T) RETURN properties(n) = {vs: 'a', vn: 3, l: [1, 2]} AS r",
        )
        // Neo4j refuses abs() of it (22N27) when it plans the statement.
        assertRefused("abs() takes a number, not a map, as in Neo4j.", "MATCH (n:T) RETURN abs(properties(n)) AS r")
        // Neo4j refuses these when it plans them too (22NB1, 22N27): see ValueOfPlannedTypeTest (#715).
        assertRefused("+ of a map takes a map or a list, not a number, as in Neo4j.", "MATCH (n:T) RETURN properties(n) + 1 AS r")
        assertRefused("size() takes a list or a text, not a map, as in Neo4j.", "MATCH (n:T) RETURN size(properties(n)) AS r")
    }

    @Test
    fun `a write of one is refused, as Neo4j refuses it, where the SQL stores wrote`() {
        assertRefused(
            "A list comprehension takes a list, not a map, as in Neo4j.",
            "MATCH (n:T) SET n.z = size([x IN head([{a: n.vs}]) | x]) RETURN n.z AS r",
            "MATCH (n:T) WITH n, [x IN head([{a: n.vs}]) | x] AS x SET n.z = 1 RETURN x AS r",
        )
    }

    @Test
    fun `a quantifier or reduce() over a map is refused`() {
        assertRefused("any() takes a list, not a map, as in Neo4j.", "RETURN any(x IN {a: 1} WHERE true) AS r")
        assertRefused("all() takes a list, not a map, as in Neo4j.", "RETURN all(x IN {a: 1} WHERE true) AS r")
        assertRefused("none() takes a list, not a map, as in Neo4j.", "RETURN none(x IN {a: 1} WHERE true) AS r")
        assertRefused("single() takes a list, not a map, as in Neo4j.", "RETURN single(x IN {a: 1} WHERE true) AS r")
        assertRefused("reduce() takes a list, not a map, as in Neo4j.", "RETURN reduce(s = 0, x IN {a: 1} | s + 1) AS r")
    }

    @Test
    fun `one over a node or a relationship is refused`() {
        assertRefused("A list comprehension takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN [x IN n | x] AS r")
        assertRefused("A list comprehension takes a list, not a relationship, as in Neo4j.", "MATCH (n:T)-[e]->() RETURN [x IN e | x] AS r")
        assertRefused("any() takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN any(x IN n WHERE true) AS r")
        assertRefused("reduce() takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN reduce(s = 0, x IN n | s + 1) AS r")
    }

    @Test
    fun `one over a list, or a value Neo4j types as any value, is compiled as before`() {
        compiles(
            "RETURN [x IN [{a: 1}] | x.a] AS r",
            "RETURN [x IN keys({a: 1}) | x] AS r",
            "MATCH (n:T) RETURN [x IN n.l | x] AS r",
            "RETURN [x IN \$l | x] AS r",
            // A key of a map given is any value.
            "RETURN [x IN \$m.a | x], [x IN \$m['a'] | x], head(\$m.a), \$m.a[0..1], 1 IN \$m.a AS r",
            "RETURN [x IN null | x] AS r",
            "MATCH (n:T) RETURN [x IN n.vs | x] AS r",
            "MATCH (n:T) RETURN [x IN [n] | x.vs] AS r",
            "MATCH (n:T) RETURN [x IN collect(n) | x.vs] AS r",
            "RETURN [x IN [{a: 1}][0].a | x] AS r",
            // UNWIND of a map gives it as one row, and + of a list and a map adds it as an item, as Neo4j runs them.
            "UNWIND {a: 1} AS x RETURN x AS r",
            "UNWIND \$m AS x RETURN x AS r",
            "RETURN [x IN [1] | x] + {a: 1} AS r",
            "MATCH (n:T) RETURN properties(n).vs, properties(n)['vs'] AS r",
            // A sum with a value of any type may be a list, and so may a coalesce() or a CASE with one, as Neo4j runs them.
            "MATCH (n:T) RETURN [x IN n.vs + 'a' | x] AS r",
            "MATCH (n:T) RETURN [x IN 'a' + n.l | x] AS r",
            "MATCH (n:T) RETURN [x IN n.vn + 1 | x] AS r",
            "MATCH (n:T) RETURN [x IN n.vs + 1 | x] AS r",
            "MATCH (n:T) RETURN [x IN coalesce(n.l, {a: 1}) | x] AS r",
            "MATCH (n:T) RETURN [x IN CASE WHEN n.vn = 3 THEN {a: 1} ELSE n.l END | x] AS r",
            "MATCH (n:T) RETURN [x IN n.l | x] + n AS r",
            "RETURN [x IN null | x], head(null), null[0..1] AS r",
        )
    }

    @Test
    fun `one over a list a function, a comprehension, a pattern or a WITH makes is compiled`() {
        // Each a list, or any value, as Neo4j types it: not each run on Neo4j, as the statements above were.
        compiles(
            "MATCH (n:T) RETURN [x IN labels(n) | x], [x IN keys(n) | x], [x IN split(n.vs, ',') | x], [x IN range(1, 3) | x] AS r",
            "MATCH p = (n:T)-[e]->() RETURN [x IN nodes(p) | x.vs], [x IN relationships(p) | type(x)], tail(nodes(p)), nodes(p)[0..1] AS r",
            "MATCH (n:T)-[e*1..2]->() RETURN [x IN e | type(x)], head(e), e[0..1], any(x IN e WHERE true), 1 IN e AS r",
            "MATCH (n:T) RETURN [x IN reverse([1, 2]) | x], [x IN tail([1, 2]) | x], [x IN [1] + [2] | x], [x IN [1] + 2 | x] AS r",
            "RETURN [x IN [y IN [1, 2] | y * 2] | x], [x IN head([[1], [2]]) | x], [x IN [[1]][0] | x], [x IN {a: [1]}.a | x] AS r",
            "MATCH (n:T) RETURN [x IN [(n)-->(m) | m] | x.vs], [x IN [y IN [{a: 1}] | y] | x.a] AS r",
            "MATCH (n:T) WITH collect(n.vs) AS l RETURN [x IN l | x], l[0..1], head(l), 1 IN l AS r",
            "MATCH (n:T) RETURN [x IN coalesce(null, [1]) | x], [x IN CASE WHEN n.vn = 3 THEN [1] END | x], [x IN CASE WHEN n.vn = 3 THEN [1] ELSE 'a' END | x] AS r",
            "MATCH (n:T) RETURN [x IN reduce(s = [], y IN [1] | s + y) | x], [x IN [[1]] | [y IN x | y]] AS r",
            "MATCH (n:T) OPTIONAL MATCH (n)-->(m) RETURN [x IN collect(m) | x.vs], [x IN m.l | x] AS r",
            "MATCH (n:T) SET n.l = [1] RETURN [x IN n.l | x] AS r",
            "MATCH (n:T) WITH n.l AS n RETURN [x IN n | x], 1 IN n, n[0..1], head(n) AS r",
            "MATCH (n:T) RETURN [n IN n.l | [x IN n | x]] AS r",
            "UNWIND [[1], [2]] AS l RETURN [x IN l | x], l[0..1] AS r",
            "MATCH (a:T)((x)-[e]->(y))+(b) RETURN [z IN e | type(z)], [z IN x | z.vs] AS r",
        )
    }

    @Test
    fun `one over a parameter given a float is compiled, as Neo4j types it as any value, and over one given an integer refused`() {
        // Neo4j 2026.10 runs each over a float given, as over a list of it, or fails it only as a row reads it (head(), last()),
        // and refuses each over an integer given when it plans the statement (#715, measured).
        val shapes = listOf(
            "[x IN \$p | x]", "\$p[0..1]", "any(x IN \$p WHERE true)", "reduce(s = 0, x IN \$p | s)",
            "head(\$p)", "last(\$p)", "tail(\$p)",
        )
        shapes.forEach { shape ->
            compiles("MATCH (n:T) RETURN ${shape.replace("\$p", "\$f")} AS r")
            refused("MATCH (n:T) RETURN ${shape.replace("\$p", "\$i")} AS r")
        }
    }

    @Test
    fun `a temporal value plus a parameter given a float is no number, as one plus a property is`() {
        // Neo4j 2026.10 refuses each in abs() when it plans the statement, over no rows and with EXPLAIN too (22N27), as it does
        // abs(n.x + date()) (#714, measured): a float given, of any type there, keeps a temporal sum no number.
        val shapes = mapOf(
            "abs(date() + \$f)" to "date", "abs(\$f + date())" to "date", "abs(datetime() + \$f)" to "datetime",
            "abs(duration('P1D') + \$f)" to "duration", "abs(n.x + date())" to "date",
        )
        shapes.forEach { (shape, kind) ->
            assertTrue(refused("MATCH (n:Nothing) RETURN $shape AS r").startsWith("abs() takes a number, not a $kind"), shape)
        }
        assertTrue(refused("MATCH (n:Nothing) WITH \$f AS v RETURN abs(v + date()) AS r").startsWith("abs() takes a number, not a date"))
    }

    @Test
    fun `a point is left to the refusal of its own, and a path is no list`() {
        // A point is refused by its own message, which says what to use: not as no list here.
        val point = "RETURN [x IN point({x: 1, y: 2}) | x] AS r"
        compilers.forEach { compiler ->
            val message = assertThrows<CompilerException>(point) { compiler.compile(point, parameters) }.message!!
            assertFalse("takes a list, not" in message, "$point: $message")
        }
        // A path, bound or an item a list holds, is no list, as Neo4j 2026.11 refuses it (liberation-data/drivine-cypher-spec#163).
        listOf("MATCH p = (n:T)-->() RETURN [x IN p | x] AS r", "MATCH p = (n:T)-->() WITH collect(p) AS ps RETURN [x IN ps[0] | x] AS r").forEach { cypher ->
            compilers.forEach { compiler ->
                assertEquals("A list comprehension takes a list, not a path, as in Neo4j.", assertThrows<CompilerException>(cypher) { compiler.compile(cypher, parameters) }.message, cypher)
            }
        }
    }
}
