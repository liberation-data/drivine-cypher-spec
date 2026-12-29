package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every text function and every function of numbers, at each argument that takes a value, nested in that argument 1 to 5
 * deep, directly or through a connector, in a read's RETURN, a read's WHERE, a write's SET and a CREATE's property, on each
 * SQL store, compiles to a statement that grows about as much at each level as at the one before it (#1013).
 *
 * A nested function whose reader reads its value more than once, to test its kind or whether it is null and then to read
 * it, writes the value's SQL out each time where it isn't bound once: each level then multiplies the statement, not adds
 * to it. #1004 and #1010 bound it for round(), a write's gathered replace() and the numbers beside a tested one; this sweep
 * finds the shapes left.
 *
 * The sweep writes each shape, its length at each level and whether it grows faster than linearly to
 * build/reports/nesting-size.tsv. Its strict twin holds each shape to it: a read's, a RETURN's and a WHERE's, since a function's
 * arguments are bound once at its call (#1013's first phase), and a write's, a SET's and a CREATE's, since each value a test of
 * a kind gathered there reads is bound by a query of its own, which the value made of it reads by name (its second phase). On
 * Oracle a text function's arguments after its text, its counts and `replace()`'s and `split()`'s other texts
 * (`left(n.s, size(…))`, `replace(n.s, trim(…), n.b)`), which Oracle binds neither at the call nor in a write's tests, as its
 * texts bind a property beside a long value themselves (#370), are only reported until the third.
 */
class NestingSizeTest {

    private enum class Kind { TEXT, INT, NUMBER, LIST, BOOL }

    /** A function: its name, the kind of each argument (null where it isn't swept, such as round()'s mode), and its result. */
    private class Function(val name: String, val args: List<Kind?>, val result: Kind, val fixed: Map<Int, String> = emptyMap()) {
        val id get() = "$name/${args.size}"
    }

    private val text = listOf("trim", "ltrim", "rtrim", "toUpper", "toLower", "reverse").map { Function(it, listOf(Kind.TEXT), Kind.TEXT) } + listOf(
        Function("substring", listOf(Kind.TEXT, Kind.INT), Kind.TEXT),
        Function("substring", listOf(Kind.TEXT, Kind.INT, Kind.INT), Kind.TEXT),
        Function("left", listOf(Kind.TEXT, Kind.INT), Kind.TEXT),
        Function("right", listOf(Kind.TEXT, Kind.INT), Kind.TEXT),
        Function("replace", listOf(Kind.TEXT, Kind.TEXT, Kind.TEXT), Kind.TEXT),
        Function("split", listOf(Kind.TEXT, Kind.TEXT), Kind.LIST),
        Function("size", listOf(Kind.TEXT), Kind.INT),
    )

    private val numbers = listOf(
        "abs", "round", "ceil", "floor", "sqrt", "exp", "log", "log10", "sin", "cos", "tan", "cot", "haversin", "asin", "acos", "atan", "degrees", "radians",
    ).map { Function(it, listOf(Kind.NUMBER), Kind.NUMBER) } + listOf(
        Function("sign", listOf(Kind.NUMBER), Kind.INT),
        Function("isNaN", listOf(Kind.NUMBER), Kind.BOOL),
        Function("round", listOf(Kind.NUMBER, Kind.INT), Kind.NUMBER),
        Function("round", listOf(Kind.NUMBER, Kind.INT, null), Kind.NUMBER, mapOf(2 to "'HALF_UP'")),
        Function("atan2", listOf(Kind.NUMBER, Kind.NUMBER), Kind.NUMBER),
    )

    private val functions = text + numbers

    /** The value read from data at an argument of each kind: the first, where the nesting starts, and a sibling's. */
    private val leaf = mapOf(Kind.TEXT to "n.s", Kind.INT to "n.k", Kind.NUMBER to "n.x")
    private val sibling = mapOf(Kind.TEXT to listOf("n.a", "n.b"), Kind.INT to listOf("n.j", "n.h"), Kind.NUMBER to listOf("n.y", "n.w"))
    private val fallback = mapOf(Kind.TEXT to "n.t", Kind.INT to "n.i", Kind.NUMBER to "n.z")

    /** The ways a value of the result's kind becomes one of the argument's: by name, and the expression. */
    private fun converters(from: Kind, to: Kind): Map<String, (String) -> String> = when (from to to) {
        Kind.TEXT to Kind.TEXT -> mapOf("direct" to { e -> e }, "toString" to { e -> "toString($e)" })
        Kind.TEXT to Kind.INT -> mapOf("size" to { e -> "size($e)" }, "toInteger" to { e -> "toInteger($e)" })
        Kind.TEXT to Kind.NUMBER -> mapOf("size" to { e -> "size($e)" }, "toFloat" to { e -> "toFloat($e)" })
        Kind.INT to Kind.INT -> mapOf("direct" to { e -> e }, "toInteger" to { e -> "toInteger($e)" })
        Kind.INT to Kind.NUMBER -> mapOf("direct" to { e -> e }, "toFloat" to { e -> "toFloat($e)" })
        Kind.INT to Kind.TEXT, Kind.NUMBER to Kind.TEXT, Kind.BOOL to Kind.TEXT -> mapOf("toString" to { e -> "toString($e)" })
        Kind.NUMBER to Kind.NUMBER -> mapOf("direct" to { e -> e }, "toFloat" to { e -> "toFloat($e)" })
        Kind.NUMBER to Kind.INT -> mapOf("toInteger" to { e -> "toInteger($e)" })
        Kind.BOOL to Kind.INT, Kind.BOOL to Kind.NUMBER -> mapOf("toInteger" to { e -> "toInteger($e)" })
        Kind.LIST to Kind.TEXT -> mapOf("[0]" to { e -> "$e[0]" })
        Kind.LIST to Kind.INT, Kind.LIST to Kind.NUMBER -> mapOf("size" to { e -> "size($e)" })
        else -> error("$from to $to")
    }

    /** What wraps the converted value: nothing, a list's item, a CASE that may not take it, or a coalesce(). */
    private fun wrappers(kind: Kind): Map<String, (String) -> String> = mapOf(
        "" to { e -> e },
        "[…][0]" to { e -> "[$e][0]" },
        "CASE" to { e -> "CASE WHEN n.c THEN $e END" },
        "coalesce" to { e -> "coalesce($e, ${fallback.getValue(kind)})" },
    )

    private val contexts = mapOf<String, (String) -> String>(
        "RETURN" to { e -> "MATCH (n:T) RETURN $e AS r" },
        "WHERE" to { e -> "MATCH (n:T) WHERE $e IS NOT NULL RETURN n.id" },
        "SET" to { e -> "MATCH (n:T) SET n.r = $e" },
        "CREATE" to { e -> "MATCH (n:T) CREATE (:U {r: $e})" },
    )

    private val compilers = listOf(OracleCypherCompiler("g"), PostgresCypherCompiler("g", null, listTextStored = true), SqliteCypherCompiler("g"))
    private val depths = 1..DEPTH

    /** A level of [function] whose argument [place] is [inner], each other argument read from data. */
    private fun level(function: Function, place: Int, inner: String): String {
        var siblings = 0
        val args = function.args.mapIndexed { i, kind ->
            when {
                i == place -> inner
                kind == null -> function.fixed.getValue(i)
                else -> sibling.getValue(kind)[siblings++ % 2]
            }
        }
        return "${function.name}(${args.joinToString(", ")})"
    }

    private class Shape(val store: String, val context: String, val function: String, val place: Int, val connector: String, val cypher: (Int) -> String)

    private fun shapes(): List<Pair<Shape, SqlCypherCompiler>> = compilers.flatMap { compiler ->
        val store = compiler::class.simpleName!!.removeSuffix("CypherCompiler")
        contexts.flatMap { (context, statement) ->
            functions.flatMap { function ->
                function.args.withIndex().filter { it.value != null }.flatMap { (place, kind) ->
                    converters(function.result, kind!!).flatMap { (converter, convert) ->
                        wrappers(kind).map { (wrapper, wrap) ->
                            val connector = if (wrapper.isEmpty()) converter else "$wrapper($converter)"
                            Shape(store, context, function.id, place, connector) { depth ->
                                // The innermost level reads the argument from data; each above reads the one below through the connector.
                                statement((2..depth).fold(level(function, place, leaf.getValue(kind))) { e, _ -> level(function, place, wrap(convert(e))) })
                            } to compiler
                        }
                    }
                }
            }
        }
    }

    private class Measured(val shape: Shape, val lengths: List<Int>, val refused: String?) {
        val increments get() = lengths.zipWithNext { a, b -> b - a }
        /** The last level's increment over the second's: about 1 where each level adds as much as the one before it. */
        val growth get() = increments.let { if (cut || it.size < 4 || it[0] <= 0) Double.NaN else it.last().toDouble() / it[0] }
        /** Cut off past [CUTOFF]: no store's statement reaches that by growing linearly. */
        val cut get() = Int.MAX_VALUE in lengths
        /**
         * Whether the last level adds more than half again what the second did, and more than the one before it: a shape whose
         * second level is the first to read one below it by name, and whose levels above each add as much as that one, as
         * `isNaN(toInteger(…))` in a write, whose first is read from data and whose test binds nothing, grows linearly.
         */
        val superLinear get() = refused == null && lengths.size == DEPTH && (cut || increments.let { it.last() > 3 * it[0] / 2 + SLACK && it.last() > it[it.size - 2] + SLACK })
    }

    private fun measure(): List<Measured> = shapes().map { (shape, compiler) ->
        val lengths = mutableListOf<Int>()
        var refused: String? = null
        for (depth in depths) {
            try {
                lengths += compiler.compile(shape.cypher(depth)).sql.length
            } catch (e: CompilerException) {
                refused = "depth $depth: ${e.message?.lineSequence()?.first()}"
                break
            } catch (e: StackOverflowError) {
                refused = "depth $depth: stack overflow"
                break
            }
            // Past a few megabytes the next level only takes longer to say so; the growth so far is the answer.
            if (lengths.last() > CUTOFF) {
                while (lengths.size < depths.last) lengths += Int.MAX_VALUE
                break
            }
        }
        Measured(shape, lengths, refused)
    }

    private fun report(measured: List<Measured>): File {
        val file = File("build/reports/nesting-size.tsv")
        file.parentFile.mkdirs()
        file.printWriter().use { out ->
            out.println(listOf("store", "context", "function", "arg", "connector", "superLinear", "growth", "L1", "L2", "L3", "L4", "L5", "refused", "cypher5").joinToString("\t"))
            measured.forEach { m ->
                val s = m.shape
                val lengths = m.lengths.map { if (it == Int.MAX_VALUE) ">$CUTOFF" else "$it" } + List(depths.last - m.lengths.size) { "" }
                out.println((listOf(s.store, s.context, s.function, "${s.place}", s.connector, "${m.superLinear}", "%.2f".format(m.growth)) + lengths +
                    listOf(m.refused ?: "", s.cypher(depths.last))).joinToString("\t"))
            }
        }
        return file
    }

    @Test
    fun `the sweep reports each shape that grows faster than linearly`() {
        val measured = measure()
        val file = report(measured)
        val superLinear = measured.filter { it.superLinear }
        println("NestingSizeTest: ${measured.size} shapes, ${superLinear.size} super-linear, ${measured.count { it.refused != null }} refused; ${file.absolutePath}")
        // The sweep reaches every function, argument and connector on every store, whatever it finds.
        assertEquals(compilers.size * contexts.size * functions.sumOf { f -> f.args.withIndex().filter { it.value != null }.sumOf { (_, k) -> converters(f.result, k!!).size * wrappers(k).size } }, measured.size)
        assertTrue(measured.count { it.refused == null } > measured.size / 2, "most shapes compile")
    }

    /** Whether the strict twin holds [shape] to the sweep: each, but for Oracle's text functions' arguments after the first (see the class). */
    private fun held(shape: Shape): Boolean = !(shape.store == "Oracle" && text.any { it.id == shape.function } && shape.place > 0)

    @Test
    fun `each shape grows about as much at each level as at the one before it`() {
        val measured = measure().filter { held(it.shape) }
        assertTrue(measured.count { it.shape.context in setOf("RETURN", "WHERE") } > 1000, "the reads are swept: ${measured.size}")
        assertTrue(measured.count { it.shape.context in setOf("SET", "CREATE") } > 1000, "the writes are swept: ${measured.size}")
        val superLinear = measured.filter { it.superLinear }
        assertTrue(superLinear.isEmpty(), superLinear.joinToString("\n") { m ->
            "${m.shape.store} ${m.shape.context} ${m.shape.function}#${m.shape.place} via ${m.shape.connector}: ${m.lengths}"
        })
    }

    private companion object {
        /** What the last increment may be past 1.5 times the second's: an alias's digits, sh9 to sh10. */
        const val SLACK = 200
        const val CUTOFF = 4_000_000
        const val DEPTH = 5
    }
}
