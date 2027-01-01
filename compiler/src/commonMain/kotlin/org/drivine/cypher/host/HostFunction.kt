package org.drivine.cypher.host

import org.drivine.DrivineInternalApi
import org.drivine.cypher.sql.Failure

/*
 * The functions compiled SQL calls on SQLite (see SqliteFunctions), written once, here, for every host: the native
 * library registers them as a SQLite extension (org.drivine.cypher.sqlite), and a host on the JVM calls them from its
 * own registrations. The spec's host.yaml pins what each gives (HostSpecTest).
 */

/** A SQL value's fundamental type, as SQLite gives an argument's. */
@DrivineInternalApi
enum class SqlType { INTEGER, FLOAT, TEXT, BLOB, NULL }

/** The text encoding a host function prefers its text arguments in, which SQLite converts them to before the call. */
@DrivineInternalApi
enum class TextEncoding { UTF8, UTF16 }

/**
 * A call's arguments, as the host reads them: valid only within the call. A read of a type other than the argument's
 * converts it as SQLite does (`sqlite3_value_double` of a text, for example).
 */
@DrivineInternalApi
interface HostArgs {
    fun type(i: Int): SqlType

    fun isNull(i: Int): Boolean = type(i) == SqlType.NULL

    fun long(i: Int): Long

    fun int(i: Int): Int

    fun double(i: Int): Double

    /** The argument as UTF-8 text, decoded (an invalid sequence as U+FFFD); null where it is NULL. */
    fun text(i: Int): String?

    /** The argument as UTF-16 text, its code units as they are (a lone surrogate kept); null where it is NULL. */
    fun text16(i: Int): String?

    /** The argument as bytes (a text's UTF-8); null where it is NULL. */
    fun blob(i: Int): ByteArray?
}

/** A call's result, as the host writes it. The last one written is the call's. */
@DrivineInternalApi
interface HostResult {
    fun nullValue()

    fun long(value: Long)

    fun int(value: Int)

    fun double(value: Double)

    /** The text, as UTF-8 (a lone surrogate as U+FFFD). */
    fun text(value: String)

    /** The text, as UTF-16: its code units as they are. */
    fun text16(value: String)

    fun blob(value: ByteArray)

    /** Fails the statement with [message]. */
    fun error(message: String)

    /**
     * Fails the statement with [failure], its code first ([Failure.text]): the one way a body fails with a code. A body's
     * [error] carries none ([HostFunction.call]).
     */
    fun fail(failure: Failure) = error(failure.text)
}

/**
 * A body's failure that carries its code, thrown where [HostResult.fail] can't be reached: the host fails the statement with
 * [failure]'s text ([HostFunction.failed]). Any other Throwable carries none.
 */
@DrivineInternalApi
open class CodedFailure(val failure: Failure) : IllegalArgumentException(failure.text)

/** A host function's body: it reads [count] arguments from [args] and writes its result to [result]. */
@DrivineInternalApi
fun interface ScalarBody {
    fun call(args: HostArgs, count: Int, result: HostResult)
}

/**
 * A scalar host function, as SQL calls it: [name], taking [arity] arguments (-1 for any number). [deterministic] where
 * it gives the same result for the same arguments within a statement, so SQLite may use it in an index or factor it out;
 * [innocuous] where it has no side effects and reads nothing outside its arguments, so a trigger or view of an
 * untrusted schema may call it; [directOnly] where it changes state, so only a statement of the host's own may call it.
 * [encoding] is the encoding SQLite converts its text arguments to. It can't be both innocuous and direct-only.
 */
@DrivineInternalApi
class HostFunction(
    val name: String,
    val arity: Int,
    val deterministic: Boolean,
    val innocuous: Boolean = deterministic,
    val directOnly: Boolean = false,
    val encoding: TextEncoding = TextEncoding.UTF8,
    val body: ScalarBody,
) {
    init {
        require(!(innocuous && directOnly)) { "$name can't be both innocuous and direct-only." }
    }

    /**
     * Runs [body], as every host runs it, so that only a failure the body gives its code, with [HostResult.fail] or a
     * [CodedFailure], carries one: a failure's text is read for a code anywhere in it (host.yaml's `failures.pattern`), and a
     * message of the body's own may quote a value it was given, which may read like one (liberation-data/drivine-cypher-spec#1048).
     * So [HostResult.error] writes its message [uncoded], and a host fails the statement with [failed] of what the call throws.
     */
    fun call(args: HostArgs, count: Int, result: HostResult) = body.call(args, count, object : HostResult by result {
        override fun error(message: String) = result.error(uncoded(message))
        override fun fail(failure: Failure) = result.fail(failure)
    })

    @DrivineInternalApi
    companion object {
        /** The text a host fails the statement with for [e], which a call of a function threw: its code first where it has one. */
        fun failed(e: Throwable): String = if (e is CodedFailure) e.failure.text else uncoded(e.message ?: e::class.simpleName ?: "failed")

        /**
         * [message], a failure that carries no code, written so that none can be read in it: each bar as U+00A6 (`¦`), as a code
         * is read only before a bar (host.yaml's `failures`: an uncoded failure's text holds no bar).
         */
        fun uncoded(message: String): String = message.replace('|', '\u00A6')
    }
}
