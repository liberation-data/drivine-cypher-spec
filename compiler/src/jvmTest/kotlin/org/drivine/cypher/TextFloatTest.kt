package org.drivine.cypher

import org.drivine.cypher.ast.Clause
import org.drivine.cypher.ast.Expression
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.number.DoubleParse
import org.drivine.cypher.number.TextFloat
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.SqliteCypherValues
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.store.ddl.PostgresDdl
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * drivine4j#696: [TextFloat] reads a text as Neo4j's `toFloat()` does. Each `toFloat()` of a text written or given in the
 * spec's queries.yaml ("toFloat() of a text, as Neo4j reads it"), where a step's statement returns a list of them alone, is
 * read here and compared with what Neo4j gives, so the reader the SQL stores' functions follow is the measurement's.
 */
class TextFloatTest {

    private val case = CypherSpec.load("queries.yaml").cases.single { it.name == "toFloat() of a text, as Neo4j reads it" }

    /** The value [expected], a row's item, as a double: `{$float: …}` is NaN or an infinity. */
    private fun double(expected: Any?): Double? = when (expected) {
        null -> null
        is Number -> expected.toDouble()
        is Map<*, *> -> (expected["\$float"] as String).toDouble()
        else -> error("$expected is no float")
    }

    /** Each text the case reads with `toFloat()`, written or given, and the value Neo4j gives for it. */
    private val spellings: List<Pair<String, Any?>> by lazy {
        buildList {
            case.steps.filter { it.runsOn("neo4j") && it.rows != null }.forEach { step ->
                val items = (CypherReader.read(step.cypher).clauses.singleOrNull() as? Clause.Return)?.projection?.items?.singleOrNull()?.expression
                    as? Expression.ListLiteral ?: return@forEach
                val texts = items.items.map { item ->
                    val argument = (item as? Expression.Function)?.takeIf { it.name.equals("toFloat", ignoreCase = true) }?.arguments?.single() ?: return@forEach
                    when (argument) {
                        is Expression.Literal -> argument.value as String
                        is Expression.Parameter -> step.parameters[argument.name] as String
                        else -> return@forEach
                    }
                }
                addAll(texts.zip(step.rows!!.single() as List<*>))
            }
        }
    }

    private fun String.escaped() = map { if (it < ' ' || it > '~') "\\u%04X".format(it.code) else "$it" }.joinToString("")

    /** Whether [got] is [want], NaN NaN, and -0.0 0.0, as the runner compares them. */
    private fun sameFloat(got: Double?, want: Double?) = if (got == null || want == null) got == want else got.isNaN() && want.isNaN() || got == want

    @Test
    fun `each text the spec reads with toFloat is read as Neo4j reads it`() {
        spellings.forEach { (text, value) ->
            val got = TextFloat.of(text)
            val want = double(value)
            assertTrue(sameFloat(got, want), "toFloat(${text.escaped()}): $got, not $want")
        }
        assertTrue(spellings.size > 200, "${spellings.size} texts read")
    }

    /**
     * Texts past the spec's spellings that the stores' functions read by steps of their own: a hexadecimal float of more
     * digits than a double holds, whose last decides its rounding, or a power of 2 that no `NUMBER` holds; a number at
     * either end of a double's range, where a bound written short would read it the other way.
     */
    private val edges = listOf(
        "0x1." + "0".repeat(2600) + "p0", "\u00A00x1." + "0".repeat(2600) + "p0", "0x1." + "0".repeat(2600) + "1p-10400",
        "0x1.00000000000008p0", "0x1.000000000000080000000000000000000001p0", "0x1.00000000000017ffffffffffffffffffffffp0",
        "0x1.fffffffffffff8p1023", "0x1.fffffffffffff7ffffffffffffffffffffffffp1023", "0x1p-1075", "0x1.0000000000000000000000000000001p-1075",
        "0x1p-1074", "0x0.0000000000001p-1022", "0x1p" + "1".repeat(200), "0x1p-" + "1".repeat(200), "-0x1p-" + "1".repeat(200),
        "0x1.00000000000018p0", "0x0.fffffffffffff8p-1022", "-0x1.fffffffffffff7p1023", "0x1p0000000000000000000003",
        "\u00A01.797693134862315807938e308", "\u00A01.797693134862315807937e308", "\u00A0-1.797693134862315807938e308",
        "\u00A02.47032822920623272089e-324", "\u00A02.47032822920623272088e-324", "1.797693134862315807938e308d",
        "\u00A01e99999", "\u00A01e-99999", "\u00A0" + "1".repeat(400) + ".5", "1_000" + " ".repeat(300),
    )

