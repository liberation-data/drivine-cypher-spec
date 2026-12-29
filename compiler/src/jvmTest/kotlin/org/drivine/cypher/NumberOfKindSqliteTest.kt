package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.SqliteFunctions
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#1010: a function of numbers, `abs()`, `sign()`, `round()`, `ceil()`, `floor()`, `sqrt()`,
 * `exp()`, `log()`, `log10()`, the trigonometric functions, `atan2()`, `degrees()`, `radians()` and `isNaN()`, given a text, a
 * truth value, a list, a map or a temporal value as the row reads it, fails in what a statement that only reads returns, as
 * Neo4j 2026.11.0 fails it (22N38), where the SQL stores gave null; within a predicate of such a statement it is null, as
 * before (#1004's rule (B), #453), and a statement that writes fails as before (#607). What each gives is the spec's
 * (writes.yaml, number-functions/gen.py): this runs SQLite's steps, the failures by name, and reads what each store compiles
 * for where a test is and isn't written.
 */
class NumberOfKindSqliteTest {

    private val writes = CypherSpec.load("writes.yaml")
    private val json = ObjectMapper()

    private fun value(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isIntegralNumber -> node.longValue()
        node.isNumber -> node.doubleValue()
        node.isTextual -> node.asText()
        node.isBoolean -> node.booleanValue()
        node.isArray -> node.map { value(it) }
        // SQLite's NaN, which its JSON holds as no number.
        node.isObject && node.size() == 1 && node.has("\$numberDouble") -> node.get("\$numberDouble").asText().toDouble()
        else -> json.treeToValue(node, Any::class.java)
    }

    private fun rows(table: List<List<String>>): List<Any?> = table.map { row -> row.map { value(json.readTree(it)) }.let { if (it.size == 1) it[0] else it } }

    /** A store with `drivine_math`, which the module doesn't implement, as drivine4j's `SqliteMathFunction` gives it. */
    private fun store() = SqliteStore().also { store ->
        store.register(SqliteFunctions.MATH, object : org.sqlite.Function() {
            override fun xFunc() {
                val name = value_text(0)!!
                val numbers = (1 until args()).map { if (value_type(it) == org.sqlite.core.Codes.SQLITE_NULL) return result() else value_double(it) }
                val x = numbers[0]
                val value: Double = MATH.getValue(name)(x, numbers.getOrElse(1) { 0.0 })
                if (!value.isFinite()) throw java.sql.SQLException("$name() of $numbers is $value, which JSON holds no value for")
                result(value)
            }
        }, -1)
    }

    private val MATH: Map<String, (Double, Double) -> Double> = mapOf(
        "exp" to { x, _ -> Math.exp(x) }, "log" to { x, _ -> Math.log(x) }, "log10" to { x, _ -> Math.log10(x) }, "sqrt" to { x, _ -> Math.sqrt(x) },
        "sin" to { x, _ -> Math.sin(x) }, "cos" to { x, _ -> Math.cos(x) }, "tan" to { x, _ -> Math.tan(x) }, "asin" to { x, _ -> Math.asin(x) },
        "acos" to { x, _ -> Math.acos(x) }, "atan" to { x, _ -> Math.atan(x) }, "atan2" to { y, x -> Math.atan2(y, x) },
        "degrees" to { x, _ -> Math.toDegrees(x) }, "radians" to { x, _ -> Math.toRadians(x) },
        "cot" to { x, _ -> 1 / Math.tan(x) }, "haversin" to { x, _ -> (1 - Math.cos(x)) / 2 },
    )

    @Test
    fun `the generated cases of each function of numbers' argument of each kind give their rows on SQLite`() {
        // number-functions/gen.py's two cases, from Neo4j 2026.11.0's answers: a step for the SQL stores where they differ.
        val generated = writes.cases.filter { it.name.startsWith("Each function of numbers' argument of each kind") }
        assertEquals(2, generated.size)
        val failures = mutableListOf<Pair<String, String>>()
        store().use { store ->
            writes.copy(cases = generated).tests("sqlite", before = { store.rows("MATCH (n) DETACH DELETE n") }) { step ->
                runCatching { rows(store.table(step.cypher, step.parameters)) }.onFailure { failures += step.cypher to it.message.orEmpty() }.getOrThrow()
            }.forEach { it.executable.execute() }
        }
        // Each failure of a value of another kind names the function, what it takes and the kind the row read.
        val named = Regex("""\w+\(\) takes (a number|numbers), not a (text|truth value|list), as in Neo4j\.""")
        val ofKind = failures.filter { (cypher, _) -> listOf("n.s", "n.b", "n.l", "n.ls", "'x'][1]", "true][1]", "[1]][1]").any { it in cypher } && "RETURN" in cypher && "WHERE" !in cypher }
        assertTrue(ofKind.isNotEmpty())
        ofKind.forEach { (cypher, message) -> assertTrue(named.containsMatchIn(message) || "Type mismatch" in message || "takes a number for its precision" in message, "$cypher: $message") }
    }

    private val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))

    private fun sql(compiler: org.drivine.cypher.sql.SqlCypherCompiler, cypher: String, parameters: Map<String, Any?> = emptyMap()) =
        compiler.compile(cypher, parameters).sql.replace("''", "'")

    private val calls = listOf(
        "abs(X)" to "abs() takes a number", "sign(X)" to "sign() takes a number", "round(X)" to "round() takes a number",
        "round(X, 1)" to "round() takes a number", "round(X, 1, 'HALF_UP')" to "round() takes a number", "ceil(X)" to "ceil() takes a number",
        "floor(X)" to "floor() takes a number", "sqrt(X)" to "sqrt() takes a number", "exp(X)" to "exp() takes a number", "log(X)" to "log() takes a number",
        "log10(X)" to "log10() takes a number", "sin(X)" to "sin() takes a number", "cos(X)" to "cos() takes a number", "tan(X)" to "tan() takes a number",
        "asin(X)" to "asin() takes a number", "acos(X)" to "acos() takes a number", "atan(X)" to "atan() takes a number", "atan2(X, 1)" to "atan2() takes numbers",
        "atan2(1, X)" to "atan2() takes numbers", "degrees(X)" to "degrees() takes a number", "radians(X)" to "radians() takes a number",
        "isNaN(X)" to "isNaN() takes a number", "cot(X)" to "cot() takes a number", "haversin(X)" to "haversin() takes a number",
    )

    @Test
    fun `a number whose kind only the row tells is tested in what a read returns, on every store, by each function, and not within a predicate`() {
        compilers.forEach { compiler ->
            calls.forEach { (call, message) ->
                val f = call.replace("X", "n.v")
                for (cypher in listOf("MATCH (n:A) RETURN $f", "MATCH (n:A) WITH $f AS u WHERE u IS NULL RETURN u", "MATCH (n:A) RETURN n ORDER BY $f")) {
                    assertTrue(message in sql(compiler, cypher), "${compiler::class.simpleName}: $cypher: ${sql(compiler, cypher)}")
                }
                for (cypher in listOf(
                    "MATCH (n:A) WHERE $f IS NULL RETURN n", "MATCH (n:A) WITH n WHERE $f > 0 RETURN n", "MATCH (n:A) RETURN [x IN n.l WHERE ${call.replace("X", "x")} > 0]",
                    "MATCH (n:A) RETURN any(x IN n.l WHERE ${call.replace("X", "x")} > 0)", "MATCH (n:A) WHERE EXISTS { MATCH (m:A) WHERE ${call.replace("X", "m.v")} > 0 } RETURN n",
                    "MATCH (n:A) MATCH (m:A {v: $f}) RETURN m",
                )) {
                    assertTrue("takes a number" !in sql(compiler, cypher) && "takes numbers" !in sql(compiler, cypher), "${compiler::class.simpleName}: $cypher: ${sql(compiler, cypher)}")
                }
            }
        }
    }

    @Test
    fun `a number the statement makes or knows is read with no test`() {
        val untested = listOf(
            "MATCH (n:A) RETURN abs(-n.v)", "MATCH (n:A) RETURN abs(n.v % 2)", "MATCH (n:A) RETURN sqrt(abs(n.v))", "MATCH (n:A) RETURN abs(size(n.l))",
            "MATCH (n:A) RETURN abs(\$p)", "MATCH (n:A) RETURN round(\$p, 2)", "UNWIND [1, 2.5] AS x RETURN abs(x)",
        )
        compilers.forEach { compiler ->
            untested.forEach { cypher ->
                val sql = sql(compiler, cypher, mapOf("p" to 1.5))
                // sqrt(abs(n.v)) tests abs()'s argument alone.
                val tests = Regex("takes (a number|numbers), not a").findAll(sql).count()
                assertTrue(tests == 0 || cypher.startsWith("MATCH (n:A) RETURN sqrt(abs") && "sqrt() takes" !in sql, "${compiler::class.simpleName}: $cypher: $sql")
            }
        }
    }

    @Test
    fun `the test is one more branch of the reader of a number, after its test of a number, so a number row reads what it read before`() {
        val branch = mapOf(
            SqliteCypherCompiler("g") to Regex("""IN \('integer', 'real'\) THEN .{1,40}? ->> '\$' WHEN json_type\(.{1,40}?\) <> 'null' THEN drivine_fail\('abs\(\) takes a number, not a '"""),
            PostgresCypherCompiler("g") to Regex("""= 'number' THEN CAST\(.{1,40}? #>> '\{\}' AS numeric\) WHEN jsonb_typeof\(.{1,40}?\) <> 'null' THEN CAST\(CAST\(concat\('abs\(\) takes a number, not a '"""),
            OracleCypherCompiler("g") to Regex("""= 'number' THEN JSON_VALUE\(.{1,40}? RETURNING NUMBER\) WHEN JSON_VALUE\(.{1,40}?\) <> 'null' THEN TO_NUMBER\('abs\(\) takes a number, not a '"""),
        )
        branch.forEach { (compiler, form) -> assertTrue(form.containsMatchIn(sql(compiler, "MATCH (n:A) RETURN abs(n.v)")), "${compiler::class.simpleName}: ${sql(compiler, "MATCH (n:A) RETURN abs(n.v)")}") }
        // No test around the call: the function's SQL starts as it did, with no CASE on the argument's kind before it.
        mapOf(
            SqliteCypherCompiler("g") to "SELECT NULLIF(json_quote(CASE WHEN json_type((n1.props -> '$.\"v\"')) = 'integer' AND",
            PostgresCypherCompiler("g") to "SELECT to_jsonb((SELECT CASE WHEN scale(sh1.v1) = 0 AND",
            OracleCypherCompiler("g") to "SELECT CASE WHEN JSON_VALUE(n1.props, '$.v.type()') = 'double' THEN JSON_SCALAR(ABS(",
        ).forEach { (compiler, start) -> assertTrue(start in sql(compiler, "MATCH (n:A) RETURN abs(n.v)"), "${compiler::class.simpleName}: ${sql(compiler, "MATCH (n:A) RETURN abs(n.v)")}") }
    }

    @Test
    fun `a function of numbers nested in another's argument beside a tested one is written out once, not again in each test`() {
        // Each long argument a tested one's test reads is bound once, as a function of texts binds them (#1004); on Oracle it isn't
        // read by the tests at all. Written out at each test, atan2() five deep was 5 MB of SQL on Oracle and SQLite.
        fun nested(depth: Int, f: (String, String) -> String) = (1..depth).fold("n.z") { inner, i -> f("n.a$i", inner) }
        val shapes = listOf<(String, String) -> String>({ x, e -> "atan2($x, $e)" }, { x, e -> "atan2($e, $x)" }, { x, e -> "round($x, toInteger($e))" })
        compilers.forEach { compiler ->
            // On Oracle round()'s precision, read as its own, doubles at each level of a round() of a round() already, before #1010.
            shapes.take(if (compiler is OracleCypherCompiler) 2 else 3).forEach { shape ->
                val (two, five) = listOf(2, 5).map { sql(compiler, "MATCH (n:A) RETURN ${nested(it, shape)}").length }
                assertTrue(five < 3 * two, "${compiler::class.simpleName}: ${nested(5, shape)}: $two then $five")
            }
        }
    }

    @Test
    fun `in a statement that writes, the test is the statement's, before it writes, and no reader fails`() {
        compilers.forEach { compiler ->
            calls.forEach { (call, message) ->
                val sql = sql(compiler, "MATCH (n:A) SET n.u = ${call.replace("X", "n.v")}")
                assertTrue(message !in sql, "${compiler::class.simpleName}: $sql")
                assertTrue("IN ('string', 'array', 'boolean') OR" in sql, "${compiler::class.simpleName}: $sql")
            }
        }
    }

    @Test
    fun `on SQLite, a value of another kind fails returned and is null within a predicate, beside a null it is null, and a number is read as before`() {
        store().use { store ->
            store.rows("CREATE (:P {name: 'abc', num: 4, f: 0.25, flag: true, list: [1], d: date('2020-01-02')})")
            fun failure(cypher: String) = runCatching { store.rows(cypher) }.exceptionOrNull()?.message.orEmpty()
            val wrong = mapOf("n.name" to "text", "n.flag" to "truth value", "n.list" to "list", "n.d" to "temporal value", "[n, {k: 1}][1]" to "map", "[n, 'x'][1]" to "text")
            for ((call, message) in calls) for ((x, kind) in wrong) {
                val f = call.replace("X", x)
                val failed = message.substringBefore(" takes") + " takes " + message.substringAfter("takes ") + ", not a $kind, as in Neo4j."
                for (cypher in listOf("MATCH (n:P) RETURN $f", "MATCH (n:P) RETURN n.name ORDER BY $f", "MATCH (n:P) WITH $f AS u WHERE u IS NULL RETURN u")) {
                    assertTrue(failed in failure(cypher), "$cypher: ${failure(cypher)}")
                }
                // Within a predicate of a read, null, as before (#453).
                assertEquals(listOf("\"abc\""), store.rows("MATCH (n:P) WHERE $f IS NULL RETURN n.name"), f)
                assertEquals(listOf("[1]"), store.rows("MATCH (n:P) RETURN [y IN [1] WHERE $f IS NULL]"), f)
                assertEquals(listOf("true"), store.rows("MATCH (n:P) RETURN EXISTS { MATCH (m:P) WHERE ${call.replace("X", x.replace("n.", "m.").replace("[n,", "[m,"))} IS NULL }"), f)
                // In a statement that writes, the statement's test fails it, before it writes anything (#607).
                assertTrue(failure("MATCH (n:P) SET n.w = $f").isNotEmpty(), "SET: $f")
            }
            // An item unwound from a list of values of several kinds, which Neo4j types as any value: as a property's.
            assertTrue("abs() takes a number, not a text, as in Neo4j." in failure("UNWIND [1, 'a'] AS x RETURN abs(x)"), failure("UNWIND [1, 'a'] AS x RETURN abs(x)"))
            assertEquals(listOf("1"), store.rows("UNWIND [1, 'a'] AS x WITH x WHERE abs(x) IS NOT NULL RETURN x"))
            // Beside a null argument, null, as Neo4j gives it; a missing value is null.
            assertEquals(listOf("[null,null,null,null,null]"), store.rows("MATCH (n:P) RETURN [abs(n.missing), round(n.name, n.missing), round(n.name, n.missing, 'HALF_UP'), atan2(n.name, n.missing), atan2(n.missing, n.flag)]"))
            // Beside a long one, bound before the tests read it, too; and beside a long one that is not null, it fails.
            assertEquals(listOf("[null,null,null]"), store.rows("MATCH (n:P) RETURN [atan2(n.name, atan2(n.missing, n.f)), atan2(atan2(n.f, n.missing), n.flag), round(n.list, toInteger(n.missing))]"))
            assertTrue("atan2() takes numbers, not a text, as in Neo4j." in failure("MATCH (n:P) RETURN atan2(n.name, atan2(n.num, n.f))"))
            // A number is read as before.
            assertEquals(listOf("[4,1,4.0,0.25,4.0,0.0,2.0,false]"), store.rows("MATCH (n:P) RETURN [abs(n.num), sign(n.num), round(n.num), round(n.f, 2), ceil(n.num), floor(n.f), sqrt(n.num), isNaN(n.num)]"))
            assertEquals(listOf("[]"), store.rows("MATCH (n:P) RETURN collect(n.w)"))
        }
    }

    @Test
    fun `on SQLite, a long argument bound beside a tested one gives each row its own answer, wherever the function is read`() {
        store().use { store ->
            // n.y is null on the second row alone, and n.s a text on the first two.
            store.rows("CREATE (:P {k: 1, a: 0.5, y: 1, z: 2, s: 'abc'}), (:P {k: 2, a: 0.5, z: 2, s: 'abc'}), (:P {k: 3, a: 0.5, y: 1, z: 2})")
            val r = Math.atan2(0.5, Math.atan2(1.0, 2.0))
            fun of(cypher: String) = rows(store.table(cypher))
            val f = "atan2(n.a, atan2(n.y, n.z))"
            assertEquals(listOf(listOf(1L, r, r, 0.5), listOf(2L, null, null, null), listOf(3L, r, r, 0.5)), of("MATCH (n:P) RETURN n.k, $f, [x IN [n.a] | atan2(x, atan2(n.y, n.z))][0], round(n.a, toInteger(n.y)) ORDER BY n.k"))
            assertEquals(listOf(listOf(2 * r, listOf(r, r))), of("MATCH (n:P) RETURN sum($f), collect($f)"))
            assertEquals(listOf(r, null), of("MATCH (n:P) RETURN DISTINCT $f AS v ORDER BY v"))
            assertEquals(listOf(listOf(r, 2L), listOf(null, 1L)), of("MATCH (n:P) RETURN $f AS v, count(*) ORDER BY v"))
            assertEquals(listOf(1L, 3L, 2L), of("MATCH (n:P) RETURN n.k ORDER BY $f, n.k"))
            assertEquals(listOf(r, null, r), of("MATCH (n:P) CALL (n) { RETURN $f AS v } RETURN v ORDER BY n.k"))
            // A text beside the bound one is read only where the CASE reaches it: null there, beside a null.
            assertEquals(listOf(0L, null, 0L), of("MATCH (n:P) RETURN CASE WHEN n.k = 2 THEN atan2(n.s, atan2(n.y, n.z)) ELSE 0 END ORDER BY n.k"))
        }
    }
}
