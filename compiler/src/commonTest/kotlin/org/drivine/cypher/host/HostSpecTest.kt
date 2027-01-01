package org.drivine.cypher.host

import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.number.oracleFile
import org.drivine.cypher.number.target
import org.drivine.cypher.sql.Carried
import org.drivine.cypher.sql.FailCode
import org.drivine.cypher.sql.Failure
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The spec's host.yaml (as host.json, `./gradlew jvmOracle`), over the module's own host functions ([HostFunctions]), called
 * as SQLite calls them, on every target: each `function` step of a function the module implements gives its `result`, fails
 * with its `error`, or its values ascend. A function host.yaml calls that the module doesn't implement yet is in [PENDING], and [PENDING] holds
 * nothing else; each function the module implements has a step. A `read` step pins each library's row reader, not the
 * module's, a `key` step a temporal value's sort key, which `ValueLayoutTest` checks, and a `write` step a value as a store's
 * layout holds it, which `LayoutJsonTest` checks: each is passed over. A `failure` step's store error carries the code it says,
 * as [FailCode.of] reads it, and host.yaml's `failures` names each [FailCode] as the module does. The cases' `pairs` are checked by each library's runner (drivine4j's HostSpecTest), which
 * compiles them. The SQLite extension's check (check/extension-native.py) runs the same steps through SQL, on the
 * native library loaded in SQLite.
 */
class HostSpecTest {

    private companion object {
        /**
         * The keys of each kind of step, beside its optional `note`: a function's result, its failure, its order, a read,
         * a temporal value's sort key (`ValueLayoutTest` checks it, over `Temporals.key`), and a value written for a store or
         * refused (`LayoutJsonTest` checks it, over the JSON request `write`).
         */
        val SHAPES = setOf(
            setOf("function", "args", "result"), setOf("function", "args", "error"), setOf("function", "ascending"), setOf("read", "value"), setOf("key", "result"),
            setOf("write", "result"), setOf("write", "error"), setOf("failure", "code"), setOf("failure", "code", "neo4j"),
            setOf("refusal", "code"), setOf("refusal", "code", "neo4j"), setOf("refusal", "code", "message"), setOf("refusal", "code", "neo4j", "message"),
        )

        /** A `failure` step's keys: the store, what raised the error, and its text as the store's driver gives it. */
        val FAILURE = setOf("store", "carrier", "text")

        /** A `refusal` step's answer's keys: the refusal's message, and the failure it carries, where it carries one. */
        val REFUSAL = setOf(setOf("refusal"), setOf("refusal", "failure"))

        /** A `failures.native` entry's keys, beside its `note`, and those it may have too. */
        val NATIVE = setOf("store", "error", "code")
        val NATIVE_OPTIONAL = setOf("message", "neo4j")

        /** Drivine's functions, and `regexp`, which SQLite calls, as `regexp(pattern, text)`, for `text REGEXP pattern`. */
        val FUNCTION = Regex("drivine_[a-z0-9_]+|regexp")

        /** The functions host.yaml calls that are not yet ported from drivine4j (#108): a port takes its own out. All are ported now. */
        val PENDING = emptySet<String>()

        /**
         * The note of a step held until the store's timestamps keep nine digits (layout 2): it is run, and must fail, so
         * the hold comes off when it passes. Matched within the note, as check/extension-native.py matches it.
         */
        const val HELD = "drivine4j#421 (layout 2)"
    }

    private val spec: JsonNode = CypherJson.readTree(oracleFile("host.json"))

    private val cases: List<JsonNode> = spec["cases"]!!.toList()

    @Test
    fun `each function step of a function the module implements gives what host_yaml says`() {
        var steps = 0
        var reads = 0
        val held = mutableListOf<String>()
        for (case in cases) {
            for ((index, step) in case["steps"]!!.withIndex()) {
                val where = "${case["name"]!!.textValue()}, step ${index + 1}"
                val outcome = check(step, where)
                if (outcome == Outcome.RAN) steps++
                if (outcome == Outcome.READ) reads++
                if (outcome == Outcome.HELD) held += where
            }
        }
        println("HostSpecTest on $target: $steps function steps of ${HostFunctions.all.size} functions ran; $reads reads are each library's.")
        println("HostSpecTest on $target: held for layout 2, and failing as they should: ${held.joinToString("; ").ifEmpty { "none" }}.")
        assertTrue(steps > 0, "No function step ran")
    }

