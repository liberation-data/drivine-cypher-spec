package org.drivine.cypher

import org.drivine.cypher.sql.FailCode
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.SqliteCypherValues
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * drivine-cypher-spec#822: `+`, `-`, `*` and `/` of two integers, a negation and `abs()`, past a long's range, fail the
 * statement by name, as Neo4j fails them (22003, numeric value out of range), where each SQL store went on in its own numbers
 * and gave a float. Of integers written, it is refused as the statement compiles, as Neo4j refuses it as it plans; of any
 * other, as a row reaches it. This runs them on SQLite in memory, and checks the SQL Postgres and Oracle are given. What
 * each gives on Neo4j is queries.yaml's "Integer arithmetic past a long's range".
 */
class LongOverflowTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private val failing = listOf(
        "UNWIND [9223372036854775807] AS x RETURN x + 1",
        "UNWIND [9223372036854775807] AS x RETURN x - -1",
        "UNWIND [3037000500] AS x RETURN x * x",
        "UNWIND [4611686018427387904] AS x RETURN x * 2",
        "UNWIND [-9223372036854775808] AS x RETURN x - 1",
        "UNWIND [-9223372036854775808] AS x RETURN -x",
        "UNWIND [-9223372036854775808] AS x RETURN x / -1",
        "UNWIND [9223372036854775807] AS x RETURN [y IN [1] | x + y]",
        "UNWIND [9223372036854775807] AS x RETURN reduce(a = x, y IN [1] | a + y)",
        "UNWIND [9223372036854775807] AS x RETURN (x + 1) IS NULL",
        "UNWIND [9223372036854775807] AS x RETURN toString(x + 1)",
        "UNWIND [9223372036854775807] AS x RETURN x + 1 - 1",
        "WITH 9223372036854775807 AS x RETURN x + 1",
        // Over an aggregate of its own projection, and over one carried.
        "UNWIND [9223372036854775807] AS x RETURN max(x) + 1",
        "UNWIND [9223372036854775807] AS x RETURN count(*) + max(x)",
        "UNWIND [-9223372036854775808] AS x RETURN -min(x)",
        "UNWIND [9223372036854775807] AS x WITH max(x) AS m RETURN m * 2",
    )

    @Test
    fun `on SQLite integers past a long's range fail by name, read, stored, given or carried`() = SqliteStore().use { store ->
        val unfailed = failing.associateWith { store.run(it) }.filterValues { !it.contains(SqliteCypherValues.LONG_OVERFLOW) }
        assertTrue(unfailed.isEmpty(), unfailed.entries.joinToString("\n"))
        val given = listOf(
            "RETURN \$m + 1" to mapOf("m" to Long.MAX_VALUE), "RETURN \$m * \$m" to mapOf("m" to 3037000500L), "RETURN -\$n" to mapOf("n" to Long.MIN_VALUE),
        ).associate { (cypher, parameters) -> cypher to store.run(cypher, parameters) }.filterValues { !it.contains(SqliteCypherValues.LONG_OVERFLOW) }
        assertTrue(given.isEmpty(), given.entries.joinToString("\n"))
        store.rows("CREATE (:T {v: 9223372036854775807, w: -9223372036854775808})")
        // A statement that writes fails before it writes anything.
        val stored = listOf("MATCH (n:T) RETURN n.v + 1", "MATCH (n:T) RETURN n.w - 1", "MATCH (n:T) RETURN n.w * n.w", "MATCH (n:T) SET n.v = n.v + 1")
            .associateWith { store.run(it) }.filterValues { !it.contains(SqliteCypherValues.LONG_OVERFLOW) }
        assertTrue(stored.isEmpty(), stored.entries.joinToString("\n"))
        assertEquals(listOf("9223372036854775807"), store.rows("MATCH (n:T) RETURN n.v"))
        // abs() of the least long, which SQLite failed of itself ("integer overflow"), read, stored, given and compared.
        val absolute = listOf("UNWIND [-9223372036854775808] AS x RETURN abs(x)", "MATCH (n:T) RETURN abs(n.w)", "MATCH (n:T) RETURN DISTINCT abs(n.w)")
            .associateWith { store.run(it) } + mapOf("RETURN abs(\$n)" to store.run("RETURN abs(\$n)", mapOf("n" to Long.MIN_VALUE)))
        assertTrue(absolute.values.all { it.contains("${SqliteCypherValues.LONG_OVERFLOW} 9223372036854775808") }, absolute.entries.joinToString("\n"))
    }

    @Test
    fun `on SQLite the test fails in a subquery, a write, an aggregate's argument and a sort term, and the rows within are as before`() = SqliteStore().use { store ->
        store.rows("CREATE (:P {id: 1, v: 9223372036854775807})")
        val unfailed = listOf(
            "UNWIND [9223372036854775807] AS x MERGE (n:Q {id: x}) ON CREATE SET n.v = x * 2 RETURN n.v",
            "MERGE (n:P {id: 1}) ON MATCH SET n.w = n.v * 2 RETURN n.w",
            "UNWIND [9223372036854775807] AS x OPTIONAL MATCH (n:P) WHERE n.v = x * 2 RETURN n",
            "UNWIND [9223372036854775807] AS x RETURN EXISTS { UNWIND [x] AS y WITH y WHERE y * 2 > 0 RETURN y }",
            "UNWIND [9223372036854775807] AS x RETURN COUNT { UNWIND [x, x] AS y WITH DISTINCT y * 2 AS z RETURN z }",
            "UNWIND [9223372036854775807] AS x CALL (x) { RETURN x AS k UNION RETURN x * 2 AS k } RETURN k",
            "UNWIND [9223372036854775807] AS x CALL (x) { WITH x * 2 AS k WITH DISTINCT k RETURN k } RETURN k",
            "UNWIND [9223372036854775807] AS x CALL (x) { WITH DISTINCT x RETURN [y IN [x] | y * 2] AS l } RETURN l",
            "UNWIND [9223372036854775807, 1] AS x RETURN collect(x * 2)",
            "UNWIND [9223372036854775807, 1] AS x RETURN count(DISTINCT x * 2)",
            "UNWIND [9223372036854775807, 1] AS x RETURN x ORDER BY x * 2",
        ).associateWith { store.run(it) }.filterValues { !it.contains(SqliteCypherValues.LONG_OVERFLOW) }
        assertTrue(unfailed.isEmpty(), unfailed.entries.joinToString("\n"))
        // A statement that writes fails before it writes anything.
        assertEquals(listOf("0"), store.rows("MATCH (n:Q) RETURN count(n)"))
        assertEquals(listOf("null"), store.rows("MATCH (n:P) RETURN n.w"))
        // An aggregate's argument whose test is bound is worked out first, a step of its own, and a CALL's DISTINCT reads it so.
        assertEquals(
            listOf("[1,2]", "[1,2]", "[2,4]"),
            store.rows("UNWIND [1, 1, 2] AS i CALL (i) { WITH i * 2 AS k WITH DISTINCT k RETURN k } RETURN i, k"),
        )
        assertEquals(
            listOf("[1,[2,2]]", "[1,[2,2]]", "[2,[4,4]]"),
            store.rows("UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y RETURN y, collect(y * 2) AS l } RETURN i, l"),
        )
        assertEquals(
            listOf("[1,2]", "[1,2]", "[2,2]"),
            store.rows("UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i, i + 1] AS y RETURN count(DISTINCT y * 2) AS c } RETURN i, c"),
        )
    }

    @Test
    fun `on SQLite the ends of the range are integers, a float makes a float, and nothing untaken is worked out`() = SqliteStore().use { store ->
        assertEquals(
            listOf("[9223372036854775807,9223372036854775806,-9223372036854775807,-9223372036854775808,9223372036854775807,-9223372036854775807,9223372036854775807,-9223372036854775807,9223372036854775807]"),
            store.rows("UNWIND [9223372036854775807] AS x RETURN [x + 0, x - 1, -x, -x - 1, x * 1, x * -1, x / 1, x / -1, (x - 1) / 2 * 2 + 1]"),
        )
        assertEquals(listOf("[9223372030926249001,-9223372030926249001]"), store.rows("UNWIND [3037000499] AS x RETURN [x * x, -x * x]"))
        assertEquals(listOf("[-9223372036854775808,9223372036854775807,0]"), store.rows("UNWIND [-9223372036854775807] AS x RETURN [x - 1, abs(x), x % -1]"))
        assertEquals(listOf("0"), store.rows("UNWIND [-9223372036854775808] AS x RETURN x % -1"))
        // Stored, where a side may be an infinity: the least long by a stored 1 is itself.
        store.rows("CREATE (:T {w: -9223372036854775808, one: 1})")
        assertEquals(listOf("[-9223372036854775808,-9223372036854775808,-9223372036854775807,-9223372036854775808]"), store.rows("MATCH (n:T) RETURN [n.w * n.one, n.w / n.one, n.w + n.one, n.w * 1]"))
        // Floats, which SQLite writes to 17 digits, where Java writes the fewest that read back as the double.
        assertEquals(
            listOf(9.223372036854776e18, 1.8446744073709552e19, 9.223372036854776e18, -9.223372036854776e18),
            store.rows("UNWIND [9223372036854775807] AS x RETURN [x + 1.0, x * 2.0, 2 ^ 63, -1.0 * x - 1.0]").single().removeSurrounding("[", "]").split(",").map { it.toDouble() },
        )
        assertEquals(listOf("0"), store.rows("UNWIND [9223372036854775807] AS x RETURN CASE WHEN false THEN x + 1 ELSE 0 END"))
        assertEquals(listOf("[9223372036854775806,9223372036854775807]"), store.rows("UNWIND [9223372036854775807] AS x RETURN range(x - 1, x)"))
        assertEquals(emptyList(), store.rows("UNWIND [] AS x RETURN x + 9223372036854775807"))
        assertEquals(listOf("9223372036854775807"), store.rows("RETURN \$m + 0", mapOf("m" to Long.MAX_VALUE)))
    }

    @Test
    fun `integers written past a long's range are refused as the statement compiles, on every store`() {
        val refused = mapOf(
            "RETURN 9223372036854775807 + 1" to "9223372036854775807 + 1",
            "RETURN -9223372036854775808 - 1" to "-9223372036854775808 - 1",
            "RETURN 3037000500 * 3037000500" to "3037000500 * 3037000500",
            // In a long, -1 times the least long is the least long, which divided by -1 is the least long again, so the product
            // passes the check a product is otherwise told past the range by: it is told apart.
            "RETURN -1 * -9223372036854775808" to "-1 * -9223372036854775808",
            "RETURN -9223372036854775808 * -1" to "-9223372036854775808 * -1",
            "RETURN -9223372036854775808 / -1" to "-9223372036854775808 / -1",
            "RETURN -(-9223372036854775808)" to "-(-9223372036854775808)",
            "RETURN CASE WHEN false THEN 9223372036854775807 + 1 END" to "9223372036854775807 + 1",
        )
        for (compiler in compilers) refused.forEach { (cypher, worked) ->
            val message = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
            assertEquals("${SqliteCypherValues.LONG_OVERFLOW} $worked", message, cypher)
        }
    }

    @Test
    fun `integers given within the range, and a side known a float, are not tested`() {
        for (compiler in compilers) {
            for (cypher in listOf("RETURN 9223372036854775806 + 1", "RETURN -9223372036854775807 - 1", "RETURN -(9223372036854775807)", "UNWIND [1.5] AS x RETURN [x + 2.5, x * 2.0, -2.0 - x]")) {
                compiler.compile(cypher).sql.let { assertFalse(it.contains("9223372036854775807 THEN"), "${compiler::class.simpleName}: $cypher: $it") }
            }
            assertFalse(compiler.compile("RETURN \$a + \$b", mapOf("a" to 1L, "b" to 2L)).sql.contains("NOT BETWEEN"), "${compiler::class.simpleName}")
            // abs() of a float, or of an integer given but the least long; a quotient by an integer given but -1.
            for (cypher in listOf("UNWIND [1.5] AS x RETURN abs(x)", "RETURN abs(-7)", "UNWIND [1] AS x RETURN [x / 2, x / \$y, x / 0]")) {
                compiler.compile(cypher, mapOf("y" to 3L)).sql.let { assertFalse(it.contains(SqliteCypherValues.LONG_OVERFLOW.take(30)), "${compiler::class.simpleName}: $cypher: $it") }
            }
            // SQLite's + is its host's drivine_add, which fails of itself.
            assertTrue(compiler.compile("UNWIND [1] AS x RETURN x - 1").sql.contains(SqliteCypherValues.LONG_OVERFLOW.take(30)), "${compiler::class.simpleName}")
        }
    }

    @Test
    fun `a side the statement makes no number is not tested`() {
        // A text, a list or a temporal value written or made, or arithmetic of one, makes the result no integer: a text, a list,
        // a temporal value or null, or a failure of its own ([noNumber]).
        for (compiler in compilers) for (cypher in listOf(
            "MATCH (n:T) RETURN [n.a - duration('P1D'), n.a * duration('P1D'), (n.a + 'x') * n.b, -(n.a + [1])]",
            "MATCH (n:T) RETURN [n.a + date(), n.a + datetime.truncate('day', n.t), n.a * toString(n.b), n.a - labels(n)]",
        )) {
            compiler.compile(cypher).sql.let { assertFalse(it.contains(SqliteCypherValues.LONG_OVERFLOW.take(30)), "${compiler::class.simpleName}: $cypher: $it") }
        }
    }

    @Test
    fun `on Postgres a result of no scale, of two integers, fails past a long's range`() {
        val sql = PostgresCypherCompiler("g").compile("UNWIND [1] AS x RETURN [x - 1, -x, x * x, abs(x)]").sql
        val failure = "CAST(concat('${FailCode.ARITHMETIC_OVERFLOW(SqliteCypherValues.LONG_OVERFLOW).text.replace("'", "''")} ', "
        val x = "CASE WHEN jsonb_typeof(u1.item) = 'number' THEN CAST(u1.item #>> '{}' AS numeric) END"
        val zero = "CASE WHEN jsonb_typeof(CAST('0' AS jsonb)) = 'number' THEN CAST(CAST('0' AS jsonb) #>> '{}' AS numeric) END"
        // Each side within a long's range: one past it is a float whose fraction jsonb dropped.
        fun tested(r: String, vararg sides: String) = "CASE WHEN scale($r) = 0 AND ${sides.joinToString("") { "$it BETWEEN -9223372036854775808 AND 9223372036854775807 AND " }}$r NOT BETWEEN -9223372036854775808 AND 9223372036854775807 THEN $failure$r) AS integer) ELSE $r END"
        // A negation is taken from 0, exactly, and abs() is its own: a float has a scale, so only an integer's result is tested.
        assertContains(sql, "to_jsonb(${tested("($zero - $x)", zero, x)})")
        assertContains(sql, "to_jsonb(${tested("abs($x)", x)})")
        // Where either may be a float, the exact result, which the doubles' test doesn't take, is tested.
        val one = "CASE WHEN jsonb_typeof(CAST('1' AS jsonb)) = 'number' THEN CAST(CAST('1' AS jsonb) #>> '{}' AS numeric) END"
        assertContains(sql, "+ 0.0) ELSE ${tested("($x - $one)", x, one)} END")
        // Of two the statement makes integers, only the range.
        val sized = PostgresCypherCompiler("g").compile("UNWIND [[1]] AS l RETURN size(l) * 3").sql
        assertContains(sized, "CASE WHEN sh1.v1 NOT BETWEEN -9223372036854775808 AND 9223372036854775807 THEN ${failure}sh1.v1) AS integer) ELSE sh1.v1 END")
        assertFalse(sized.contains("scale("), sized)
        // Over an aggregate of its own projection, the result is tested where it is written, bound in no subquery, so the
        // aggregate is worked out where it was: count(*) + 1 is two integers, worked out exactly, with no double.
        val counted = PostgresCypherCompiler("g").compile("MATCH (n) RETURN count(*) + 1").sql
        assertContains(counted, " NOT BETWEEN -9223372036854775808 AND 9223372036854775807 THEN $failure")
        assertFalse(counted.contains("float8") || counted.contains("scale(") || counted.contains("sh1."), counted)
    }

    @Test
    fun `on Postgres a statement that may work out NaN or an infinity tests a long's range where a result is past a double's too`() {
        // Past a double's normal range the exact result is written as the double Java gives of it (pastRange), and that is what
        // is tested: an integer reaches it as it is, of no scale; an infinity and NaN, of none, and a double, of one, fail nothing.
        val cypher = "UNWIND [1] AS x RETURN [x - 1, x * x, \$f]"
        val finite = PostgresCypherCompiler("g").compile(cypher, mapOf("f" to 1.5))
        val nonFinite = PostgresCypherCompiler("g").compile(cypher, mapOf("f" to Double.NaN))
        assertFalse(finite.nonFinite)
        assertTrue(nonFinite.nonFinite && "'Infinity'::numeric" in nonFinite.sql, nonFinite.sql)
        fun tests(sql: String) = Regex(" NOT BETWEEN -9223372036854775808 AND 9223372036854775807 THEN ").findAll(sql).count()
        assertEquals(tests(finite.sql), tests(nonFinite.sql), nonFinite.sql)
        assertTrue(tests(nonFinite.sql) >= 2, nonFinite.sql)
    }

    @Test
    fun `on Oracle a NUMBER of two NUMBERs, which are integers, fails past a long's range`() {
        val sql = OracleCypherCompiler("g").compile("UNWIND [1] AS x RETURN [x - 1, abs(x)]").sql
        val failure = "TO_NUMBER('${FailCode.ARITHMETIC_OVERFLOW(SqliteCypherValues.LONG_OVERFLOW).text.replace("'", "''")} ' || "
        assertContains(sql, " NOT BETWEEN -9223372036854775808 AND 9223372036854775807 THEN $failure")
        // A double is worked out in doubles, as before, untested.
        assertContains(sql, "THEN JSON_SCALAR(ABS(JSON_VALUE(")
        val stored = OracleCypherCompiler("g").also { it.failStored = true }.compile("UNWIND [1] AS x RETURN x * 2").sql
        assertContains(stored, "THEN g_fail('${FailCode.ARITHMETIC_OVERFLOW(SqliteCypherValues.LONG_OVERFLOW).text.replace("'", "''")} ' || ")
    }

    @Test
    fun `on Oracle a result tested where it is written is put to the message in brackets`() {
        // Oracle's || binds as + and - do, left to right: `'…' || a + b` added b to the message, and failed with ORA-01722
        // ("unable to convert string value containing 'I'") in place of the message.
        val message = "g_fail('${FailCode.ARITHMETIC_OVERFLOW(SqliteCypherValues.LONG_OVERFLOW).text.replace("'", "''")} ' || "
        for (cypher in listOf(
            "UNWIND [9223372036854775807, 9223372036854775807] AS x CALL (x) { RETURN DISTINCT x + 1 AS j } RETURN j",
            "UNWIND [9223372036854775807] AS x RETURN x + 1 AS s, count(*) AS c",
            "UNWIND [9223372036854775807] AS x RETURN DISTINCT x - 1 AS s",
            "UNWIND [-9223372036854775808] AS x RETURN DISTINCT -x AS s",
        )) {
            val sql = OracleCypherCompiler("g").also { it.failStored = true }.compile(cypher).sql
            val failures = sql.split(message).drop(1)
            assertTrue(failures.isNotEmpty() && failures.all { it.startsWith("(") }, "$cypher\n$sql")
        }
        // Bound, the message reads the bound value's column.
        assertContains(OracleCypherCompiler("g").also { it.failStored = true }.compile("UNWIND [1] AS x RETURN x + 1").sql, "${message}sh")
    }

    @Test
    fun `on Oracle a result in a CALL's query is bound as outside one, and the SELECT that joins a CALL that compares rows is hinted`() {
        val message = "g_fail('${FailCode.ARITHMETIC_OVERFLOW(SqliteCypherValues.LONG_OVERFLOW).text.replace("'", "''")} ' || "
        val compiler = OracleCypherCompiler("g").also { it.failStored = true }
        fun bound(sql: String) = "${message}sh" in sql
        fun inline(sql: String) = "$message(" in sql
        // Bound beside a CALL's DISTINCT, the test read the row's values as null while Oracle merged the CALL's outer rows into
        // the SELECT that joins it; NO_MERGE keeps them apart (#835, #837), so it is bound there too, at any depth. Only an item
        // the rows are compared by is written inline, as outside a CALL (`i * 2` beside `DISTINCT i`).
        listOf(
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i, i * 2 AS k RETURN i AS j, k } RETURN i, j, k" to (0 to 1),
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH y * 2 AS k WITH DISTINCT k RETURN k } RETURN i, k" to (1 to 0),
            "UNWIND [1] AS i CALL (i) { CALL (i) { RETURN i + 1 AS k } WITH k * 2 AS m RETURN DISTINCT m } RETURN m - 1 AS n" to (3 to 0),
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { UNWIND [i, i] AS y WITH y + 1 AS k RETURN k } RETURN DISTINCT k } RETURN i, k" to (1 to 0),
            "UNWIND [9223372036854775807] AS i CALL (i) { CALL (i) { RETURN i AS k } WITH k * 2 AS m RETURN DISTINCT m } RETURN m" to (1 to 0),
            "UNWIND [4611686018427387904] AS i CALL (i) { UNWIND [i, i] AS y WITH y * 1 * 2 AS k WITH DISTINCT k RETURN k } RETURN i, k" to (2 to 0),
        ).forEach { (cypher, counts) ->
            val sql = compiler.compile(cypher).sql
            assertEquals(counts, (sql.split("${message}sh").size - 1) to (sql.split("$message(").size - 1), "$cypher\n$sql")
            assertTrue(Regex("""SELECT /\*\+ [^*]*NO_MERGE\(u1\)""").containsMatchIn(sql), "$cypher\n$sql")
        }
        // A CALL's query that compares no rows binds it as well, and its SELECT is not hinted: written inline beside an UNWIND
        // of the query's own, Oracle gave [null] for [6] (queries.yaml's "CALL imports only what it names", step 22).
        for (cypher in listOf(
            "UNWIND [1] AS i CALL { WITH * UNWIND [5] AS k WITH * RETURN i + k AS x } RETURN x",
            "UNWIND [1] AS i CALL (i) { UNWIND [5] AS k RETURN i + k AS x } RETURN x",
            "UNWIND [1] AS i CALL (i) { RETURN DISTINCT i + 1 AS j } RETURN j UNION ALL UNWIND [1] AS x RETURN x + 1 AS j",
        )) compiler.compile(cypher).sql.let { assertTrue(bound(it) && ("DISTINCT" in cypher) == inline(it), "$cypher\n$it") }
        compiler.compile("UNWIND [1] AS i CALL { WITH * UNWIND [5] AS k WITH * RETURN i + k AS x } RETURN x").sql.let { assertFalse("NO_MERGE(u" in it, it) }
    }

    @Test
    fun `a whole number past a long's range is a float, which fails nothing`() = SqliteStore().use { store ->
        // As a store holds one that no library wrote as a float: each reads it as one, as Neo4j holds no such integer.
        store.rows("CREATE (:T {b: \$b, one: 1})", mapOf("b" to java.math.BigInteger("10000000000000000000")))
        assertEquals(
            listOf("[10000000000000000001,10000000000000000001,1.0e+19,1.0e+19,-1.0e+19,1.0e+19,1.0e+19,20000000000000000000]"),
            store.rows("MATCH (n:T) RETURN [n.b + 1, 1 + n.b, n.b - 1, n.b * 1, -n.b, n.b / n.one, abs(n.b), n.b + n.b]"),
        )
        // On Postgres and Oracle, each test reads its sides within the range too.
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
            val sql = compiler.compile("MATCH (n:T) RETURN [n.b - n.one, n.b * n.one, -n.b, n.b / n.one, abs(n.b)]").sql
            val tests = Regex("NOT BETWEEN -9223372036854775808 AND 9223372036854775807").findAll(sql).count()
            val sides = Regex("(?<!NOT) BETWEEN -9223372036854775808 AND 9223372036854775807 AND ").findAll(sql).count()
            assertTrue(tests >= 5 && sides >= tests, "${compiler::class.simpleName}: $tests tests, $sides sides: $sql")
        }
    }

    @Test
    fun `an item rows are compared by holds no subquery its test added`() {
        // A DISTINCT's item, and a group's key: bound beside the DISTINCT of a CALL's query, Oracle read the row's values as
        // null; a key so bound was worked out first, and read of its group (OracleCalledDistinctTest, OracleSortTermApartTest).
        // A DISTINCT that keeps the order of its rows works its items out where it numbers them, and compares their columns.
        // Postgres groups a number by keys it works out first, where it binds them as before.
        for (compiler in compilers.filter { it !is PostgresCypherCompiler }) for (cypher in listOf(
            "MATCH (n:K) RETURN n.a + n.b AS s, count(*) AS c",
            "MATCH (n:K) RETURN DISTINCT n.a - n.b AS d ORDER BY d",
            "MATCH (n:K) RETURN n.a * 2 AS k, count(*) AS c ORDER BY k",
        )) {
            val sql = compiler.compile(cypher).sql
            // SQLite's + is its host's drivine_add, which fails of itself.
            assertTrue(SqliteCypherValues.LONG_OVERFLOW.take(30) in sql || "drivine_add(" in sql, "${compiler::class.simpleName}: $cypher")
            assertFalse(Regex("""\) sh\d+""").containsMatchIn(sql) || "DENSE_RANK" in sql, "${compiler::class.simpleName}: $cypher\n$sql")
        }
    }
}
