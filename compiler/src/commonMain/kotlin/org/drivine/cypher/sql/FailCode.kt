package org.drivine.cypher.sql

/**
 * What a compiled statement fails with as it runs, named the way Neo4j names its own failure of the same value: its GQLSTATE
 * and the GQLSTATE of each cause beneath it (liberation-data/drivine-cypher-spec#1019). Each failure the compiler writes states
 * one ([Failure]), which every carrier of every store hands on at the start of its message, as [Failure.text] writes it:
 * `<code>|<message>`, so a host reads the code out of the store's error ([of]) and raises the error Neo4j would have, by code,
 * not by the words. Each code here is the chain Neo4j 2026.11.0 gave for a statement that fails as one compiled here fails; where
 * Neo4j gives the statement's answer and the store cannot hold or work it out, the code is [DRIVINE_NOT_HELD], Drivine's own,
 * never one of Neo4j's. host.yaml's `failures` pins each code, its meaning and what a host raises for it.
 *
 * [neo4j] is the error code Neo4j's drivers report beside the GQLSTATE (`Neo.ClientError.Statement.TypeError`), for a host that
 * raises the error by it; null for [DRIVINE_NOT_HELD].
 */
enum class FailCode(chain: String, val neo4j: String?) {

    /** A value of a kind an operator, a condition, an index or a key doesn't take: `true + 1`, `WHERE 1`, `[1][n.name]`, `n.n.foo`. */
    TYPE_MISMATCH("22G03>22N01", "Neo.ClientError.Statement.TypeError"),

    /**
     * A value Neo4j's planner finds is of a kind that can't be read for its items, nor given to `keys()`, `labels()` or `type()`,
     * and fails the statement for over no rows too: `[x IN {a: 1} | x]`, `keys(1)`. A compiled statement fails only as a row
     * reaches it.
     */
    ENTITY_TYPE("22G03>22N27", "Neo.ClientError.Statement.SyntaxError"),

    /**
     * A value that can't be coerced to the number a function reads: `datetime.fromepoch('a', 0)`, and of a list, a map, a truth
     * value or a temporal value read as it runs.
     */
    COERCION("22G03>22N37", "Neo.ClientError.Statement.TypeError"),

    /** A `MERGE` of a property that is null or NaN, which is equal to nothing, so nothing merges: `MERGE (:Q {k: null})`. */
    MERGE_NULL("22G03>22N31", "Neo.ClientError.Statement.SemanticError"),

    /** A list no property holds: of more than one kind, of lists or maps, or holding null: `SET n.x = [1, 'a']`. */
    PROPERTY_LIST("22G03>22N39", "Neo.ClientError.Statement.TypeError"),

    /**
     * A function given an argument of a kind it doesn't take: `abs('a')`, `head(1)`, `toInteger([1])`, `sum()` of a text, and
     * `keys()`, `labels()` or `type()` of a value whose kind only the row tells.
     */
    ARGUMENT_TYPE("22N38>22N01", "Neo.ClientError.Statement.TypeError"),

    /** A function given an argument out of its range: `substring('a', -1)`, `round(1.5, -1)`, `range(1, 3, 0)`. */
    ARGUMENT_VALUE("22N38>22N03", "Neo.ClientError.Statement.ArgumentError"),

    /** A temporal value made of a value that is neither a text nor a map of fields: `date(1)`, `date([1])`. */
    TEMPORAL_CALL("42001>42I51", "Neo.ClientError.Procedure.ProcedureCallFailed"),

    /** A field of a temporal value given as a value of the wrong kind: `date({year: 'a'})`. */
    TEMPORAL_FIELD_TYPE("22G06>22N40", "Neo.ClientError.Statement.TypeError"),

    /** A field of a duration given as a value of the wrong kind: `duration({days: 'a'})`. */
    DURATION_FIELD_TYPE("22G08>22N40", "Neo.ClientError.Statement.TypeError"),

    /** A temporal value made of a map whose fields are all null: `duration({days: null})`. */
    TEMPORAL_FIELD_NULL("22007>22N30", "Neo.ClientError.Statement.ArgumentError"),

