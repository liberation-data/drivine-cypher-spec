package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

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

    private val parameters = mapOf("m" to mapOf("a" to 1L), "l" to listOf(1L))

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
        assertRefused("last() takes a list, not a map, as in Neo4j.", "RETURN last({a: 1}) AS r")
        assertRefused("tail() takes a list, not a map, as in Neo4j.", "RETURN tail({a: 1}) AS r")
        assertRefused("A slice takes a list, not a map, as in Neo4j.", "RETURN {a: 1}[0..1] AS r")
        assertRefused("IN takes a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN 1 IN n AS r")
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
}
