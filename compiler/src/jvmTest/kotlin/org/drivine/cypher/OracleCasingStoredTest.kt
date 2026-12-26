package org.drivine.cypher

import org.drivine.DrivineInternalApi
import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.sql.OracleCasing
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.store.ddl.OracleDdl
import org.drivine.cypher.store.ddl.OracleFunctionProbes
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#919: `toLower()` and `toUpper()` on Oracle call the store's functions of casing,
 * `<graph>_lower`, `<graph>_lower_short`, `<graph>_upper` and `<graph>_upper_short`, where the session may call them
 * (`GraphOptions.casingStored`, true where left out), and write [OracleCasing]'s SQL out where it is read where it may not.
 * Written out, the casing of a key a statement groups by and orders by beside `count(*)` took Oracle past
 * `PGA_AGGREGATE_LIMIT` to parse (ORA-04036), as #774's sort term did, in queries.yaml's "Implicit grouping key" and "Order
 * by a key's expression beside an aggregate".
 */
@OptIn(DrivineInternalApi::class)
class OracleCasingStoredTest {

    private val names = OracleCypherCompiler.casingNames("g")

    /** The steps of queries.yaml that failed with ORA-04036 with the casing written out: each groups and orders by toUpper(). */
    private val heavy: List<CypherSpec.Step> = CypherSpec.load("queries.yaml").cases
        .filter { it.name in listOf("Implicit grouping key", "Order by a key's expression beside an aggregate") }
        .flatMap { it.steps }
        .filter { "toupper(" in it.cypher.lowercase() }

    private fun compiled(cypher: String, parameters: Map<String, Any?> = emptyMap(), stored: Boolean = true) =
        CypherCompiler.compile(Store.ORACLE, GraphOptions("g", casingStored = stored), cypher, parameters) as Compiled

    @Test
    fun `the steps Oracle took past its PGA to parse call the store's functions of casing, and write none of it out`() {
        assertEquals(4, heavy.size, heavy.joinToString { it.cypher })
        for (step in heavy) {
            val on = compiled(step.cypher, step.parameters)
            val off = compiled(step.cypher, step.parameters, stored = false)
            assertTrue("${names.upperShort}(" in on.sql && "${names.upper}(" in on.sql, on.sql)
            assertFalse(upperWrittenOut in on.sql, "the casing written out: ${step.cypher}")
            assertTrue(on.storedFunctions!!.casing, step.cypher)
            // Written out, each is some 25 KB, the casing three times over; calling the functions, about 8 KB, none of it.
            assertTrue(on.sql.length * 3 < off.sql.length, "${on.sql.length} against ${off.sql.length}: ${step.cypher}")
            assertTrue(on.sql.length < 10_000, "${on.sql.length}: ${step.cypher}")
            assertTrue(upperWrittenOut in off.sql, off.sql)
            assertFalse(names.all.any { "$it(" in off.sql }, off.sql)
            assertFalse(off.storedFunctions!!.casing, step.cypher)
            assertEquals(on.parameters, off.parameters)
        }
    }

    /** Of [OracleCasing.upper], a piece no other SQL writes: its test of the characters it replaces. */
    private val upperWrittenOut = OracleCasing.upper("t", clob = false).substringAfter("REGEXP_LIKE(t, ").substringBefore(")")

    @Test
    fun `a text is cased by the short function as a VARCHAR2 and by the CLOB's where that gives null, as written out`() {
        for ((cypher, short, long) in listOf(
            Triple("MATCH (n:Person) RETURN toLower(n.name) AS v", names.lowerShort, names.lower),
            Triple("MATCH (n:Person) RETURN toUpper(n.name) AS v", names.upperShort, names.upper),
            Triple("RETURN toUpper(\$p) AS v", names.upperShort, names.upper),
        )) {
            val on = compiled(cypher, mapOf("p" to "x")).sql
            val off = compiled(cypher, mapOf("p" to "x"), stored = false).sql
            // The same SQL around each, the call standing where the casing was: the VARCHAR2's first, the CLOB's after it.
            assertTrue(on.indexOf("$short(") in 0 until on.indexOf("$long("), on)
            val casing = if (short == names.lowerShort) OracleCasing::lower else OracleCasing::upper
            // Each call made the SQL it stands for, over the same text, gives the SQL written out.
            assertEquals(off, writtenOut(on, mapOf(short to { t -> casing(t, false) }, long to { t -> casing(t, true) })), cypher)
        }
    }

    /** [sql] with each call of a function of [bodies] made what its body gives over its argument. */
    private fun writtenOut(sql: String, bodies: Map<String, (String) -> String>): String {
        val out = StringBuilder()
        var at = 0
        while (true) {
            val (start, name) = bodies.keys.mapNotNull { name -> Regex("""\b${Regex.escape(name)}\(""").find(sql, at)?.let { it.range.first to name } }
                .minByOrNull { it.first } ?: break
            // The argument, to its parenthesis: parentheses in a quoted text aren't counted.
            var depth = 0
            var quoted = false
            var end = start + name.length
            while (true) {
                val c = sql[end]
                if (c == '\'') quoted = !quoted
                if (!quoted && c == '(') depth++
                if (!quoted && c == ')' && --depth == 0) break
                end++
            }
            out.append(sql, at, start).append(bodies.getValue(name)(sql.substring(start + name.length + 1, end)))
            at = end + 1
        }
        return out.append(sql.substring(at)).toString()
    }

