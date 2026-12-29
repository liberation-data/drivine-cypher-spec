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
 * liberation-data/drivine-cypher-spec#1004: a text function's text, `size()`'s and `reverse()`'s, and `replace()`'s and `split()`'s
 * other texts, that are a number, a float, a truth value or a list as the row reads it (no list where a list is taken), fail
 * there, as Neo4j 2026.11.0 fails them (22N38, 22G03), where the SQL stores gave null; and a count, or `round()`'s precision,
 * that is NaN reads as 0, where an infinity fails, and a precision of another kind fails where a number is rounded. What each gives is the spec's (writes.yaml): this runs SQLite's steps, the
 * failures by name, and reads what each store compiles for where a test is and isn't written.
 */
class TextOfKindSqliteTest {

    private val writes = CypherSpec.load("writes.yaml")
    private val case = writes.cases.single { it.name == "A text function's text, separator or replacement of a value of another kind, and a count that is NaN or an infinity" }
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

    /** A store with each library's own `drivine_split` and `drivine_reverse`, which the module doesn't implement, as Java gives them. */
    private fun store() = SqliteStore().also { store ->
        store.register(SqliteFunctions.SPLIT, object : org.sqlite.Function() {
            override fun xFunc() {
                val text = value_text(0) ?: return result()
                result(json.writeValueAsString(text.split(value_text(1) ?: return result())))
            }
        }, 2)
        store.register(SqliteFunctions.REVERSE, object : org.sqlite.Function() {
            override fun xFunc() = value_text(0)?.let { result(StringBuilder(it).reverse().toString()) } ?: result()
        }, 1)
    }

    /**
     * How a failure of a step reads: named by the function, what it takes and the kind the row read; a count past its range;
     * a kind refused as the statement is planned; or, in a statement that writes, as its test of the kinds it reads fails it.
     */
    private val named = Regex(
        """\w+\(\) takes (a text|texts|a text or a list), not a (number|truth value|list|map), as in Neo4j\.""" +
            """|\w+\(\) takes a (length|start) from 0 to 2147483647, as in Neo4j\.""" +
            """|\w+\(\) takes an integer for its (length|start), not a (truth value|list|text|node), as in Neo4j\.""" +
            """|round\(\) takes a number for its precision, not a truth value, as in Neo4j\.""" +
            """|A value is of a kind Neo4j fails the statement for""",
    )

    @Test
    fun `the spec's steps give Neo4j 2026_11's rows on SQLite, and fail by name where it fails`() {
        // Each failure as the step fails, its parameters as the spec gives them (`{$float: …}` the double it names).
        val failures = mutableListOf<Pair<String, String>>()
        store().use { store ->
            writes.copy(cases = listOf(case)).tests("sqlite", before = {}) { step ->
                runCatching { rows(store.table(step.cypher, step.parameters)) }.onFailure { failures += step.cypher to it.message.orEmpty() }.getOrThrow()
            }.forEach { it.executable.execute() }
        }
        failures.forEach { (cypher, message) -> assertTrue(named.containsMatchIn(message), "$cypher: $message") }
        assertEquals(case.steps.count { it.runsOn("sqlite") && it.error != null }, failures.size)
        assertEquals(85, failures.size)
    }

    @Test
    fun `the generated cases of each text function's argument of each kind give their rows on SQLite`() {
        // text-functions/gen.py's two cases, from Neo4j 2026.11.0's answers: a step for the SQL stores where they differ.
        val generated = writes.cases.filter { it.name.startsWith("Each text function's argument of each kind") }
        assertEquals(2, generated.size)
        store().use { store ->
            writes.copy(cases = generated).tests("sqlite", before = { store.rows("MATCH (n) DETACH DELETE n") }) { step ->
                rows(store.table(step.cypher, step.parameters))
            }.forEach { it.executable.execute() }
        }
    }