    @Test
    fun `host_yaml's failures name each code the module writes as it does and its patterns and context are the module's`() {
        val failures = spec["failures"]!!
        assertEquals(FailCode.PATTERN, failures["pattern"]!!.textValue())
        assertEquals(FailCode.CONTEXT, failures["context"]!!.textValue())
        assertEquals(FailCode.REFUSAL_PREFIX, failures["refusalPrefix"]!!.textValue())
        assertTrue(failures["excludes"]!!.textValue()!!.isNotBlank(), "failures.excludes")
        val codes = failures["codes"]!!.toList()
        assertEquals(FailCode.entries.map { it.code }, codes.map { it["code"]!!.textValue() }, "failures.codes, in the module's order")
        for ((entry, code) in FailCode.entries.zip(codes)) {
            assertEquals(entry.name, code["name"]!!.textValue(), entry.code)
            assertEquals(entry.gqlStatus, code["gqlStatus"]!!.textValue(), entry.code)
            assertEquals(entry.causes, code["causes"]!!.map { it.textValue() }, entry.code)
            assertEquals(entry.neo4j, code["neo4j"]!!.textValue(), entry.code)
            assertTrue(code["meaning"]!!.textValue()!!.isNotBlank(), entry.code)
        }
        val steps = cases.flatMap { case -> case["steps"]!!.filter { it.has("failure") } }
        assertTrue(steps.isNotEmpty(), "No failure step")
        val stores = mapOf("postgres" to Regex("[0-9A-Z]{5}"), "oracle" to Regex("ORA-[0-9]{5}"), "sqlite" to Regex("SQLITE_[A-Z_]+"))
        for (native in failures["native"]!!) {
            val where = "native ${native["error"]}"
            val keys = native.keys() - "note"
            assertTrue(keys.containsAll(NATIVE) && (keys - NATIVE).all { it in NATIVE_OPTIONAL }, "$where: ${native.keys()}")
            val code = assertNotNull(FailCode.entries.singleOrNull { it.code == native["code"]!!.textValue() }, where)
            val store = native["store"]!!.textValue()!!
            for (error in native["error"]!!.textValue()!!.split(' ')) assertTrue(stores.getValue(store).matches(error), "$where: $error")
            // An entry's own error code, where Neo4j gives the store's error another than its code's, is one a failure of the code
            // may carry (Failure's own check: of Neo4j's form, and none for Drivine's own), one of FailCode's named, and not the code's.
            native["neo4j"]?.let { own ->
                Failure(code, "", own.textValue())
                assertTrue(own.textValue() in setOf(FailCode.REGEX_INVALID, FailCode.TEMPORAL_TEXT_INVALID, FailCode.TO_INTEGER_RANGE), "$where: ${own.textValue()}")
                assertTrue(code.neo4j != own.textValue(), "$where: the code's own needs no neo4j")
            }
            // An entry's words are those of a store's error a step pins, which carries no code of its own.
            native["message"]?.let { words ->
                val pinned = steps.filter { it["failure"]!!["store"]!!.textValue() == store && words.textValue()!! in it["failure"]!!["text"]!!.textValue()!! }
                assertTrue(pinned.isNotEmpty() && pinned.all { it["code"]!!.isNull }, "$where: a step of the store's error with the words ${words.textValue()}")
            }
        }
        // The module reads CONTEXT by a scan (FailCode.beforeContext), which cuts each step's text, joined or not, where the
        // regular expression a host matches does, and where its first form did, a bare \s+, of which a match started at each
        // character of a run of white space, in time quadratic in it.
        val bare = Regex("""\s+(?:Where|Detail|Hint|Position|Location|CONTEXT|DETAIL|HINT|QUERY|STATEMENT|LINE [0-9]+):|ORA-06512:|ORA-03301:""")
        val context = Regex(FailCode.CONTEXT)
        for (text in steps.map { it["failure"]!!["text"]!!.textValue()!! }.flatMap { listOf(it, it.replace("\n", " "), it.replace("\n", "\n\t  ")) }) {
            val cut = context.find(text)?.range?.first
            assertEquals(bare.find(text)?.range?.first, cut, text)
            assertEquals(cut?.let { text.substring(0, it) } ?: text, FailCode.beforeContext(text), text)
        }
        // Oracle's unique constraint error, whose ORA-03301 detail line quotes the row's values, carries no code: native maps it.
        val unique = steps.single { "ORA-03301:" in it["failure"]!!["text"]!!.textValue()!! }
        assertTrue(unique["code"]!!.isNull, "the ORA-03301 step carries no code")
        val oracleUnique = failures["native"]!!.single { it["store"]!!.textValue() == "oracle" && "ORA-00001" in it["error"]!!.textValue()!!.split(' ') }
        assertEquals(FailCode.UNIQUE_CONSTRAINT.code, oracleUnique["code"]!!.textValue())
    }

