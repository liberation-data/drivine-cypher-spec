package org.drivine.cypher.store.marker

import org.drivine.DrivineInternalApi
import org.drivine.cypher.store.ddl.OracleDdl
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.cypher.store.ddl.StoreDdl
import org.drivine.cypher.store.ValueLayout

/**
 * What a library's session says of the store layout it writes, and how a store refuses a write of a session that says
 * less (liberation-data/drivine-cypher-spec#623): the half of the version gate a library sets, and the errors it tells
 * apart, each the module's, so every library declares alike and maps the store's refusals alike.
 *
 * A client older than the layout a store holds writes values in its own layout's shape, and they are read wrong after,
 * with no error. On Postgres and Oracle a trigger on the graph's tables is to refuse a write of a session that declares a
 * layout below the store's, or none, as every client before this one does: an older client's write fails loudly in place
 * of being read wrong. The module makes no such trigger yet: until it does, the declaration is read by nothing. Each
 * library declares the layout it writes, [ValueLayout.LAYOUT], on every connection it opens, under [SETTING]:
 * - On Postgres, as the connection's startup options ([postgresOptions], JDBC's and node-postgres's `options`, psycopg's
 *   `options` conninfo key), so a pool's `DISCARD ALL` or `RESET ALL` keeps it; on a connection opened by the application,
 *   whose options a library can't set, [postgresStatement] each time it takes one; and behind a pooler in transaction mode,
 *   which keeps no session, [postgresTransaction] at each transaction's start.
 * - On Oracle, [oracleStatement] in `CLIENTCONTEXT`, which any session may set with no grant, once as each connection
 *   opens. It joins [org.drivine.cypher.store.ddl.OracleSession]'s statements, which each library runs already, when the
 *   gate is made: until then a session that may not call `DBMS_SESSION` (a database that revokes it from `PUBLIC`) would be
 *   refused for a declaration nothing reads.
 * - SQLite has no session a trigger can read, and no gate: a repair ([org.drivine.cypher.store.migrate.LayoutRepairer])
 *   re-encodes what an older client wrote.
 *
 * The declaration is a claim, not a credential: any session may make it. It is enough for the gate's purpose, which is
 * that no older client makes it.
 *
 * The store's refusals ([refusals]) are two, told apart by their codes, never by their messages: [Refusal.VERSION], the
 * version gate's, where the session declares less than the store's layout ("upgrade Drivine"), and [Refusal.MIGRATING],
 * the migration's, where another session migrates the graph ("wait for the migration to end").
 */
@DrivineInternalApi
object LayoutGate {

    /** The name a session declares its layout under, on Postgres a setting and on Oracle a `CLIENTCONTEXT` attribute. */
    const val SETTING = "drivine.layout"

    /** The layout a session of this module's declares: the one it writes. */
    const val LAYOUT: Int = ValueLayout.LAYOUT

    /** Postgres's startup options that declare [LAYOUT] for the connection's whole life, a pool's resets and all. */
    const val postgresOptions: String = "-c $SETTING=$LAYOUT"

    /** Postgres's statement that declares [LAYOUT] for the session, where a library can't set its startup options. */
    const val postgresStatement: String = "SET $SETTING = '$LAYOUT'"

    /** Postgres's statement that declares [LAYOUT] for the transaction alone, at its start, behind a pooler in transaction mode. */
    const val postgresTransaction: String = "SELECT set_config('$SETTING', '$LAYOUT', true)"

    /** Oracle's statement that declares [LAYOUT] for the session, run once as a connection opens. */
    const val oracleStatement: String = "CALL DBMS_SESSION.SET_CONTEXT('CLIENTCONTEXT', '$SETTING', '$LAYOUT')"

    /** A refusal of the store's, by the codes it is raised with on each store. */
    enum class Refusal(val word: String, val postgres: String, val oracle: Int) {
        /**
         * The version gate's: the session declares a layout below the store's, or none. A newer Drivine writes here. On
         * Postgres the codes are of a class of their own, `ZD`, among those the SQL standard leaves to implementations and
         * Postgres uses none of, so no error of Postgres's own reads as one of the gate's.
         */
        VERSION("version", "ZD623", 20623),

        /** The migration's: another session is migrating the graph, and every other session's write waits until it ends. */
        MIGRATING("migrating", "ZD624", 20624),
    }

    /**
     * Oracle's error that wraps a trigger's on a `TRUNCATE`, which a schema trigger refuses: a library reads the error it
     * wraps, its next, or the code in its message, as the refusal.
     */
    const val ORACLE_WRAPPED = 4088

    /**
     * The refusals [ddl]'s store raises, by their words: on Postgres each `{"sqlState": …}`, and on Oracle each
     * `{"errorCode": …, "wrappedBy": [4088]}`, the number without its sign, as a driver gives it; null on a store with no gate.
     */
    fun refusals(ddl: StoreDdl): Map<String, Map<String, Any>>? = when (ddl) {
        is PostgresDdl -> Refusal.entries.associate { it.word to mapOf("sqlState" to it.postgres) }
        is OracleDdl -> Refusal.entries.associate { it.word to mapOf("errorCode" to it.oracle, "wrappedBy" to listOf(ORACLE_WRAPPED)) }
        else -> null
    }

    /** What a library of [ddl]'s store declares, as `storeStatements` gives it: null on a store with no gate. */
    fun declaration(ddl: StoreDdl): Map<String, Any>? = when (ddl) {
        is PostgresDdl -> linkedMapOf(
            "setting" to SETTING, "layout" to LAYOUT,
            "options" to postgresOptions, "statement" to postgresStatement, "transaction" to postgresTransaction,
        )
        is OracleDdl -> linkedMapOf("setting" to SETTING, "layout" to LAYOUT, "statement" to oracleStatement)
        else -> null
    }
}
