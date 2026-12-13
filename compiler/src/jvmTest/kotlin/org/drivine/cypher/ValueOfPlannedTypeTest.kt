package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/**
 * liberation-data/drivine-cypher-spec#715: what #688 (ListOfNoListTest) left. `size()` of a value Neo4j types as no list or
 * text, `+` of a map Neo4j types as one and a value that is no map or list, IN a number, a text or a truth value the statement
 * works out, and a list's function of a `CASE` or a `coalesce()` of a number and a value of another kind, compiled on the SQL
 * stores, where Neo4j refuses each when it plans the statement, with EXPLAIN too (22N27, "Invalid input 'MAP' for argument at
 * index 0 of function size()", or 22NB1, "Type mismatch: expected to be LIST but was 'INTEGER'", or "'ANY'" of such a union).
 * Postgres failed with a raw SQL error or gave null, and Oracle and SQLite gave null, false or true. Each SQL store refuses it as
 * it compiles. Each statement here was run on Neo4j 2026.10 with `(:T {vs: 'a', vn: 3, l: [1, 2]})`: those refused here it
 * refused when it planned them, and those compiled here it ran, or failed only as a row reached them.
 */
class ValueOfPlannedTypeTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private val parameters = mapOf("m" to mapOf("a" to 1L), "l" to listOf(1L))

    private fun refused(cypher: String): String = compilers.map { compiler ->
        assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message!!
    }.distinct().single()

    private fun assertRefused(message: String, vararg cyphers: String) = cyphers.forEach { assertEquals(message, refused(it), it) }

    private fun compiles(vararg cyphers: String) = cyphers.forEach { cypher -> compilers.forEach { it.compile(cypher, parameters) } }

    @Test
    fun `size() of a value Neo4j types as no list or text is refused`() {
        assertRefused(
            "size() takes a list or a text, not a map, as in Neo4j.",
            "MATCH (n:T) RETURN size(properties(n)) AS r",
            "RETURN size(\$m) AS r",
            "RETURN size(head([{a: 1}])) AS r",
        )
        assertRefused("size() takes a list or a text, not a map or a node, as in Neo4j.", "MATCH (n:T) RETURN size(coalesce({a: 1}, n)) AS r")
        assertRefused("size() takes a list or a text, not a number, as in Neo4j.", "RETURN size(1) AS r", "MATCH (n:T) RETURN size(size(n.l)) AS r")
        assertRefused("size() takes a list or a text, not a truth value, as in Neo4j.", "RETURN size(true) AS r")
        assertRefused("size() takes a list or a text, not a date, as in Neo4j.", "RETURN size(date()) AS r")
        assertRefused("size() takes a list or a text, not a map or a number, as in Neo4j.", "MATCH (n:T) RETURN size(CASE WHEN n.vn > 1 THEN {a: 1} ELSE 1 END) AS r")
        // A union that may be a text or a list Neo4j runs, and a property; a CASE of a map and a property it fails only as the row
        // reaches the map (22N01), with EXPLAIN run.
        compiles(
            "MATCH (n:T) RETURN size(n.l), size(n.vs), size(CASE WHEN n.vn > 1 THEN 'a' ELSE true END), size(CASE WHEN n.vn > 1 THEN 'a' ELSE 1 END) AS r",
            "MATCH (n:T) RETURN size(CASE WHEN n.vn > 1 THEN {a: 1} ELSE n.l END) AS r",
        )
    }

    @Test
    fun `size() is a number, as Neo4j types it`() {
        assertRefused("A list comprehension takes a list, not a number, as in Neo4j.", "MATCH (n:T) RETURN [x IN size(n.l) | x] AS r")
        assertRefused("head() takes a list, not a number, as in Neo4j.", "MATCH (n:T) RETURN head(size(n.l)) AS r")
        assertRefused("A slice takes a list, not a number, as in Neo4j.", "MATCH (n:T) RETURN size(n.l)[0..1] AS r")
        assertRefused("A list comprehension takes a list, not a number, as in Neo4j.", "MATCH (n:T) RETURN [x IN abs(n.vn) | x] AS r")
        // round() and toFloat() are numbers too, though IN them keeps the compiler's own message (below).
        assertRefused(
            "A list comprehension takes a list, not a number, as in Neo4j.",
            "MATCH (n:T) RETURN [x IN round(n.vn) | x] AS r",
            "MATCH (n:T) RETURN [x IN toFloat(n.vs) | x] AS r",
        )
        compiles("MATCH (n:T) RETURN size(n.l) + 1, abs(size(n.l)) AS r")
    }

    @Test
    fun `IN a number, a text or a truth value the statement works out is refused`() {
        assertRefused(
            "IN takes a list, not a number, as in Neo4j.",
            "MATCH (n:T) RETURN 1 IN size(n.l) AS r",
            "MATCH (n:T) RETURN 1 IN size(n.l) + 1 AS r",
            "MATCH (n:T) RETURN 1 IN abs(n.vn) AS r",
            "MATCH (n:T) RETURN 1 IN sign(n.vn) AS r",
            "MATCH (n:T) RETURN 1 IN toInteger(n.vs) AS r",
            "RETURN 1 IN count(*) AS r",
            "MATCH (n:T) RETURN 1 IN count(n.vn) AS r",
            "MATCH p = (n:T) RETURN 1 IN length(p) AS r",
            "RETURN 1 IN min(1) AS r",
            "RETURN 1 IN reduce(s = 0, y IN [1] | s + y) AS r",
            "RETURN 1 IN reduce(s = 0, y IN [[1]] | s + y) AS r",
            // A WITH carries its type: Neo4j refuses it as 22N27, "Invalid input 'INTEGER' for `s`".
            "MATCH (n:T) WITH size(n.l) AS s RETURN 1 IN s AS r",
        )
        assertRefused(
            "IN takes a list, not a text, as in Neo4j.",
            "MATCH (n:T) RETURN 1 IN toString(n.vn) AS r",
            "MATCH (n:T) RETURN 1 IN toUpper(n.vs) AS r",
            "MATCH (n:T) SET n.z = 1 IN toString(n.vn) RETURN n.z AS r",
        )
        assertRefused(
            "IN takes a list, not a truth value, as in Neo4j.",
            "MATCH (n:T) RETURN 1 IN (n.vn > 1) AS r",
            "MATCH (n:T) RETURN 1 IN (n.vn = 1) AS r",
            "MATCH (n:T) RETURN 1 IN (n:T) AS r",
            "MATCH (n:T) RETURN 1 IN isEmpty(n.l) AS r",
        )
    }

    @Test
    fun `IN a number the statement works out is refused in any part of it`() {
        assertRefused(
            "IN takes a list, not a number, as in Neo4j.",
            "MATCH (n:T) WHERE 1 IN size(n.l) RETURN n.vs AS r",
            "MATCH (n:T) WITH n, size(n.l) AS s ORDER BY 1 IN s RETURN n.vs AS r",
            "RETURN 1 AS r UNION RETURN 1 IN size([1]) AS r",
            "MATCH (n:T) CALL (n) { RETURN 1 IN size(n.l) AS r } RETURN r",
            "MATCH (n:T) FOREACH (x IN [1] | SET n.z = 1 IN size(n.l))",
        )
        // The compiler's own refusal of another part comes first.
        assertRefused("IN takes a list, not an integer, as in Neo4j.", "MATCH (n:T) RETURN 1 IN size(n.l), 1 IN 1 + 1 AS r")
    }

    @Test
    fun `IN a value whose kind the compiler's own test knows keeps its message`() {
        // That test names a number's kind, and runs first.
        assertRefused("IN takes a list, not an integer, as in Neo4j.", "RETURN 1 IN 1 + 1 AS r", "RETURN 1 IN -1 AS r", "RETURN 1 IN 123 AS r")
        assertRefused("IN takes a list, not a float, as in Neo4j.", "MATCH (n:T) RETURN 1 IN round(n.vn) AS r", "MATCH (n:T) RETURN 1 IN toFloat(n.vs) AS r")
        assertRefused("IN takes a list, not a text, as in Neo4j.", "RETURN 1 IN 'a' + 'b' AS r")
    }

    @Test
    fun `IN a value Neo4j types as any value, or as one that may be a list, is compiled as before`() {
        compiles(
            "MATCH (n:T) RETURN 1 IN n.l, 1 IN n.vs, 1 IN split(n.vs, ''), 1 IN reverse(n.vs) AS r",
            "MATCH (n:T) RETURN 1 IN n.vn + 1, 1 IN n.vs + 'a', 1 IN n.vs + n.vn AS r",
            "MATCH (n:T) RETURN 1 IN coalesce(n.vn, 1), 1 IN CASE WHEN n.vn > 1 THEN [1] ELSE 1 END AS r",
        )
    }

    @Test
    fun `a CASE or a coalesce() of a number and a value of another kind is refused where none of them is taken`() {
        // Neo4j: 22NB1, "expected to be LIST but was 'ANY'", with EXPLAIN too, where Postgres failed with a raw SQL error and
        // Oracle and SQLite gave false, true, the map or its values.
        assertRefused(
            "IN takes a list, not a map or a number, as in Neo4j.",
            "MATCH (n:T) RETURN 1 IN CASE WHEN n.vn > 1 THEN {a: 1} ELSE 1 END AS r",
            "RETURN 1 IN coalesce({a: 1}, 1) AS r",
            "MATCH (n:T) WITH CASE WHEN n.vn > 1 THEN {a: 1} ELSE 1 END AS v RETURN 1 IN v AS r",
        )
        assertRefused("IN takes a list, not a text or a number, as in Neo4j.", "MATCH (n:T) RETURN 1 IN CASE WHEN n.vn > 1 THEN 'a' ELSE 1 END AS r")
        assertRefused("IN takes a list, not a date or a number, as in Neo4j.", "MATCH (n:T) RETURN 1 IN CASE WHEN n.vn > 1 THEN date() ELSE 1 END AS r")
        assertRefused("A list comprehension takes a list, not a map or a number, as in Neo4j.", "MATCH (n:T) RETURN [x IN CASE WHEN n.vn > 1 THEN {a: 1} ELSE 1 END | x] AS r")
        assertRefused("head() takes a list, not a map or a number, as in Neo4j.", "MATCH (n:T) RETURN head(CASE WHEN n.vn > 1 THEN {a: 1} ELSE 1 END) AS r")
        // abs() takes one, as it may be a number (#607, #632), and Neo4j runs each; a sum with one it fails only as the row reaches it.
        compiles(
            "MATCH (n:T) RETURN abs(CASE WHEN n.vn > 1 THEN n.vn ELSE {a: 1} END), abs(coalesce(n.vn, {a: 1})) AS r",
            "MATCH (n:T) RETURN abs(CASE WHEN n.vn > 1 THEN 1 ELSE {a: 1} END), abs(coalesce(1, {a: 1})) AS r",
            "MATCH (n:T) RETURN CASE WHEN n.vn > 1 THEN {a: 1} ELSE 1 END + 1 AS r",
        )
        // A union of no number is refused by abs() as before.
        assertRefused("abs() takes a number, not a text or a truth value, as in Neo4j.", "MATCH (n:T) RETURN abs(CASE WHEN n.vn > 1 THEN 'a' ELSE true END) AS r")
    }

    @Test
    fun `+ of a map Neo4j types as one and a value that is no map or list is refused`() {
        // Neo4j: 22NB1, "Type mismatch: expected to be MAP or LIST but was 'STRING'", with EXPLAIN too, where the SQL stores gave null.
        assertRefused("+ of a map takes a map or a list, not a text, as in Neo4j.", "MATCH (n:T) RETURN properties(n) + 'a' AS r")
        assertRefused(
            "+ of a map takes a map or a list, not a number, as in Neo4j.",
            "MATCH (n:T) RETURN properties(n) + 1 AS r",
            "MATCH (n:T) RETURN 1 + properties(n) AS r",
            "MATCH (n:T) RETURN properties(n) + size(n.l) AS r",
            "MATCH (n:T) SET n.z = properties(n) + 1 RETURN n.z AS r",
        )
        assertRefused("+ of a map takes a map or a list, not a truth value, as in Neo4j.", "MATCH (n:T) RETURN properties(n) + true AS r")
        assertRefused("+ of a map takes a map or a list, not a temporal value, as in Neo4j.", "MATCH (n:T) RETURN properties(n) + date() AS r")
        assertRefused("+ of a map takes a map or a list, not a node, as in Neo4j.", "MATCH (n:T) RETURN properties(n) + n AS r")
        assertRefused("+ of a map takes a map or a list, not a text or a truth value, as in Neo4j.", "MATCH (n:T) RETURN properties(n) + CASE WHEN n.vn > 1 THEN 'a' ELSE true END AS r")
        // A map written keeps the compiler's own message, which names a number's kind (#341).
        assertRefused("+ of a map takes a map or a list, not an integer, as in Neo4j.", "RETURN {a: 1} + 1 AS r")
        // A map or a list beside it Neo4j runs; a property beside it, any value, it fails only as the row reaches it (22N01).
        compiles(
            "MATCH (n:T) RETURN properties(n) + [1], properties(n) + {b: 1}, properties(n) + properties(n) AS r",
            "MATCH (n:T) RETURN properties(n) + n.vn AS r",
        )
        // A union of values each refused beside it is refused; one that may be a value left as before is compiled, as is that
        // value: a node before the map, a relationship (unmeasured).
        assertRefused("+ of a map takes a map or a list, not a node or a number, as in Neo4j.", "MATCH (n:T) RETURN properties(n) + CASE WHEN n.vn > 1 THEN n ELSE 1 END AS r")
        compiles(
            "MATCH (n:T) RETURN n + properties(n), CASE WHEN n.vn > 1 THEN n ELSE 1 END + properties(n) AS r",
            "MATCH (n:T)-[e]->() RETURN properties(n) + e, properties(n) + CASE WHEN n.vn > 1 THEN e ELSE 1 END AS r",
        )
    }
}