    @Test
    fun `a failure step of another shape or whose text carries another code fails`() {
        val good = CypherJson.readTree("""{"failure": {"store": "postgres", "carrier": "cast", "text": "x: \"25N13|y\""}, "code": "25N13"}""")
        assertEquals(Outcome.RAN, check(good, "good"))
        val none = CypherJson.readTree("""{"failure": {"store": "postgres", "carrier": "store", "text": "ERROR: division by zero"}, "code": null}""")
        assertEquals(Outcome.RAN, check(none, "none"))
        val other = CypherJson.readTree("""{"failure": {"store": "postgres", "carrier": "cast", "text": "25N13|y"}, "code": "G1001"}""")
        assertContains(assertFails { check(other, "other") }.message!!, "other")
        val legacy = CypherJson.readTree("""{"failure": {"store": "postgres", "carrier": "cast", "text": "x: \"22003>22N03;Neo.ClientError.Statement.TypeError|y\""}, "code": "22003>22N03", "neo4j": "Neo.ClientError.Statement.TypeError"}""")
        assertEquals(Outcome.RAN, check(legacy, "legacy"))
        val otherLegacy = CypherJson.readTree("""{"failure": {"store": "postgres", "carrier": "cast", "text": "22003>22N03|y"}, "code": "22003>22N03", "neo4j": "Neo.ClientError.Statement.TypeError"}""")
        assertContains(assertFails { check(otherLegacy, "otherLegacy") }.message!!, "otherLegacy")
        val misspelt = CypherJson.readTree("""{"failure": {"store": "postgres", "carier": "cast", "text": "25N13|y"}, "code": "25N13"}""")
        assertContains(assertFails { check(misspelt, "misspelt") }.message!!, "a failure has the keys")
    }

    @Test
    fun `a refusal step of another shape or whose failure carries another code fails`() {
        val good = CypherJson.readTree("""{"refusal": {"refusal": "y", "failure": "25N13|y"}, "code": "25N13"}""")
        assertEquals(Outcome.RAN, check(good, "good"))
        val none = CypherJson.readTree("""{"refusal": {"refusal": "y"}, "code": null}""")
        assertEquals(Outcome.RAN, check(none, "none"))
        val other = CypherJson.readTree("""{"refusal": {"refusal": "y", "failure": "25N13|y"}, "code": "G1001"}""")
        assertContains(assertFails { check(other, "other") }.message!!, "other")
        // A code pattern finds after the start of the text is no code of a refusal's.
        val found = CypherJson.readTree("""{"refusal": {"refusal": "y", "failure": "x 25N13|y"}, "code": "25N13"}""")
        assertContains(assertFails { check(found, "found") }.message!!, "found")
        val misspelt = CypherJson.readTree("""{"refusal": {"refusal": "y", "failur": "25N13|y"}, "code": "25N13"}""")
        assertContains(assertFails { check(misspelt, "misspelt") }.message!!, "a refusal has the keys")
        // A failure of another message still carries its code, and a host raises with the refusal's message, not the failure's.
        val unequal = CypherJson.readTree("""{"refusal": {"refusal": "a", "failure": "25N13|b"}, "code": "25N13", "message": "a"}""")
        assertEquals(Outcome.RAN, check(unequal, "unequal"))
        val failures = CypherJson.readTree("""{"refusal": {"refusal": "a", "failure": "25N13|b"}, "code": "25N13", "message": "b"}""")
        assertContains(assertFails { check(failures, "failures") }.message!!, "failures")
    }

