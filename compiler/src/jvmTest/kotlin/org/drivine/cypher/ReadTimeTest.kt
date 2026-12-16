package org.drivine.cypher

import org.antlr.v4.kotlinruntime.BailErrorStrategy
import org.antlr.v4.kotlinruntime.CharStreams
import org.antlr.v4.kotlinruntime.CommonTokenStream
import org.antlr.v4.kotlinruntime.atn.PredictionMode
import org.drivine.cypher.grammar.CypherLexer
import org.drivine.cypher.grammar.CypherParser
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * Reading a statement with a large literal costs about what parsing it does: walking the parse tree into the syntax tree
 * adds a fraction to it, not a multiple (#550). Testing each operator by the text of every child of a rule rebuilt the text
 * of each operand's subtree at each level of precedence, and an APOC export's batch of 1,000 node maps took twelve times as
 * long to read as to parse. The bound is a ratio of two timings taken in the same process, so a slower machine slows both;
 * each pair is timed one after the other, so a busy machine slows both alike too.
 */
class ReadTimeTest {

    /** An APOC export's node batch of [rows] rows, as `apoc.export.cypher.all` writes it. */
    private fun nodeBatch(rows: Int): String = (0 until rows).joinToString(", ", "UNWIND [", "] AS row\n") { i ->
        "{_id:$i, properties:{active:${i % 2 == 0}, age:${i % 90}, bio:\"Lorem ipsum dolor sit amet $i\", email:\"p$i@example.com\", " +
            "id:$i, name:\"Person $i\", score:${i / 7.0}, tags:[\"alpha\", \"beta\", \"${i % 13}\"]}}"
    } + "CREATE (n:`UNIQUE IMPORT LABEL`{`UNIQUE IMPORT ID`: row._id}) SET n += row.properties SET n:Person"

    /** The statement parsed as [CypherReader.read] parses it, and not walked. */
    private fun parse(cypher: String) {
        val lexer = CypherLexer(CharStreams.fromString(cypher))
        val parser = CypherParser(CommonTokenStream(lexer))
        val caches = ParserCaches.of(lexer.atn, parser.atn)
        ParserCaches.reading(lexer, caches)
        try {
            parser.apply {
                ParserCaches.predicting(this, caches)
                removeErrorListeners()
                interpreter.predictionMode = PredictionMode.SLL
                errorHandler = BailErrorStrategy()
            }.oC_Cypher()
        } finally {
            ParserCaches.parsed(caches, lexer.atn, parser.atn)
        }
    }

    /** The time [block] takes, in nanoseconds. */
    private fun timed(block: () -> Unit): Long = System.nanoTime().let { start -> block(); System.nanoTime() - start }

    /**
     * The least of [runs] timings of parsing [cypher] and of reading it, in nanoseconds, after [warm] runs of each to warm the JIT
     * and the caches. Each parse is timed just before a read, so a runner busy with other work slows both, where timing every
     * parse first and every read after let a burst of other work land on one side alone, and fail the ratio (seen on CI).
     */
    private fun least(cypher: String, warm: Int = 5, runs: Int = 9): Pair<Long, Long> {
        repeat(warm) { parse(cypher); CypherReader.read(cypher) }
        var parsing = Long.MAX_VALUE
        var reading = Long.MAX_VALUE
        repeat(runs) {
            parsing = minOf(parsing, timed { parse(cypher) })
            reading = minOf(reading, timed { CypherReader.read(cypher) })
        }
        return parsing to reading
    }

    /**
     * Measured on the JVM: read in 165 ms and parsed in 14 before #550's fix, 12 times; read in 23 ms after, under 2 times. Timed
     * so, 20 times over on 12 cores, idle and beside 12 and 24 threads kept busy, the ratio was 1.44 to 1.76. The bound, 6, is
     * over three times that, for a runner with fewer cores and more to do, and half the 12 it guards against. One more
     * measure is taken before failing, and no more, so a busy moment can't fail the build and a slow read can't pass it.
     */
    @Test
    fun `a batch of 1,000 node maps is read in under six times the time it takes to parse`() {
        val cypher = nodeBatch(1_000)
        val first = least(cypher)
        val (parsing, reading) = if (first.second < 6 * first.first) first else least(cypher)
        assertTrue(
            reading < 6 * parsing,
            "read in ${reading / 1_000_000} ms, parsed in ${parsing / 1_000_000} ms: ${"%.2f".format(reading.toDouble() / parsing)} times, twice over",
        )
    }
}
