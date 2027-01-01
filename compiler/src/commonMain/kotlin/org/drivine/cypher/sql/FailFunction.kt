package org.drivine.cypher.sql

import org.drivine.DrivineInternalApi

/**
 * The function Postgres and Oracle keep that fails a statement with a message of the compiler's, as the statement runs
 * (liberation-data/drivine-cypher-spec#400, #706). Where a statement is refused only as a row reaches the refusal, a temporal
 * arithmetic of no kinds Cypher has, `date()` of a number, a key of a list, a deleted node read, `keys()` of a number, the
 * compiler writes a failure there (`SqlCypherCompiler.failure`). Compiled with `GraphOptions.failStored`, that failure calls
 * this function, `<function>('<message> ' || …)`, and the user reads the message alone: on Postgres as the error's text, on
 * Oracle as `ORA-20419: <message>`. Compiled without it, as by default, the failure casts the message to a number, as before:
 * Postgres's error then reads `invalid input syntax for type integer: "<message> …"`, and Oracle's ORA-01722 names only the
 * first character it couldn't convert, and gives the message in its ORA-03302 detail line (`FailCode.beforeContext`).
 *
 * It is optional: the cast is the fallback, and fails the same statements at the same rows. A store an earlier version made
 * gains it when it is next ensured (`PostgresDdl.ensuring`, `OracleDdl.ensuring`), where its user may make a function; the
 * store layout stays as it was. Given null, it gives null, so a session finds whether it may call it by calling it
 * (`OracleFunctionProbes`): a failure's message is never null.
 *
 * SQLite keeps none: its failure calls the host function `FAIL`, which gives the message alone already.
 */
@DrivineInternalApi
object FailFunction {

    /**
     * The function the store of the graph [graph] keeps: what it adds to the graph's name is at most 16 long, as each name the
     * store gives is, so it fits the store's longest name for every graph's name it takes (`SqlStoreDdl.refusal`).
     */
    fun name(graph: String) = "${graph}_fail"

    /** The error Oracle's function raises, beside the function of temporal arithmetic's -20418. */
    const val ORACLE_ERROR = -20419

    /**
     * The most bytes of the message Oracle's function raises: `RAISE_APPLICATION_ERROR` takes a message of at most 2048 bytes,
     * and the function cuts a longer one, by `SUBSTRB`, to this, short of it. A failure's message is a sentence and the value
     * it names, far shorter.
     */
    const val ORACLE_MESSAGE_BYTES = 2000

    /**
     * The Postgres function of the graph [graph], as `CREATE OR REPLACE FUNCTION`: PL/pgSQL, its body a text in quotes, not
     * dollars, so the block `PostgresDdl.ensuring` makes the store in reads it as one statement.
     *
     * It is `VOLATILE`, never `IMMUTABLE` or `STABLE`. Postgres works out an immutable function of constants as it plans the
     * statement, and a stable one as it estimates a comparison (drivine-cypher-spec#399): either would fail a statement over
     * a row it never reaches, as a read that gives null where its kind is wrong does not (#453). A volatile function is worked
     * out only where a row takes the branch that holds it. It is `PARALLEL SAFE`, which raising an error is, so a statement
     * that calls it may still be planned in parallel.
     */
    fun postgres(graph: String): String = """
        CREATE OR REPLACE FUNCTION ${name(graph)}(p text) RETURNS integer LANGUAGE plpgsql VOLATILE PARALLEL SAFE AS '
        BEGIN
            IF p IS NULL THEN
                RETURN NULL;
            END IF;
            RAISE EXCEPTION ''%'', p USING ERRCODE = ''22000'';
        END
        '
    """.trimIndent()

    /**
     * The Oracle function of the graph [graph], with no `CREATE OR REPLACE`, as `OracleDdl` keeps its functions: PL/SQL that
     * raises [ORACLE_ERROR] with the message cut to [ORACLE_MESSAGE_BYTES]. Not `DETERMINISTIC`, so Oracle never reuses one
     * call's outcome for another.
     */
    fun oracle(graph: String): String = """
        FUNCTION ${name(graph)}(p VARCHAR2) RETURN NUMBER IS
        BEGIN
            IF p IS NULL THEN
                RETURN NULL;
            END IF;
            RAISE_APPLICATION_ERROR($ORACLE_ERROR, SUBSTRB(p, 1, $ORACLE_MESSAGE_BYTES));
        END;
    """.trimIndent()
}
