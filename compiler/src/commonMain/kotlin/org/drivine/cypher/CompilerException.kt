package org.drivine.cypher

import org.drivine.cypher.sql.Failure

/**
 * The compiler's refusal of a statement, or of a value it is given: [message] is what each library throws, as the spec's
 * refusals pin it.
 *
 * drivine4j throws its own `org.drivine.DrivineException`, which names the query it ran, and turns this into one at each of
 * its calls into the compiler, keeping the message, the causes and the stack trace.
 *
 * @param rootCause the error the refusal comes of, if any.
 * @param detail what the refusal says past its pinned message, which no library checks: null until the spec's refusals
 *   have one (drivine-cypher-spec#62). It is a parameter now, so that giving one later changes no signature.
 * @param failure the fail channel's code of a value the compiler fails as it compiles, where Neo4j fails the same value as the
 *   statement runs (liberation-data/drivine-cypher-spec#1047): the [Failure] a compiled statement fails with where it reads the
 *   value from a row, its message this refusal's, byte for byte. A host raises Neo4j's error for it, as it does for the same
 *   failure at run time. Null for a refusal of Cypher not compiled yet, and for every other refusal.
 */
open class CompilerException(
    message: String? = null,
    val rootCause: Throwable? = null,
    val detail: String? = null,
    val failure: Failure? = null,
) : RuntimeException(message ?: rootCause?.message ?: "An unknown error occurred", rootCause) {
    init {
        require(failure == null || failure.message == this.message) { "A refusal's failure has its message: ${failure?.message} is not ${this.message}" }
    }
}
