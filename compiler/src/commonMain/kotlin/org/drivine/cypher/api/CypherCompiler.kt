package org.drivine.cypher.api

import org.drivine.cypher.CompilerException
import org.drivine.cypher.ParserCaches

import org.drivine.cypher.sql.ColumnKind
import org.drivine.cypher.sql.Failure
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.ResultColumn
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.schema.VectorIndexSpec

/** A store Drivine compiles Cypher to SQL for. */
enum class Store(val id: String) {
    POSTGRES("postgres"),
    ORACLE("oracle"),
    SQLITE("sqlite");

    companion object {
        /** The store named [id], as the JSON request names it: `postgres`, `oracle` or `sqlite`. */
        fun of(id: String): Store? = entries.firstOrNull { it.id == id }
    }
}

/**
 * What the compiler is told of the graph a statement runs over.
 *
 * @param name the graph's name: its tables are `<name>_node` and `<name>_edge`.
 * @param nullsEqualStored on Oracle, whether the store keeps the graph's function that compares two values that may hold
 *   a null, and the one that reads a text as `toFloat` does (drivine4j#696). A store made by an earlier version, or by a
 *   user who may not make a function, has none: compile again with false where [Compiled.storedFunctions] says the
 *   statement calls them and the store hasn't them.
 * @param eraStored on Oracle, whether the store keeps the graph's era functions, likewise: a text whose year may be before
 *   1600 is read through `<name>_era`, which refuses a nanosecond past the microsecond (#779).
 * @param temporalArithmeticStored on Oracle, whether the store keeps the graph's function of temporal arithmetic, likewise: where
 *   it doesn't, `+`, `-`, `*` and `/` of a temporal value read from the store fail by name as the statement runs (drivine4j#418).
 * @param indexedProperties on Oracle, the labels and properties a range index or a one-property uniqueness constraint is
 *   over, each `label to property`: a node a pattern finds by one is read through that index.
 * @param oracleRowsAsText on Oracle, whether a statement that writes and returns rows returns them all as one row of JSON
 *   text, a list in their order, in a column named `rows:json` ([OracleCypherCompiler.ROWS_AS_TEXT]), in place of a row
 *   of `JSON` each. The text is Oracle's extended JSON (`JSON_SERIALIZE(… EXTENDED)`), so a float stays a float: an
 *   object of the one key `$numberDouble` is one, `{"$numberDouble": 2}`, `{"$numberDouble": 2.5}`, and NaN and the
 *   infinities `{"$numberDouble": "Nan"}`, `"Inf"` and `"-Inf"`. Every other value is plain JSON, as the `JSON` rows
 *   hold it: a whole number in full, a text, a temporal value as its ISO 8601 text, a list, a map. A map the statement
 *   returns whose one key is `$numberDouble` is written as a float is, and read as one. One row, as a host reads it while
 *   the driver's prefetch is at least one row (node-oracledb's default is 2).
 *
 *   It is for a host whose Oracle driver can't read an implicit result's `JSON` column: in node-oracledb's thin mode such
 *   a result gives only its prefetched rows, 2 by default and none with `prefetchRows: 0`, with no error
 *   (oracle/node-oracledb#1795), and some values fail with `NJS-126: OSON version 2 is not supported`. A `CLOB` column
 *   is cut short alike, a row each, and a `VARCHAR2` holds too little of a row. It is temporary: Drivine for TypeScript
 *   drops it once a node-oracledb release with the fix ships, and drivine-python once python-oracledb's thin mode, another
 *   driver, is known to read every row (liberation-data/drivine-python#468). A statement that returns no rows, or
 *   reads only, and every statement on the other stores, is compiled alike either way.
 * @param oracleReencodeJson on Oracle, whether each value a statement returns is encoded again, as
 *   `JSON_TRANSFORM(value, KEEP '$')`. A document updated in place comes back as OSON version 2 where the statement doesn't
 *   make it anew, as a node with no stamp is returned, and the thin drivers read only versions 1 and 3: python-oracledb's
 *   thin mode gives `DPY-3021: OSON version 2 is not supported` (oracle/python-oracledb#622), node-oracledb's
 *   `NJS-126` (oracle/node-oracledb#1796). For a host on a thin driver, reading or writing; JDBC reads version 2, so
 *   drivine4j leaves it false. With [oracleRowsAsText] a write's rows are text already, and its reads still need this.
 *   A statement that returns nothing, and every statement on the other stores, is compiled alike either way.
 * @param oracleReadsAsText on Oracle, whether a statement that only reads gives each row's value as its text in Oracle's
 *   extended JSON, a `CLOB` in the column `result`, in place of `JSON`: `JSON_SERIALIZE(… RETURNING CLOB EXTENDED)`, as
 *   [oracleRowsAsText] gives a write's rows. A whole number keeps its digits and a float is marked as one, for a host whose
 *   driver reads a `JSON` value's numbers through a double: node-oracledb's thin mode does, so 9007199254740993 came back
 *   9007199254740992 (#198). The rows keep their order. drivine4j leaves it false, as JDBC keeps a number's digits. A
 *   statement that writes, one compiled typed, and every statement on the other stores, is compiled alike either way.
 * @param indexKinds of [indexedProperties], the kind of each index over a label's property, as `(label, property, kind)`: one
 *   for each the store has, so a property with a range index and a uniqueness constraint over it alone is given twice. On
 *   Oracle, a lookup by a property compares the expressions of the index the store has, and of no other, which it evaluates
 *   as a filter on each row the index gives (liberation-data/drivine-cypher-spec#306): a uniqueness constraint's where there is
 *   one, as Oracle reads through it, else a range index's. Where none is given for a property, as before #306, both are compared.
 * @param vectorIndexes the graph's vector indexes, as its catalog records them: what `db.index.vector.queryNodes` searches by
 *   name, its label, property, dimensions and similarity, as a SQL store keeps no index a statement can name
 *   (liberation-data/drivine-cypher-spec#160). An index not given is refused as Neo4j refuses one that does not exist.
 * @param vectorTables on SQLite, the side table of packed embeddings each vector index's record names (its `object_name`), by the
 *   index's name, where it is made in that form: `db.index.vector.queryNodes` then reads it, and a node it doesn't hold yet
 *   by its JSON. An index not named here is searched by each node's JSON, as one of form 2 is (liberation-data/drivine-cypher-spec#834).
 * @param bindLiterals on every store, whether a constant list or map literal of 16 leaves or more, the outermost, is bound as a
 *   parameter of the statement rather than written into its SQL (`SqlCypherCompiler.bindLiterals`, liberation-data/drivine4j#955):
 *   true where left out. Statements that differ only in such a literal are then one SQL text, which a store parses once. False
 *   writes every literal into the SQL, as before: a host's way out, should a store read a bound literal otherwise.
 * @param listTextStored on Postgres, whether `toString()` of a list of open kind calls the graph's function that writes a list's
 *   text, which a store made at layout 17 or later keeps: false where left out, which writes the text out where it is read, as
 *   the function's body does (liberation-data/drivine-cypher-spec#566). Postgres plans the function's query on every call, and on
 *   a server that JIT-compiles at the default `jit_above_cost` compiles it on every call too, some 17 ms a row; the text written
 *   out costs at most one compile of the statement, some 0.3 s. True only where the probe in `storeStatements`' `storedFunctions`
 *   (`PostgresFunctionProbes`) gives a row: the function is there and JIT won't fire on it. A library asks once for a pool.
 * @param failStored on Postgres and Oracle, whether the store keeps the graph's function that fails a statement with a message
 *   of the compiler's as it runs ([org.drivine.cypher.sql.FailFunction], liberation-data/drivine-cypher-spec#400): false where
 *   left out, and every statement compiles as before, a refusal raised as a row reaches it casting its message to a number,
 *   which Postgres names in its cast's error and Oracle in the ORA-03302 detail line of its ORA-01722. True, such a refusal calls `<graph>_fail`, and the
 *   error's text is the message alone on Postgres, and `ORA-20419: <message>` on Oracle. A store an earlier version made gains
 *   the function when it is next ensured, where its user may make a function: on Oracle compile again with false where
 *   [Compiled.storedFunctions] says the statement calls it and the session may not, as for [nullsEqualStored]. SQLite's
 *   failure gives the message alone already, and is compiled alike either way.
 * @param casingStored on Oracle, whether the store keeps the graph's functions of casing, `<graph>_lower`, `<graph>_lower_short`,
 *   `<graph>_upper` and `<graph>_upper_short` ([OracleCypherCompiler.casingFunctions], liberation-data/drivine-cypher-spec#919):
 *   true where left out, and `toLower()` and `toUpper()` call them, over a CLOB and over a `VARCHAR2` as a text is read. False,
 *   they write the casing out where it is read, some 4 KB of SQL for `toLower()` and 8 KB for `toUpper()` at each of the
 *   forms a text takes, which gives the same text but which Oracle may take past `PGA_AGGREGATE_LIMIT` to parse where a
 *   statement groups and orders by it (ORA-04036). A store an earlier version made gains them when it is next ensured, where
 *   its user may make a function: compile again with false where [Compiled.storedFunctions] says the statement calls them and
 *   the session may not, as for [nullsEqualStored]. A library lowers a `@CaseInsensitive` property's copy by the same flag:
 *   `OracleDdl.lowered` and `OracleDdl.loweredInto`; and plans its schema by it, which samples a refill's keys so:
 *   `StoreSchema.of(ddl, casingStored)`.
 */