    @Test
    fun `a refusal's failure is read by its prefix alone and never by the pattern`() {
        assertEquals(Carried(FailCode.ARGUMENT_VALUE, FailCode.ARGUMENT_VALUE.neo4j), FailCode.refused(FailCode.ARGUMENT_VALUE("a").payload()))
        val syntax = FailCode.INVALID_VALUE("'22012>22N28|x' is no time zone.", FailCode.TEMPORAL_TEXT_INVALID)
        assertEquals(Carried(FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID), FailCode.refused(syntax.payload()))
        assertEquals(Carried(FailCode.DRIVINE_NOT_HELD, null), FailCode.refused("DRIVINE_NOT_HELD;Neo.ClientError.Statement.TypeError|y"))
        for (none in listOf("", "|", "y", "25N13", " 25N13|y", "x|25N13|y", "25N13 |y", "25N13;TypeError|y", "22ZZZ|y", "25N13;Neo.ClientError.Statement.TypeError;x|y",
            "|y", "25N13;|y", "25n13|y", "25N13\uFF5Cy", "25N13\uFF5Cx|y", "22N38>22N03>22N03>22N03>22N03>22N03>22N03>22N03>22N03|y", "DRIVINE_NOT_HELD>22N01|y",
            "TYPE_MISMATCH|y", "25N13;Neo.ClientError.TypeError|y")) {
            assertEquals(null, FailCode.refused(none), none)
        }
    }

    @Test
    fun `the pending functions are exactly those host_yaml calls that the module does not implement`() {
        val called = cases.flatMap { case -> case["steps"]!!.mapNotNull { it["function"]?.textValue() } }.toSet()
        val implemented = HostFunctions.all.map { it.name }.toSet()
        assertEquals(emptySet(), PENDING - called, "Pending, but host.yaml calls none of them")
        assertEquals(emptySet(), PENDING intersect implemented, "Implemented now: take them out of PENDING")
        assertEquals(emptySet(), called - implemented - PENDING, "Called by host.yaml, but neither implemented nor pending")
        assertEquals(emptySet(), implemented - called, "Implemented, with no step in host.yaml to pin it")
    }

