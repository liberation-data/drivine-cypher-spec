package org.drivine.cypher.store.ddl

import org.drivine.DrivineInternalApi

/**
 * How a library finds whether a Postgres session should call the graph's functions a compiler flag gates, so it compiles a
 * statement to call them only where it should (liberation-data/drivine-cypher-spec#566), as [OracleFunctionProbes] does on
 * Oracle. drivine4j runs these; TypeScript and Python read them through the JSON entry (`storeStatements`'s `storedFunctions`).
 *
 * The one flag, `listTextStored`, is off where a library doesn't ask: `<graph>_list_text`, which `toString()` of a list of open
 * kind calls under it, is a `LANGUAGE sql` function Postgres plans on every call, and on a server that JIT-compiles at the
 * default `jit_above_cost` (100000) compiles on every call too, some 17 ms a row, where the text written out costs at most one
 * compile of the statement. So its probe gives a row only where the function is there and JIT won't fire on it: JIT is off or
 * not available, or `jit_above_cost` is negative or at least [JIT_ABOVE_COST], as Drivine opens a connection with
 * (#697). Any other answer, no row or an error, leaves the flag off: the text written out is never slow
 * past that one compile, and the function called where JIT fires is.
 */
@DrivineInternalApi
object PostgresFunctionProbes {

    /**
     * The `jit_above_cost` at or past which JIT is taken not to fire on the function's query: the one Drivine opens a Postgres
     * connection with (drivine-cypher-spec#697), past the function's query's cost.
     */
    const val JIT_ABOVE_COST: Long = 10_000_000

    /** The condition the probe gives a row under: JIT won't compile the function's query in this session. Every function and setting here is in Postgres 11 and later. */
    private const val JIT_WONT_FIRE =
        "current_setting('jit') = 'off' OR NOT pg_jit_available() OR current_setting('jit_above_cost')::float8 < 0 " +
            "OR current_setting('jit_above_cost')::float8 >= $JIT_ABOVE_COST"

    /**
     * The statement that calls every function the compiler flag names calls, by the flag's name (`listTextStored`): it gives a
     * row where the session may call them all and JIT won't fire on them, and no row, or fails, where the flag stays off.
     */
    fun probes(graph: String): Map<String, String> =
        calls(graph).mapValues { (_, each) -> "SELECT ${each.values.joinToString(", ")} WHERE $JIT_WONT_FIRE" }

    /**
     * For each flag of [probes], each function it lets the compiler call, by its name, and a statement that calls that one
     * alone, with no condition: a library whose probe gives no row or fails names, by these, the function missing, where
     * one is.
     */
    fun functions(graph: String): Map<String, Map<String, String>> =
        calls(graph).mapValues { (_, each) -> each.mapValues { (_, call) -> "SELECT $call" } }

    private fun calls(graph: String): Map<String, Map<String, String>> {
        val listText = PostgresDdl.listTextName(graph)
        return linkedMapOf("listTextStored" to linkedMapOf(listText to "$listText('[1]'::jsonb)"))
    }

    /**
     * The SQLSTATEs a probe that finds no function to call fails with: `42883` (undefined_function) where there is none, and
     * `42501` (insufficient_privilege) where the session may not call it. A library leaves the flag off on any error, these
     * or another; these say the function is missing, which is worth a warning, where another is the connection's to report.
     */
    val NO_FUNCTION: List<String> = listOf("42883", "42501")
}