data class GraphOptions(
    val name: String,
    val nullsEqualStored: Boolean = true,
    val eraStored: Boolean = true,
    val indexedProperties: Set<Pair<String, String>> = emptySet(),
    val oracleRowsAsText: Boolean = false,
    val oracleReencodeJson: Boolean = false,
    val oracleReadsAsText: Boolean = false,
    val vectorIndexes: List<VectorIndexSpec> = emptyList(),
    val vectorTables: Map<String, String> = emptyMap(),
    val temporalArithmeticStored: Boolean = true,
    val indexKinds: Set<Triple<String, String, IndexKind>> = emptySet(),
    val bindLiterals: Boolean = true,
    val listTextStored: Boolean = false,
    val failStored: Boolean = false,
    val casingStored: Boolean = true,
)

/** What compiling a statement gives: the SQL, or the compiler's refusal of the statement. */
sealed interface CompileResult

/**
 * A statement as SQL.
 *
 * @param sql the statement to run, binding [parameters].
 * @param parameters the values the statement binds, by name: the caller's under the compiler's names for them, and what the
 *   compiler binds of its own, a long constant literal's `_cyl_<n>` among them ([GraphOptions.bindLiterals]). A host binds
 *   each as given, and reads no meaning into a name.
 * @param setup statements to run first, in the same session, binding nothing: on Postgres, a statement that writes is a
 *   function of the session's own (`pg_temp`), which [sql] calls.
 * @param warnings what the compiler warns of, for the host to log.
 * @param nonFinite whether the statement is given NaN or an infinity, or works one out: a store whose JSON holds no such
 *   float then gives it in the rows as a value of its own (`{"$numberDouble": "NaN"}`), which the host reads back.
 * @param storedFunctions on Oracle, which of the graph's stored functions [sql] calls; null on the other stores.
 * @param raisesFloor the write level the store's write floor is raised to before [sql] runs, where it writes and may write a
 *   moment in a time zone by name: the library runs the store's `raiseFloor` (`storeStatements`) first, once for each store in
 *   each process, remembered as raised only once the transaction it ran in commits; null otherwise (liberation-data/drivine-cypher-spec#255).
 * @param columns the columns of the statement's rows, each named as a graph engine names it, and of the kind the compiler
 *   knows it holds: see [ColumnKind]. None for a statement that returns nothing.
 */
