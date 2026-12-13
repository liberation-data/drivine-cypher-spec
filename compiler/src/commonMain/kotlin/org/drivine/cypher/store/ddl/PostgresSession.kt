package org.drivine.cypher.store.ddl

import org.drivine.DrivineInternalApi

/**
 * What a library's Postgres connection sets before it runs a statement the compiler makes (drivine-cypher-spec#697): a
 * threshold of JIT compilation high enough that Postgres doesn't compile the statements it compiles for no gain.
 *
 * Postgres JIT-compiles a statement whose planned cost passes `jit_above_cost`, 100,000 by default. The SQL the compiler
 * writes for a join, a walk or a comparison of lists carries branches that never run for most values, and the planner's
 * cost of each counts them, so a statement over tens of thousands of rows passes the threshold where JIT only spends time.
 * A join of two labels of 50,000 nodes each by a property, at a planned cost of 4.2 million, took 422 ms with JIT and
 * 102 ms without: three quarters of each run was JIT's inlining, optimisation and emission. Aggregates over 1,000,000 nodes,
 * the work JIT is for, ran 3% to 12% slower with it. At [JIT_ABOVE_COST], 10 million, JIT ran for none of them, nor for any
 * of Graph Bench's statements at scale 1, and each took as long as at 1 billion.
 *
 * Postgres decides whether to JIT-compile a statement when it plans it, and a driver that prepares a statement keeps its
 * plan, so the threshold is to be in place before a connection prepares anything:
 * - A library sets it as the connection's startup options, [OPTIONS] (JDBC's and node-postgres's `options`, psycopg's
 *   `options` conninfo key), on each connection it opens itself. It holds for the connection's whole life, a pool's
 *   `DISCARD ALL` or `RESET ALL` included.
 * - On a connection the application opens and hands it, whose startup options it can't set, it runs [STATEMENTS] each time
 *   it takes one. They reach only the plans made after them: a statement the application prepared before keeps its own.
 * - A pooler in transaction mode carries neither: PgBouncer refuses a connection whose startup carries `options`, with
 *   SQLSTATE `08P01`, unless its `ignore_startup_parameters` names it, and then drops the setting unheard, and keeps no
 *   session for a `SET`. A library that is refused so connects again without [OPTIONS] and sets nothing, as a session's
 *   `SET` there would reach another client's statements. There the threshold is the database's to hold:
 *   `ALTER ROLE … SET jit_above_cost = 10000000`, or `ALTER DATABASE`.
 *
 * The user's own threshold wins. A `-c jit_above_cost=…` of theirs in the options they give is put after [OPTIONS], and the
 * last of a setting's options is the one Postgres takes. A startup option is taken over a role's or a database's setting, so
 * a user who sets it there turns the library's off, as each library lets them. drivine4j reads these through the Kotlin
 * types; TypeScript and Python through the JSON entry (`storeStatements`'s `session` on Postgres).
 */
@DrivineInternalApi
object PostgresSession {

    /** The planned cost above which Postgres JIT-compiles a statement on a library's connection: see the object. */
    const val JIT_ABOVE_COST: Long = 10_000_000

    /** The startup options a library opens each of its own connections with. */
    const val OPTIONS: String = "-c jit_above_cost=$JIT_ABOVE_COST"

    /** The statements a library runs each time it takes a connection the application opened, in order: see the object. */
    val STATEMENTS: List<String> = listOf("SET jit_above_cost = $JIT_ABOVE_COST")
}