    @Test
    fun `a step of another shape or a result the function does not give or a function it has not fails`() {
        val good = CypherJson.readTree("""{"function": "drivine_float_text", "args": [{"${'$'}float": "Infinity"}], "result": "Infinity"}""")
        assertEquals(Outcome.RAN, check(good, "good"))
        val wrong = CypherJson.readTree("""{"function": "drivine_float_text", "args": [2.0], "result": "2"}""")
        assertContains(assertFails { check(wrong, "wrong") }.message!!, "wrong")
        val typed = CypherJson.readTree("""{"function": "drivine_float_text", "args": [null], "result": "null"}""")
        assertFails { check(typed, "typed") }
        val misspelt = CypherJson.readTree("""{"function": "drivine_float_text", "args": [1.0], "reslt": "1.0"}""")
        assertContains(assertFails { check(misspelt, "misspelt") }.message!!, "a step has the keys")
        val unknown = CypherJson.readTree("""{"function": "drivine_nothing", "args": [1], "result": 1}""")
        assertContains(assertFails { check(unknown, "unknown") }.message!!, "neither implemented nor pending")
        val arity = CypherJson.readTree("""{"function": "drivine_float_text", "args": [1.0, 2.0], "result": "1.0"}""")
        assertContains(assertFails { check(arity, "arity") }.message!!, "takes 1 argument")
        val one = CypherJson.readTree("""{"function": "drivine_float_text", "ascending": [1.0]}""")
        assertContains(assertFails { check(one, "one") }.message!!, "two values or more")
        val nulls = CypherJson.readTree("""{"function": "drivine_float_text", "ascending": [null, 1.0]}""")
        assertContains(assertFails { check(nulls, "nulls") }.message!!, "before")
        val descending = CypherJson.readTree("""{"function": "drivine_float_text", "ascending": [2.0, 1.0]}""")
        assertContains(assertFails { check(descending, "descending") }.message!!, "before")
        val foreign = CypherJson.readTree("""{"function": "abs", "args": [1], "result": 1}""")
        assertContains(assertFails { check(foreign, "foreign") }.message!!, "no function of Drivine's")
        // SQLite reads a text as a float otherwise than Kotlin does ('Infinity' is 0.0 to it), so the step fails, not passes.
        val text = CypherJson.readTree("""{"function": "drivine_float_text", "args": ["Infinity"], "result": "Infinity"}""")
        assertContains(assertFails { check(text, "text") }.message!!, "No step reads the float of the text")
        val nan = CypherJson.readTree("""{"function": "drivine_float_text", "args": [{"${'$'}float": "NaN"}], "result": "NaN"}""")
        assertContains(assertFails { check(nan, "nan") }.message!!, "can't be given NaN")
        val nanAscending = CypherJson.readTree("""{"function": "drivine_float_text", "ascending": [1.0, {"${'$'}float": "NaN"}]}""")
        assertContains(assertFails { check(nanAscending, "nanAscending") }.message!!, "can't be given NaN")
        val truth = CypherJson.readTree("""{"function": "drivine_float_text", "args": [true], "result": "1.0"}""")
        assertContains(assertFails { check(truth, "truth") }.message!!, "No SQL value of")
        val fails = CypherJson.readTree("""{"function": "drivine_round", "args": [2.5, 0, "UNNECESSARY"], "error": "Rounding necessary"}""")
        assertEquals(Outcome.RAN, check(fails, "fails"))
        val gives = CypherJson.readTree("""{"function": "drivine_float_text", "args": [1.0], "error": "x"}""")
        assertContains(assertFails { check(gives, "gives") }.message!!, "gave no error")
        val otherError = CypherJson.readTree("""{"function": "drivine_round", "args": [2.5, 0, "UNNECESSARY"], "error": "no such"}""")
        assertContains(assertFails { check(otherError, "otherError") }.message!!, "Rounding necessary")
        val untexted = CypherJson.readTree("""{"function": "drivine_round", "args": [2.5, 0, "UNNECESSARY"], "error": 1}""")
        assertContains(assertFails { check(untexted, "untexted") }.message!!, "error is a text, not 1")
        val pending = CypherJson.readTree("""{"function": "drivine_pending", "args": ["local", "x"], "result": null}""")
        assertEquals(Outcome.PENDING, check(pending, "pending", setOf("drivine_pending")))
        val read = CypherJson.readTree("""{"read": {"store": "sqlite", "nonFinite": false, "column": "1"}, "value": 1, "note": "n"}""")
        assertEquals(Outcome.READ, check(read, "read"))
        val write = CypherJson.readTree("""{"write": {"store": "sqlite", "value": 1}, "result": "1"}""")
        assertEquals(Outcome.READ, check(write, "write"))
        val writeRefused = CypherJson.readTree("""{"write": {"store": "sqlite", "value": 1}, "error": "x"}""")
        assertEquals(Outcome.READ, check(writeRefused, "writeRefused"))
        val writeOfValue = CypherJson.readTree("""{"write": {"store": "sqlite", "value": 1}, "value": "1"}""")
        assertContains(assertFails { check(writeOfValue, "writeOfValue") }.message!!, "a step has the keys")
        val failing = HostFunction("drivine_failing", 1, deterministic = true) { _, _, result -> result.error("no") }
        assertContains(assertFails { call(listOf(failing), listOf(1L), "failing") }.message!!, "failing: drivine_failing failed: no")
        val nanResult = HostFunction("drivine_nan", 0, deterministic = true) { _, _, result -> result.double(Double.NaN) }
        assertEquals(null, call(listOf(nanResult), emptyList(), "nanResult"), "SQLite gives NULL of a NaN result")
    }

