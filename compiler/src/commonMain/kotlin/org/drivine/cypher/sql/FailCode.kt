package org.drivine.cypher.sql

import org.drivine.cypher.CompilerException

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
 * raises the error by it; null for [DRIVINE_NOT_HELD]. Neo4j gives most failures of one chain one error code, but not all: where a
 * site's differs from the chain's, its [Failure] names it, and its text carries it after the chain (`<code>;<neo4j>|<message>`).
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
     * Neo4j's invalid value, of any kind: a value it is given that it can't work with. Neo4j gives it the error code [neo4j]'s
     * `TypeError` but for two: a regular expression it can't read, `'a' =~ '['` ([REGEX_INVALID]), and a temporal value's text that
     * names no day, or a time zone by no name a zone has ([TEMPORAL_TEXT_INVALID]). On Postgres and Oracle the compiler writes
     * neither: the store's own error fails the first two, which host.yaml's `failures.native` maps with Neo4j's error code, and a
     * zone read as it runs fails with [DRIVINE_NOT_HELD]. On SQLite the module's host functions fail all three
     * with this code and Neo4j's error code for each after it: `regexp` a pattern Java refuses, `drivine_temporal` a temporal
     * value's text that names no day (`date('2021-02-30')`) or a zone by no name a zone has. The compiler writes it for a temporal value Neo4j can't make or measure
     * from what it is given, and a field of a date or a time that its kind has none of: `duration.inDays(localtime(), localtime())`,
     * `date().hour`, `localtime().year`.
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
     * Neo4j reports `toInteger()` of a text past a long's range with the error code `Neo.ClientError.Statement.TypeError`, which
     * its failure carries ([TO_INTEGER_RANGE]), the rest with [neo4j]'s `ArgumentError`, beside the one GQLSTATE chain.
     */
    NUMBER_RANGE("22003>22N03", "Neo.ClientError.Statement.ArgumentError"),

    /**
     * A field of a temporal value given out of its range, a day past its month's end, or a year past Neo4j's, from -999999999 to
     * 999999999: `date({month: 13})`.
     */
    TEMPORAL_FIELD_RANGE("22007>22N11", "Neo.ClientError.Statement.ArgumentError"),

    /**
     * A fraction of a second out of its range: `datetime.fromepoch(0, 1000000000)`, `localtime({hour: 1, millisecond: 1000})`;
     * and a temporal text's part past what its year or its form has: `date('2016-W53')`, week 53 of a year of 52, and
     * `duration('P2012-13-01')`, a month of 13 in a duration's alternative form.
     */
    FRACTION_RANGE("22007>22N03", "Neo.ClientError.Statement.ArgumentError"),

    /** A temporal text Neo4j reads in a form of ISO 8601's but can't parse in it: `date('2015-2')`, a month of one digit. */
    TEMPORAL_TEXT_FORM("22007>22N35", "Neo.ClientError.Statement.SyntaxError"),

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
     * A vector index queried for a number of neighbours out of its range, 1 to 2147483647, written or given: `0`, `-1`. The
     * compiler refuses it as the statement compiles, as it reads the number (liberation-data/drivine-cypher-spec#1047).
     */
    VECTOR_NEIGHBOURS("52N37>22N38>22N03", "Neo.ClientError.Statement.ArgumentError"),

    /** A field a temporal value's map names that no temporal value has: `duration({quarters: 1})`. */
    TEMPORAL_FIELD_UNKNOWN("22G0I", "Neo.ClientError.Statement.ArgumentError"),

    /**
     * A field a temporal value's map names that its kind, or the calendar its other fields name, hasn't: `localtime({year: 2020})`,
     * `date({date: x, hour: 1})`, `date({year: 2020, month: 1, week: 1})`, a truncation's `{day: 1, dayOfWeek: 1}`.
     */
    TEMPORAL_FIELD_ASSIGN("22G05>22N40", "Neo.ClientError.Statement.TypeError"),

    /**
     * A temporal value's map that leaves out a field another it names needs: `date({year: 2020, dayOfWeek: 1})`, `date({week: 1})`,
     * `localtime({minute: 1})`, `datetime({time: t, year: 2020})`.
     */
    TEMPORAL_FIELD_MISSING("22007>22N12", "Neo.ClientError.Statement.ArgumentError"),

    /** A temporal value's map that selects a `datetime` beside a `date` or a `time`. */
    TEMPORAL_SELECT_BOTH("22007>22N14", "Neo.ClientError.Statement.ArgumentError"),

    /** A temporal value's map that selects a `date`, a `time` or a `datetime` of a value that is no temporal value: `date({date: 'x'})`. */
    TEMPORAL_CONSTRUCT("22007>22N25", "Neo.ClientError.Statement.ArgumentError"),

    /** `round()` by a mode it has none of: `round(1.5, 0, 'FOO')`. */
    ROUNDING_MODE("22000>22N26", "Neo.ClientError.Statement.ArgumentError"),

    /**
     * A truncation to a unit there is none of: `date.truncate('foo', d)`. Neo4j 2026.11.0 fails it as an error of the database's,
     * not of the statement's, and the code is its own.
     */
    TRUNCATE_UNIT("50N00", "Neo.DatabaseError.Statement.ExecutionFailed"),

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

    /** A failure with this code and [message], and Neo4j's error code for it, [neo4j] where Neo4j gives the site the chain's. */
    operator fun invoke(message: String, neo4j: String? = this.neo4j) = Failure(this, message, neo4j)

    companion object {
        /** An error code of Neo4j's, as its drivers report it: `Neo.ClientError.Statement.SemanticError`. */
        const val NEO4J = """Neo\.[A-Za-z]+\.[A-Za-z]+\.[A-Za-z]+"""

        /** The most causes [PATTERN] reads in a chain after its GQLSTATE: more than any code has. */
        const val MOST_CAUSES = 7

        /** A code, `<code>[;<neo4j>]`: the code the first group, Neo4j's error code the second. [PATTERN] finds it, and a refusal's failure starts with it ([refused]). */
        private const val CODE = """(DRIVINE_NOT_HELD|[0-9A-Z]{5}(?:>[0-9A-Z]{5}){0,$MOST_CAUSES})(?:;($NEO4J))?"""

        /**
         * A refusal's failure's prefix, the text before its first `|`, as [refused] reads it: a code only where this matches the
         * prefix whole, the code the first group, Neo4j's error code the second. host.yaml's `failures.refusalPrefix` is this,
         * which each host matches as it is, whole, never by a search (liberation-data/drivine-cypher-spec#1047).
         */
        const val REFUSAL_PREFIX = CODE

        /**
         * The code a failure's text starts with, found anywhere in a store's error but its context ([CONTEXT]), as each store wraps the
         * text in words of its own (`ERROR: `, `invalid input syntax for type integer: "`, `ORA-20419: `): the code the first
         * group, and Neo4j's error code the second, where the text carries one after the code ([Failure.neo4j]). host.yaml's
         * `failures.pattern` is this, which each host matches as it is. A chain is of [MOST_CAUSES] causes at most, more than any
         * code has: the module's own engine on Kotlin/Native and Wasm repeats a group by recursion, so an unbounded one overflowed
         * the stack on an error holding a chain of 5,000 (`>22N01` again and again, a value a failure names). A longer chain is no
         * code either way, as none is in [entries], and no match starts inside it, after a capital, a digit or a `>`.
         */
        const val PATTERN = """(?:^|[^0-9A-Za-z_>])$CODE\|"""

        /**
         * Where a store's error text goes on into context, which a host never reads a code in ([beforeContext]): Postgres's parts
         * after its message, `Where:`, `Detail:`, `Hint:`, `Position:` or `Location:` as its JDBC driver writes them, `CONTEXT:`,
         * `DETAIL:`, `HINT:`, `QUERY:`, `STATEMENT:` or `LINE <n>:` as libpq does, each after a run of white space, from the run's
         * first character; and Oracle's call stack, `ORA-06512:`, and the ORA-03301 detail line of a unique constraint broken
         * (ORA-00001), which quotes the row's values, each with every line after it. SQLite's error has none. Postgres's `Where:`
         * quotes the SQL of a write's procedure, which holds the text of each of the statement's other failures, and a `Detail:`,
         * like Oracle's ORA-03301, the value a constraint was broken with, so a code found there is none the statement raised.
         *
         * White space is ASCII's, `[ \t\n\x0B\f\r]` (Java's `\s`), on every engine, as `\s` is Unicode's on some (JavaScript's,
         * Python's), which would cut a text at a no-break space before `Where:` where Java's doesn't. A match starts only at a run's
         * first character, which the lookbehind says, as a bare `[ \t\n\x0B\f\r]+` is tried from each character of a run, in
         * time quadratic in it: an error of a value of 40,000 spaces took 12.8 s on the JVM. Java's, JavaScript's and Python's
         * engines try a lookbehind of one character at once; the module's own regular expressions on Kotlin/Native and Wasm try
         * one in time that grows with how far into the text it is, so [beforeContext] finds the same first match by a scan of
         * the text, with no regular expression. host.yaml's `failures.context` is this.
         */
        const val CONTEXT = """(?<![ \t\n\x0B\f\r])[ \t\n\x0B\f\r]+(?:Where|Detail|Hint|Position|Location|CONTEXT|DETAIL|HINT|QUERY|STATEMENT|LINE [0-9]+):|ORA-06512:|ORA-03301:"""

        /** Neo4j's error code for `toInteger()` of a text past a long's range, which its chain, [NUMBER_RANGE]'s, gives `ArgumentError` elsewhere. */
        const val TO_INTEGER_RANGE = "Neo.ClientError.Statement.TypeError"

        /**
         * Neo4j's error code for a temporal value's text that names no day, `date('2021-02-30')`, and a time zone by no name a zone
         * has, `datetime({year: 2020, timezone: 'abc'})`, which their chain, [INVALID_VALUE]'s, gives `TypeError` elsewhere.
         */
        const val TEMPORAL_TEXT_INVALID = "Neo.ClientError.Statement.SyntaxError"

        /** Neo4j's error code for a regular expression it can't read, `'a' =~ '['`, which its chain, [INVALID_VALUE]'s, gives `TypeError` elsewhere. */
        const val REGEX_INVALID = "Neo.ClientError.Statement.SemanticError"

        private val pattern = Regex(PATTERN)

        private val neo4jCode = Regex(NEO4J)

        private val byCode = entries.associateBy { it.code }

        /** The words of [CONTEXT] that follow a run of white space, each before a colon, but for `LINE <n>`. */
        private val contextWords = listOf("Where", "Detail", "Hint", "Position", "Location", "CONTEXT", "DETAIL", "HINT", "QUERY", "STATEMENT")

        /** The lines of [CONTEXT] that are context wherever they start. */
        private val contextLines = listOf("ORA-06512:", "ORA-03301:")

        /** [CONTEXT]'s white space, ASCII's. */
        private fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r'

        /** Whether one of [contextWords] and its colon, or `LINE <n>:`, starts at [at] in [text]. */
        private fun contextWordAt(text: String, at: Int): Boolean {
            if (contextWords.any { text.startsWith(it, at) && text.startsWith(":", at + it.length) }) return true
            if (!text.startsWith("LINE ", at)) return false
            var end = at + 5
            while (end < text.length && text[end] in '0'..'9') end++
            return end > at + 5 && text.startsWith(":", end)
        }

        /**
         * A store's error [text] up to its first [CONTEXT], where a host reads the code: the whole text where it has none. Oracle's
         * lines before its call stack are all read: ORA-01722's ORA-03302 detail line is where the cast of a failure's text to a
         * number, where the store keeps no `<graph>_fail`, carries it. A scan of the text that finds the match [CONTEXT] finds
         * first, each run of white space looked past once, in time linear in the text on every target.
         */
        fun beforeContext(text: String): String {
            var at = 0
            while (at < text.length) {
                if (isSpace(text[at])) {
                    var end = at + 1
                    while (end < text.length && isSpace(text[end])) end++
                    if (contextWordAt(text, end)) return text.substring(0, at)
                    at = end
                } else if (contextLines.any { text.startsWith(it, at) }) return text.substring(0, at)
                else at++
            }
            return text
        }

        /** The code a store's error [text] carries before its context ([beforeContext], [PATTERN]), or null where it carries none of these. */
        fun of(text: String): FailCode? = carried(text)?.code

        /**
         * The code a store's error [text] carries before its context ([beforeContext], [PATTERN]), and Neo4j's error code with it:
         * the one the text carries after the chain, or the code's [neo4j] where it carries none; none for [DRIVINE_NOT_HELD],
         * whatever follows it, which is never one of Neo4j's errors. Null where it carries no code of these.
         */
        fun carried(text: String): Carried? = pattern.findAll(beforeContext(text)).firstNotNullOfOrNull { match ->
            byCode[match.groupValues[1]]?.let { Carried(it, it.neo4j?.let { own -> match.groupValues[2].ifEmpty { own } }) }
        }

        internal fun isNeo4jCode(text: String) = neo4jCode.matches(text)

        /**
         * A refusal's failure's prefix, `<code>[;<neo4j>]`, whole: the code the first group, Neo4j's error code the second. Never
         * [PATTERN]: that finds a code anywhere in a store's error, where a refusal's failure is the compiler's own, code first.
         */
        private val prefix = Regex(REFUSAL_PREFIX)

        /**
         * The code a refusal's failure carries ([org.drivine.cypher.CompilerException.failure], a JSON answer's `failure`,
         * [Failure.payload]), read as host.yaml's `failures.refusals` reads it (liberation-data/drivine-cypher-spec#1047): the
         * text before its first `|`, whole, is the code, with `;` and Neo4j's error code after it or not, and the code is one of
         * [entries]; anything else is no code, null. Neo4j's error code is the one it carries, else the code's [neo4j]; none for
         * [DRIVINE_NOT_HELD], whatever follows it. The message after the bar, which may quote a value of the user's, is never read.
         */
        fun refused(failure: String): Carried? {
            val bar = failure.indexOf('|')
            if (bar < 0) return null
            val match = prefix.matchEntire(failure.substring(0, bar)) ?: return null
            val code = byCode[match.groupValues[1]] ?: return null
            return Carried(code, code.neo4j?.let { own -> match.groupValues[2].ifEmpty { own } })
        }
    }
}

/**
 * The compiler's refusal, as it compiles, of a value Neo4j fails as the statement runs: [message], the refusal's message byte
 * for byte as before, carrying [code]'s failure of it, with Neo4j's error code [neo4j] where it is not the code's own
 * (liberation-data/drivine-cypher-spec#1047). The code is the one the same failure carries where the value is read from a
 * row, or, where the compiler fails the value only as it compiles, the one Neo4j 2026.11.0 gives for it. A refusal of Cypher
 * not compiled yet carries none, but where the store can't hold or work out what Neo4j answers and the same failure at run
 * time carries [FailCode.DRIVINE_NOT_HELD], it carries that.
 */
internal fun refusedAs(code: FailCode, message: String, neo4j: String? = code.neo4j, rootCause: Throwable? = null): CompilerException =
    CompilerException(message, rootCause, failure = code(message, neo4j))

/** What a store's error carries ([FailCode.carried]): the [code], and Neo4j's error code a host raises it with, [neo4j]. */
data class Carried(val code: FailCode, val neo4j: String?)

/**
 * A failure a compiled statement writes: its [code], its [message], and Neo4j's error code for it, [neo4j], the code's own unless
 * Neo4j gives this site another beside the same chain (`toInteger()` of a text past a long's range, `TypeError` where the chain's
 * is `ArgumentError`), as [text] gives them to a store's carrier.
 */
data class Failure(val code: FailCode, val message: String, val neo4j: String? = code.neo4j) {

    init {
        require(neo4j == code.neo4j || code.neo4j != null && neo4j != null && FailCode.isNeo4jCode(neo4j)) {
            "${code.code}: Neo4j's error code is one of Neo4j's, and Drivine's own has none: $neo4j"
        }
    }

    /** The code and the message, as every carrier passes them on: `<code>|<message>`, or `<code>;<neo4j>|<message>` ([FailCode.PATTERN]). */
    val text: String get() = payload()

    /**
     * The one builder of what a failure fails with, `<code>|<message>`, with `;` and [neo4j] after the code where it is not the
     * code's own: the text the compiler's eager failure hands its carrier ([SqlCypherCompiler.failure]), and the text a failure
     * deferred to one raise later in the statement raises ([FailureSites]), so the two are the same, byte for byte.
     */
    fun payload(): String = if (neo4j == code.neo4j) "${code.code}|$message" else "${code.code};$neo4j|$message"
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
