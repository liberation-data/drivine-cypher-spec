package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import org.drivine.cypher.sql.SqlCypherCompiler
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.fail

/**
 * A compiler kept and given one statement after another compiles each as a fresh one does (drivine-cypher-spec#977): every
 * statement of the corpus, on each SQL store, under each graph's options the corpus asks it with, compiled through one
 * compiler for each store and options, in the corpus's order, in reverse and in a shuffle of a fixed seed; and every case of
 * `fragments.yaml` alike, through one compiler for each store, as drivine4j keeps one for its fragments. Each answer, its SQL,
 * parameters, warnings and the stored functions it calls, is byte for byte a fresh compiler's.
 *
 * A fresh compiler's answer to each statement is the corpus's own (`corpus.jsonl`, which `jvmOracle` writes and the corpus's
 * digest pins), so a statement is compiled once in each order here, not again fresh. Where a reused compiler's answer differs,
 * the statement is compiled fresh on this JVM too, so an answer the pinned JDK gives apart from this one is no leak.
 *
 * Corpus checks compile each statement with a fresh compiler, so they can't see what one statement leaves for the next: a
 * sweep run by hand found a temporal truncation compiled wrongly after another statement on Oracle (#975), and `toString()`'s
 * name check written otherwise after an `=~` (#953). Each compiler keeps what is a statement's own in one object made anew as
 * each starts (`SqlCypherCompiler.StatementState`, #976); this holds that it does.
 */
class ReusedCompilerSweepTest {

    private val mapper = ObjectMapper()

    private val dir = File(requireNotNull(System.getenv("DRIVINE_ORACLE")) { "DRIVINE_ORACLE names no directory: run ./gradlew jvmOracle" })

    /** A request asked of the JSON entry, the answer a fresh compiler gives it, and what names it in a failure. */
    private class Item(val request: String, val fresh: String, val label: String)

    /** The corpus's statements on [store], in its order: each compiled with its graph's options, typed or not. */
    private fun statements(store: Store, corpus: List<JsonNode>): List<Item> = corpus.mapNotNull { line ->
        val request = line["request"].textValue()
        val tree = mapper.readTree(request)
        if (tree["store"]?.textValue() != store.id || tree["cypher"] == null) return@mapNotNull null
        // Named by its statement, and by what else it asks where it asks more than the graph's name.
        val options = tree.properties().filter { (key, value) -> key !in setOf("store", "cypher", "parameters") && !(key == "graph" && value.size() == 1) }
        val parameters = tree["parameters"]?.takeIf { it.size() > 0 }?.let { " given $it" }.orEmpty()
        Item(request, line["answer"].textValue(), tree["cypher"].textValue() + parameters + if (options.isEmpty()) "" else " (with ${options.joinToString { (k, v) -> "$k: $v" }})")
    }

    /** `fragments.yaml`'s cases on [store], as a library asks them (see `FragmentsTest`), with a fresh compiler's answer. */
    private fun fragments(store: Store, spec: JsonNode): List<Item> = spec["cases"].map { case ->
        val part = listOf("condition", "value", "order").single { case[it] != null }
        val descending = case["descending"]?.let { ", \"descending\": $it" }.orEmpty()
        val request = "{\"store\": \"${store.id}\", \"graph\": {\"name\": ${spec["graph"]}, \"indexedProperties\": ${spec["indexed"]}}, " +
            "\"fragment\": {\"$part\": ${case[part]}$descending, \"variables\": ${spec["variables"]}}, \"parameters\": ${case["parameters"] ?: "{}"}}"
        Item(request, CompileJson.compile(request), "fragment ${case["name"].textValue()}: ${case[part].textValue()}")
    }

    /** [items] answered in [order] by one compiler for each graph's options: a failure for each that a fresh compiler answers otherwise. */
    private fun sweep(store: Store, order: String, items: List<Item>): List<String> {
        val kept = HashMap<GraphOptions, SqlCypherCompiler>()
        val reused = { s: Store, graph: GraphOptions -> kept.getOrPut(graph) { CypherCompiler.compiler(s, graph) } }
        val failures = ArrayList<String>()
        var previous: Item? = null
        for (item in items) {
            val got = CompileJson.compile(item.request, reused)
            if (got != item.fresh) {
                // The pinned JDK's answer may differ from this JVM's: only one a fresh compiler here doesn't give is a leak.
                val fresh = CompileJson.compile(item.request)
                if (got != fresh) failures += failure(store, order, item, previous, fresh, got)
            }
            previous = item
        }
        return failures
    }

    private fun failure(store: Store, order: String, item: Item, previous: Item?, fresh: String, got: String): String {
        val at = fresh.indices.firstOrNull { it >= got.length || fresh[it] != got[it] } ?: fresh.length
        fun around(text: String) = "…" + text.substring(maxOf(0, at - 120), minOf(text.length, at + 200)) + "…"
        return "On ${store.id}, in $order order: ${item.label}\n  compiled after: ${previous?.label ?: "nothing"}\n" +
            "  fresh:  ${around(fresh)}\n  reused: ${around(got)}"
    }

    @Test
    fun aReusedCompilerCompilesEachCorpusStatementAndFragmentAsAFreshOneDoes() {
        val started = System.nanoTime()
        val corpus = dir.resolve("corpus.jsonl").readLines().map { mapper.readTree(it) }
        val spec = mapper.readTree(dir.resolve("fragments.json"))
        val stores = listOf(Store.POSTGRES, Store.ORACLE, Store.SQLITE)
        val sequences = stores.flatMap { store ->
            val statements = statements(store, corpus)
            val fragments = fragments(store, spec)
            listOf(
                "forward" to { list: List<Item> -> list },
                "reverse" to { list: List<Item> -> list.reversed() },
                "shuffled (seed 977)" to { list: List<Item> -> list.shuffled(Random(977)) },
            ).flatMap { (order, ordered) -> listOf(Triple(store, order, ordered(statements)), Triple(store, order, ordered(fragments))) }
        }
        // Each sequence on a thread of its own, with compilers of its own: the longest, Oracle's statements, sets the time. Cut
        // into shorter runs they took no less, as the threads then share the machine, and a run's first statement follows none.
        val pool = Executors.newFixedThreadPool(minOf(sequences.size, Runtime.getRuntime().availableProcessors()))
        val failures = try {
            pool.invokeAll(sequences.map { (store, order, items) -> Callable { sweep(store, order, items) } }).flatMap { it.get() }
        } finally {
            pool.shutdown()
        }
        val compiled = sequences.sumOf { it.third.size }
        println("ReusedCompilerSweepTest: $compiled compiled through reused compilers in ${(System.nanoTime() - started) / 1_000_000} ms, ${failures.size} unlike a fresh compiler.")
        // Every failure, where CI keeps it; the message holds the first.
        File("build/reused-compiler-sweep.txt").writeText(failures.joinToString("\n\n"))
        if (failures.isNotEmpty()) {
            val counts = failures.groupingBy { it.substringBefore(":") }.eachCount().entries.joinToString { (where, n) -> "$n ${where.removePrefix("On ")}" }
            fail("${failures.size} statements compiled through a reused compiler unlike a fresh one ($counts), all in build/reused-compiler-sweep.txt:\n\n" +
                failures.take(20).joinToString("\n\n"))
        }
    }
}
