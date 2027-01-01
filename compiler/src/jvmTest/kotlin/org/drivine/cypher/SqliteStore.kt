package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.ddl.SqliteDdl
import org.sqlite.Function
import java.sql.Connection
import java.sql.SQLException

/**
 * A SQLite store, in memory unless a file is given, its tables made as the store's DDL makes them, with the module's host functions and
 * `drivine_cypher`, which carries out the procedure a statement that writes compiles to, as drivine4j's
 * `SqliteCypherFunction` does: for tests that run a statement that writes, and read back what it left.
 */
internal class SqliteStore(
    vectorIndexes: List<org.drivine.schema.VectorIndexSpec> = emptyList(),
    /** Where the store is: in memory, or a file a test opens from two connections, each a store of its own. */
    url: String = "jdbc:sqlite::memory:",
    /** Each vector index's side table, by its name, as a library gives its catalog's (`GraphOptions.vectorTables`, #834). */
    vectorTables: Map<String, String> = emptyMap(),
) : AutoCloseable {
    private val connection: Connection = SqliteHost.connection(url).also { c ->
        // As each library's SQLite connection has it on: a DETACH DELETE of a node takes its relationships by ON DELETE CASCADE.
        c.createStatement().use { s -> s.execute("PRAGMA foreign_keys = ON") }
        c.createStatement().use { s -> SqliteDdl(GRAPH).ddl.forEach { s.execute(it.trimIndent()) } }
        Function.create(c, "drivine_cypher", Procedure(c))
        // drivine_similarity is the module's now, among HostFunctions.all (#834); a test that counts its calls registers its own over it ([register]).
    }

    private val compiler = SqliteCypherCompiler(GRAPH).also { it.vectorIndexes = vectorIndexes; it.vectorTables = vectorTables }

    /**
     * What [cypher] gives, given [parameters]: its rows' first values as JSON text, or `fails` and the message; [typed] as a
     * library compiles it for its typed results, nodes and relationships tagged.
     */
    fun run(cypher: String, parameters: Map<String, Any?> = emptyMap(), typed: Boolean = false): String =
        runCatching { rows(cypher, parameters, typed).toString() }.getOrElse { e -> "fails: ${e.message}" }

    /** The rows [cypher] gives, given [parameters], each its first value as JSON text; it throws where the statement fails. */
    fun rows(cypher: String, parameters: Map<String, Any?> = emptyMap(), typed: Boolean = false): List<String> {
        val compiled = compiler.compile(cypher, parameters, typed)
        return connection.prepareStatement(compiled.sql).use { statement ->
            names(compiled.sql).forEachIndexed { i, name -> statement.setObject(i + 1, compiled.parameters[name]) }
            statement.executeQuery().use { r -> generateSequence { if (r.next()) r.getString(1) ?: "null" else null }.toList() }
        }
    }

    /** The rows [cypher] gives, given [parameters], each its values as JSON text; it throws where the statement fails. */
    fun table(cypher: String, parameters: Map<String, Any?> = emptyMap()): List<List<String>> {
        val compiled = compiler.compile(cypher, parameters)
        return connection.prepareStatement(compiled.sql).use { statement ->
            names(compiled.sql).forEachIndexed { i, name -> statement.setObject(i + 1, compiled.parameters[name]) }
            statement.executeQuery().use { r ->
                generateSequence { if (r.next()) (1..r.metaData.columnCount).map { r.getString(it) ?: "null" } else null }.toList()
            }
        }
    }

    /** Makes the range index over [property] of the nodes of [label], as the store's DDL makes it. */
    fun rangeIndex(label: String, vararg properties: String) = connection.createStatement().use { s ->
        SqliteDdl(GRAPH).createIndex(org.drivine.schema.RangeIndexSpec(label, properties.toList()), null)
            .forEach { s.execute((it as org.drivine.cypher.store.ddl.DdlStatement.Text).statement) }
    }

    /** Runs [sql], which reads no parameter: a table, an index, a fill. */
    fun execute(sql: String) = connection.createStatement().use { s -> s.execute(sql) }

    /** The rows [sql] gives, its parameters `$name` bound from [parameters], each its values as JDBC reads them. */
    fun select(sql: String, parameters: Map<String, Any?> = emptyMap()): List<List<Any?>> =
        connection.prepareStatement(sql).use { statement ->
            names(sql).forEachIndexed { i, name -> statement.setObject(i + 1, parameters[name]) }
            statement.executeQuery().use { r -> generateSequence { if (r.next()) (1..r.metaData.columnCount).map { r.getObject(it) } else null }.toList() }
        }

    /**
     * Registers the functions a full-text search's SQL calls that each library registers itself, as drivine4j does:
     * `drivine_regexp_count` and `drivine_math`. `drivine_fts_words`, the words an FTS5 index holds, and `drivine_lower` are
     * the module's own, among those [SqliteHost] registers (liberation-data/drivine-cypher-spec#834, #916).
     */
    fun registerSearchFunctions() {
        Function.create(connection, org.drivine.cypher.store.SqliteFunctions.REGEXP_COUNT, object : Function() {
            override fun xFunc() {
                val text = value_text(0)
                val expression = value_text(1)
                result(if (text == null || expression == null) 0 else org.drivine.cypher.host.regex.JavaPatterns.of(expression).count(text))
            }
        }, 2, Function.FLAG_DETERMINISTIC)
        Function.create(connection, org.drivine.cypher.store.SqliteFunctions.MATH, object : Function() {
            override fun xFunc() {
                require(value_text(0) == "log") { "only log is registered here" }
                result(Math.log(value_double(1)))
            }
        }, -1, Function.FLAG_DETERMINISTIC)
    }

    /** Registers each library's own `drivine_split` and `drivine_reverse`, which the module doesn't implement, as Java gives them. */
    fun registerTextFunctions() {
        register(org.drivine.cypher.store.SqliteFunctions.SPLIT, object : Function() {
            override fun xFunc() {
                val text = value_text(0) ?: return result()
                result(ObjectMapper().writeValueAsString(text.split(value_text(1) ?: return result())))
            }
        }, 2)
        register(org.drivine.cypher.store.SqliteFunctions.REVERSE, object : Function() {
            override fun xFunc() = value_text(0)?.let { result(StringBuilder(it).reverse().toString()) } ?: result()
        }, 1)
    }

    /** Makes the full-text index over [properties] of the nodes of [label], as the store's DDL makes it (drivine-cypher-spec#834). */
    fun fullTextIndex(label: String, vararg properties: String) = connection.createStatement().use { s ->
        SqliteDdl(GRAPH).createIndex(org.drivine.schema.FullTextIndexSpec(label, properties.toList()), null)
            .forEach { s.execute((it as org.drivine.cypher.store.ddl.DdlStatement.Text).statement) }
    }

    /** Each row [sql] gives, each column as text: SQL as a library or a plain `sqlite3` runs it, not compiled Cypher. */
    fun sql(sql: String): List<List<String?>> = connection.createStatement().use { s ->
        if (!s.execute(sql)) return emptyList()
        s.resultSet.use { r -> buildList { while (r.next()) add((1..r.metaData.columnCount).map { r.getString(it) }) } }
    }

    /** Registers [name] on the store's connection, where a test stands in for a function a library registers. */
    fun register(name: String, function: org.sqlite.Function, arity: Int) = org.sqlite.Function.create(connection, name, function, arity, org.sqlite.Function.FLAG_DETERMINISTIC)

    override fun close() = connection.close()

    /** The names of the parameters `$name` the SQL reads, in the order SQLite numbers them: each at its first, outside a quoted text. */
    private fun names(sql: String): List<String> {
        val names = linkedSetOf<String>()
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            if (c == '\'' || c == '"') {
                var end = i + 1
                while (end < sql.length) if (sql[end] != c) end++ else if (end + 1 < sql.length && sql[end + 1] == c) end += 2 else break
                i = end + 1
            } else if (c == '$') {
                var end = i + 1
                while (end < sql.length && (sql[end].isLetterOrDigit() || sql[end] == '_')) end++
                names += sql.substring(i + 1, end)
                i = end
            } else i++
        }
        return names.toList()
    }

    /** `drivine_cypher(steps, parameters)`, as drivine4j's `SqliteCypherFunction` carries it out, within a savepoint. */
    private class Procedure(private val connection: Connection) : Function() {
        override fun xFunc() {
            val steps = json.readTree(value_text(0))
            val variables = hashMapOf<String, Any?>("cy_params" to value_text(1))
            val rows = mutableListOf<Any?>()
            connection.createStatement().use { it.execute("SAVEPOINT drivine_cypher") }
            try {
                run(steps["steps"], variables, rows)
                connection.createStatement().use { it.execute("RELEASE drivine_cypher") }
            } catch (failure: Throwable) {
                connection.createStatement().use { it.execute("ROLLBACK TO drivine_cypher") }
                connection.createStatement().use { it.execute("RELEASE drivine_cypher") }
                throw failure
            }
            result(rows.joinToString(",", "[", "]") { it?.toString() ?: "null" })
        }

        private fun run(steps: JsonNode, variables: MutableMap<String, Any?>, rows: MutableList<Any?>) {
            for (step in steps) {
                when (val op = step["op"].asText()) {
                    "select" -> variables[step["variable"].asText()] = query(step, variables).firstOrNull()
                    "loop" -> query(step, variables).forEach { item ->
                        variables[step["record"].asText()] = item
                        run(step["body"], variables, rows)
                    }
                    "if" -> if ((query(step, variables).firstOrNull() as? Number)?.toInt() == 1) run(step["body"], variables, rows)
                    "raise" -> throw SQLException(step["message"].asText())
                    "execute" -> {
                        val into = step["variable"]?.takeUnless { it.isNull }?.asText()
                        if (into != null) variables[into] = query(step, variables).firstOrNull()
                        else connection.prepareStatement(step["sql"].asText()).use { s -> bind(s, step, variables); s.executeUpdate() }
                    }
                    "kept" -> variables[step["variable"].asText()] = Kept()
                    "keep" -> (variables[step["variable"].asText()] as Kept) += query(step, variables).firstOrNull()
                    "return" -> rows.addAll(query(step, variables))
                    else -> throw SQLException("drivine_cypher has no step $op.")
                }
            }
        }

        private fun bind(statement: java.sql.PreparedStatement, step: JsonNode, variables: Map<String, Any?>) =
            step["variables"].forEachIndexed { i, name -> statement.setObject(i + 1, variables[name.asText()].let { if (it is Kept) it.json() else it }) }

        /** The step's rows, each its first value: every row, a null among them. */
        private fun query(step: JsonNode, variables: Map<String, Any?>): List<Any?> = connection.prepareStatement(step["sql"].asText()).use { s ->
            bind(s, step, variables)
            s.executeQuery().use { r -> buildList { while (r.next()) add(r.getObject(1).let { if (it is Int) it.toLong() else it }) } }
        }

        private class Kept : ArrayList<Any?>() {
            fun json() = joinToString(",", "[", "]") { it?.toString() ?: "null" }
        }
    }

    companion object {
        const val GRAPH = "g"
        private val json = ObjectMapper()
    }
}