    @Test
    fun `drivine_float_text writes a finite float as Java does where host_yaml pins only the infinities`() {
        for ((arg, text) in listOf("2.0" to "2.0", "1.0E7" to "1.0E7", "1.2E-4" to "1.2E-4", "0.3333333333333333" to "0.3333333333333333", "2" to "2.0")) {
            val step = CypherJson.readTree("""{"function": "drivine_float_text", "args": [$arg], "result": "$text"}""")
            assertEquals(Outcome.RAN, check(step, arg))
        }
    }

    @Test
    fun `the functions of JSON values take an empty text and JSON's null as no value and fail on a text that is no JSON`() {
        // As drivine4j's do: Jackson reads a text of nothing but JSON's whitespace as a missing node, which is no value.
        for ((step, where) in listOf(
            """{"function": "drivine_equal", "args": ["", "1"], "result": null}""" to "equal",
            """{"function": "drivine_add", "args": [" ", "[1]"], "result": "[null,1]"}""" to "add",
            """{"function": "drivine_canonical", "args": ["\n"], "result": "\n"}""" to "canonical",
            """{"function": "drivine_value_key", "args": ["\n"], "result": "\n"}""" to "valueKey",
            """{"function": "drivine_sort_key", "args": ["\t"], "result": null}""" to "sortKey",
            """{"function": "drivine_sort_key", "args": ["null"], "result": null}""" to "sortKeyNull",
            """{"function": "drivine_list_order", "args": ["null", "[1]"], "result": null}""" to "listOrderNull",
            """{"function": "drivine_list_order", "args": ["[1]", "\r"], "result": null}""" to "listOrderEmpty",
        )) assertEquals(Outcome.RAN, check(CypherJson.readTree(step), where))
        for (function in listOf("drivine_equal", "drivine_add", "drivine_canonical", "drivine_value_key", "drivine_sort_key", "drivine_list_order")) {
            val args = if (function == "drivine_canonical" || function == "drivine_value_key" || function == "drivine_sort_key") """["[1"]""" else """["[1", "[1]"]"""
            assertFails { check(CypherJson.readTree("""{"function": "$function", "args": $args, "result": null}"""), function) }
        }
    }

    @Test
    fun `drivine_round rounds a whole number and reads a float precision as SQLite does where host_yaml pins neither`() {
        for ((args, result) in listOf(
            """[15, -1, "HALF_EVEN"]""" to "20.0",
            """[-15, -1, "HALF_DOWN"]""" to "-10.0",
            """[9223372036854775807, -18, "CEILING"]""" to "1.0E19",
            """[2.345, 2.9, "HALF_UP"]""" to "2.35",
            """[2.5, -9223372036854775808, "UP"]""" to """{"${'$'}float": "Infinity"}""",
            """[2.5, 0, "UNNECESSARY"]""" to null,
        )) {
            val step = CypherJson.readTree("""{"function": "drivine_round", "args": $args, "result": ${result ?: "3.0"}}""")
            if (result != null) assertEquals(Outcome.RAN, check(step, args))
            else assertContains(assertFails { check(step, args) }.message!!, "Rounding necessary")
        }
        val unknown = CypherJson.readTree("""{"function": "drivine_round", "args": [2.5, 0, "half_up"], "result": 3.0}""")
        assertContains(assertFails { check(unknown, "unknown") }.message!!, "no rounding mode is named half_up")
    }

    @Test
    fun `values ascend as SQLite orders them`() {
        assertTrue(sqliteOrder(null, 1L) < 0)
        assertTrue(sqliteOrder(1L, 1.5) < 0)
        assertTrue(sqliteOrder(2.0, 2L) == 0)
        assertTrue(sqliteOrder(9L, "1") < 0)
        // SQLite's BINARY collation compares UTF-8 bytes: a supplementary character after U+FFFD, as UTF-16 would not put it.
        assertTrue(sqliteOrder("�", "😀") < 0)
        assertTrue(sqliteOrder("Infinity", "-Infinity") > 0)
    }