    /**
     * Neo4j's invalid value, of any kind: a value it is given that it can't work with, as a regular expression it can't read fails
     * with too (`'a' =~ '['`, with the error code `Neo.ClientError.Statement.SemanticError` beside it). The compiler writes it for a
     * temporal value Neo4j can't make or measure from what it is given, and a field of a date or a time that its kind has none of:
     * `duration.inDays(localtime(), localtime())`, `date('2021-02-30')`, `date().hour`, `localtime().year`.
     */
    INVALID_VALUE("22000>22N11", "Neo.ClientError.Statement.TypeError"),

    /**
     * A field read of a temporal value that has none of the name, of a duration, an epoch, a time zone or an offset among them:
     * `date('2020-01-01').foo`, `date().timezone`, `duration('P1D').hour`.
     */
    TEMPORAL_FIELD_NAME("22G05>22N15", "Neo.ClientError.Statement.TypeError"),

    /** Integer arithmetic past a long's range: `9223372036854775807 + 1`. */
    ARITHMETIC_OVERFLOW("22003>22N28", "Neo.ClientError.Statement.ArithmeticError"),

    /**
     * A number out of the range it is read in: `toInteger('99999999999999999999')`, a negative `SKIP`, a percentile past 1.
     * Neo4j reports `toInteger()` of a text past a long's range with the error code `Neo.ClientError.Statement.TypeError`, the
     * rest with [neo4j]'s `ArgumentError`, beside the one GQLSTATE chain.
     */
    NUMBER_RANGE("22003>22N03", "Neo.ClientError.Statement.ArgumentError"),

    /**
     * A field of a temporal value given out of its range, a day past its month's end, or a year past Neo4j's, from -999999999 to
     * 999999999: `date({month: 13})`.
     */
    TEMPORAL_FIELD_RANGE("22007>22N11", "Neo.ClientError.Statement.ArgumentError"),

    /** A fraction of a second out of its range: `datetime.fromepoch(0, 1000000000)`, `localtime({hour: 1, millisecond: 1000})`. */
    FRACTION_RANGE("22007>22N03", "Neo.ClientError.Statement.ArgumentError"),

    /** A temporal text that can't be parsed: `duration('PT0.0000000001S')`. */
    TEMPORAL_PARSE("22007>22N36", "Neo.ClientError.Statement.SyntaxError"),

    /** A duration whose length passes a long: `duration({months: 9223372036854775807}) + duration('P1M')`. */
    DURATION_OVERFLOW("22015>22N28", "Neo.ClientError.Statement.ArgumentError"),

    /**
     * An integer, or a duration, divided by zero: `1 / 0`, `1 % 0`. On Postgres and Oracle the store raises its own (22012,
     * ORA-01476), which a host maps to it; SQLite's compiled SQL fails by name.
     */
    DIVISION_BY_ZERO("22012>22N28", "Neo.ClientError.Statement.ArithmeticError"),

    /** A property or a label read of a node or a relationship the statement deleted. */
    DELETED_ENTITY("25N13", "Neo.ClientError.Statement.EntityNotFound"),

    /** A node deleted that still has relationships. Neo4j raises it as the transaction commits, a SQL store as the statement runs. */
    DELETE_CONNECTED("G1001", "Neo.ClientError.Schema.ConstraintValidationFailed"),

    /**
     * A uniqueness constraint a write breaks. No compiled statement writes it: each store raises its own (Postgres's 23505,
     * Oracle's ORA-00001, SQLite's SQLITE_CONSTRAINT_UNIQUE), which a host maps to it, as host.yaml's `failures.native` says.
     */
    UNIQUE_CONSTRAINT("22N79>22N80", "Neo.ClientError.Schema.ConstraintValidationFailed"),

    /** A vector index queried with a vector of other dimensions than the index's. */
    VECTOR_DIMENSIONS("52N37>51N65", "Neo.ClientError.Statement.TypeError"),

    /** A vector index queried with null for its vector. */
    VECTOR_NULL("52N37>22N06", "Neo.ClientError.Statement.ArgumentError"),

    /** A vector index queried with a vector that is no list: a text, a number or a map. */
    VECTOR_TYPE("52N37>22N38>22N01", "Neo.ClientError.Statement.TypeError"),

