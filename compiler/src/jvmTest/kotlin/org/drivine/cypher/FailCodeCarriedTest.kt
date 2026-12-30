package org.drivine.cypher

import org.drivine.cypher.sql.FailCode
import org.drivine.cypher.sql.Failure
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * Each statement [FailCodeSqliteTest] runs on SQLite, compiled for Postgres and Oracle, carries the code Neo4j failed it with
 * (liberation-data/drivine-cypher-spec#1019): the compiled SQL writes the failure's text, `<code>|<message>`, as a text its
 * carrier raises, `<graph>_fail`'s, the cast's or a write's `RAISE`, so the store's error starts its message with the code.
 */
class FailCodeCarriedTest {

    /** Each store's compiler, by the carrier it fails with. */
    private val compilers: List<Pair<String, () -> SqlCypherCompiler>> = listOf(
        "Postgres, its cast" to { PostgresCypherCompiler("g") },
        "Postgres, g_fail" to { PostgresCypherCompiler("g").also { it.failStored = true } },
        "Oracle, g_fail" to { OracleCypherCompiler("g").also { it.failStored = true } },
    )

    /**
     * The code as the compiled SQL writes it, at the start of a text its carrier raises, of [statement]: with Neo4j's error code
     * after it where Neo4j gives the statement's failure another than its code's ([neo4jOwn]).
     */
    private fun quoted(code: FailCode, statement: String = "") =
        "'" + Failure(code, "", neo4jOwn.entries.firstOrNull { it.key in statement }?.value ?: code.neo4j).payload()

    /** The statements whose failure Neo4j reports with another error code than its code's, beside the same chain, and that code. */
    private val neo4jOwn = mapOf("toInteger(p.big)" to FailCode.TO_INTEGER_RANGE)

    @Test
    fun `each statement Neo4j fails as it runs carries Neo4j's code in its SQL on Postgres and Oracle`() {
        val wrong = mutableListOf<String>()
        val expected = with(FailCodeSqliteTest) {
            reads.map { (s, code) -> written(s) to code } + writes +
                // The gathered raise carries 22G03>22N01, whichever test held, on each store, as on SQLite.
                gathered.map { (s, _) -> written(s) to FailCode.TYPE_MISMATCH } +
                // Postgres and Oracle work these out in the SQL they are given, where SQLite calls a host function: the code is the SQL's.
                pending.filter { it.second !in storesOwn }.map { (s, code) -> written(s) to code }
        }
        for ((name, compiler) in compilers) for ((statement, code) in expected) {
            // Oracle refuses reduce() in a statement that writes.
            if (compiler() is OracleCypherCompiler && "reduce(" in statement) continue
            val sql = compiler().compile(statement).sql
            if (quoted(code, statement) !in sql) {
                val carried = Regex("'([0-9A-Z_>]+(;[A-Za-z.]+)?)\\|").findAll(sql).map { it.groupValues[1] }.toSet()
                wrong += "$name: $statement: ${quoted(code, statement)} wanted, $carried carried"
            }
        }
        // The rest carry no code: integer division by zero the store fails itself (22012, ORA-01476), which failures.native maps;
        // a duration scaled by NaN fails inside the store's temporal arithmetic function, whose body keeps its message alone until
        // the store layout's next change; and a time's hour of 24 the SQL doesn't test, which Postgres and Oracle both read as
        // midnight (`localtime({hour: 24})` gives 00:00:00, a datetime's the next day's), where Neo4j fails it (22007>22N11).
        for ((name, compiler) in compilers) for ((statement, code) in FailCodeSqliteTest.pending.filter { it.second in storesOwn }) {
            val sql = compiler().compile(FailCodeSqliteTest.written(statement)).sql
            if (listOf("'${code.code}|", "'${code.code};").any { it in sql }) wrong += "$name: $statement: ${code.code} carried, where the store fails it itself: move it to those carried"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    /** The codes of [FailCodeSqliteTest.pending] that no failure in Postgres's or Oracle's SQL writes. */
    private val storesOwn = setOf(FailCode.DIVISION_BY_ZERO, FailCode.TEMPORAL_FIELD_RANGE, FailCode.DURATION_OVERFLOW)

    @Test
    fun `a pattern or a temporal text the store can't read fails with the store's own error, which failures_native maps, and a zone by name with Drivine's own`() {
        // Neo4j 2026.11.0 fails each with 22000>22N11: a pattern it can't read with the error code SemanticError, a text of a day
        // past its month's end and a time zone by no name a zone has with SyntaxError. The SQL hands the pattern and the text to
        // the store, whose own error fails them (Postgres's 2201B and 22008, Oracle's ORA-12725 to ORA-12733 and ORA-01839, which host.yaml's
        // failures.native maps), as a test of either in SQL would need Java's regular expressions or grow every temporal text's
        // read. A zone read as it runs fails with DRIVINE_NOT_HELD whether it names a zone, which Neo4j answers, or none: telling
        // the two apart needs Java's zones, which the SQL has none of yet.
        val wrong = mutableListOf<String>()
        for ((name, compiler) in compilers) {
            for (statement in storesOwnNative) {
                val sql = compiler().compile(FailCodeSqliteTest.written(statement)).sql
                if (listOf("'${FailCode.INVALID_VALUE.code}|", "'${FailCode.INVALID_VALUE.code};").any { it in sql }) wrong += "$name: $statement: carried, where the store fails it itself"
            }
            val zone = compiler().compile(FailCodeSqliteTest.written("RETURN datetime({year: 2020, timezone: p.name})")).sql
            if (quoted(FailCode.DRIVINE_NOT_HELD) + "A time zone" !in zone) wrong += "$name: a zone read as it runs: DRIVINE_NOT_HELD wanted"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    /** Those Postgres and Oracle fail with their own error, which host.yaml's failures.native maps to Neo4j's code. */
    private val storesOwnNative = listOf(
        "RETURN p.name =~ p.pat",
        "RETURN date(p.bad)",
        "RETURN localdatetime(p.bad + 'T10:00')",
        "RETURN datetime(p.bad + 'T10:00Z')",
        "RETURN localtime(p.bad)",
    )

    @Test
    fun `a vector query read as it runs carries Neo4j's code for each failure on every SQL store`() {
        // Neo4j 2026.11.0: null 52N37>22N06; a number, a text, a map or a truth value 52N37>22N38>22N01; a list holding other than
        // numbers, null or lists among them, and one of no length by cosine 52N37>22NBG; of other dimensions 52N37>51N65.
        val codes = listOf(FailCode.VECTOR_NULL, FailCode.VECTOR_TYPE, FailCode.VECTOR_VALUE, FailCode.VECTOR_DIMENSIONS)
        val index = VectorIndexSpec("Chunk", "embedding", 3, SimilarityFunction.COSINE, name = "chunk_cos")
        val wrong = mutableListOf<String>()
        for ((name, compiler) in compilers + ("SQLite" to { SqliteCypherCompiler("g", null) })) {
            val sql = compiler().also { it.vectorIndexes = listOf(index) }
                .compile("MATCH (p:P) CALL db.index.vector.queryNodes('chunk_cos', 1, p.v) YIELD node RETURN node.id").sql
            for (code in codes) if (quoted(code) !in sql) wrong += "$name: ${code.code}"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }
}
