package org.drivine.cypher

import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.ArrayNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.sql.FailFunction
import org.drivine.cypher.store.ddl.OracleDdl
import org.drivine.cypher.store.ddl.OracleFunctionProbes
import org.drivine.cypher.store.ddl.PostgresDdl
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A refusal raised as a statement runs, on Postgres and Oracle, by the store's function of failure (`<graph>_fail`,
 * [FailFunction]) where the host opts in with `GraphOptions.failStored`, and by casting its message to a number, as before,
 * where it doesn't (liberation-data/drivine-cypher-spec#400, #706). The cast loses the message on Oracle, whose ORA-01722
 * names only the first character it couldn't convert, and Postgres names it inside its cast's error. The spec pins each such
 * step `error: true`; what the stores say of it is pinned by the libraries' store runs.
 */
class RunTimeRaiseTest {

    private val fail = FailFunction.name("g")

    /** A statement of each family a store refuses only as a row reaches the refusal, and the start of its message. */
    private val families = listOf(
        // Temporal arithmetic of kinds no stored function works out, on Oracle without it.
        "MATCH (n:T) CREATE (:U {d: n.d - n.e})" to "Temporal arithmetic",
        "MATCH (n:T) CREATE (:U {d: date(n.x)})" to "date()",
        "MATCH (n:T) WITH collect(n) AS l UNWIND ['a'] AS k RETURN l[k]" to "key of a list",
        "MATCH (n:T) DELETE n RETURN n.num" to "deleted node",
        // keys() of a value only the row tells is a number (#706).
        "MATCH (n:T) RETURN keys(collect(n.vn)[0])" to "keys()",
        // A truth value beside a number, as #400 found it, and in a relationship's properties matched ([failureOf], #399).
        "MATCH (n:DivP) WHERE n.i = 3 MERGE (n)-[r:DB {w: n.flag + 1}]->(n) RETURN r.w" to "truth value",
        "MATCH (n:A) MERGE (n)-[r:R {w: 1 / n.i}]->(n) RETURN r.w" to "failureOf",
    )

    private fun compiled(store: Store, cypher: String, failStored: Boolean): Compiled {
        val result = CypherCompiler.compile(store, GraphOptions("g", temporalArithmeticStored = false, failStored = failStored), cypher)
        assertTrue(result is Compiled, "$store, $cypher: $result")
        return result
    }

    /** What the store runs: on Postgres a statement that writes is a function of the session's, in the setup. */
    private fun Compiled.text() = (setup + sql).joinToString("\n")

    /** Postgres's failure as a cast, and as the function's call. */
    private val postgresCast = Regex("""CAST\(concat\('""")
    private val postgresCall = Regex("""\b${fail}\(concat\('""")

    @Test
    fun `without failStored, the default, each refusal is the cast it was`() {
        for ((cypher, family) in families) {
            for (store in listOf(Store.POSTGRES, Store.ORACLE)) {
                val default = CypherCompiler.compile(store, GraphOptions("g", temporalArithmeticStored = false), cypher) as Compiled
                val off = compiled(store, cypher, failStored = false)
                assertEquals(default, off, "$store, $family")
                assertFalse("$fail(" in off.text(), "$store, $family:\n${off.text()}")
            }
            // Postgres works out temporal arithmetic of a value read by its stored function, which fails by name itself.
            if (family != "Temporal arithmetic") assertTrue(postgresCast.containsMatchIn(compiled(Store.POSTGRES, cypher, false).text()), "Postgres, $family")
            assertTrue("TO_NUMBER('" in compiled(Store.ORACLE, cypher, false).text(), "Oracle, $family")
        }
    }

    @Test
    fun `with failStored, Postgres calls the store's function for each refusal, and casts none`() {
        for ((cypher, family) in families) {
            val off = compiled(Store.POSTGRES, cypher, false).text()
            val on = compiled(Store.POSTGRES, cypher, true).text()
            assertEquals(postgresCast.findAll(off).count(), postgresCall.findAll(on).count(), "$family:\n$on")
            assertFalse(postgresCast.containsMatchIn(on), "$family:\n$on")
            // Volatile, it is never worked out of constants, so it reads nothing of the row to keep a planner from it (#399).
            assertFalse("left(CAST(" in on, "$family:\n$on")
        }
    }

    /** [sql] with each subquery, `(SELECT …)`, as `(…)`: what is left of a condition is what an index could serve. */
    private fun outsideSubqueries(sql: String): String = buildString {
        var at = 0
        while (at < sql.length) {
            if (!sql.startsWith("(SELECT", at)) { append(sql[at++]); continue }
            var depth = 0
            var quoted = false
            do {
                when (sql[at]) {
                    '\'' -> quoted = !quoted
                    '(' -> if (!quoted) depth++
                    ')' -> if (!quoted) depth--
                }
                at++
            } while (depth > 0)
            append("(…)")
        }
    }

