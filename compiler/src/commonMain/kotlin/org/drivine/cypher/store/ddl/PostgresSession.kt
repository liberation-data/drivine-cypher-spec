package org.drivine.cypher.store.ddl

import org.drivine.DrivineInternalApi

/**
 * What a library's Postgres connection sets before it runs a statement the compiler makes (drivine-cypher-spec#697, #841):
 * no JIT compilation, which Postgres takes `jit_above_cost` of -1 for, so that it doesn't compile the statements the
 * compiler makes for no gain.
 *
 * Postgres JIT-compiles a statement whose planned cost passes `jit_above_cost`, 100,000 by default. The SQL the compiler
 * writes for a join, a walk or a comparison of lists carries branches that never run for most values, and the planner's
 * cost of each counts them, so a statement over tens of thousands of rows passes the threshold where JIT only spends time.
 * A join of two labels of 50,000 nodes each by a property, at a planned cost of 4.2 million, took 422 ms with JIT and
 * 102 ms without: three quarters of each run was JIT's inlining, optimisation and emission. Aggregates over 1,000,000 nodes,
 * the work JIT is for, ran 3% to 12% slower with it. At 10 million JIT ran for none of them, nor for any of Graph Bench's
 * statements at scale 1, and each took as long as at 1 billion.
 *
 * No threshold holds, though (#841). The planner takes 100 rows for each list a statement reads the items of
 * (`jsonb_array_elements`), and a list read within a list, as nested `UNWIND`s, comprehensions and quantifiers read them,
 * multiplies those: the TCK's Quantifier11 [3], three `UNWIND`s of nine items and quantifiers over lists of them, is planned at
 * a cost of 6.56e11, some 65,000 times 10 million, and ran 39 s at that threshold, all of it JIT's, where without JIT it ran
 * 0.2 s. Such a cost grows with each list read within another, however few its items, so it says nothing of the work, and
 * no threshold keeps JIT from the compiler's statements and for a scan that is long indeed. Across the openCypher TCK,
 * 3,896 statements ran 659 s at 10 million and 40 s to 62 s without JIT: two that ran past the harness's 30 s passed, none
 * failed that had passed, and one ran slower, by a tenth of a second.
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
 *   `SET` there would reach another client's statements. There the setting is the database's to hold:
 *   `ALTER ROLE … SET jit_above_cost = -1`, or `ALTER DATABASE`.
 *
 * The user's own threshold wins. A `-c jit_above_cost=…` of theirs in the options they give is put after [OPTIONS], and the
 * last of a setting's options is the one Postgres takes; a `SET jit_above_cost = …` of theirs on a connection holds for the
 * plans made after it. So a user whose statement does scan a great deal, where JIT may pay, turns it back on for that
 * connection. A startup option is taken over a role's or a database's setting, so a user who sets it there turns the
 * library's off, as each library lets them. drivine4j reads these through the Kotlin
 * types; TypeScript and Python through the JSON entry (`storeStatements`'s `session` on Postgres).
 */
@DrivineInternalApi
object PostgresSession {

    /** The planned cost above which Postgres JIT-compiles a statement on a library's connection: -1, never. See the object. */
    const val JIT_ABOVE_COST: Long = -1

    /** The startup options a library opens each of its own connections with. */
    const val OPTIONS: String = "-c jit_above_cost=$JIT_ABOVE_COST"

    /** The statements a library runs each time it takes a connection the application opened, in order: see the object. */
    val STATEMENTS: List<String> = listOf("SET jit_above_cost = $JIT_ABOVE_COST")
}