data class Compiled(
    val sql: String,
    val parameters: Map<String, Any?>,
    val setup: List<String>,
    val warnings: List<String>,
    val nonFinite: Boolean,
    val storedFunctions: StoredFunctions?,
    val columns: List<ResultColumn> = emptyList(),
    val raisesFloor: Int? = null,
) : CompileResult

/**
 * Which of the graph's stored functions an Oracle statement calls: see [GraphOptions]. [fail] is the function a refusal as the
 * statement runs calls, only where compiled with [GraphOptions.failStored]; [casing], the functions `toLower()` and `toUpper()`
 * call, only where compiled with [GraphOptions.casingStored].
 */
data class StoredFunctions(
    val nullsEqual: Boolean,
    val era: Boolean,
    val temporalArithmetic: Boolean = false,
    val fail: Boolean = false,
    val casing: Boolean = false,
)

/**
 * The compiler refuses the statement, with [message]: what each library throws, as the spec's refusals pin it. Or a
 * full-text search's query ([FullTextSearch]), or a vector search ([VectorSearch]). [failure] is the fail channel's code of a
 * value the compiler fails as it compiles where Neo4j fails it as the statement runs ([CompilerException.failure],
 * liberation-data/drivine-cypher-spec#1047), which a host raises Neo4j's error for; null for every other refusal.
 */
data class Refusal(val message: String, val failure: Failure? = null) : CompileResult, SearchResult, VectorResult

/**
 * Drivine's Cypher compiler: a statement in Drivine's flavour of Cypher, as SQL for Postgres, Oracle or SQLite.
 *
 * The parameters are the values a JVM caller binds: `Long` (or `Int`), `Double`, `String`, `Boolean`, null, lists, maps,
 * bignum's `BigInteger` and `BigDecimal`, a `ByteArray`, and [org.drivine.cypher.json.TemporalValue] for a temporal value,
 * and on the JVM java.time's types too. A host that has no such types gives its parameters as JSON: see [CompileJson].
 */
object CypherCompiler {

    /**
     * The most DFA states the parser's prediction caches hold, for the whole process, before they are made anew: 5,000 where
     * it is not set, about 15 MB at their most (#179). A server that compiles many more distinct statements than about 300
     * may raise it, trading memory for the few tens of microseconds a statement pays after the caches are made anew; see
     * [parserCacheRenewals] for how often they are.
     */
    var parserCacheStates: Int
        get() = ParserCaches.cap
        set(value) {
            require(value >= 1) { "The parser's caches hold at least one DFA state: $value." }
            ParserCaches.cap = value
        }