    @Test
    fun `a step held for layout 2 must fail and is listed and one that passes fails the run`() {
        val heldFailing = CypherJson.readTree("""{"note": "x $HELD", "function": "drivine_float_text", "args": [1.0], "result": "1"}""")
        assertEquals(Outcome.HELD, check(heldFailing, "heldFailing"))
        val heldErring = CypherJson.readTree("""{"note": "$HELD", "function": "drivine_round", "args": [2.5, 0, "UNNECESSARY"], "result": 3.0}""")
        assertEquals(Outcome.HELD, check(heldErring, "heldErring"))
        val heldPassing = CypherJson.readTree("""{"note": "$HELD", "function": "drivine_float_text", "args": [1.0], "result": "1.0"}""")
        assertContains(assertFails { check(heldPassing, "heldPassing") }.message!!, "and passing: take the hold off")
        val heldWrongError = CypherJson.readTree("""{"note": "$HELD", "function": "drivine_float_text", "args": [1.0], "error": "x"}""")
        assertEquals(Outcome.HELD, check(heldWrongError, "heldWrongError"))
        // A step the runner can't run is no hold.
        val heldUnreadable = CypherJson.readTree("""{"note": "$HELD", "function": "drivine_float_text", "args": [true], "result": "1.0"}""")
        assertContains(assertFails { check(heldUnreadable, "heldUnreadable") }.message!!, "No SQL value of")
        // Nor is a step of an error whose argument the runner can't hand over as SQLite would: its failure is the runner's.
        val heldUnreadableError = CypherJson.readTree("""{"note": "$HELD", "function": "drivine_temporal", "args": ["add_months", "2024-01-31T00:00:00.000000", 2.5], "error": "x"}""")
        assertContains(assertFails { check(heldUnreadableError, "heldUnreadableError") }.message!!, "No step reads the text of the float")
        val otherNote = CypherJson.readTree("""{"note": "drivine4j#421", "function": "drivine_float_text", "args": [1.0], "result": "1"}""")
        assertFails { check(otherNote, "otherNote") }
        val heldPending = CypherJson.readTree("""{"note": "$HELD", "function": "drivine_pending", "args": ["local", "x"], "result": null}""")
        assertEquals(Outcome.PENDING, check(heldPending, "heldPending", setOf("drivine_pending")))
    }

    private enum class Outcome { RAN, PENDING, READ, HELD }

    /** Runs [step], of a shape the spec's README gives. */
    private fun check(step: JsonNode, where: String, pending: Set<String> = PENDING): Outcome {
        val keys = step.keys() - "note"
        require(keys in SHAPES) { "$where: a step has the keys of one of $SHAPES, and an optional note, not $keys" }
        if ("read" in keys || "key" in keys || "write" in keys) return Outcome.READ
        if ("failure" in keys) {
            val failure = step["failure"]!!
            require(failure.keys() == FAILURE) { "$where: a failure has the keys $FAILURE, not ${failure.keys()}" }
            val code = step["code"]!!.let { if (it.isNull) null else it.textValue() ?: throw IllegalArgumentException("$where: code is a text or null") }
            val carried = FailCode.carried(failure["text"]!!.textValue()!!)
            assertEquals(code, carried?.code?.code, "$where: the code ${failure["store"]!!.textValue()}'s error carries")
            step["neo4j"]?.let { assertEquals(it.textValue(), carried?.neo4j, "$where: Neo4j's error code ${failure["store"]!!.textValue()}'s error carries") }
            return Outcome.RAN
        }
        if ("refusal" in keys) {
            val answer = step["refusal"]!!
            require(answer.keys() in REFUSAL) { "$where: a refusal has the keys of one of $REFUSAL, not ${answer.keys()}" }
            val code = step["code"]!!.let { if (it.isNull) null else it.textValue() ?: throw IllegalArgumentException("$where: code is a text or null") }
            val carried = answer["failure"]?.let { FailCode.refused(it.textValue()!!) }
            assertEquals(code, carried?.code?.code, "$where: the code the refusal carries")
            step["neo4j"]?.let { assertEquals(it.textValue(), carried?.neo4j, "$where: Neo4j's error code the refusal carries") }
            // A host raises with the refusal's message, never the failure's after its bar, which the compiler writes the same but
            // which a host never reads (RefusalCodeTest pins that the compiler's are equal).
            step["message"]?.let { assertEquals(it.textValue(), answer["refusal"]!!.textValue(), "$where: the message a host raises the refusal with") }
            return Outcome.RAN
        }
        val name = step["function"]!!.textValue()!!
        require(name.matches(FUNCTION)) { "$where: $name is no function of Drivine's" }
        val functions = HostFunctions.all.filter { it.name == name }
        if (functions.isEmpty()) {
            require(name in pending) { "$where: $name is neither implemented nor pending" }
            return Outcome.PENDING
        }
        if (step["note"]?.textValue()?.contains(HELD) != true) {
            run(step, name, functions, where)
            return Outcome.RAN
        }
        // Held: it must fail, by an assertion or as the function fails, but not as the runner can't run it.
        val failed = try {
            run(step, name, functions, where)
            false
        } catch (e: AssertionError) {
            true
        } catch (e: HostFailure) {
            true
        }
        if (!failed) throw AssertionError("$where: held for layout 2 ($HELD), and passing: take the hold off")
        return Outcome.HELD
    }