    /** [pattern], a Postgres regular expression, as Java reads it: its `$` is the text's end, as theirs is. */
    private fun java(pattern: String) = Regex(pattern.replace(Regex("""\$(?=\)|\||$)"""), """\\z"""))

    /**
     * Postgres's `_to_float` ([PostgresDdl.toFloatFunction]), step by step: its own patterns, taken from its text, matched as
     * Java reads them, and its arithmetic on `numeric` done in [BigDecimal], so each step's reading is checked against
     * [TextFloat], the reference, on every spelling the spec measured and the [edges].
     */
    @Test
    fun `Postgres's function reads each spelling as TextFloat does, by its own patterns`() {
        val function = PostgresDdl("g").ddl.single { "g_to_float(t text)" in it }.let { it.substring(it.indexOf("AS '") + 4).replace("''", "'") }
        fun pattern(before: String) = Regex(Regex.escape(before) + "'([^']*)'").find(function)!!.groupValues[1]
        val ends = java(pattern("regexp_replace(t, "))
        val decimal = java(pattern("m := regexp_match(s, "))
        val hexadecimal = java(Regex(Regex.escape("m := regexp_match(s, ") + "'([^']*)'").findAll(function).toList()[1].groupValues[1])
        val names = java(pattern("ELSIF s ~ "))
        val cypher = java(pattern("regexp_match(t, "))
        val (large, bound) = Regex(Regex.escape("regexp_replace(d, ") + "'([^']*)', '\\\\1([0-9]+)'").find(function)!!.destructured
        assertTrue("abs(v) >= power(2::numeric, 1024) - power(2::numeric, 970)" in function && "abs(v) * power(2::numeric, 1075) <= 1" in function, function)
        assertTrue("IF length(n) > 30 THEN" in function && "substr(n, 1, 29)" in function, function)
        val overflow = BigDecimal(BigInteger.TWO.pow(1024) - BigInteger.TWO.pow(970))
        fun read(d: String): Double {
            val v = BigDecimal(d.replace(Regex(large), "\$1$bound"))
            return when {
                v.abs() >= overflow -> if (v.signum() < 0) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
                v.abs().multiply(BigDecimal(BigInteger.TWO.pow(1075))) <= BigDecimal.ONE -> 0.0
                else -> v.toDouble()
            }
        }
        fun postgres(t: String): Double? {
            val s = t.replace(ends, "")
            decimal.find(s)?.let { m -> return read(m.groupValues[1] + m.groupValues[2] + m.groupValues[3]) }
            hexadecimal.find(s)?.takeIf { (it.groupValues[2] + it.groupValues[3]).isNotEmpty() }?.let { m ->
                val negative = m.groupValues[1] == "-"
                var n = (m.groupValues[2] + m.groupValues[3]).trimStart('0')
                var e = BigDecimal(m.groupValues[4]).max(BigDecimal(-100000000)).min(BigDecimal(100000000)).toLong() - 4 * m.groupValues[3].length
                val lead = 4 * n.length + e
                if (n.isEmpty() || lead < -1200) return 0.0
                if (lead > 1100) return if (negative) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
                if (n.length > 30) {
                    e += 4 * (n.length - 30)
                    n = n.substring(0, 29) + if (n.substring(29).trimEnd('0').isEmpty()) "0" else "1"
                }
                val v = BigInteger(n, 16)
                val d = if (e >= 0) (v * BigInteger.TWO.pow(e.toInt())).toString() else "${v * BigInteger.valueOf(5).pow(-e.toInt())}e-${-e}"
                return read((if (negative) "-" else "") + d)
            }
            if (names.containsMatchIn(s)) return null
            val m = cypher.find(t) ?: return null
            val n = m.groupValues[2].replace("_", "")
            val sign = if (m.groupValues[1] == "-") "-" else ""
            if (!(n.startsWith("0x") || n.startsWith("0o") || n.all(Char::isDigit))) return read(sign + n)
            if (Regex("^0[0-9]").containsMatchIn(n)) return null
            val v = when {
                n.startsWith("0x") -> BigInteger(n.drop(2), 16)
                n.startsWith("0o") -> BigInteger(n.drop(2), 8)
                else -> BigInteger(n)
            }
            if (v > BigInteger.valueOf(Long.MAX_VALUE) + if (sign == "-") BigInteger.ONE else BigInteger.ZERO) return null
            return read(sign + v)
        }
        // Postgres's texts hold no U+0000.
        val wrong = (spellings.map { it.first } + edges).filter { '\u0000' !in it }.filter { t ->
            val want = TextFloat.of(t).takeUnless { t.trim { it <= ' ' }.trimStart('+', '-') in setOf("NaN", "Infinity") }
            !sameFloat(postgres(t), want)
        }
        assertEquals(emptyList(), wrong.map { "${it.take(80).escaped()}: ${postgres(it)}, not ${TextFloat.of(it)}" })
    }

