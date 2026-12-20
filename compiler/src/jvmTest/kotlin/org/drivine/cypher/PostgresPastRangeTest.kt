package org.drivine.cypher

import org.drivine.DrivineInternalApi
import org.drivine.cypher.json.CypherEncoder
import org.drivine.cypher.json.DoubleNode
import org.drivine.cypher.json.TemporalValue
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.Temporal
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Postgres a float worked out past a double's range, or within its least, and read again, is read as the infinity or 0.0
 * Java gives, so the statement is compiled as one that may work out NaN or an infinity (#809). The rows are queries.yaml's,
 * run on each store by each library: this pins which statements are compiled so, and that none compiles that didn't.
 */
class PostgresPastRangeTest {

    private fun compiled(cypher: String, parameters: Map<String, Any?> = emptyMap()) = PostgresCypherCompiler("g").compile(cypher, parameters)

    @Test
    fun `a float worked out and read again, by an operator, a comparison, a function, an aggregate or a name, reads NaN and the infinities`() {
        listOf(
            "UNWIND [1e308] AS x RETURN x * 10 / 10", "UNWIND [1e-200] AS x RETURN x * x = 0.0", "UNWIND [1e308] AS x RETURN sum(x * 10)",
            "UNWIND [1e308] AS x WITH x * 10 AS y RETURN y", "MATCH (n) RETURN abs(n.a * n.b)", "MATCH (n) WHERE n.a * 2.0 > 1.0 RETURN n",
            "UNWIND [2] AS x RETURN x ^ 2000 + 1", "RETURN \$a * \$b / \$c", "RETURN -(1e308 * 10) + 1",
            "UNWIND [1e308] AS x RETURN [x * 10][0] / 10", "UNWIND [1e308, 1.5e308] AS x RETURN DISTINCT x * 10",
            "UNWIND [1e308, 1.5e308] AS x RETURN x * 10 AS k, count(*) AS c", "UNWIND [1e308] AS x WITH DISTINCT x * 10 AS y RETURN count(*)",
            "MATCH (n) RETURN n.name ORDER BY n.a * 10, n.name", "UNWIND [1e308] AS x RETURN DISTINCT [x * 10]", "UNWIND [1e308] AS x WITH [x * 10] AS l RETURN l",
            "UNWIND [1e308] AS x UNWIND [x * 10] AS y RETURN y / 10", "MATCH (n) UNWIND [n.a * 10] AS y RETURN y / 10",
            // A name a star carries, compared by DISTINCT, as each name in scope is.
            "UNWIND [1e308, 1.5e308] AS x WITH x * 10 AS y RETURN DISTINCT *", "UNWIND [1e308, 1.5e308] AS x WITH x * 10 AS y WITH DISTINCT * RETURN count(*)",
            // A comprehension's projection, and a reduce's step, held in the value they make, which is read again.
            "UNWIND [x IN [1e308] | x * 10] AS y RETURN y / 10", "WITH [x IN [1e308] | x * 10] AS l RETURN l[0] / 10",
            "MATCH (n) UNWIND [(n)-->(m) | m.a * 10] AS y RETURN y / 10", "WITH reduce(s = 0.0, x IN [1e308] | x * 10) AS y RETURN y / 10",
            "RETURN reduce(s = 0.0, x IN [1e308] | x * 10) / 10",
            // A sum of two that may be floats.
            "MATCH (n) RETURN (n.a + n.b) + 1",
            // A value unwound that is no list, which is its one item.
            "UNWIND \$s AS x RETURN x * 10 / 10",
        ).forEach { cypher ->
            assertTrue(compiled(cypher, mapOf("a" to 1e200, "b" to 1e200, "c" to 1e300, "s" to 1e308)).nonFinite, cypher)
        }
    }

    @Test
    fun `a float worked out and matched by a pattern's property map is read again, as the store's value is compared with it`() {
        listOf(
            "UNWIND [1e-200] AS x MATCH (n {a: x * x}) RETURN n", "UNWIND [1e-200] AS x MATCH ()-[r {a: x * x}]->() RETURN r",
            "UNWIND [1e-200] AS x MATCH (n) WHERE EXISTS { (n)-->({a: x * x}) } RETURN n",
            "UNWIND [1e-200] AS x MATCH (n) RETURN [(n)-->(m {a: x * x}) | m]",
        ).forEach { cypher -> assertTrue(compiled(cypher).nonFinite, cypher) }
        assertFalse(compiled("UNWIND [1e-200] AS x MATCH (n {a: x}) RETURN n").nonFinite)
    }

    /** A value of the application's own class, which the host's encoder writes as a float. */
    private class Amount(val value: Double)

    @OptIn(DrivineInternalApi::class)
    @Test
    fun `items of the application's own class may be floats, as the host's encoder writes them, and the platform's integers are none`() {
        val compiler = PostgresCypherCompiler("g", CypherEncoder { (it as? Amount)?.let { a -> DoubleNode(a.value) } }, false)
        assertTrue(compiler.compile("UNWIND \$l AS x RETURN x * 10 / 10", mapOf("l" to listOf(Amount(1e308)))).nonFinite)
        assertFalse(compiler.compile("UNWIND \$l AS x RETURN x * 10 / 10", mapOf("l" to listOf(1L, 2L))).nonFinite)
    }

    @Test
    fun `a name bound to each item of a list comprehension or of collect() is a float only where an item may be one`() {
        mapOf(
            "UNWIND [x IN [1.5, 2.5] WHERE x > 1] AS y RETURN y * 10 / 10" to true,
            "UNWIND [x IN [1, 2] WHERE x > 1] AS y RETURN y * 10 / 10" to false,
            "UNWIND [x IN range(1, 3) | x * 2] AS y RETURN y * 10 / 10" to false,
            "MATCH (n) RETURN [x IN collect(n.a) | x * 10 / 10]" to true,
            "MATCH (n) RETURN [x IN collect(size(n.l)) | x * 10 / 10]" to false,
        ).forEach { (cypher, reads) -> assertEquals(reads, compiled(cypher).nonFinite, cypher) }
    }

    @Test
    fun `a float written straight out, and integers, compile as before`() {
        listOf(
            "UNWIND [1e308] AS x RETURN x * 10", "UNWIND range(1, 3) AS i RETURN i * 2 + 1", "MATCH (n) RETURN count(*) + 1",
            "MATCH (n) RETURN size(n.l) * 2 - 1", "RETURN \$i * \$j + 1", "UNWIND [1, 2] AS x WITH x * 2 AS y RETURN y + 1",
            "RETURN 1e300 % 1e-300", "MATCH (n) RETURN n.a + 1", "MATCH (n) RETURN [n.a * 2.0, toString(n.b)]",
            "MATCH (c) RETURN (c.day + duration('P1D')) + duration('P1D')", "MATCH (c) RETURN (c.s + 'a') + 'b'",
            "MATCH (c) RETURN (randomUUID() + c.s) + 'x'", "MATCH (n) RETURN max(n.t) + ': ' + max(n.f) + ' ' + max(n.l)",
            "MATCH (n) RETURN toString(count(*) * 10 + 1)", "MATCH (n) RETURN n.a AS k, count(*) AS c ORDER BY n.a + count(*)",
            "MATCH (n) RETURN (n.a % 2.0) % 3.0", "MATCH (b) RETURN COUNT { MATCH (x) } * datetime(b.at).minute + 1", "MATCH (c) RETURN (c.day + \$d) + \$d", "MATCH (c) RETURN (c.s + \$t) + \$t",
            // A temporal value made by a function of its kind, as `date.truncate` makes one, is no number.
            "MATCH (c) RETURN (date.truncate('month', c.day) + c.p) + c.p",
            // A sum of a float and an integer stays within a double's range; a comprehension's or a reduce's written straight out.
            "MATCH (n) RETURN (n.a + 1) - 1", "UNWIND [1e308] AS x RETURN [y IN [x] | y * 10]", "RETURN reduce(s = 0.0, x IN [1e308] | x * 10)",
            // An integer negated is one still.
            "UNWIND [1, 2] AS x RETURN -x * 10 / 10",
            // Text added to is text all along it, wherever the text is added, so what is added to it after is no sum of floats.
            "MATCH (n) RETURN toUpper(n.name + ': ' + n.a + n.b)",
        ).forEach { cypher ->
            assertFalse(compiled(cypher, mapOf("i" to 2L, "j" to 3L, "d" to TemporalValue(Temporal.DURATION, "P1D"), "t" to "x")).nonFinite, cypher)
        }
    }

    @Test
    fun `a statement that writes compiles as before, as Postgres would store the number that stands for an infinity`() {
        val write = compiled("UNWIND [1e308] AS x CREATE (:N {v: x * 10 / 10})")
        assertFalse(write.nonFinite)
    }

    @Test
    fun `a statement refused is refused still, with the same message, where a float it works out is read again`() {
        listOf(
            "MATCH (p:Person) WITH p AS q, count(*) AS c ORDER BY EXISTS { (q)-->() WHERE p.name IS NOT NULL }, q.name RETURN q.name" to
                "MATCH (p:Person) WITH p AS q, count(*) AS c ORDER BY EXISTS { (q)-->() WHERE p.age * 1.5 / 2.0 > 1.0 }, q.name RETURN q.name",
            "MATCH (n) RETURN n SKIP 1.5" to "MATCH (n) WITH n, n.a * 1.5 / 2.0 AS h RETURN n SKIP 1.5",
            "MATCH (n) WHERE n.a = \$x RETURN n" to "MATCH (n) WHERE n.a * 1.5 / 2.0 = \$x RETURN n",
        ).forEach { (plain, chained) ->
            val before = assertFailsWith<CompilerException>(plain) { compiled(plain) }.message
            val after = assertFailsWith<CompilerException>(chained) { compiled(chained) }.message
            assertEquals(before, after, chained)
        }
    }

    @Test
    fun `a statement that makes a value anew compiles as before, each value made once for each row`() {
        // Compiled so, a value made anew was read twice, two UUIDs; bound once, in a subquery that reads no row, Postgres made it
        // once for the statement: a reduce of 200 coin flips was 0 or 200. Arithmetic whose size is known within a double's range
        // can't leave it.
        listOf(
            "UNWIND [1.0] AS x RETURN toString(rand() * x * 2)" to Regex("""\brandom\("""),
            "RETURN reduce(s = 0, x IN range(1, 200) | s + CASE WHEN rand() < 0.5 THEN 1 ELSE 0 END)" to Regex("""\brandom\("""),
            "UNWIND range(1, 3) AS i WITH rand() AS r RETURN [r * 2 = r + r, r - r, r / 3 * 1e290]" to Regex("""\brandom\("""),
            "UNWIND [1.0] AS x RETURN randomUUID() AS u, x * 10 / 10 AS y ORDER BY y" to Regex("""gen_random_uuid\("""),
        ).forEach { (cypher, call) ->
            val compiled = compiled(cypher)
            assertFalse(compiled.nonFinite, cypher)
            assertEquals(1, call.findAll(compiled.sql).count(), "$cypher:\n${compiled.sql}")
        }
    }

    @Test
    fun `a list added to beside a value made anew is no float, so the TCK's quantifier invariants compile`() {
        // Quantifier9-12 join a list chosen by rand() to an item, `CASE … THEN reverse(list) ELSE list END + x`, which was taken
        // for a sum of two floats past a double's range and refused; a name bound only to lists, reverse(), tail(), a CASE or
        // coalesce() of lists, null, and a key of a written map that holds a list are no number (#840).
        listOf(
            """WITH [1, null, true, 4.5, 'abc', false, '', [234, false], {a: null, b: true, c: 15.2}, {}, [], [null], [[{b: [null]}]]] AS inputList
               UNWIND inputList AS x
               WITH inputList, x, [y IN inputList WHERE rand() > 0.5 | y] AS list
               WITH inputList, CASE WHEN rand() < 0.5 THEN reverse(list) ELSE list END + x AS list
               WITH list WHERE size(list) > 0
               WITH none(x IN list WHERE false) AS result, count(*) AS cnt
               RETURN result""",
            """UNWIND [{list: [2], fixed: true}, {list: [1, 2, 3], fixed: false}] AS input
               WITH CASE WHEN input.fixed THEN input.list ELSE null END AS fixedList, CASE WHEN NOT input.fixed THEN input.list ELSE [1] END AS inputList
               UNWIND inputList AS x
               WITH fixedList, inputList, x, [y IN inputList WHERE rand() > 0.5 | y] AS list
               WITH fixedList, inputList, CASE WHEN rand() < 0.5 THEN reverse(list) ELSE list END + x AS list
               WITH coalesce(fixedList, list) AS list
               WITH none(x IN list WHERE x % 2 = 0) = (size([x IN list WHERE x % 2 = 0 | x]) = 0) AS result, count(*) AS cnt
               RETURN result""",
            "WITH [1.5] AS l, rand() AS r RETURN tail(l) + r, r",
        ).forEach { cypher -> assertFalse(compiled(cypher).nonFinite, cypher) }
    }

    @Test
    fun `a statement that makes a value anew and reads a float past a double's range again is refused on Postgres, after any other refusal`() {
        // Read as Java reads it, the value made anew would be made twice or once for the statement; kept exact, 1e309 and 1.5e309
        // sort as two values where Neo4j's two infinities are one. So it is refused, not compiled to give either.
        listOf(
            "UNWIND [1e308, 1.5e308] AS x RETURN randomUUID() AS u, x * 10 AS b ORDER BY b",
            "UNWIND [1e308] AS x RETURN randomUUID() AS u, x * 10 / 10 AS y",
            "UNWIND [1e308, 1.5e308] AS x RETURN DISTINCT x * 10, rand() < 2",
            "UNWIND [1e308] AS x RETURN x * rand() * 10 / 10",
            "MATCH (n) RETURN rand() * n.a * 10 > 1e308",
            // A number among the values a CASE, coalesce() or a written map's key may give is one still (#840).
            "UNWIND [1e308] AS x RETURN CASE WHEN rand() < 0.5 THEN x ELSE 'a' END * 10 / 10",
            "UNWIND [1e308] AS x RETURN coalesce(null, x) * 10 / 10, rand()",
            "UNWIND [{v: 1e308, l: [1]}] AS m RETURN m.v * 10 / 10, rand()",
            "UNWIND [1e308] AS x WITH x AS l WITH reverse([l]) AS r, l RETURN l * 10 / 10, rand()",
            "UNWIND [1e308] AS x RETURN CASE WHEN rand() < 0.5 THEN x END * 10 / 10", "WITH 1e308 AS x WITH x + 1 AS x RETURN x * 10 / 10, rand()",
            // A key a map written gives twice, a number one of the times, whichever is kept.
            "UNWIND [1e308] AS x WITH {a: [1], a: x} AS m RETURN m.a * 10 / 10, rand()", "UNWIND [1e308] AS x WITH {a: x, a: [1]} AS m RETURN m.a * 10 / 10, rand()",
            // A key read again through its own map, which is read no further round.
            "UNWIND [1e308] AS x WITH {a: x} AS m WITH {a: m.a} AS m RETURN m.a * 10 / 10, rand()",
            // A node's property, though another query of the UNION binds the name to a map written whose key holds a list.
            "MATCH (n) RETURN n.a * 10 / 10 AS v, rand() AS r UNION WITH {a: [1]} AS n RETURN n.a AS v, 1 AS r",
            "RETURN reduce(s = 0.5, x IN range(1, 200) | s + CASE WHEN rand() < 0.5 THEN 1.5 ELSE 0.5 END)",
        ).forEach { cypher ->
            val refused = assertFailsWith<Exception>(cypher) { compiled(cypher) }
            assertTrue(refused.message!!.startsWith("A statement that makes a value anew"), "$cypher: ${refused.message}")
            // Oracle and SQLite keep no exact value past a double's range, and compile it.
            OracleCypherCompiler("g").compile(cypher, emptyMap())
            SqliteCypherCompiler("g").compile(cypher, emptyMap())
        }
        // Another refusal is named first.
        val other = assertFailsWith<Exception> { compiled("MATCH (n) WITH n LIMIT toInteger(rand() * n.count) RETURN n") }
        assertFalse(other.message!!.startsWith("A statement that makes a value anew"), other.message)
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a name or a key read twice at each of many steps is read once, beside a value made anew`() {
        // Read again for each time it is named, `a39` was read 2^40 times over (#840).
        val names = (1..40).joinToString(" ") { "WITH a${it - 1} + a${it - 1} AS a$it" }
        val keys = (1..40).joinToString(" ") { "WITH {a: m${it - 1}.a + m${it - 1}.a} AS m$it" }
        listOf("MATCH (n) WITH n.a AS a0 $names RETURN a40 * 10 / 10, rand()", "WITH {a: 1.5} AS m0 $keys RETURN m40.a * 10 / 10, rand()").forEach { cypher ->
            val refused = assertFailsWith<CompilerException>(cypher) { compiled(cypher) }
            assertTrue(refused.message!!.startsWith("A statement that makes a value anew"), "$cypher: ${refused.message}")
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `names and keys each read from the two before them are each read once, however many paths reach them`() {
        // Read along every path, as `m39` is through `m38` and `m37`, the reads doubled at each step, so #840 took each name or key
        // past 10,000 reads for a number; each is now worked out once (#847). Numbers are refused beside a value made anew still.
        fun earlier(i: Int, name: String) = (0 until i).joinToString { "$name$it" }
        val keys = (2..40).joinToString(" ") { "WITH ${earlier(it, "m")}, {a: m${it - 1}.a + m${it - 2}.a} AS m$it" }
        val names = (2..40).joinToString(" ") { "WITH ${earlier(it, "a")}, a${it - 1} + a${it - 2} AS a$it" }
        listOf(
            "MATCH (n) WITH {a: n.a} AS m0, {a: n.b} AS m1 $keys RETURN m40.a * 10 / 10, rand()",
            "MATCH (n) WITH n.a AS a0, n.b AS a1 $names RETURN a40 * 10 / 10, rand()",
        ).forEach { cypher ->
            val refused = assertFailsWith<CompilerException>(cypher) { compiled(cypher) }
            assertTrue(refused.message!!.startsWith("A statement that makes a value anew") && refused.message!!.endsWith("(liberation-data/drivine-cypher-spec#809)."), "$cypher: ${refused.message}")
        }
        // Lists so added, which #840 took for numbers past its cap and refused, and lists each chosen from the two before them by
        // a CASE that reads both, compile.
        val lists = (2..40).joinToString(" ") { "WITH ${earlier(it, "a")}, CASE WHEN rand() < 0.5 THEN a${it - 1} ELSE a${it - 2} END + $it AS a$it" }
        val maps = (2..40).joinToString(" ") { "WITH ${earlier(it, "m")}, {a: CASE WHEN rand() < 0.5 THEN m${it - 1}.a ELSE m${it - 2}.a END} AS m$it" }
        val sums = (2..40).joinToString(" ") { "WITH ${earlier(it, "a")}, a${it - 1} + a${it - 2} AS a$it" }
        val keySums = (2..40).joinToString(" ") { "WITH ${earlier(it, "m")}, {a: m${it - 1}.a + m${it - 2}.a} AS m$it" }
        listOf(
            "WITH [1, 2] AS a0, ['x'] AS a1 $lists RETURN a40, rand()",
            "WITH {a: [1]} AS m0, {a: ['x']} AS m1 $maps RETURN m40.a + 1, rand()",
            "WITH [1, 2] AS a0, ['x'] AS a1 $sums RETURN (a40 + rand()) * 10 / 10",
            "WITH {a: [1]} AS m0, {a: ['x']} AS m1 $keySums RETURN (m40.a + rand()) * 10 / 10",
        ).forEach { cypher -> assertFalse(compiled(cypher).nonFinite, cypher) }
    }

    @Test
    fun `a name or a key read round through another is no number where each value it is given elsewhere is none`() {
        // `x` is given a list, and `y`, which is given only `x`: so neither is ever a number. #840 read `y` through `x` along the
        // path from `x`, found `x` given only by a name being read, and took both for numbers; each is worked out for all its
        // values now (#847). So is a key read round through its own map, as `m.a` is.
        listOf(
            "WITH [1.5] AS x WITH x AS y WITH y AS x RETURN (x + rand()) * 10 / 10",
            "WITH {a: [1.5]} AS m WITH {a: m.a} AS m RETURN (m.a + rand()) * 10 / 10",
            // And a key of a name bound to another name, as `m.a` is `m0.a` after `WITH m0 AS m`, and after `WITH m0` carries it.
            "WITH {a: [1.5]} AS m0 WITH m0 AS m RETURN (m.a + rand()) * 10 / 10",
            "WITH {a: [1.5]} AS m0 WITH m0, 1 AS i WITH m0, i RETURN (m0.a + rand()) * 10 / 10",
            "UNWIND [{a: [1.5]}] AS m0 WITH m0 AS m RETURN (m.a + rand()) * 10 / 10",
            // A key a map written leaves out is null there, which is given no other value than itself read round.
            "WITH {b: 1} AS m WITH {a: m.a} AS m RETURN (m.a + rand()) * 10 / 10",
            // A key read round through names bound to one another, and the items of a list so read.
            "WITH {a: ['x']} AS m WITH m AS n WITH n AS m RETURN (m.a + rand()) * 10 / 10",
            "WITH ['a'] AS x WITH x AS y WITH y AS x RETURN (x[0] + rand()) * 10 / 10",
        ).forEach { cypher -> assertFalse(compiled(cypher).nonFinite, cypher) }
        // Given a number anywhere round, each is one still.
        listOf(
            "WITH 1e308 AS x WITH x AS y WITH y AS x RETURN (x + rand()) * 10 / 10",
            "WITH {a: 1e308} AS m WITH {a: m.a} AS m RETURN (m.a + rand()) * 10 / 10",
            "WITH 1e308 AS z WITH [1.5] AS x, z WITH x AS y, z WITH z AS x RETURN (x + rand()) * 10 / 10",
            // A key of a name bound to another name is that name's key, a number here.
            "WITH {a: 1e308} AS m0 WITH m0 AS m WITH m, {a: m.a} AS n RETURN (n.a + rand()) * 10 / 10",
            // Or a node's property, where the other name is a pattern's, though another query binds the name to a map.
            "MATCH (n) WITH n AS m RETURN (m.a + rand()) * 10 / 10 AS v UNION WITH {a: ['x']} AS m RETURN (m.a + rand()) * 10 / 10 AS v",
            "MATCH (n) CALL { WITH n RETURN n AS m } RETURN (m.a + rand()) * 10 / 10",
            // A key given twice, a number once.
            "WITH {a: [1], a: 1e308} AS m RETURN (m.a + rand()) * 10 / 10",
            "WITH {a: 1e308} AS m WITH m AS n WITH n AS m RETURN (m.a + rand()) * 10 / 10",
            "WITH [1e308] AS x WITH x AS y WITH y AS x RETURN (x[0] + rand()) * 10 / 10",
        ).forEach { cypher ->
            val refused = assertFailsWith<CompilerException>(cypher) { compiled(cypher) }
            assertTrue(refused.message!!.startsWith("A statement that makes a value anew") && refused.message!!.endsWith("(liberation-data/drivine-cypher-spec#809)."), "$cypher: ${refused.message}")
        }
    }

    @Test
    fun `an item of a pattern's name is no item of a list another query of a UNION binds the name to`() {
        // `n['a']` is a node's property, a number it may be, though the other query binds `n` to a list of texts (#847).
        val cypher = "MATCH (n) RETURN n['a'] * 10 / 10 AS v, rand() AS r UNION WITH [['x']] AS n RETURN n AS v, 1 AS r"
        val refused = assertFailsWith<CompilerException>(cypher) { compiled(cypher) }
        assertTrue(refused.message!!.startsWith("A statement that makes a value anew") && refused.message!!.endsWith("(liberation-data/drivine-cypher-spec#809)."), "$cypher: ${refused.message}")
    }

    @Test
    fun `a name a comprehension, a quantifier or a reduce binds to each item of a list may be a number, though a WITH binds it to a list`() {
        // Bound to each item of a list, the name is taken for what it may be, a number, whatever else binds it (#847).
        listOf(
            "WITH ['a'] AS x RETURN [x IN [1e308] | (x + rand()) * 10 / 10]",
            "WITH ['a'] AS x RETURN any(x IN [1e308] WHERE (x + rand()) * 10 / 10 > 0)",
            "WITH ['a'] AS x RETURN none(x IN [1e308] WHERE (x + rand()) * 10 / 10 > 0)",
            "WITH ['a'] AS x RETURN reduce(s = 0, x IN [1e308] | (x + rand()) * 10 / 10)",
            "WITH 'a' AS acc RETURN (reduce(acc = 1e308, x IN [1] | acc) + rand()) * 10 / 10",
        ).forEach { cypher ->
            val refused = assertFailsWith<CompilerException>(cypher) { compiled(cypher) }
            assertTrue(refused.message!!.startsWith("A statement that makes a value anew") && refused.message!!.endsWith("(liberation-data/drivine-cypher-spec#809)."), "$cypher: ${refused.message}")
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `the items of a name bound twice at each of many steps are read once`() {
        // Each query of the UNION binds `x40` to `x39`, and so on: read through both bindings at each step, `x0` was read 2^40
        // times over (#847).
        val chain = (1..40).joinToString(" ") { "WITH x${it - 1} AS x$it" }
        val cypher = "WITH [randomUUID()] AS x0 $chain RETURN (x40[0] + 1) * 10 / 10 AS v UNION WITH ['a'] AS x0 $chain RETURN (x40[0] + 1) * 10 / 10 AS v"
        assertFalse(compiled(cypher).nonFinite, cypher)
    }

    @Test
    fun `a name only a search binds is no list, though a WITH binds it to itself again or another query of a UNION to a list`() {
        // The check reads no value of a name a search's YIELD binds; `WITH score AS score` binds it only to itself, which is
        // no sign of a list or a text, nor is a list or a map another query of the UNION binds the name to, nor a CASE or a
        // coalesce() that gives the score itself (#840).
        val compiler = PostgresCypherCompiler("g").apply { vectorIndexes = listOf(VectorIndexSpec("Chunk", "embedding", 3, SimilarityFunction.COSINE, name = "chunk_cos")) }
        listOf(
            "CALL db.index.vector.queryNodes('chunk_cos', 2, [1.0, 0.0, 0.0]) YIELD node, score WITH score AS score RETURN score * 1e308 * 10, rand()",
            "CALL db.index.vector.queryNodes('chunk_cos', 2, [1.0, 0.0, 0.0]) YIELD node, score WITH score AS s WITH s AS score RETURN score * 1e308 * 10, rand()",
            "CALL db.index.vector.queryNodes('chunk_cos', 2, [1.0, 0.0, 0.0]) YIELD node, score RETURN score * 1e308 * 10 AS v, rand() AS r UNION WITH [1] AS score RETURN score AS v, 1 AS r",
            "CALL db.index.vector.queryNodes('chunk_cos', 2, [1.0, 0.0, 0.0]) YIELD node, score RETURN node.a * 10 / 10 AS v, rand() AS r UNION WITH {a: [1]} AS node RETURN node.a AS v, 1 AS r",
            "CALL db.index.vector.queryNodes('chunk_cos', 2, [1.0, 0.0, 0.0]) YIELD node, score WITH CASE WHEN rand() < 0.5 THEN score ELSE [1] END AS score RETURN score * 1e308 * 10",
            "CALL db.index.vector.queryNodes('chunk_cos', 2, [1.0, 0.0, 0.0]) YIELD node, score WITH coalesce(score, [1]) AS score RETURN score * 1e308 * 10, rand()",
        ).forEach { cypher ->
            val refused = assertFailsWith<CompilerException>(cypher) { compiler.compile(cypher, emptyMap()) }
            assertTrue(refused.message!!.startsWith("A statement that makes a value anew"), "$cypher: ${refused.message}")
        }
    }

    @Test
    fun `a value made anew in a walk's map beside a float past a double's range read again is refused once, by each store's own reason`() {
        // #826 makes a walk's map anew for each relationship on Postgres and SQLite, and refuses it on Oracle; read beside a float
        // past a double's range, Postgres refuses it for that instead, and neither refusal takes the other's place.
        listOf(
            "UNWIND [1e308, 1.5e308] AS x MATCH (a)-[:R*1..2 {id: randomUUID()}]->(b) RETURN DISTINCT x * 10",
            "MATCH (a)-[:R*1..2 {w: rand() * a.big * 10}]->(b) RETURN b",
        ).forEach { cypher ->
            val postgres = assertFailsWith<Exception>(cypher) { compiled(cypher) }
            assertTrue(postgres.message!!.startsWith("A statement that makes a value anew"), "$cypher: ${postgres.message}")
            val oracle = assertFailsWith<Exception>(cypher) { OracleCypherCompiler("g").compile(cypher, emptyMap()) }
            assertTrue(oracle.message!!.startsWith("rand() or randomUUID() in the map or WHERE of a variable-length relationship"), "$cypher: ${oracle.message}")
            SqliteCypherCompiler("g").compile(cypher, emptyMap())
        }
        // One whose arithmetic stays within the range is compiled, made anew for each relationship.
        compiled("MATCH (a)-[:R*1..2 {born: toInteger(rand() * 2)}]->(b) RETURN b.x * 2 ORDER BY b.name")
    }

    @Test
    fun `a result within a double's normal range, or 0, is kept as it is where it may be past it, so an integer worked out stays one`() {
        // Given NaN, so worked out as one that may be past a double's range: `p.born + 1` may be an integer, which no `float8` is to make a float of.
        listOf("MATCH (p) WITH p, p.born + 1 AS b RETURN b, \$n", "MATCH (p) RETURN p.born * 2 - 1, \$n").forEach { cypher ->
            val sql = compiled(cypher, mapOf("n" to Double.NaN)).sql
            val pastRange = Regex("""THEN 0\.0 ELSE sign\(""").findAll(sql).count()
            val kept = Regex("""CASE WHEN (.+?) = 0 OR abs\(\1\) BETWEEN 1e-307 AND 1e308 THEN \1 WHEN""").findAll(sql).count()
            assertTrue(pastRange > 0, "$cypher:\n$sql")
            assertEquals(pastRange, kept, "$cypher:\n$sql")
        }
    }

    @Test
    fun `a float worked out past a double's range is cast to float8 only where it is within it, so Postgres casts no constant past it as it plans`() {
        listOf("RETURN 1e308 * 10 / 10", "RETURN 1e-200 * 1e-200 = 0.0").forEach { cypher ->
            val sql = compiled(cypher).sql
            assertFalse(Regex("""CAST\((?!CASE WHEN)[^()]*\bAS float8\)""").containsMatchIn(sql), "$cypher:\n$sql")
            // Each one, a sum or a product of what the statement writes too, which holds parentheses, is a CASE that gives null unless the test holds.
            assertEquals(Regex("""\bAS float8\)""").findAll(sql).count(), Regex("""\bEND AS float8\)""").findAll(sql).count(), "$cypher:\n$sql")
        }
    }
}
