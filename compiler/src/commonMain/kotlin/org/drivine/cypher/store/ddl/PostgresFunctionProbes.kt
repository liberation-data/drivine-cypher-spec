package org.drivine.cypher.store.ddl

import org.drivine.DrivineInternalApi

/**
 * How a library finds whether its Postgres session may call the graph's functions a compiler flag gates, so it compiles a
 * statement to call them only where it may (liberation-data/drivine-cypher-spec#566), as [OracleFunctionProbes] does on
 * Oracle. A store an earlier version made, which a user who may not ensure it reads, lacks the functions later layouts make:
 * `<graph>_list_text`, which `toString()` of a list of open kind calls, came with layout 17. Each is found by calling it.
 * drivine4j runs these; TypeScript and Python read them through the JSON entry (`storeStatements`'s `storedFunctions`).
 */
@DrivineInternalApi
object PostgresFunctionProbes {

    /** The statement that calls every function the compiler flag names calls, by the flag's name: `listTextStored`. Each gives a row where the session may call them all. */
    fun probes(graph: String): Map<String, String> =
        calls(graph).mapValues { (_, each) -> "SELECT ${each.values.joinToString(", ")}" }

    /** For each flag of [probes], each function it lets the compiler call, by its name, and a statement that calls that one alone. */
    fun functions(graph: String): Map<String, Map<String, String>> =
        calls(graph).mapValues { (_, each) -> each.mapValues { (_, call) -> "SELECT $call" } }

    private fun calls(graph: String): Map<String, Map<String, String>> {
        val listText = PostgresDdl.listTextName(graph)
        return linkedMapOf("listTextStored" to linkedMapOf(listText to "$listText('[1]'::jsonb)"))
    }

    /**
     * The SQLSTATEs a probe that finds no function to call fails with: `42883` (undefined_function) where there is none, and
     * `42501` (insufficient_privilege) where the session may not call it. Any other error, a connection lost among them, is
     * the statement's to report.
     */
    val NO_FUNCTION: List<String> = listOf("42883", "42501")
}