    /** Runs the function step [step] of [name], one of [functions]: throws where it doesn't give what the step says. */
    private fun run(step: JsonNode, name: String, functions: List<HostFunction>, where: String) {
        val ascending = step["ascending"]
        if (ascending != null) {
            val values = ascending.map(::expanded)
            require(values.size >= 2) { "$where: ascending has two values or more, each before the next" }
            refuseNaN(values, where)
            values.zipWithNext().forEach { (a, b) ->
                val x = call(functions, listOf(a), where)
                val y = call(functions, listOf(b), where)
                // As SQL's `<` reads them (check/extension-native.py): a null on either side is no order.
                assertTrue(x != null && y != null && sqliteOrder(x, y) < 0, "$where: $name($a) before $name($b), not $x and $y")
            }
        } else {
            val args = step["args"]!!.map(::expanded)
            refuseNaN(args, where)
            val error = step["error"]?.let { it.textValue() ?: throw IllegalArgumentException("$where: error is a text, not ${CypherJson.writeValueAsString(it)}") }
            if (error == null) assertEquals(expanded(step["result"]!!), call(functions, args, where), "$where: $name$args")
            else {
                // An argument the runner can't hand over (Unreadable) is the step's failure to run, never the function's error.
                val failure = runCatching { call(functions, args, where) }.exceptionOrNull()?.also { if (it is Unreadable) throw it }
                    ?: throw AssertionError("$where: $name$args fails with \"$error\", but gave no error")
                assertContains(failure.message!!, error, message = "$where: $name$args")
            }
        }
    }

    /** SQLite binds a NaN as NULL (check/extension-native.py refuses it too): the function would be given null. */
    private fun refuseNaN(values: List<Any?>, where: String) =
        require(values.none { it is Double && it.isNaN() }) { "$where: SQLite can't be given NaN as an argument" }

    /** The function of [functions] that takes [args], called as SQLite calls it: its result, or why it failed. */
    private fun call(functions: List<HostFunction>, args: List<Any?>, where: String): Any? = callHost(functions, args, where)

    private fun expanded(node: JsonNode): Any? = sqlValue(node)

    /** SQLite's order of two values: null first, then numbers by value, then texts by their UTF-8 bytes (BINARY). */
    private fun sqliteOrder(a: Any?, b: Any?): Int {
        fun rank(v: Any?) = when (v) {
            null -> 0
            is Long, is Double -> 1
            is String -> 2
            else -> 3
        }
        if (rank(a) != rank(b)) return rank(a).compareTo(rank(b))
        return when (a) {
            null -> 0
            is Long -> if (b is Long) a.compareTo(b) else a.toDouble().compareTo(b as Double)
            is Double -> a.compareTo((b as Number).toDouble())
            is String -> {
                val x = a.encodeToByteArray()
                val y = (b as String).encodeToByteArray()
                (0 until minOf(x.size, y.size)).firstOrNull { x[it] != y[it] }
                    ?.let { (x[it].toInt() and 0xFF).compareTo(y[it].toInt() and 0xFF) } ?: x.size.compareTo(y.size)
            }
            else -> error("No order of $a")
        }
    }
}
