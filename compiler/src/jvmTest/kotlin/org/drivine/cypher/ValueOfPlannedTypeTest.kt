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

    private val parameters = mapOf("m" to mapOf("a" to 1L), "l" to listOf(1L), "f" to 1.5, "i" to 1L, "b" to true, "d" to java.time.LocalDate.of(2024, 1, 1))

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
        // A date given too (22N27, "Invalid input 'DATE' for argument at index 0 of function size() parameter: d", measured on
        // Neo4j 2026.11).
        assertRefused("size() takes a list or a text, not a date, as in Neo4j.", "RETURN size(\$d) AS r", "MATCH (n:Nope) RETURN size(\$d) AS r")
        // A point too (22N27, "Invalid input 'POINT'"), and a path a list's item gives keeps the hint of a path bound to a variable.
        assertRefused("size() takes a list or a text, not a point, as in Neo4j.", "RETURN size(point({x: 1, y: 2})) AS r")
        assertRefused(
            "size() takes a list or a text, not a path, as in Neo4j: length() takes a path.",
            "MATCH p = (n:T)-->() RETURN size(p) AS r",
            "MATCH p = (n:T)-->() RETURN size(head([p])) AS r",
        )
        // One that may be a path or a point (22N27 of 'ANY', measured) names neither length() nor anything else.
        assertRefused(
            "size() takes a list or a text, not a path or a point, as in Neo4j.",
            "MATCH p = (n:T)-->() RETURN size(CASE WHEN n.vn > 1 THEN p ELSE point({x: 1, y: 1}) END) AS r",
            "MATCH p = (n:T)-->() RETURN size(CASE WHEN n.vn > 1 THEN head([p]) ELSE point({x: 1, y: 1}) END) AS r",
        )
        assertRefused("size() takes a list or a text, not a map or a number, as in Neo4j.", "MATCH (n:T) RETURN size(CASE WHEN n.vn > 1 THEN {a: 1} ELSE 1 END) AS r")
        assertRefused("size() takes a list or a text, not a truth value, as in Neo4j.", "MATCH (n:T) RETURN size(n.vn > 1) AS r", "RETURN size(\$b) AS r")
        // A parameter given an integer, a truth value or a map Neo4j refuses when it plans the statement, over no rows too (22N27).
        assertRefused(
            "size() takes a list or a text, not a number, as in Neo4j.",
            "RETURN size(\$i) AS r",
            "MATCH (n:Nope) RETURN size(\$i) AS r",
        )
        assertRefused("size() takes a list or a text, not a map, as in Neo4j.", "MATCH (n:Nope) RETURN size(\$m) AS r")
        // One given a float Neo4j fails only as a row reads it (22N01), and runs over no rows.
        compiles("RETURN size(\$f) AS r", "MATCH (n:Nope) RETURN size(\$f) AS r")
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
        assertRefused("A list comprehension takes a list, not a text, as in Neo4j.", "MATCH (n:T) RETURN [x IN 'a' + size(n.l) | x] AS r")
        compiles("MATCH (n:T) RETURN size(n.l) + 1, abs(size(n.l)) AS r")
    }

    @Test
    fun `a temporal value added to a number is refused`() {
        // Neo4j refuses each as it plans the statement, over no rows and with EXPLAIN too (22NB1, "expected to be STRING,
        // DURATION or LIST but was 'INTEGER'", or 'FLOAT', or of a number first "expected to be FLOAT, INTEGER, STRING or LIST
        // but was 'DATE'"; 22N27 of an integer given, "Invalid input 'INTEGER' for parameter: i"). A number of a kind the
        // compiler knows, written, given or worked out of such, is refused by its own test, which names the kind (#608).
        assertRefused(
            "+ of a date takes a duration, a text or a list, not an integer, as in Neo4j.",
            "RETURN date() + 1 AS r",
            "RETURN 1 + date() AS r",
            "RETURN date() + (1 + 2) AS r",
            "RETURN date() + -1 AS r",
            "MATCH (n:Nope) RETURN date() + \$i AS r",
            "RETURN \$i + date() AS r",
            "RETURN \$d + 1 AS r",
            "WITH date() AS d RETURN d + 1 AS r",
            "MATCH (n:T) SET n.z = date() + 1 RETURN n.z AS r",
            // Neo4j names the + first, as here, though not of an integer given, where it names abs()'s 'ANY' (refused either way).
            "RETURN abs(date() + 1) AS r",
            "RETURN abs(date() + \$i) AS r",
            // Within a list comprehension too (measured).
            "MATCH (n:Nope) RETURN [x IN [1] | date() + x] AS r",
        )
        assertRefused("+ of a date takes a duration, a text or a list, not a float, as in Neo4j.", "MATCH (n:Nope) RETURN date() + 1.5 AS r", "RETURN date() + round(1.5) AS r")
        // A number Neo4j types as one whose kind the compiler doesn't know, a function's or a count's, is refused here.
        assertRefused(
            "+ of a date takes a duration, a text or a list, not a number, as in Neo4j.",
            "MATCH (n:T) RETURN date() + size(n.l) AS r",
            "MATCH (n:T) RETURN date() + count(*) AS r",
            "MATCH (n:T) RETURN date() + COUNT { MATCH (m:T) } AS r",
            "MATCH (n:T) RETURN date() + toInteger(n.vs) AS r",
            "MATCH (n:T) RETURN date() + abs(n.vn) AS r",
            // For the +, not abs(), as Neo4j names it.
            "MATCH (n:T) RETURN abs(date() + size(n.l)) AS r",
            "MATCH (n:T) RETURN abs(date() + count(*)) AS r",
        )
        assertRefused("+ of a time takes a duration, a text or a list, not an integer, as in Neo4j.", "RETURN time() + 1 AS r")
        assertRefused("+ of a localtime takes a duration, a text or a list, not an integer, as in Neo4j.", "RETURN localtime() + 1 AS r")
        assertRefused("+ of a datetime takes a duration, a text or a list, not an integer, as in Neo4j.", "RETURN datetime() + 1 AS r")
        assertRefused("+ of a localdatetime takes a duration, a text or a list, not an integer, as in Neo4j.", "RETURN localdatetime() + 1 AS r")
        assertRefused("+ of a duration takes a temporal value, a text or a list, not an integer, as in Neo4j.", "RETURN duration('P1D') + 1 AS r")
        assertRefused("+ of a duration takes a temporal value, a text or a list, not a float, as in Neo4j.", "RETURN duration('P1D') + 1.5 AS r")
        assertRefused(
            "+ of a duration takes a temporal value, a text or a list, not a number, as in Neo4j.",
            "MATCH (n:T) RETURN duration('P1D') + size(n.l) AS r",
            "MATCH (n:T) RETURN abs(duration('P1D') + size(n.l)) AS r",
        )
        // A CASE of an integer and a float is a number (22NB1, "expected to be STRING, DURATION or LIST but was 'INTEGER | FLOAT'",
        // over no rows and with EXPLAIN too, measured on Neo4j 2026.11).
        assertRefused(
            "+ of a date takes a duration, a text or a list, not a number, as in Neo4j.",
            "MATCH (n:T) RETURN date() + CASE WHEN n.vn > 1 THEN 1 ELSE 2.5 END AS r",
            "MATCH (n:Nope) RETURN date() + CASE WHEN n.vn > 1 THEN 1 ELSE 2.5 END AS r",
        )
        // A value Neo4j types as any value it fails only as a row reads it, and runs over no rows: a property, a parameter given a
        // float, a CASE of a number and a text. A duration times or divided by a number, and a temporal value plus a duration, it runs.
        compiles(
            "MATCH (n:Nope) RETURN datetime() + n.vn, n.vn + date(), date() + \$f, \$f + date(), duration('P1D') + \$f AS r",
            "MATCH (n:Nope) SET n.z = date() + \$f, n.y = \$f + date(), n.x = duration('P1D') + \$f",
            "MATCH (n:Nope) RETURN date() + CASE WHEN n.vn > 1 THEN 1 ELSE 'a' END AS r",
            // The other way round it runs, giving a text of the date, `a2026-12-13` (measured).
            "MATCH (n:T) RETURN CASE WHEN n.vn > 1 THEN 'a' ELSE 1 END + date() AS r",
            "MATCH (n:T) RETURN duration('P1D') * 2, 2 * duration('P1D'), duration('P1D') * size(n.l), duration('P1D') / 2, date() + duration('P1D') AS r",
        )
        // abs() of a sum with a float given is refused for abs(), as Neo4j refuses it ('ANY', #714).
        assertRefused("abs() takes a number, not a date, a text or a list, as in Neo4j.", "MATCH (n:Nope) RETURN abs(date() + \$f) AS r")
    }

    @Test
    fun `a temporal value and a number taken away are refused`() {
        // Neo4j refuses each as it plans the statement, over no rows and with EXPLAIN too (22NB1, "expected to be DURATION but
        // was 'INTEGER'", or of a number first "expected to be FLOAT or INTEGER but was 'DURATION'"; 22N27 of an integer given).
        // A number of a kind the compiler knows is refused by its own test, which names the kind (#608).
        assertRefused(
            "- takes a duration from a date, not an integer, as in Neo4j.",
            "RETURN date() - 1 AS r",
            "MATCH (n:Nope) RETURN date() - \$i AS r",
            "RETURN \$d - 1 AS r",
            "WITH date() AS d RETURN d - 1 AS r",
            "MATCH (n:T) SET n.z = date() - 1 RETURN n.z AS r",
            "RETURN abs(date() - 1) AS r",
            // Within a list comprehension too (measured).
            "MATCH (n:Nope) RETURN [x IN [1] | date() - x] AS r",
        )
        // A number Neo4j types as one whose kind the compiler doesn't know is refused here.
        assertRefused(
            "- of a date takes a duration, not a number, as in Neo4j.",
            "MATCH (n:Nope) RETURN date() - size(n.l) AS r",
            "MATCH (n:T) RETURN date() - count(*) AS r",
            "MATCH (n:T) RETURN date() - toInteger(n.vs) AS r",
        )
        assertRefused("- takes a duration from a localtime, not an integer, as in Neo4j.", "RETURN localtime() - 1 AS r")
        assertRefused("- takes a duration from a time, not an integer, as in Neo4j.", "RETURN time() - 1 AS r")
        assertRefused("- takes a duration from a datetime, not an integer, as in Neo4j.", "RETURN datetime() - 1 AS r")
        assertRefused("- takes a duration from a localdatetime, not an integer, as in Neo4j.", "RETURN localdatetime() - 1 AS r")
        assertRefused("- takes a duration from a duration, not an integer, as in Neo4j.", "RETURN duration('P1D') - 1 AS r")
        assertRefused("- takes a duration from a duration, not a float, as in Neo4j.", "RETURN duration('P1D') - 1.5 AS r")
        assertRefused("- takes a duration from a temporal value, not from an integer, as in Neo4j.", "RETURN 1 - duration('P1D') AS r")
        // A temporal value other than a duration taken away Neo4j refuses from any value, a property or a float given too ("expected
        // to be FLOAT, INTEGER or DURATION but was 'DATE'"), over no rows too; from a number too, and from a CASE of a number and a
        // text (measured), each refused by the compiler's own test (#608).
        assertRefused(
            "- takes a duration from a temporal value, not a date, as in Neo4j.",
            "RETURN date() - date() AS r",
            "RETURN duration('P1D') - date() AS r",
            "MATCH (n:Nope) RETURN n.vn - date() AS r",
            "MATCH (n:Nope) RETURN \$f - date() AS r",
            "RETURN 1 - date() AS r",
            "MATCH (n:Nope) RETURN \$i - date() AS r",
            "MATCH (n:Nope) RETURN CASE WHEN n.vn > 1 THEN 1 ELSE 'a' END - date() AS r",
            "MATCH (n:T) RETURN CASE WHEN n.vn > 1 THEN 'a' ELSE 1 END - date() AS r",
        )
        assertRefused("- takes a duration from a temporal value, not a datetime, as in Neo4j.", "RETURN datetime() - datetime() AS r")
        // A text, a truth value, a list or a map before it keeps the compiler's own message, which names that side (#420).
        assertRefused("- takes numbers, not a text, as in Neo4j.", "RETURN 'a' - date() AS r")
        assertRefused("- takes numbers, not a truth value, as in Neo4j.", "UNWIND [true] AS b RETURN b - date() AS r")
        assertRefused("- takes numbers, not a map, as in Neo4j.", "RETURN {a: 1} - date() AS r")
        // A property or a float given taken from a temporal value it fails only as a row reads it, and runs over no rows. A temporal
        // value less a duration, and a duration less one, it runs.
        compiles(
            "MATCH (n:Nope) RETURN date() - n.vn, date() - \$f AS r",
            "MATCH (n:Nope) SET n.z = date() - \$f",
            "MATCH (n:T) RETURN date() - duration('P1D'), datetime() - duration('P1D'), duration('P1D') - duration('P1D') AS r",
        )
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
            "MATCH (n:T) RETURN 1 IN COUNT { MATCH (m:T) } AS r",
            "MATCH (n:T) RETURN 1 IN count(n.vn) AS r",
            "MATCH p = (n:T) RETURN 1 IN length(p) AS r",
            "RETURN 1 IN min(1) AS r",
            "RETURN 1 IN reduce(s = 0, y IN [1] | s + y) AS r",
            // A WITH carries its type: Neo4j refuses it as 22N27, "Invalid input 'INTEGER' for `s`".
            "MATCH (n:T) WITH size(n.l) AS s RETURN 1 IN s AS r",
        )
        // A reduce() whose step adds a list to a number's start is refused itself first, as Neo4j refuses it bare (22N27, #653).
        assertRefused(
            "reduce()'s expression is of its accumulator's first value's type, a number, not a list, as in Neo4j.",
            "RETURN 1 IN reduce(s = 0, y IN [[1]] | s + y) AS r",
        )
        assertRefused(
            "IN takes a list, not a text, as in Neo4j.",
            "MATCH (n:T) RETURN 1 IN toString(n.vn) AS r",
            "MATCH (n:T) RETURN 1 IN toUpper(n.vs) AS r",
            "MATCH (n:T) SET n.z = 1 IN toString(n.vn) RETURN n.z AS r",
            // A text plus a CASE of a number and a text is a text (22NB1, "expected to be LIST but was 'STRING'", over no rows and
            // with EXPLAIN too, measured on Neo4j 2026.11).
            "MATCH (n:T) RETURN 1 IN 'a' + CASE WHEN n.vn > 1 THEN 1 ELSE 'b' END AS r",
            "MATCH (n:Nope) RETURN 1 IN 'a' + CASE WHEN n.vn > 1 THEN 1 ELSE 'b' END AS r",
        )
        assertRefused(
            "A list comprehension takes a list, not a text, as in Neo4j.",
            "MATCH (n:T) RETURN [x IN 'a' + CASE WHEN n.vn > 1 THEN 1 ELSE 'b' END | x] AS r",
            "MATCH (n:Nope) RETURN [x IN 'a' + CASE WHEN n.vn > 1 THEN 1 ELSE 'b' END | x] AS r",
        )
        assertRefused(
            "IN takes a list, not a truth value, as in Neo4j.",
            "MATCH (n:T) RETURN 1 IN (n.vn > 1) AS r",
            "MATCH (n:T) RETURN 1 IN (n.vn = 1) AS r",
            "MATCH (n:T) RETURN 1 IN (n:T) AS r",
            "MATCH (n:T) RETURN 1 IN isEmpty(n.l) AS r",
            "MATCH (n:T) RETURN 1 IN (n.x IS NULL) AS r",
            "MATCH (n:T) RETURN 1 IN (n.vs STARTS WITH 'a') AS r",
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
            "MERGE (n:T) ON CREATE SET n.z = 1 IN size(n.l)",
            "MATCH (n:T) WHERE EXISTS { MATCH (m:T) WHERE 1 IN size(m.l) } RETURN n.vs AS r",
        )
        // So is a temporal value beside a number, in a node's properties or a map projection too.
        assertRefused(
            "+ of a date takes a duration, a text or a list, not an integer, as in Neo4j.",
            "CREATE (n:T {z: date() + 1})",
            "MATCH (n:T) RETURN n {.vs, z: date() + 1} AS r",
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
        // An item of a list collected of one keeps its type (22N27, "Invalid input 'ANY' for `x`. Expected to be LIST.", over no
        // rows and with EXPLAIN too, measured on Neo4j 2026.11).
        assertRefused(
            "IN takes a list, not a number or a text, as in Neo4j.",
            "MATCH (n:T) WITH collect(CASE WHEN n.vn > 1 THEN 1 ELSE 'a' END) AS l UNWIND l AS x RETURN 1 IN x AS r",
            "MATCH (n:Nope) WITH collect(CASE WHEN n.vn > 1 THEN 1 ELSE 'a' END) AS l UNWIND l AS x RETURN 1 IN x AS r",
        )
        // One that may be a path keeps the path's own message, as a path does (22NB1 of 'ANY' on Neo4j).
        assertRefused(
            "A path is not a value drivine gives the same on each store: use nodes(p), relationships(p) and length(p).",
            "MATCH p = (n:T)-->() RETURN 1 IN CASE WHEN n.vn > 1 THEN 1 ELSE p END AS r",
            "MATCH p = (n:T)-->() RETURN 1 IN CASE WHEN n.vn > 1 THEN 'a' ELSE p END AS r",
        )
        assertRefused("A list comprehension takes a list, not a text or a number, as in Neo4j.", "MATCH (n:Nope) RETURN [x IN CASE WHEN n.vn > 1 THEN 'a' ELSE 1 END | x] AS r")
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
        // A node or a relationship on either side (22NB1, "expected to be MAP or LIST but was 'NODE'", or "LIST but was 'MAP'"),
        // refused by the compiler's own test, which names the node first (#681).
        assertRefused(
            "+ of a node takes a list, not a map, as in Neo4j.",
            "MATCH (n:T) RETURN properties(n) + n AS r",
            "MATCH (n:T) RETURN n + properties(n) AS r",
            "MATCH (n:T) RETURN {a: 1} + n AS r",
        )
        assertRefused(
            "+ of a relationship takes a list, not a map, as in Neo4j.",
            "MATCH (n:T)-[e]->() RETURN properties(n) + e AS r",
            "MATCH (n:T)-[e]->() RETURN e + properties(n) AS r",
        )
        assertRefused("+ of a map takes a map or a list, not a text or a truth value, as in Neo4j.", "MATCH (n:T) RETURN properties(n) + CASE WHEN n.vn > 1 THEN 'a' ELSE true END AS r")
        assertRefused("+ of a map takes a map or a list, not a number or a text, as in Neo4j.", "MATCH (n:T) RETURN properties(n) + CASE WHEN n.vn > 1 THEN 1 ELSE 'a' END AS r")
        // A map written keeps the compiler's own message, which names a number's kind (#341).
        assertRefused("+ of a map takes a map or a list, not an integer, as in Neo4j.", "RETURN {a: 1} + 1 AS r")
        // A map or a list beside it Neo4j runs; a property beside it, any value, it fails only as the row reaches it (22N01).
        compiles(
            "MATCH (n:T) RETURN properties(n) + [1], properties(n) + {b: 1}, properties(n) + properties(n) AS r",
            "MATCH (n:T) RETURN properties(n) + n.vn AS r",
        )
        // A union of values each refused beside it is refused, on either side (22NB1, "expected to be FLOAT, INTEGER, STRING or
        // LIST but was 'MAP'").
        assertRefused(
            "+ of a map takes a map or a list, not a node or a number, as in Neo4j.",
            "MATCH (n:T) RETURN properties(n) + CASE WHEN n.vn > 1 THEN n ELSE 1 END AS r",
            "MATCH (n:T) RETURN CASE WHEN n.vn > 1 THEN n ELSE 1 END + properties(n) AS r",
        )
    }

    @Test
    fun `a parameter given a float is of any value, as Neo4j types it, and one given an integer a number`() {
        // Neo4j plans each of a float given, over one row and over none: it fails size(), head(), last() and + of a map only as a
        // row reaches the float (22N01), and runs the others, as of a list of it (#715, measured).
        val uses = listOf(
            "size(%s + 1)", "1 IN %s + 1", "1 IN %s", "head(%s)", "last(%s)", "tail(%s)", "[x IN %s | x]", "%s[0..1]",
            "any(x IN %s WHERE true)", "reduce(s = 0, x IN %s | s)", "properties(n) + %s", "properties(n) + (%s + 1)", "abs(%s)",
        )
        uses.forEach { use -> compiles("MATCH (n:T) RETURN ${use.format("\$f")} AS r", "MATCH (n:Nope) RETURN ${use.format("\$f")} AS r") }
        // Each but abs() of an integer given Neo4j refuses when it plans the statement, over no rows too.
        assertRefused("size() takes a list or a text, not a number, as in Neo4j.", "MATCH (n:Nope) RETURN size(\$i + 1) AS r")
        assertRefused("IN takes a list, not a number, as in Neo4j.", "MATCH (n:Nope) RETURN 1 IN \$i + 1 AS r")
        assertRefused("IN takes a list, not an integer, as in Neo4j.", "MATCH (n:Nope) RETURN 1 IN \$i AS r")
        assertRefused("head() takes a list, not a number, as in Neo4j.", "MATCH (n:Nope) RETURN head(\$i) AS r")
        assertRefused("A list comprehension takes a list, not a number, as in Neo4j.", "MATCH (n:Nope) RETURN [x IN \$i | x] AS r")
        assertRefused("A slice takes a list, not a number, as in Neo4j.", "MATCH (n:Nope) RETURN \$i[0..1] AS r")
        assertRefused("+ of a map takes a map or a list, not a number, as in Neo4j.", "MATCH (n:T) RETURN properties(n) + \$i AS r", "MATCH (n:Nope) RETURN properties(n) + (\$i + 1) AS r")
        compiles("MATCH (n:Nope) RETURN abs(\$i) AS r")
    }
}