    /** A vector index queried with a vector it can't measure: of no length where it measures by cosine, or a list of other than numbers. */
    VECTOR_VALUE("52N37>22NBG", "Neo.ClientError.Statement.ArgumentError"),

    /**
     * Drivine's own: the statement is Cypher that Neo4j answers, and this store can't hold the value or the compiler can't
     * work it out on it yet: a year past 9999, a time zone by name read as it runs, NaN stored on SQLite, `toString()` of a
     * map read as it runs. Never one of Neo4j's errors.
     */
    DRIVINE_NOT_HELD("DRIVINE_NOT_HELD", null);

    /** The code as a failure's text starts with it: the GQLSTATE, then `>` and the GQLSTATE of each cause beneath it, as Neo4j chains them. */
    val code: String = chain

    /** The GQLSTATE Neo4j gives, the top of [code]: [DRIVINE_NOT_HELD] for Drivine's own. */
    val gqlStatus: String get() = code.substringBefore('>')

    /** The GQLSTATE of each cause beneath [gqlStatus], in Neo4j's order: none for some, two for a vector query of a text. */
    val causes: List<String> get() = code.split('>').drop(1)

    /** A failure with this code and [message]. */
    operator fun invoke(message: String) = Failure(this, message)

    companion object {
        /**
         * The code a failure's text starts with, found anywhere in a store's error, as each store wraps the text in words of its
         * own (`ERROR: `, `invalid input syntax for type integer: "`, `ORA-20419: `): the first group. host.yaml's
         * `failures.pattern` is this, which each host matches as it is.
         */
        const val PATTERN = """(?:^|[^0-9A-Za-z_>])(DRIVINE_NOT_HELD|[0-9A-Z]{5}(?:>[0-9A-Z]{5})*)\|"""

        private val pattern = Regex(PATTERN)

        private val byCode = entries.associateBy { it.code }

        /** The code a store's error [text] carries ([PATTERN]), or null where it carries none of these. */
        fun of(text: String): FailCode? = pattern.findAll(text).firstNotNullOfOrNull { byCode[it.groupValues[1]] }
    }
}

/** A failure a compiled statement writes: its [code] and its [message], as [text] gives the two to a store's carrier. */
data class Failure(val code: FailCode, val message: String) {

    /** The code and the message, as every carrier passes them on: `<code>|<message>` ([FailCode.PATTERN]). */
    val text: String get() = payload()

    /**
     * The one builder of what a failure fails with, `<code>|<message>`: the text the compiler's eager failure hands its carrier
     * ([SqlCypherCompiler.failure]), and the text a failure deferred to one raise later in the statement raises ([FailureSites]),
     * so the two are the same, byte for byte.
     */
    fun payload(): String = "${code.code}|$message"
}

/**
 * The failures one statement defers, each at a site of its own: where a statement tests rows first and raises once after, as a
 * write that sets a flag in a lazy branch and fails at the end, it numbers each failure by [site], keeps the number in an
 * integer column or variable, and raises [payloads] of it, the [Failure.payload] of the site the number names, so a deferred
 * failure carries the code and message its eager form would. One per statement: the numbers are its own. Nothing calls it
 * yet: a statement that writes raises its gathered tests of kinds only the row tells as one failure, `22G03>22N01`
 * (`SqlCypherCompiler.KIND_ONLY_THE_ROW_TELLS`), whichever test held.
 */
class FailureSites {

    private val sites = mutableListOf<Failure>()

    /** The number, 1 or more, of [failure]'s site: the same failure, code and message alike, is given the same number. */
    fun site(failure: Failure): Int = sites.indexOf(failure).let { if (it >= 0) it + 1 else { sites += failure; sites.size } }

    /** Each site's failure, in the order of their numbers, the first numbered 1. */
    val failures: List<Failure> get() = sites.toList()

    /**
     * A SQL `CASE` of the whole number [number], a column or an expression, giving the [Failure.payload] of the site it names,
     * each written as the store writes a text by [literal]; null for a number no site has. Null where no site was numbered.
     */
    fun payloads(number: String, literal: (String) -> String): String? =
        if (sites.isEmpty()) null
        else "CASE $number ${sites.withIndex().joinToString(" ") { (i, f) -> "WHEN ${i + 1} THEN ${literal(f.payload())}" }} END"
}