    private val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))

    private fun sql(compiler: org.drivine.cypher.sql.SqlCypherCompiler, cypher: String, parameters: Map<String, Any?> = emptyMap()) =
        compiler.compile(cypher, parameters).sql.replace("''", "'")

    @Test
    fun `a text whose kind only the row tells is tested on every store, in each function and at each text it takes`() {
        val tested = mapOf(
            "MATCH (n:A) RETURN trim(n.v)" to "trim() takes a text, not a",
            "MATCH (n:A) RETURN ltrim(n.v)" to "ltrim() takes a text, not a",
            "MATCH (n:A) RETURN toUpper(n.v)" to "toUpper() takes a text, not a",
            "MATCH (n:A) RETURN toLower(n.v)" to "toLower() takes a text, not a",
            "MATCH (n:A) RETURN substring(n.v, 1)" to "substring() takes a text, not a",
            "MATCH (n:A) RETURN left(n.v, 1)" to "left() takes a text, not a",
            "MATCH (n:A) RETURN replace('abc', 'a', n.v)" to "replace() takes texts, not a",
            "MATCH (n:A) RETURN split('a,b', n.v)" to "split() takes texts, not a",
            "MATCH (n:A) RETURN size(n.v)" to "size() takes a text or a list, not a",
            "MATCH (n:A) RETURN reverse(n.v)" to "reverse() takes a text or a list, not a",
            "MATCH (n:A) RETURN trim(n.name + 'x')" to "trim() takes a text, not a",
            "UNWIND [1, 'x'] AS x RETURN trim(x)" to "trim() takes a text, not a",
            "RETURN reverse({k: 1})" to "reverse() takes a text or a list, not a",
        )
        compilers.forEach { compiler ->
            tested.forEach { (cypher, message) ->
                assertTrue(message in sql(compiler, cypher), "${compiler::class.simpleName}: $cypher: ${sql(compiler, cypher)}")
            }
            assertTrue("trim() takes a text, not a" in sql(compiler, "RETURN trim(\$p)", mapOf("p" to 1.5)), "${compiler::class.simpleName}: a float given")
        }
    }

    @Test
    fun `a value of another kind beside a null argument is null, as Neo4j gives it, in a read and in a write`() {
        val beside = listOf(
            "replace(n.missing, n.num, 'x')", "replace(n.missing, 'a', n.num)", "replace('abc', n.missing, n.num)", "replace('abc', n.num, n.missing)",
            "replace(n.num, n.missing, 'x')", "replace(n.num, 'a', n.missing)", "replace(n.name, n.missing, n.num)", "split(n.missing, n.num)",
            "split(n.num, n.missing)", "split(n.name, n.missing)", "left(n.missing, n.name)", "left(n.num, n.missing)", "substring(n.missing, n.name)",
            "substring(n.num, n.missing)", "right(n.num, n.missing)", "substring(n.num, 0, n.missing)", "split(n.num, [n.missing][0])",
            "replace(replace(n.missing, 'a', 'b'), n.num, 'x')", "replace(n.num, replace(n.name, 'a', 'b'), replace(n.missing, 'a', 'b'))",
        )
        store().use { store ->
            store.rows("CREATE (:P {name: 'abc', num: 1})")
            beside.forEach { call -> assertEquals(listOf("null"), store.rows("MATCH (n:P) RETURN $call"), call) }
            beside.forEach { call -> assertEquals(listOf("null"), store.rows("MATCH (n:P) SET n.w = $call RETURN n.w"), "SET: $call") }
            // Beside a value that is not null, it fails as before.
            assertTrue(runCatching { store.rows("MATCH (n:P) RETURN replace(n.name, n.name, n.num)") }.exceptionOrNull()?.message.orEmpty().contains("replace() takes texts, not a number"))
            assertTrue(runCatching { store.rows("MATCH (n:P) RETURN replace(replace(n.name, 'a', 'b'), n.num, 'x')") }.exceptionOrNull()?.message.orEmpty().contains("replace() takes texts, not a number"))
            assertEquals(listOf(listOf("[\"abc\",null,1]")), store.table("MATCH (n:P) RETURN n.name, replace(n.num, replace(n.name, 'a', 'b'), replace(n.missing, 'a', 'b')), count(*)"))
            assertTrue(runCatching { store.rows("MATCH (n:P) RETURN left(n.num, n.num)") }.exceptionOrNull()?.message.orEmpty().contains("left() takes a text, not a number"))
            // Three deep in a write, where the test binds each level and the one above reads it there (#1004): a number beside
            // a level that is null is null, beside one that is not it fails, at any level, and texts are replaced as before.
            val deep = { s: String, a: String, top: String -> "replace(replace(replace($s, $a, 'b'), 'b', n.name), $top, 'x')" }
            assertTrue(" AS bad" in sql(SqliteCypherCompiler("g"), "MATCH (n:P) SET n.w = ${deep("n.name", "'a'", "n.num")}"), "the test binds its levels")
            listOf(deep("n.missing", "'a'", "n.num"), deep("n.name", "n.missing", "n.num"), deep("n.missing", "n.num", "'a'"), deep("n.name", "n.name", "n.missing")).forEach { call ->
                assertEquals(listOf("null"), store.rows("MATCH (n:P) SET n.w = $call RETURN n.w"), "SET: $call")
            }
            assertEquals(listOf("\"xbcxbcc\""), store.rows("MATCH (n:P) SET n.w = ${deep("n.name", "'a'", "'a'")} RETURN n.w"))
            listOf(deep("n.name", "'a'", "n.num"), deep("n.name", "n.num", "'a'"), deep("n.num", "'a'", "'a'"), "replace(n.name, n.num, ${deep("n.name", "'a'", "'a'")})").forEach { call ->
                val failed = runCatching { store.rows("MATCH (n:P) SET n.w = $call RETURN n.w") }.exceptionOrNull()?.message.orEmpty()
                assertTrue("A value is of a kind Neo4j fails the statement for" in failed, "SET: $call: $failed")
            }
            assertEquals(listOf("\"xbcxbcc\""), store.rows("MATCH (n:P) RETURN n.w"), "a statement that failed wrote nothing")
        }
        // The test of a text reads its siblings again, but a long one, a replace() nested, is bound once: n.a is read as often
        // nested three deep as alone, where each level wrote it out three times again. Not on Oracle, whose texts bind a property
        // beside a long value themselves (#370).
        val readOfA = Regex("""-> 'a'\)|\$\."a"""")
        listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g")).forEach { compiler ->
            val alone = readOfA.findAll(sql(compiler, "MATCH (n:A) RETURN replace(n.a, n.b, n.c)")).count()
            val nested = readOfA.findAll(sql(compiler, "MATCH (n:A) RETURN replace(replace(replace(n.a, n.b, n.c), n.d, n.e), n.f, n.g)")).count()
            assertEquals(alone, nested, "${compiler::class.simpleName}")
        }
    }

    @Test
    fun `a value the statement knows is a text, or a list where one is taken, is read with no test`() {
        val untested = listOf(
            "MATCH (n:A) RETURN trim(toString(n.v))", "MATCH (n:A) RETURN toUpper(trim(toString(n.v)))", "MATCH (n:A) RETURN trim(randomUUID())",
            "MATCH (n:A) RETURN trim('a' + 'b')", "MATCH (n:A) RETURN left(substring(toUpper(toString(n.v)), 1), 2)", "MATCH ()-[r]->() RETURN toLower(type(r))",
            "MATCH (n:A) WITH \$p AS s RETURN trim(s)", "MATCH (n:A) WITH \$p AS s RETURN trim(s + s + 'x')", "MATCH (n:A) RETURN trim(\$p)", "UNWIND ['a', 'b'] AS x RETURN trim(x)",
            "MATCH (n:A) RETURN [size(keys(n)), size(labels(n)), reverse(range(1, 3)), size(split('a,b', ',')), reverse([1, 2])]",
            "MATCH (n:A) RETURN size(collect(n.name))", "MATCH (n:A) RETURN split(toString(n.v), ',')",
        )
        compilers.forEach { compiler ->
            untested.forEach { cypher ->
                val sql = sql(compiler, cypher, mapOf("p" to "x"))
                assertTrue("takes a text" !in sql && "takes texts" !in sql, "${compiler::class.simpleName}: $cypher: $sql")
            }
        }
    }

    @Test
    fun `in a statement that writes, the test is the statement's, before it writes, and no reader fails`() {
        compilers.forEach { compiler ->
            val sql = sql(compiler, "MATCH (n:A) SET n.u = toUpper(n.v)")
            assertTrue("toUpper() takes a text, not a" !in sql, "${compiler::class.simpleName}: $sql")
            assertTrue("A value is of a kind Neo4j fails the statement for" in sql, "${compiler::class.simpleName}: $sql")
        }
    }

    @Test
    fun `the test is one more branch of the reader, after its read of a text, and each text is tested once, on Oracle too`() {
        // Not a test around the function's call, which cost up to half again over 200,000 nodes, where the branch cost nothing.
        val branch = Regex("= '(?:string|text)' THEN .{1,60}? WHEN .{1,60}? <> 'null' THEN [A-Za-z_(]*'toUpper\\(\\) takes a text, not a '")
        compilers.forEach { compiler ->
            for (cypher in listOf("MATCH (n:A) RETURN toUpper(n.name)", "MATCH (n:A) WITH toUpper(n.name) AS u WHERE u = 'X' RETURN u", "MATCH (n:A) RETURN n ORDER BY toUpper(n.name)")) {
                assertTrue(branch.containsMatchIn(sql(compiler, cypher)), "${compiler::class.simpleName}: $cypher: ${sql(compiler, cypher)}")
            }
            // Oracle's REPLACE reads the lengths first, in its guard, and its other reads of them carry no test.
            mapOf("MATCH (n:A) RETURN toUpper(n.a)" to 1, "MATCH (n:A) RETURN left(n.a, 1)" to 1, "MATCH (n:A) RETURN split(n.a, n.b)" to 2, "MATCH (n:A) RETURN replace(n.a, n.b, n.c)" to 3)
                .forEach { (cypher, tests) ->
                    val sql = sql(compiler, cypher)
                    assertEquals(tests, Regex("takes (a text|texts), not a").findAll(sql).count(), "${compiler::class.simpleName}: $cypher: $sql")
                }
        }
    }

    @Test
    fun `a value guarded by STARTS WITH the empty text is read only where it is a text, as the README says`() {
        store().use { store ->
            store.rows("CREATE (:P {name: 'abc', num: 1, list: [1, 2]})")
            val guarded = "[CASE WHEN n.num STARTS WITH '' THEN toUpper(n.num) END, CASE WHEN n.list STARTS WITH '' THEN toUpper(n.list) END, CASE WHEN n.name STARTS WITH '' THEN toUpper(n.name) END]"
            assertEquals(listOf("[null,null,\"ABC\"]"), store.rows("MATCH (n:P) RETURN $guarded"))
            assertEquals(emptyList(), store.rows("MATCH (n:P) WHERE CASE WHEN n.num STARTS WITH '' THEN toUpper(n.num) END = 'X' RETURN n.name"))
            assertEquals(listOf("null"), store.rows("MATCH (n:P) SET n.u = CASE WHEN n.num STARTS WITH '' THEN toUpper(n.num) END RETURN n.u"))
        }
    }

    @Test
    fun `a count that is NaN reads as 0 and one that is an infinity fails, on every store, by its name`() {
        compilers.forEach { compiler ->
            val sql = sql(compiler, "MATCH (n:A) RETURN left('abc', [n, 0.0/0.0][1])")
            assertTrue("left() takes a length from 0 to 2147483647, as in Neo4j." in sql, "${compiler::class.simpleName}: $sql")
        }
        // Oracle holds NaN and the infinities in what it stores, so it tests a count read from data for either.
        val oracle = sql(OracleCypherCompiler("g"), "MATCH (n:A) RETURN left('abc', n.c), round(1.5, n.p)")
        assertTrue("IS NAN" in oracle && "IS INFINITE" in oracle, oracle)
    }

    @Test
    fun `round()'s precision of another kind than a number fails where a number is rounded, and a null is null`() {
        compilers.forEach { compiler ->
            for (cypher in listOf("MATCH (n:A) RETURN round(1.5, n.p)", "MATCH (n:A) RETURN round(n.x, n.p, 'HALF_UP')")) {
                assertTrue("round() takes a number for its precision, not a" in sql(compiler, cypher), "${compiler::class.simpleName}: $cypher: ${sql(compiler, cypher)}")
            }
        }
        store().use { store ->
            store.rows("CREATE (:P {flag: true, s: 'x', list: [1], two: 2})")
            mapOf("n.flag" to "truth value", "n.s" to "text", "n.list" to "list", "[n, {k: 1}][1]" to "map", "[n, 1][0]" to "node").forEach { (precision, kind) ->
                for (call in listOf("round(1.5, $precision)", "round(1.25, $precision, 'HALF_UP')")) {
                    val failed = runCatching { store.rows("MATCH (n:P) RETURN $call") }.exceptionOrNull()?.message.orEmpty()
                    assertTrue("round() takes a number for its precision, not a $kind, as in Neo4j." in failed, "$call: $failed")
                }
            }
            // A null precision, or a null value beside a precision of another kind, is null; a number is rounded as before.
            assertEquals(listOf("[null,null,null,1.25,1.3]"), store.rows("MATCH (n:P) RETURN [round(1.5, n.missing), round(n.missing, n.flag), round(n.missing, n.s, 'HALF_UP'), round(1.25, n.two), round(1.25, 1.0 * n.two - 1)]"))
            // In a statement that writes, the statement's test of the kinds fails it first, as before (#607).
            val written = runCatching { store.rows("MATCH (n:P) SET n.w = round(1.5, n.flag)") }.exceptionOrNull()?.message.orEmpty()
            assertTrue("A value is of a kind Neo4j fails the statement for" in written || "take numbers, as in Neo4j, not" in written, written)
        }
    }

    @Test
    fun `a count read from data reads its kind once, and on Postgres a stored one is not tested for NaN, which jsonb holds none of`() {
        // One CASE on the count's kind, which reads its number and fails another kind: no test of its kind before it.
        val once = mapOf(
            SqliteCypherCompiler("g") to "CASE COALESCE(json_type((n1.props -> '$.\"k\"')), 'null') WHEN 'integer' THEN",
            PostgresCypherCompiler("g") to "CASE COALESCE(jsonb_typeof((n1.props -> 'k')), 'null') WHEN 'number' THEN",
            OracleCypherCompiler("g") to "CASE NVL(JSON_VALUE(n1.props, '$.k.type()'), 'null') WHEN 'number' THEN",
        )
        once.forEach { (compiler, read) ->
            for (cypher in listOf("MATCH (n:A) RETURN left(n.name, n.k)", "MATCH (n:A) WHERE left(n.name, n.k) = 'x' RETURN n", "MATCH (n:A) RETURN substring(n.name, n.k)")) {
                val sql = sql(compiler, cypher)
                assertTrue(read in sql && "<> 'number' AND NOT" !in sql, "${compiler::class.simpleName}: $cypher: $sql")
            }
        }
        // Bound once on Postgres, where the length's range is read three times.
        assertEquals(1, Regex("""TRUNC\(CAST\(\(n1\.props -> 'k'\)""").findAll(sql(PostgresCypherCompiler("g"), "MATCH (n:A) RETURN left(n.name, n.k)")).count())
        // Beside NaN given, Postgres tests a count for the number that stands for NaN where the statement works it out, not where it is stored.
        val nanTest = Regex("""= to_jsonb\(2e309 \+ 0\.5\)\) THEN 0 """)
        val nan = mapOf("p" to Double.NaN)
        val postgres = PostgresCypherCompiler("g")
        listOf(
            "MATCH (n:A) RETURN left(n.name, n.k), \$p", "MATCH (n:A) WITH n RETURN left(n.name, n.k), \$p", "MATCH ()-[r]->() RETURN left(r.name, r.k), \$p",
            "MATCH (n:A) RETURN substring(n.name, n.k, n.j), \$p", "MATCH (n:A) RETURN round(n.x, n.k), \$p", "MATCH (n:A) RETURN round(n.x, n.k, 'HALF_UP'), \$p",
        ).forEach { cypher -> assertTrue(!nanTest.containsMatchIn(sql(postgres, cypher, nan)), "$cypher: ${sql(postgres, cypher, nan)}") }
        listOf(
            "MATCH (n:A) RETURN left('abc', [n, 0.0/0.0][1]), \$p", "MATCH (n:A) RETURN left('abc', -n.k), \$p", "MATCH (n:A) RETURN left('abc', n.k + 1), \$p",
            "MATCH (n:A) RETURN left('abc', CASE WHEN n.j > 0 THEN n.k END), \$p", "MATCH (n:A) RETURN left('abc', coalesce(n.j, n.k)), \$p",
            "MATCH (n:A) RETURN left('abc', {k: n.k}.k), \$p", "MATCH (n:A) UNWIND [n.k] AS x RETURN left('abc', x), \$p", "MATCH (n:A) WITH n.k AS k RETURN left('abc', k), \$p",
            "MATCH (n:A) RETURN round(1.5, [n, 0.0/0.0][1]), \$p",
        ).forEach { cypher -> assertTrue(nanTest.containsMatchIn(sql(postgres, cypher, nan)), "$cypher: ${sql(postgres, cypher, nan)}") }
        // On SQLite, given NaN, which it writes as a map, a map is told from NaN, and a node from both.
        store().use { store ->
            store.rows("CREATE (:P {name: 'abc'})")
            mapOf("[n, {a: 1}][1]" to "not a map", "[n, 1][0]" to "not a node").forEach { (count, kind) ->
                val failed = runCatching { store.rows("MATCH (n:P) RETURN left('abc', $count), \$p", nan) }.exceptionOrNull()?.message.orEmpty()
                assertTrue("left() takes an integer for its length, $kind, as in Neo4j." in failed, "$count: $failed")
            }
            assertEquals(listOf("[\"\",\"ab\"]"), store.rows("MATCH (n:P) WITH n, \$p AS x RETURN [left('abc', [n, 0.0/0.0][1]), left('abc', [n, 2.5][1])]", nan))
        }
    }

    @Test
    fun `within a predicate of a statement that only reads, a value of another kind is null, as before, where the same call returned fails`() {
        // A WHERE's, a WITH's, an EXISTS { }'s, a comprehension's, a quantifier's and a pattern's properties: the reader as
        // before #1004, with no test, as SQL orders a predicate's conditions as it likes (#453).
        val predicates = listOf(
            "MATCH (n:A) WHERE toUpper(n.v) = 'X' RETURN n", "MATCH (n:A) WITH n WHERE trim(n.v) IS NULL RETURN n",
            "MATCH (n:A) WHERE EXISTS { MATCH (m:A) WHERE replace(m.v, 'a', m.w) IS NULL } RETURN n", "MATCH (n:A) RETURN [x IN n.l WHERE toLower(x) = 'a']",
            "MATCH (n:A) RETURN any(x IN n.l WHERE size(x) > 1)", "MATCH (n:A) RETURN none(x IN n.l WHERE reverse(x) = 'a')", "MATCH (n:A) MATCH (m:A {v: toUpper(n.w)}) RETURN m",
            "MATCH (n:A) WHERE left(n.v, 1) = 'a' AND substring(n.v, 1) = 'b' RETURN n", "MATCH (n:A) WHERE left('abc', n.p) = 'a' AND substring('abc', 0, n.q) = '' RETURN n",
        )
        compilers.forEach { compiler ->
            predicates.forEach { cypher ->
                val sql = sql(compiler, cypher)
                assertTrue("takes a text" !in sql && "takes texts" !in sql && "takes an integer" !in sql, "${compiler::class.simpleName}: $cypher: $sql")
            }
            // The same calls in what the statement returns are tested.
            val returned = sql(compiler, "MATCH (n:A) WHERE n.k = 1 RETURN toUpper(n.v), [x IN n.l | toLower(x)]")
            assertTrue("toUpper() takes a text, not a" in returned && "toLower() takes a text, not a" in returned, "${compiler::class.simpleName}: $returned")
        }
        store().use { store ->
            store.rows("CREATE (:P {name: 'abc', num: 1, flag: true, list: [1]})")
            store.rows("MATCH (n:P) SET n.inf = \$inf", mapOf("inf" to Double.POSITIVE_INFINITY))
            fun failure(cypher: String) = runCatching { store.rows(cypher) }.exceptionOrNull()?.message.orEmpty()
            val calls = mapOf(
                "toUpper(n.num)" to "toUpper() takes a text, not a number", "trim(n.list)" to "trim() takes a text, not a list",
                "replace('abc', 'a', n.num)" to "replace() takes texts, not a number", "size(n.flag)" to "size() takes a text or a list, not a truth value",
                "left('abc', n.inf)" to "left() takes a length from 0 to 2147483647", "round(1.5, n.flag)" to "round() takes a number for its precision, not a truth value",
                "round(1.5, n.inf)" to "round() takes a precision from 0 to 2147483647",
                // A count of another kind, #997's (#1004).
                "left('abc', n.flag)" to "left() takes an integer for its length, not a truth value",
                "substring(n.name, n.list)" to "substring() takes an integer for its start, not a list",
            )
            calls.forEach { (call, failed) ->
                assertEquals(listOf("\"abc\""), store.rows("MATCH (n:P) WHERE $call IS NULL RETURN n.name"), call)
                assertEquals(listOf("\"abc\""), store.rows("MATCH (n:P) WITH n WHERE $call IS NULL RETURN n.name"), call)
                assertEquals(listOf("true"), store.rows("MATCH (n:P) RETURN any(x IN [n] WHERE ${call.replace("n.", "x.")} IS NULL)"), call)
                assertEquals(listOf("[1]"), store.rows("MATCH (n:P) RETURN [x IN [1] WHERE $call IS NULL]"), call)
                assertEquals(listOf("true"), store.rows("MATCH (n:P) RETURN EXISTS { MATCH (m:P) WHERE ${call.replace("n.", "m.")} IS NULL }"), call)
                assertEquals(emptyList(), store.rows("MATCH (n:P) MATCH (m:P {name: $call}) RETURN m.name"), call)
                // Returned, ordered by, or a WITH's item a WHERE then reads, it fails, as in Neo4j.
                for (cypher in listOf("MATCH (n:P) RETURN $call", "MATCH (n:P) RETURN n.name ORDER BY $call", "MATCH (n:P) WITH $call AS u WHERE u IS NULL RETURN u")) {
                    assertTrue(failed in failure(cypher), "$cypher: ${failure(cypher)}")
                }
                // In a statement that writes, the WHERE fails it too, before it writes anything.
                assertTrue(failure("MATCH (n:P) WHERE $call IS NULL SET n.w = 1").isNotEmpty(), "SET: $call")
            }
            // A NaN count reads as 0 in a predicate too.
            assertEquals(listOf("\"abc\""), store.rows("MATCH (n:P) WHERE left('abc', [n, 0.0/0.0][1]) = '' RETURN n.name"))
            assertEquals(listOf("[]"), store.rows("MATCH (n:P) RETURN collect(n.w)"))
        }
    }
}