    @Test
    fun `a statement with no toLower() or toUpper() is compiled alike either way, and says it calls none`() {
        for (cypher in listOf("MATCH (n:Person) RETURN n.name AS v", "RETURN trim(' a ') AS v")) {
            val on = compiled(cypher)
            assertEquals(compiled(cypher, stored = false), on)
            assertFalse(on.storedFunctions!!.casing)
        }
        // Postgres and SQLite are compiled alike either way.
        for (store in listOf(Store.POSTGRES, Store.SQLITE)) {
            val cypher = "MATCH (n:Person) RETURN toLower(n.name) AS l, toUpper(n.name) AS u"
            assertEquals(
                CypherCompiler.compile(store, GraphOptions("g"), cypher),
                CypherCompiler.compile(store, GraphOptions("g", casingStored = false), cypher),
            )
        }
    }

    @Test
    fun `the JSON entry reads casingStored, true where left out, and says a statement calls the functions`() {
        fun compile(graph: String) = CompileJson.compile("{\"store\": \"oracle\", \"graph\": $graph, \"cypher\": \"RETURN toLower(\$p) AS v\", \"parameters\": {\"p\": \"A\"}}")
        val stored = compile("{\"name\": \"g\"}")
        assertEquals(stored, compile("{\"name\": \"g\", \"casingStored\": true}"))
        assertEquals(stored, compile("{\"name\": \"g\", \"casingStored\": null}"))
        assertTrue("\"casing\":true}" in stored && "${names.lowerShort}(" in stored, stored)
        val without = compile("{\"name\": \"g\", \"casingStored\": false}")
        assertFalse("\"casing\"" in without || names.all.any { "$it(" in without }, without)
        assertEquals("{\"error\":\"A request's graph gives casingStored as true or false.\"}", compile("{\"name\": \"g\", \"casingStored\": \"false\"}"))
    }

    @Test
    fun `the probe calls each function of casing, and the store makes each, versioned by its body`() {
        val probes = OracleFunctionProbes.probes("g")
        assertEquals(
            "SELECT LENGTH(g_lower(TO_CLOB('A'))), g_lower_short('A'), LENGTH(g_upper(TO_CLOB('a'))), g_upper_short('a') FROM DUAL",
            probes.getValue("casingStored"),
        )
        assertEquals(names.all, OracleFunctionProbes.functions("g").getValue("casingStored").keys.toList())
        val ddl = OracleDdl("g")
        assertEquals(names, ddl.casing)
        for (name in names.all) {
            val made = ddl.functions.single { it.startsWith("CREATE OR REPLACE FUNCTION $name(") }
            assertTrue(made.substringBefore('\n').endsWith("-- drivine:${ddl.versions.getValue(name)}"), made)
            assertTrue("compile('${name.uppercase()}', " in ddl.ensuring, name)
        }
    }

    @Test
    fun `each function of casing is the module's casing over its argument, a CLOB or a VARCHAR2`() {
        val functions = OracleCypherCompiler.casingFunctions("g")
        assertEquals(names.all, functions.keys.toList())
        assertEquals(OracleCypherCompiler.lowerFunction("g"), functions.getValue(names.lower))
        for ((name, expected) in listOf(
            names.lower to Triple("CLOB", "CLOB", OracleCasing.lower("p_text", clob = true)),
            names.lowerShort to Triple("VARCHAR2", "VARCHAR2(32767)", OracleCasing.lower("p_text", clob = false)),
            names.upper to Triple("CLOB", "CLOB", OracleCasing.upper("p_text", clob = true)),
            names.upperShort to Triple("VARCHAR2", "VARCHAR2(32767)", OracleCasing.upper("p_text", clob = false)),
        )) {
            val (type, variable, body) = expected
            val text = functions.getValue(name)
            assertTrue(text.startsWith("FUNCTION $name(p_text $type) RETURN $type DETERMINISTIC IS\n    r $variable;\n"), text)
            // Its body is the casing over its argument, written in lines a space at a time.
            assertTrue("SELECT $body INTO r FROM DUAL;" in text.replace(Regex("\n +"), " "), text)
        }
    }

    @Test
    fun `a library's fill and write block lower a copy by the store's function where they may call it, else as it does`() {
        val ddl = OracleDdl("g")
        val value = "JSON_VALUE(n.props, '\$.email' RETURNING CLOB)"
        assertEquals("g_lower($value)", ddl.lowered(value, casingStored = true))
        assertEquals(OracleCasing.lower(value, clob = true), ddl.lowered(value, casingStored = false))
        assertEquals("v_lower := g_lower(v_text);", ddl.loweredInto("v_lower", "v_text", casingStored = true))
        val into = ddl.loweredInto("v_lower", "v_text", casingStored = false)
        assertEquals("SELECT ${OracleCasing.lower("v_text", clob = true)} INTO v_lower FROM DUAL;", into.replace(Regex("\n +"), " "))
        // The JSON entry answers the same, for TypeScript and Python.
        fun asked(lowering: String) = CompileJson.compile("{\"storeStatements\": {\"store\": \"oracle\", \"graph\": \"g\", \"lowering\": $lowering}}")
        fun answer(sql: String) = CypherJson.writeValueAsString(mapOf("lowering" to sql))
        assertEquals(answer("g_lower(x)"), asked("{\"value\": \"x\", \"casingStored\": true}"))
        assertEquals(answer(OracleCasing.lower("x", clob = true)), asked("{\"value\": \"x\", \"casingStored\": false}"))
        assertEquals(answer(into), asked("{\"value\": \"v_text\", \"casingStored\": false, \"into\": \"v_lower\"}"))
        assertTrue("\"error\"" in asked("{\"value\": \"x\"}"))
        assertTrue("\"error\"" in CompileJson.compile("{\"storeStatements\": {\"store\": \"postgres\", \"graph\": \"g\", \"lowering\": {\"value\": \"x\", \"casingStored\": true}}}"))
    }
}