    @Test
    fun `with failStored, Postgres calls the store's function in no condition an index could serve`() {
        // Volatile, the call would keep a comparison that held it from an index: each is read in a subquery of its own, or out
        // of an earlier WITH's, which Postgres then plans on its own, and the comparison reads its column.
        // Postgres works out temporal arithmetic of a value read by its stored function, which fails by name itself.
        for (cypher in families.filter { it.second != "Temporal arithmetic" }.map { it.first } + listOf(
            "MATCH (a:A) MATCH (b:B {id: a.l[0]}) RETURN b",
            "MATCH (a:A) MATCH (b:B {d: date(a.s)}) RETURN b",
            "MATCH (a:A) WITH a.l[0] AS x MATCH (b:B {id: x}) RETURN b",
            "MATCH (a:A) WITH a, a.l[0] AS x WHERE a.id = 5 RETURN x",
            "MATCH (a:A) MERGE (b:B {id: a.i + 1}) RETURN b",
            "MATCH (a:A) MATCH (b:B {id: a.l[0]}) SET b.y = 1",
        )) {
            val on = compiled(Store.POSTGRES, cypher, true).text()
            assertTrue("$fail(" in on, "$cypher:\n$on")
            val conditions = on.lines().map(String::trim).filter { line -> listOf("WHERE ", "AND ", "OR ").any(line::startsWith) || " ON " in line }
            assertTrue(conditions.isNotEmpty(), cypher)
            for (condition in conditions) assertFalse("$fail(" in outsideSubqueries(condition), "$cypher:\n$condition")
        }
    }

    @Test
    fun `with failStored, Oracle calls the store's function where it read the message as a number, and says so`() {
        for ((cypher, family) in families) {
            val off = compiled(Store.ORACLE, cypher, false)
            val on = compiled(Store.ORACLE, cypher, true)
            // The same SQL, the store's function in place of each TO_NUMBER of a message.
            assertEquals(off.text(), on.text().replace("$fail(", "TO_NUMBER("), family)
            assertTrue("$fail('" in on.text(), "$family:\n${on.text()}")
            assertTrue(on.storedFunctions!!.fail, family)
            assertFalse(off.storedFunctions!!.fail, family)
        }
    }

    @Test
    fun `Oracle says it calls the store's function exactly where its SQL does`() {
        for (cypher in families.map { it.first } + listOf(
            "MATCH (n:T) RETURN n.x",
            "MATCH (n:T) CREATE (:U {d: n.d + 1})",
            "MATCH (n:T) CREATE (:U {d: n.d + n.flag})",
            "MATCH (n:T) CREATE (:U {d: date('2024-01-01') + n.x})",
        )) {
            for (temporalArithmeticStored in listOf(true, false)) {
                val on = CypherCompiler.compile(Store.ORACLE, GraphOptions("g", temporalArithmeticStored = temporalArithmeticStored, failStored = true), cypher) as Compiled
                assertEquals("$fail(" in on.sql, on.storedFunctions!!.fail, "$cypher, temporalArithmeticStored = $temporalArithmeticStored")
            }
        }
    }

    @Test
    fun `SQLite compiles alike either way`() {
        for ((cypher, family) in families) {
            val off = CypherCompiler.compile(Store.SQLITE, GraphOptions("g"), cypher)
            val on = CypherCompiler.compile(Store.SQLITE, GraphOptions("g", failStored = true), cypher)
            assertEquals(off, on, family)
            assertFalse("$fail(" in (on as Compiled).sql, family)
        }
    }

    @Test
    fun `the JSON entry takes failStored, false where left out, and says fail only where the statement calls it`() {
        val cypher = "MATCH (n:T) RETURN keys(collect(n.vn)[0])"
        fun answer(store: String, failStored: String?): ObjectNode {
            val flag = failStored?.let { ", \"failStored\": $it" } ?: ""
            return CypherJson.readTree(CompileJson.compile("{\"store\": \"$store\", \"graph\": {\"name\": \"g\"$flag}, \"cypher\": \"$cypher\"}")) as ObjectNode
        }
        for (store in listOf("postgres", "oracle")) {
            assertFalse("$fail(" in answer(store, null)["sql"]!!.textValue()!!, store)
            assertEquals(answer(store, null).toString(), answer(store, "false").toString(), store)
            assertTrue("$fail(" in answer(store, "true")["sql"]!!.textValue()!!, store)
        }
        assertNull(answer("oracle", null)["storedFunctions"]!!["fail"])
        assertEquals(true, answer("oracle", "true")["storedFunctions"]!!["fail"]!!.booleanValue())
        // A statement with no refusal calls none, with the flag.
        val none = CypherJson.readTree(CompileJson.compile("{\"store\": \"oracle\", \"graph\": {\"name\": \"g\", \"failStored\": true}, \"cypher\": \"RETURN 1\"}"))
        assertNull(none["storedFunctions"]!!["fail"])
    }