    @Test
    fun `a minus zero is a negative zero, as Java and Cypher read one`() {
        listOf("-0", "-0.0", "-0x0p0", " -0", "- 0x0").forEach { assertEquals((-0.0).toBits(), TextFloat.of(it)?.toBits(), it) }
    }

    @Test
    fun `Cypher's spaces are Neo4j's lexer's, and no other`() {
        val spaces = (0..0xFFFF).map(Int::toChar).filter(TextFloat::space)
        assertEquals(
            listOf('\t', '\n', '\u000B', '\u000C', '\r', '\u001C', '\u001D', '\u001E', '\u001F', ' ', '\u0085', ' ', ' ') +
                (' '..' ') + listOf(' ', ' ', ' ', ' ', '　'),
            spaces,
        )
    }

    @Test
    fun `a whole number Cypher writes is read to a long's ends, a negative one to its least`() {
        assertEquals(Long.MAX_VALUE.toDouble(), TextFloat.of(" 9_223_372_036_854_775_807"))
        assertEquals(null, TextFloat.of(" 9_223_372_036_854_775_808"))
        assertEquals(Long.MIN_VALUE.toDouble(), TextFloat.of(" -9_223_372_036_854_775_808"))
        assertEquals(null, TextFloat.of(" -9_223_372_036_854_775_809"))
        assertEquals(Long.MIN_VALUE.toDouble(), TextFloat.of("-0o1000000000000000000000"))
        assertEquals(null, TextFloat.of("0o1000000000000000000000"))
    }

    @Test
    fun `a hexadecimal or octal digit of another script is none, as Cypher's lexer reads ASCII's alone`() {
        // Kotlin's digitToIntOrNull reads a fullwidth or Arabic-Indic digit as its value: the reader takes ASCII's alone.
        listOf("0x１", "0x1０", "0o١", "0o1٧").forEach { assertEquals(null, TextFloat.of(it), it.escaped()) }
    }

    /** Each row [cypher] gives on SQLite in memory, its one column read as JSON, or `fails: <message>`. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?>): Any = SqliteHost.connection().use { c ->
        runCatching {
            val compiled = SqliteCypherCompiler("g").compile(cypher, parameters)
            c.prepareStatement(compiled.sql).use { s ->
                compiled.parameters.values.forEachIndexed { i, v -> s.setObject(i + 1, v) }
                s.executeQuery().use { r ->
                    buildList { while (r.next()) add(r.getString(1)?.let { SqliteCypherValues.read(it) }?.let(::plain)) }
                }
            }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    /** [node] as the spec writes a row's value: a float, NaN or an infinity as `{$float: …}`, a list of them. */
    private fun plain(node: JsonNode): Any? = when {
        node.isArray -> node.map(::plain)
        node.isNull -> null
        node.isObject && node.has("\$numberDouble") -> mapOf("\$float" to node["\$numberDouble"]!!.asText())
        node.isNumber && node.doubleValue().isInfinite() -> mapOf("\$float" to if (node.doubleValue() > 0) "Infinity" else "-Infinity")
        node.isIntegralNumber -> node.longValue()
        node.isNumber -> node.doubleValue()
        node.isTextual -> node.asText()
        node.isBoolean -> node.booleanValue()
        else -> node.toString()
    }

    /** Whether [got], a row's value, is [want], the spec's: numbers by their double values, so 0.0 is -0.0, and 1.0 is 1. */
    private fun same(got: Any?, want: Any?): Boolean = when {
        got is List<*> && want is List<*> -> got.size == want.size && got.zip(want).all { (g, w) -> same(g, w) }
        got is Number && want is Number -> got.toDouble() == want.toDouble()
        else -> got == want
    }

    @Test
    fun `each step of the spec's case gives Neo4j's rows on SQLite, by the host's reading`() {
        // A negative zero is no value SQLite keeps (drivine4j#552), which the case's last step reads; a step SQLite is left out
        // of is one it doesn't yet give Neo4j's rows for (drivine-cypher-spec#668).
        val failing = case.steps.filter { it.runsOn("neo4j") && it.runsOn("sqlite") && it.rows != null && "#552" !in it.note.orEmpty() }.mapNotNull { step ->
            val parameters = step.parameters.mapValues { (_, v) -> if (v is Map<*, *> && v.containsKey("\$float")) (v["\$float"] as String).toDouble() else v }
            val rows = sqlite(step.cypher, parameters)
            if (rows is List<*> && same(rows, step.rows)) null else "step ${case.steps.indexOf(step) + 1}: ${step.cypher}\n  gave $rows\n  not ${step.rows}"
        }
        assertEquals(emptyList(), failing, failing.joinToString("\n"))
    }
}