    /**
     * How many times the parser's caches have been made anew since the process began: a library logs it, at debug, where it
     * has grown since it last looked, so a statement set too large for [parserCacheStates] shows in the log.
     */
    val parserCacheRenewals: Int get() = ParserCaches.renewals

    /** The DFA states the parser's caches hold now. */
    val parserCacheHeld: Int get() = ParserCaches.states()

    fun compile(store: Store, graph: GraphOptions, cypher: String, parameters: Map<String, Any?> = emptyMap()): CompileResult =
        compile(store, graph, cypher, parameters, typed = false)

    /**
     * [cypher] compiled as the [compile] above compiles it, and with [typed] its rows' nodes and relationships tagged with their
     * labels and type, in the columns [ColumnKind.tagged] names. Untyped, the SQL is byte for byte the other's.
     */
    fun compile(store: Store, graph: GraphOptions, cypher: String, parameters: Map<String, Any?>, typed: Boolean): CompileResult {
        val compiler = compiler(store, graph)
        val compiled = try {
            compiler.compile(cypher, parameters, typed)
        } catch (e: Exception) {
            return Refusal(e.message ?: e.toString(), (e as? CompilerException)?.failure)
        }
        val (setup, sql) = if (store == Store.POSTGRES) postgresSetup(compiled.sql) else emptyList<String>() to compiled.sql
        return Compiled(
            sql = sql,
            parameters = compiled.parameters,
            setup = setup,
            warnings = compiler.warnings.toList(),
            nonFinite = compiled.nonFinite,
            storedFunctions = storedFunctions(compiler, setup + sql),
            columns = compiled.columns,
            raisesFloor = compiled.raisesFloor,
        )
    }

    /** The store's compiler of [graph], as a statement and a fragment ([org.drivine.cypher.sql.SqlFragment]) are compiled by. */
    internal fun compiler(store: Store, graph: GraphOptions): SqlCypherCompiler {
        val compiler: SqlCypherCompiler = when (store) {
            Store.POSTGRES -> PostgresCypherCompiler(graph.name, null, listTextStored = graph.listTextStored).apply { failStored = graph.failStored }
            // A property given only with its kind is indexed too.
            Store.ORACLE -> OracleCypherCompiler(graph.name, graph.nullsEqualStored, graph.eraStored, graph.indexedProperties + graph.indexKinds.map { (label, property) -> label to property }, encoder = null, rowsAsText = graph.oracleRowsAsText, reencodeJson = graph.oracleReencodeJson, readsAsText = graph.oracleReadsAsText, temporalArithmeticStored = graph.temporalArithmeticStored)
            Store.SQLITE -> SqliteCypherCompiler(graph.name)
        }
        compiler.vectorIndexes = graph.vectorIndexes
        compiler.vectorTables = graph.vectorTables
        compiler.bindLiterals = graph.bindLiterals
        (compiler as? OracleCypherCompiler)?.apply {
            indexKinds = graph.indexKinds
            failStored = graph.failStored
            casingStored = graph.casingStored
        }
        return compiler
    }

    /**
     * Whether a statement or a fragment [compiler] compiled, as the SQL texts [written], calls each function the store keeps
     * beside the graph, on Oracle: null elsewhere. The function of failure and those of casing are said to be called only where
     * [written] calls them, as the compiler may write SQL it then sets aside.
     */
    internal fun storedFunctions(compiler: SqlCypherCompiler, written: List<String>): StoredFunctions? =
        (compiler as? OracleCypherCompiler)?.let {
            val fail = it.callsStoredFail && written.any { text -> "${it.storedFail}(" in text }
            val casing = it.callsStoredCasing && written.any { text -> it.storedCasing.all.any { name -> "$name(" in text } }
            StoredFunctions(it.callsStoredNullsEqual, it.callsStoredEra, it.callsStoredTemporalArithmetic, fail, casing)
        }

    /**
     * A Postgres statement that writes, split into the function it makes and the call of it. The compiler writes them as one
     * text, which drivine4j's JDBC driver runs as two statements; a driver that binds parameters runs one statement at a
     * time, so the function is made first.
     */
    private fun postgresSetup(sql: String): Pair<List<String>, String> {
        if (!sql.startsWith(PG_FUNCTION)) return emptyList<String>() to sql
        // The function's body is quoted by a tag no text in it holds; the call follows it.
        val at = sql.lastIndexOf(PG_CALL)
        return listOf(sql.substring(0, at)) to sql.substring(at + 1)
    }

    private const val PG_FUNCTION = "CREATE OR REPLACE FUNCTION pg_temp."
    private const val PG_CALL = "\nSELECT cy.result FROM pg_temp."
}