    @Test
    fun `failStored is true or false in a request's graph, and a fragment says fail as a statement does`() {
        assertEquals(
            "{\"error\":\"A request's graph gives failStored as true or false.\"}",
            CompileJson.compile("{\"store\": \"oracle\", \"graph\": {\"name\": \"g\", \"failStored\": \"true\"}, \"cypher\": \"RETURN 1\"}"),
        )
        assertEquals(
            CompileJson.compile("{\"store\": \"oracle\", \"graph\": {\"name\": \"g\"}, \"cypher\": \"RETURN 1\"}"),
            CompileJson.compile("{\"store\": \"oracle\", \"graph\": {\"name\": \"g\", \"failStored\": null}, \"cypher\": \"RETURN 1\"}"),
        )
        fun ask(store: String, failStored: Boolean, value: String) = CypherJson.readTree(CompileJson.compile(
            "{\"store\": \"$store\", \"graph\": {\"name\": \"g\", \"temporalArithmeticStored\": false, \"failStored\": $failStored}, " +
                "\"fragment\": {\"value\": \"$value\", \"variables\": {\"n\": {\"node\": \"people_\"}}}}",
        ))
        fun on(value: String) = ask("oracle", true, value)
        // A fragment holds a refusal as it runs on Oracle, in its temporal arithmetic: Postgres's stored temporal arithmetic
        // raises its refusal by name itself, and no other form the fragment API takes fails as it runs there.
        val value = "n.a - n.b"
        val off = ask("oracle", false, value)
        assertTrue((on(value)["terms"] as ArrayNode).any { "$fail(" in it.textValue()!! }, "${on(value)}")
        assertFalse((off["terms"] as ArrayNode).any { "$fail(" in it.textValue()!! }, "$off")
        assertNull(off["storedFunctions"]?.get("fail"), "$off")
        assertEquals(true, on(value)["storedFunctions"]!!["fail"]!!.booleanValue())
        assertNull(on("n.a")["storedFunctions"]!!["fail"])
    }

    @Test
    fun `each store makes the function, Postgres's volatile, and the layout stays drivine 18`() {
        val postgres = PostgresDdl("g")
        val made = FailFunction.postgres("g")
        assertTrue(made.startsWith("CREATE OR REPLACE FUNCTION g_fail(p text) RETURNS integer LANGUAGE plpgsql VOLATILE PARALLEL SAFE AS '"), made)
        assertFalse("IMMUTABLE" in made || "STABLE" in made, made)
        assertTrue("RAISE EXCEPTION ''%'', p USING ERRCODE = ''22000'';" in made, made)
        // Apart from the version's DDL, so a store made at drivine:18 gains it, where the session finds none.
        assertEquals("drivine:18", PostgresDdl.VERSION)
        assertTrue(postgres.ddl.none { "g_fail" in it })
        val ensuring = postgres.ensuring
        val at = ensuring.indexOf("IF to_regprocedure('g_fail(text)') IS NULL THEN")
        assertTrue(at > ensuring.indexOf("COMMENT ON TABLE g_node IS 'drivine:18'"), ensuring.takeLast(1500))
        val inBlock = ensuring.substring(at).lines().map(String::trim).dropWhile { !it.startsWith("CREATE OR REPLACE FUNCTION g_fail(") }
        assertEquals("$made;".lines().map(String::trim), inBlock.take(made.lines().size))
        // Made under the graph's lock, as the DDL is, looked for again once held, and left unmade where the session may not
        // make a function or may not write.
        val failing = ensuring.substring(at).lines().map(String::trim)
        assertEquals(
            listOf("PERFORM pg_advisory_xact_lock(hashtext('drivine:g'));", "IF to_regprocedure('g_fail(text)') IS NULL THEN", "BEGIN"),
            failing.subList(1, 4),
        )
        assertEquals(
            listOf("EXCEPTION WHEN insufficient_privilege OR read_only_sql_transaction THEN", "NULL;", "END;", "END IF;", "END IF;", "END"),
            failing.drop(3 + made.lines().size + 1).take(6),
        )

        val oracle = OracleDdl("g")
        val function = oracle.functions.single { it.startsWith("CREATE OR REPLACE FUNCTION g_fail(") }
        assertTrue(function.startsWith("CREATE OR REPLACE FUNCTION g_fail(p VARCHAR2) RETURN NUMBER IS -- drivine:${oracle.versions.getValue("g_fail")}"), function)
        assertTrue("RAISE_APPLICATION_ERROR(${FailFunction.ORACLE_ERROR}, SUBSTRB(p, 1, ${FailFunction.ORACLE_MESSAGE_BYTES}));" in function, function)
        assertEquals(-20419, FailFunction.ORACLE_ERROR)
        assertTrue(FailFunction.ORACLE_MESSAGE_BYTES <= 2048)
        assertTrue("o.object_name = 'G_FAIL'" in oracle.ensuring)
        // A session finds whether it may call it by calling it with null, which gives null.
        assertEquals(mapOf("g_fail" to "SELECT g_fail(NULL) FROM DUAL"), OracleFunctionProbes.functions("g").getValue("failStored"))
    }
}
