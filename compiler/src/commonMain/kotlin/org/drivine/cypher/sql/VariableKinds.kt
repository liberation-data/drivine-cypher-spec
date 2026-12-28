package org.drivine.cypher.sql

import org.drivine.cypher.CompilerException
import org.drivine.cypher.ast.Clause
import org.drivine.cypher.ast.Expression
import org.drivine.cypher.ast.Expression.Binary.Operator
import org.drivine.cypher.ast.Pattern
import org.drivine.cypher.ast.Projection
import org.drivine.cypher.ast.Query
import org.drivine.cypher.ast.RelationshipPattern
import org.drivine.cypher.ast.SetItem

/**
 * The kind of each variable of a statement, as Neo4j works it out when it plans the statement, and the statements it
 * refuses for them: a variable used as two kinds, `MATCH (a)-[a]->()` (Neo4j's VariableTypeConflict), and one bound
 * already where a pattern makes it, `MATCH (a) CREATE (a)` (VariableAlreadyBound). Read from the statement alone, before
 * it is compiled, so a statement that compiles is compiled as it was, and one refused here is refused for what is wrong
 * with it, not for what the compiler does not take yet.
 *
 * Only a kind the statement fixes is known: a pattern's node, relationship, variable-length relationship or path, a value
 * written, and a variable a `WITH` passes on as it is; and, for `size()` alone, an item an `UNWIND` gives of a list
 * written of maps, and a map projection a `WITH` binds (see [Kind.SIZED_MAP]); and, for a text key alone, a temporal value the
 * statement makes and an item an `UNWIND` gives of a list written of texts (see [Kind.TEMPORAL]). Any other value (a property,
 * a parameter, any other unwound item, any other function's result) may be of any kind, and is never refused here as being of
 * another: what it is used as is left to the compiler, as before.
 *
 * [aggregates] is the compiler's test of whether an expression aggregates, outside a nested query of its own, passed in
 * as [Aggregates] has it: after a `WITH` or a `RETURN` that groups, what its `ORDER BY` reads is not what it reads after one
 * that does not. [textGiven] is whether the statement's parameter of a name is given a text, so a key given as one is
 * known to be a text ([textKey]). [noMapGiven] is what the parameter of a name is given as, in words, where that is no map and
 * not null, so that `SET n = $p` of it is refused ([noMap]).
 *
 * Apart from the kinds, each value's [Planned] type is worked out as Neo4j types it when it plans the statement, for one test
 * alone: a function of numbers ([takesNumbers]) of a value Neo4j types as no number is refused, as Neo4j refuses it, where the
 * SQL stores gave null (liberation-data/drivine-cypher-spec#632; see [numbers]). [given] is the value the statement's parameter
 * of a name is given, typed by it as the statement is compiled for each call, and [temporalNoun] names a temporal value of a kind.
 */
internal class VariableKinds(
    private val aggregates: (Expression) -> Boolean,
    private val textGiven: (String) -> Boolean = { false },
    private val noMapGiven: (String) -> String? = { null },
    private val given: (String) -> Any? = { null },
    private val takesNumbers: (Expression.Function) -> Boolean = { false },
    private val temporalNoun: (Temporal) -> String = { "a temporal value" },
) {

    /** A kind of variable: see [VariableKinds]. [noun] names a variable of it, as a message does; a value's kind is named as in [Value.Known]. */
    private enum class Kind(val noun: String) {
        NODE("a node"), RELATIONSHIP("a relationship"), RELATIONSHIPS("a list of relationships"), PATH("a path"),
        INTEGER("an integer"), FLOAT("a float"), TEXT("a text"), BOOLEAN("a truth value"), LIST("a list"), MAP("a map"),

        /**
         * A value Neo4j types a map when it compiles the statement, for `size()` alone (#364): one an `UNWIND` gives of a list
         * written of maps, `UNWIND [{a: 1}] AS m`, or a map projection a `WITH` binds, `WITH n {.a} AS m`. A write of it as a
         * property, or a pattern that reads it as a node, fails only as each row runs, and not over no rows, so it is any
         * value to all else ([fits], [stored]).
         */
        SIZED_MAP("a map"),

        /**
         * A temporal value the statement makes: a temporal function's value, a `WITH` that binds one, or an item an `UNWIND`
         * gives of a list written of them. Neo4j refuses a text key of it when it plans the statement
         * (liberation-data/drivine-cypher-spec#484), and `SET n = x` of it (#485, [noMap]); it is any value to all else ([fits]).
         */
        TEMPORAL("a temporal value"),

        /** An item an `UNWIND` gives of a list written of texts, a text to a key of a temporal value ([textKey]) and to `SET n = x` ([noMap]), and any value to all else ([fits]). */
        UNWOUND_TEXT("a text"),

        /** Any kind at all: a value whose kind the statement leaves open. */
        ANY("a value"),
    }

    /**
     * The variables in scope, by name, each of its kind. Of them, those a `WITH` passes on not, read in its `WHERE` ([dropped]):
     * a value there may read them, but a pattern names none of them (see [use]), in a subquery's too. One bound again within, as a
     * comprehension's variable, is no longer one of them. Of those, the ones a `WITH` that neither groups nor is `DISTINCT`
     * drops that no `WITH` before it had dropped ([shadowing]): Neo4j still reads them there, so a quantified path pattern's group names none of them as its own
     * (see [grouped]). [shadowing] holds the names a subquery has from outside it too, those a `CALL`'s brackets import and those in
     * scope for an `EXISTS { … }` or a `COUNT { … }`: within it, a `WITH`'s or an `UNWIND`'s alias, or a `CALL`'s item, binds
     * none of them again, nor, in an `EXISTS { … }` or a `COUNT { … }`, its `RETURN`'s alias, as Neo4j refuses (its 42N07,
     * drivine4j#819; see [rebinding]); a `WITH` that passes one on as it is keeps it so. A `CALL () { … }` within, which imports
     * none, binds them as its own, but they stay [outer] in it, at any depth, and a `CALL`'s item there names none of them
     * either: Neo4j has it so within an `EXISTS { … }` or a `COUNT { … }`, and the names a `CALL` imports are taken alike.
     *
     * Within the `WHERE` or the order of a `WITH` or a `RETURN` that groups or is DISTINCT, in a subquery there at any depth
     * too, [horizon] holds the names that projection can read, its items and what a subquery reads from outside it: Neo4j
     * reads the brackets of a `CALL (a) { … }` within as of that projection, and refuses one that names any other (its
     * 42N44), though it is the subquery's own (see [called]). Null outside any such projection. A projection that groups
     * within it, in a subquery, holds a horizon of its own there, its items and what its subquery reads from outside it. A
     * `CALL (*) { … }` within imports what its horizon doesn't hold too ([hidden]), but Neo4j refuses a read of it there
     * (its 42N44 too), in a pattern or as a value; a procedure's call, `CALL db.labels() YIELD label WHERE …`, does not hide
     * it. A subquery within, `EXISTS { … }` or `COUNT { … }`, reads as of where it is: what is in scope
     * there joins its horizon, a comprehension's variable or a subquery's own, but not what a `CALL (*)` hides (see [query]).
     */
    private class Scope(
        val kinds: MutableMap<String, Kind> = LinkedHashMap(),
        val dropped: MutableSet<String> = LinkedHashSet(),
        val shadowing: MutableSet<String> = LinkedHashSet(),
        var horizon: Set<String>? = null,
        val hidden: MutableSet<String> = LinkedHashSet(),
        val outer: MutableSet<String> = LinkedHashSet(),
        /** The [Planned] type of each variable Neo4j types as narrower than any value, by name; a variable not here is of any. */
        val planned: MutableMap<String, Planned> = LinkedHashMap(),
    ) {
        fun copy() = Scope(LinkedHashMap(kinds), LinkedHashSet(dropped), LinkedHashSet(shadowing), horizon, LinkedHashSet(hidden), LinkedHashSet(outer), LinkedHashMap(planned))

        /** A copy, with [name] bound within an expression, as a comprehension's variable, of any kind, and of the [Planned] type [type]. */
        fun binding(name: String, type: Planned?) = binding(name).also { scope -> type?.let { scope.planned[name] = it } }

        /** A copy, with [names] bound within an expression, as a comprehension's variable, of any kind. */
        fun binding(vararg names: String) = copy().also { scope -> names.forEach { scope[it] = Kind.ANY } }
        operator fun get(name: String) = kinds[name]
        operator fun set(name: String, kind: Kind) {
            kinds[name] = kind
            planned -= name
            dropped -= name
            shadowing -= name
            hidden -= name
            outer -= name
        }
    }

    /**
     * Refuses [query] where a variable of it is used as two kinds, or made where it is bound already; where a pattern in a
     * `WITH`'s `WHERE` names a variable the `WITH` drops (see [Scope]), or in the `ORDER BY` of one that groups (see
     * [projected]); where a `WITH` or a `RETURN` names two items alike; where a pattern is used as a value, not as a
     * condition (see [valued]); and where a pattern or a subquery is in a property a `CREATE` or a `MERGE` makes, or a value
     * a `MERGE` sets, where Neo4j refuses it (see [made] and [merged]), and as not compiled yet where one is in the properties
     * a `CREATE` or a `MERGE` makes (see [timed]).
     */
    fun check(query: Query): CompilerException? {
        query(query, Scope())
        return inaccessible
    }

    /**
     * The first `CALL (a) { … }` whose brackets name a variable the projection that groups it is within can't read (see
     * [Scope.horizon]): given back by [check], not thrown, as Neo4j refuses a variable not defined anywhere in the statement
     * before it (its 42N62), and the compiler finds those as it compiles.
     */
    private var inaccessible: CompilerException? = null

    /**
     * The first refusal [check] found that the compiler's own tests may name better, where they know the kind of the value
     * refused: IN a number, a text or a truth value, `+` of a map and a value that is no map or list, a temporal value beside a
     * number ([temporalBesideNumber]), and `-` of a temporal value taken away ([subtracted]). The compiler throws it once it has compiled the statement, so `1 IN 1 + 1` is refused as "not an integer" there, and `1 IN size(n.l)` as
     * "not a number" here (liberation-data/drivine-cypher-spec#715).
     */
    var deferred: CompilerException? = null
        private set

    private fun defer(refusal: CompilerException) {
        if (deferred == null) deferred = refusal
    }

    /** [query]'s variables, from those of [outer] it reads: what each part of it returns. */
    private fun query(query: Query, outer: Scope): List<Scope> {
        // Those of [outer] stay in scope after each WITH within, as Neo4j has a subquery read them, but those a WITH outside drops.
        val kept = outer.kinds.filterKeys { name -> name !in outer.dropped }
        // Within a horizon, what [outer] reads joins it, but what a CALL (*) hides, as Neo4j reads a CALL's brackets as of where the subquery is (drivine4j#681).
        val horizon = outer.horizon?.plus(kept.keys - outer.hidden)
        // What it reads from outside, it binds not again (drivine4j#819).
        return (listOf(query.clauses) + query.unions.map { it.clauses }).map { part ->
            clauses(part, outer.copy().also { it.horizon = horizon; it.shadowing += kept.keys }, kept = kept, returning = true)
        }
    }

    /**
     * [clauses] in turn, over [scope]: what their `RETURN` returns, of the kinds it returns. Within a `FOREACH`, [foreach],
     * a `CREATE` or a `MERGE` may name a variable bound already, as Neo4j takes it there. [kept] stay in scope after each
     * `WITH` that does not name them, as what a `CALL`'s brackets import does, and a subquery's variables from outside it.
     * Those of an `EXISTS { … }` or a `COUNT { … }`, [returning], bind with their `RETURN`'s aliases too; and an `UNWIND` binds
     * no variable in scope again (see [redeclared]).
     */
    private fun clauses(
        clauses: List<Clause>, scope: Scope, foreach: Boolean = false, kept: Map<String, Kind> = emptyMap(), returning: Boolean = false,
    ): Scope {
        var current = scope
        var returned = Scope()
        for (clause in clauses) {
            when (clause) {
                is Clause.Match -> {
                    clause.patterns.forEach { matched(it, current) }
                    clause.where?.let { expression(it, current) }
                }
                is Clause.Unwind -> {
                    expression(clause.list, current)
                    valued(clause.list, condition = false)
                    rebinding(clause.variable, current.shadowing)
                    if (clause.variable !in current.shadowing && current[clause.variable] != null && clause.variable !in current.dropped) throw redeclared(clause.variable)
                    val item = itemOf(clause.list, current)
                    current[clause.variable] = (clause.list as? Expression.ListLiteral)?.items
                        ?.takeIf { items -> items.isNotEmpty() && items.all { it is Expression.MapLiteral || it is Expression.MapProjection } }
                        ?.let { Kind.SIZED_MAP }
                        ?: (clause.list as? Expression.ListLiteral)?.items?.takeIf { it.isNotEmpty() }?.let { items ->
                            when {
                                items.all { temporal(it, current) } -> Kind.TEMPORAL
                                items.all { (it as? Expression.Literal)?.value is String } -> Kind.UNWOUND_TEXT
                                else -> null
                            }
                        } ?: Kind.ANY
                    item?.let { current.planned[clause.variable] = it }
                }
                is Clause.With -> {
                    // An item that passes a variable on as it is, WITH m1, binds nothing again.
                    clause.projection.items.forEach { if ((it.expression as? Expression.Variable)?.name != it.name) rebinding(it.name, current.shadowing) }
                    current = projected(clause.projection, current, clause.where, kept.keys).also { next ->
                        // Into its kinds alone, so one an outer WITH's WHERE still reads, kept in a subquery of an order there, stays shadowing (drivine4j#681).
                        kept.forEach { (name, kind) ->
                            if (next[name] == null) {
                                next.kinds[name] = kind
                                current.planned[name]?.let { next.planned[name] = it }
                            }
                        }
                    }
                }
                is Clause.Return -> {
                    // EXISTS { RETURN 'x' AS m1 } binds m1 again, as Neo4j has it (drivine4j#819).
                    if (returning) clause.projection.items.forEach { if ((it.expression as? Expression.Variable)?.name != it.name) rebinding(it.name, current.shadowing) }
                    returned = projected(clause.projection, current, null, kept.keys)
                }
                is Clause.Create -> {
                    val made = mutableSetOf<String>()
                    val before = current.copy()
                    val own = madeBy(clause.patterns, before)
                    clause.patterns.forEach { made(it, current, before, own, made, merging = false, foreach) }
                    clause.patterns.forEach { pattern -> (pattern.nodes.mapNotNull { it.properties } + pattern.relationships.mapNotNull { it.properties }).forEach(::timed) }
                }
                is Clause.Merge -> {
                    merged(clause, current)
                    made(clause.pattern, current, current.copy(), madeBy(listOf(clause.pattern), current), mutableSetOf(), merging = true, foreach)
                    (clause.onCreate + clause.onMatch).forEach { set(it, current) }
                    (clause.pattern.nodes.mapNotNull { it.properties } + clause.pattern.relationships.mapNotNull { it.properties }).forEach(::timed)
                }
                is Clause.Set -> clause.items.forEach { set(it, current) }
                is Clause.Remove -> {}
                is Clause.Delete -> clause.expressions.forEach { expression(it, current) }
                is Clause.VectorSearch -> {
                    expression(clause.k, current)
                    expression(clause.vector, current)
                    clause.node?.let { current[it] = Kind.NODE }
                    clause.score?.let { current[it] = Kind.FLOAT }
                    clause.where?.let { expression(it, current) }
                }
                is Clause.Foreach -> {
                    expression(clause.list, current)
                    valued(clause.list, condition = false)
                    val inner = current.copy()
                    inner[clause.variable] = Kind.ANY
                    itemOf(clause.list, current)?.let { inner.planned[clause.variable] = it }
                    clauses(clause.clauses, inner, foreach = true)
                }
                is Clause.Call -> called(clause, current).let { (kinds, planned) ->
                    kinds.forEach { (name, kind) ->
                        rebinding(name, current.shadowing + current.outer)
                        current[name] = kind
                        planned[name]?.let { current.planned[name] = it }
                    }
                }
            }
        }
        return returned
    }

    /**
     * What [call] returns, of the kinds each of its queries returns, read from the row [scope] holds: only a variable its
     * brackets import, `CALL (a) { … }` or `CALL (*) { … }`, or where it has none its leading `WITH` imports as it is, or
     * with `*`, of the kind it is; any other of the row is a new variable there, as in Neo4j. With the kinds, the [Planned] type
     * of each that every query returns as one.
     */
    private fun called(call: Clause.Call, scope: Scope): Pair<Map<String, Kind>, Map<String, Planned>> {
        // In the WHERE or the order of a projection that groups, Neo4j reads the brackets as of that projection (drivine4j#681).
        scope.horizon?.let { horizon ->
            call.imports?.firstOrNull { it !in horizon }?.let {
                inaccessible = inaccessible ?: CompilerException("$it is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.")
            }
        }
        val query = call.query
        val parts = (listOf(query.clauses) + query.unions.map { it.clauses }).map { clauses ->
            val imported = imports(call, clauses, scope.kinds.keys)
            val inner = scope.kinds.filterTo(LinkedHashMap()) { (name, _) -> name in imported }
            // What a WITH outside drops, imported by a CALL within its WHERE, CALL (*) { … }, stays dropped in the call (drivine4j#504).
            val dropped = scope.dropped.filterTo(LinkedHashSet()) { it in imported }
            val shadowing = scope.shadowing.filterTo(LinkedHashSet()) { it in imported }
            // What CALL (*) imports there that the projection can't read, is refused where it is read (drivine4j#681); not a procedure's.
            val hidden = imported.filterTo(LinkedHashSet()) { it in scope.hidden || (call.importsAll && !call.procedure && scope.horizon?.contains(it) == false) }
            // What its brackets import, it binds not again; and what a subquery around it has from outside stays outer within it (drivine4j#819).
            // What a leading WITH imports, Neo4j has declared in the subquery's own scope, as at the top (see [redeclared]).
            // Not a procedure's: the WITH of its WHERE yields a variable as its item, and one bound already is refused as such, as without one.
            val bracketed = call.imports != null || call.importsAll
            if (bracketed && !call.procedure) shadowing += imported - dropped
            val outer = LinkedHashSet(scope.outer).apply { addAll(scope.shadowing) }
            val planned = scope.planned.filterTo(LinkedHashMap()) { (name, _) -> name in imported }
            clauses(clauses, Scope(inner, dropped, shadowing, scope.horizon, hidden, outer, planned), kept = if (bracketed) inner.filterKeys { it !in dropped } else emptyMap())
        }
        return parts.first().kinds.mapValues { (name, kind) -> if (parts.all { it[name] == kind }) kind else Kind.ANY } to
            parts.first().planned.filter { (name, type) -> parts.all { it.planned[name] == type } }
                // Given where any part's is, whichever is written first ([Planned.given]).
                .mapValues { (name, type) -> type.copy(given = parts.any { it.planned[name]?.given == true }) }
    }

    companion object {
        /**
         * Each variable [query] names, in its patterns and its expressions, a subquery's within among them, whether it binds it
         * anew or not, but a comprehension's, a quantifier's or `reduce()`'s variable where they bind it: as much as Neo4j may
         * read from outside it. It reads a variable a clause within binds, `UNWIND [1] AS a RETURN a`, as the one outside.
         * [scoped], of a `CALL { … }` within only what it imports ([imports]), as a name it doesn't import is a new variable
         * in it: what the SQL step reads from outside, which binds only those.
         */
        internal fun namedIn(query: Query, scoped: Boolean = false): Set<String> {
            val names = LinkedHashSet<String>()
            fun expression(expression: Expression, bound: Set<String> = emptySet()) {
                fun name(name: String) { if (name !in bound) names += name }
                when (expression) {
                    is Expression.Variable -> name(expression.name)
                    is Expression.MapProjection -> {
                        name(expression.variable)
                        expression.elements.forEach { if (it is Expression.MapProjection.Element.Variable) name(it.name) }
                    }
                    is Expression.PatternPredicate -> named(expression.pattern).forEach(::name)
                    // What its pattern names it binds anew, as at the top of a write's properties (drivine4j#814); its WHERE and projection are read below.
                    is Expression.PatternComprehension -> {}
                    is Expression.Exists -> expression.patterns.forEach { named(it).forEach(::name) }
                    is Expression.Subquery -> namedIn(expression.query, scoped).forEach(::name)
                    is Expression.ListComprehension -> {
                        expression(expression.list, bound)
                        listOfNotNull(expression.where, expression.projection).forEach { expression(it, bound + expression.variable) }
                        return
                    }
                    is Expression.Quantifier -> {
                        expression(expression.list, bound)
                        expression.where?.let { expression(it, bound + expression.variable) }
                        return
                    }
                    is Expression.Reduce -> {
                        expression(expression.initial, bound)
                        expression(expression.list, bound)
                        expression(expression.expression, bound + expression.accumulator + expression.variable)
                        return
                    }
                    else -> {}
                }
                parts(expression).forEach { expression(it, bound) }
            }
            fun pattern(pattern: Pattern) {
                names += named(pattern)
                pattern.nodes.forEach { node -> node.properties?.let(::expression) }
                pattern.relationships.forEach { relationship -> relationship.properties?.let(::expression) }
                // A quantified path pattern's own pattern and its WHERE.
                pattern.relationships.forEach { relationship -> relationship.group?.let { group -> pattern(group.pattern); group.where?.let(::expression) } }
            }
            fun projection(projection: Projection) {
                projection.items.forEach { expression(it.expression) }
                projection.orderBy.forEach { expression(it.expression) }
                listOfNotNull(projection.skip, projection.limit).forEach(::expression)
            }
            fun clauses(clauses: List<Clause>) {
                clauses.forEach { clause ->
                    when (clause) {
                        is Clause.Match -> { clause.patterns.forEach(::pattern); clause.where?.let(::expression) }
                        is Clause.Unwind -> expression(clause.list)
                        is Clause.With -> { projection(clause.projection); clause.where?.let(::expression) }
                        is Clause.Return -> projection(clause.projection)
                        is Clause.Create -> clause.patterns.forEach(::pattern)
                        is Clause.Merge -> { pattern(clause.pattern); (clause.onCreate + clause.onMatch).mapNotNull { setValue(it) }.forEach(::expression) }
                        is Clause.Set -> clause.items.mapNotNull { setValue(it) }.forEach(::expression)
                        is Clause.Remove -> {}
                        is Clause.Delete -> clause.expressions.forEach(::expression)
                        is Clause.VectorSearch -> { expression(clause.k); expression(clause.vector); clause.where?.let(::expression) }
                        is Clause.Foreach -> { expression(clause.list); clauses(clause.clauses) }
                        is Clause.Call -> {
                            val within = clause.imports.orEmpty() + namedIn(clause.query, scoped)
                            // Each query of a UNION imports by its own leading WITH. One whose importing WITH imports as no WITH may
                            // is refused when it is compiled; here it imports nothing.
                            names += if (!scoped) within else (listOf(clause.query.clauses) + clause.query.unions.map { it.clauses }).flatMap { clauses ->
                                try { imports(clause, clauses, within) } catch (_: CompilerException) { emptySet() }
                            }
                        }
                    }
                }
            }
            clauses(query.clauses)
            query.unions.forEach { clauses(it.clauses) }
            return names
        }

        /** The variables [pattern] names, its nodes' and its relationships', in the order written. */
        private fun named(pattern: Pattern) =
            pattern.nodes.indices.flatMap { i -> listOfNotNull(pattern.nodes[i].variable, pattern.relationships.getOrNull(i)?.variable) }

        /** The expressions directly within [expression], but those of a pattern or a subquery's query. */
        internal fun parts(expression: Expression): List<Expression> = when (expression) {
            is Expression.Literal, is Expression.Parameter, is Expression.Variable, Expression.CountStar, is Expression.PatternPredicate, is Expression.Subquery -> emptyList()
            is Expression.Property -> listOf(expression.subject)
            is Expression.HasLabels -> listOf(expression.subject)
            is Expression.ListLiteral -> expression.items
            is Expression.MapLiteral -> expression.entries.map { it.second }
            is Expression.MapProjection -> expression.elements.mapNotNull { (it as? Expression.MapProjection.Element.Entry)?.value }
            is Expression.Binary -> listOf(expression.left, expression.right)
            is Expression.Unary -> listOf(expression.operand)
            is Expression.Index -> listOf(expression.subject, expression.index)
            is Expression.Slice -> listOfNotNull(expression.subject, expression.from, expression.to)
            is Expression.Function -> expression.arguments
            is Expression.Case -> listOfNotNull(expression.subject, expression.otherwise) + expression.alternatives.flatMap { listOf(it.first, it.second) }
            is Expression.ListComprehension -> listOfNotNull(expression.list, expression.where, expression.projection)
            is Expression.Quantifier -> listOfNotNull(expression.list, expression.where)
            is Expression.Reduce -> listOf(expression.initial, expression.list, expression.expression)
            is Expression.PatternComprehension -> listOfNotNull(expression.where, expression.projection)
            is Expression.Exists -> listOfNotNull(expression.where)
        }

        /** A `SET` item's value, or none for one that sets labels. */
        private fun setValue(item: SetItem): Expression? = when (item) {
            is SetItem.Property -> item.value
            is SetItem.Replace -> item.value
            is SetItem.Add -> item.value
            is SetItem.Labels -> null
        }

        /**
         * The refusal of [function], a function of numbers, of a value Neo4j types as [noun] when it plans the statement: `abs()
         * takes a number, not a text, as in Neo4j.` (liberation-data/drivine-cypher-spec#607, #632).
         */
        fun numberRefusal(function: Expression.Function, noun: String): CompilerException {
            val name = function.name.lowercase()
            val takes = if (name == "atan2" || name == "round" && function.arguments.size > 1) "numbers" else "a number"
            return CompilerException("${function.name}() takes $takes, not $noun, as in Neo4j.")
        }

        /** Functions whose value Neo4j types as a text ([planned]). */
        private val TEXT_FUNCTIONS = setOf(
            "tostring", "tostringornull", "toupper", "tolower", "upper", "lower", "trim", "ltrim", "rtrim", "btrim", "replace",
            "substring", "left", "right", "type", "elementid", "randomuuid", "normalize", "valuetype",
        )

        /**
         * The [Type]s [iterated] leaves to the compiler, though they are no list: a path and a point, which it refuses as values
         * drivine gives on no store alike, with a message that says what to use.
         */
        private val REFUSED_ELSEWHERE = setOf(Type.PATH, Type.POINT)

        /**
         * A map, a node and a relationship: what `properties()` takes, and what IN is refused here ([expression]), as are a temporal
         * value and a union of no list. IN a number, a text or a truth value is refused by the compiler's own test where it knows
         * the value's kind, which names a number's (drivine4j#420), and here, after it, where only Neo4j's type of it tells
         * ([deferred], liberation-data/drivine-cypher-spec#715).
         */
        private val ENTITIES = setOf(Type.MAP, Type.NODE, Type.RELATIONSHIP)

        /** A number, a text and a truth value, which IN is refused, after the compiler's own test ([deferred]). */
        private val SCALARS = setOf(Type.NUMBER, Type.TEXT, Type.BOOLEAN)

        /**
         * Functions whose value Neo4j types as a number ([planned]), whatever their argument: `1 IN size(n.l)`, `1 IN abs(n.vn)`,
         * `1 IN toInteger(n.vs)` and `1 IN count(*)` are refused when it plans the statement (22NB1, "expected to be LIST but was
         * 'INTEGER'", or 'INTEGER | FLOAT' of `abs()`), and so are `size()` and `head()` of `size(n.l)` (#715, each measured on
         * Neo4j 2026.10).
         */
        private val NUMBER_FUNCTIONS = setOf("size", "abs", "sign", "round", "tointeger", "tofloat", "count", "length")

        /**
         * Functions of texts, by the places of the arguments each takes as a text, which Neo4j refuses a node or a relationship at
         * when it plans the statement ([texts], liberation-data/drivine-cypher-spec#932, each measured on Neo4j 2026.11.0), and
         * which the compiler fails as a row reads one there (`SqlCypherCompiler`'s `TEXT_TAKEN`).
         */
        val TEXT_ARGUMENTS = mapOf(
            "trim" to listOf(0), "ltrim" to listOf(0), "rtrim" to listOf(0), "btrim" to listOf(0), "toupper" to listOf(0), "tolower" to listOf(0),
            "upper" to listOf(0), "lower" to listOf(0), "substring" to listOf(0), "left" to listOf(0), "right" to listOf(0),
            "replace" to listOf(0, 1, 2), "split" to listOf(0, 1),
        )

        /**
         * The functions of texts that take a length or a start, by the place of each and what it is, which Neo4j refuses a value
         * it types as no number at when it plans the statement ([counts], liberation-data/drivine-cypher-spec#997, measured on
         * Neo4j 2026.11.0), and which the compiler fails as a row reads one there (`SqlCypherCompiler`'s `countOf`).
         */
        val COUNT_ARGUMENTS = mapOf(
            "left" to listOf(1 to "length"), "right" to listOf(1 to "length"), "substring" to listOf(1 to "start", 2 to "length"),
        )

        /** Functions of a list alone, which Neo4j refuses of a value that is no list when it plans the statement ([iterated]). */
        private val LIST_FUNCTIONS = setOf("head", "last", "tail")

        /** Functions whose value Neo4j types as a truth value ([planned]). */
        private val BOOLEAN_FUNCTIONS = setOf("toboolean", "tobooleanornull", "isempty", "isnan", "exists")

        /** How a refusal of a value that all of a node's or a relationship's properties are set from starts ([noMap]): `SqlCypherCompiler.NO_MAP`'s words. */
        const val NO_MAP = "All the properties of a node or a relationship are set from a map, a node or a relationship"

        /** The kinds a variable is bound as that are no map, node or relationship, which `SET n = x` of it is refused for ([noMap]). */
        private val NO_MAPS = setOf(
            Kind.INTEGER, Kind.FLOAT, Kind.TEXT, Kind.BOOLEAN, Kind.LIST, Kind.TEMPORAL, Kind.UNWOUND_TEXT, Kind.PATH, Kind.RELATIONSHIPS,
        )

        /** Functions whose value is never a map, node or relationship, as Neo4j types them: a text's, a number's, a list's or an id's. */
        private val NO_MAP_FUNCTIONS = setOf(
            "toupper", "tolower", "trim", "ltrim", "rtrim", "btrim", "replace", "substring", "left", "right", "reverse", "split",
            "tostring", "tostringornull", "tointeger", "tointegerornull", "tofloat", "tofloatornull", "toboolean", "tobooleanornull",
            "size", "length", "abs", "ceil", "floor", "round", "sign", "sqrt", "exp", "log", "log10", "rand", "pi", "e",
            "id", "elementid", "type", "labels", "keys", "range", "nodes", "relationships", "char_length", "character_length",
            "normalize", "lower", "upper", "tail", "sin", "cos", "tan", "asin", "acos", "atan", "atan2", "degrees", "radians",
            "isempty", "isnan", "exists", "randomuuid", "timestamp", "valuetype",
        )

        /**
         * The variables of the row, of [names], that the query [clauses] of [call] imports, as Neo4j has it: those its brackets
         * name, `CALL (a, b) { … }`, or each with `CALL (*) { … }`; with no brackets, those its leading `WITH` names as they are,
         * or each with `WITH *`; none where it has neither, `CALL () { … }` or `CALL { MATCH … }`. The compiler reads a call's
         * scope from it too, so the two agree. Refuses a bracketed name not of the row, and, as Neo4j does (its 42I28), a leading
         * `WITH` that names a variable of the row, or `*`, with anything more: such a `WITH` imports, and one that names none is
         * any `WITH`, `CALL { WITH 1 AS one WHERE … }`.
         */
        fun imports(call: Clause.Call, clauses: List<Clause>, names: Collection<String>): Set<String> {
            val all = names.toSet()
            if (call.importsAll) return all
            call.imports?.let { imports ->
                imports.firstOrNull { it !in all }?.let { throw CompilerException("$it is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.") }
                return imports.toSet()
            }
            val with = clauses.firstOrNull() as? Clause.With ?: return emptySet()
            val leading = with.projection
            if (!leading.star && leading.items.none { (it.expression as? Expression.Variable)?.name in all }) return emptySet()
            val plain = leading.items.all { (it.expression as? Expression.Variable)?.name == it.name }
            if (!plain || with.where != null || leading.distinct || leading.orderBy.isNotEmpty() || leading.skip != null || leading.limit != null) {
                throw CompilerException(
                    "The importing WITH of a CALL { … } names variables of the row alone, as in Cypher: no alias, expression, DISTINCT, WHERE, ORDER BY, SKIP " +
                        "or LIMIT. Import them with CALL (a, b) { … }, and work on them in a WITH after."
                )
            }
            return if (leading.star) all else all intersect leading.items.map { it.name }.toSet()
        }
    }

    /**
     * The scope after a `WITH` or a `RETURN` of [projection] over [scope]: each item of the kind its expression is, and with
     * `*` each variable in scope. Its `WHERE`, [where], and its order read the items, and a variable before it as of any kind;
     * but a pattern in the `WHERE` names only what the `WITH` passes on, and what a `CALL`'s brackets import or a subquery
     * reads from outside it, [kept], as Neo4j has it after a `WITH` that groups or is DISTINCT (drivine4j#504). After one
     * that neither groups nor is DISTINCT, Neo4j reads in the `WHERE` what it drops, but what a `WITH` before had dropped already, so a quantified path pattern's group there
     * names none of them as its own (Neo4j's 42N07, drivine4j#681). After one that groups or is DISTINCT, a term of its order
     * that doesn't aggregate reads only the items, and [kept]: a pattern used as an expression there that names a variable
     * from before is refused, as Neo4j refuses it (its 42N29), where the compiler would read it as a new node that matches every
     * row; an `EXISTS { … }`, a `COUNT { … }` or a pattern comprehension binds such a variable as its own, as Neo4j does
     * (drivine4j#680). Refuses two items of one name (Neo4j's 42N38).
     */
    private fun projected(projection: Projection, scope: Scope, where: Expression?, kept: Set<String> = emptySet()): Scope {
        projection.items.groupBy { it.name }.entries.firstOrNull { it.value.size > 1 }?.let { (name, _) ->
            throw CompilerException("Two items are named $name, as Cypher refuses: name each item of a WITH or a RETURN once, with AS.")
        }
        projection.items.forEach {
            expression(it.expression, scope)
            valued(it.expression, condition = false)
        }
        // What a WITH outside drops stays dropped after a subquery's own WITH, but for an item that names it again.
        // The clauses after it are within whatever projection [scope] is within, as it is.
        val next = if (projection.star) scope.copy() else Scope(dropped = LinkedHashSet(scope.dropped), shadowing = LinkedHashSet(scope.shadowing), horizon = scope.horizon, hidden = LinkedHashSet(scope.hidden), outer = LinkedHashSet(scope.outer))
        val types = projection.items.associate { it.name to planned(it.expression, scope) }
        projection.items.forEach { item ->
            next[item.name] = kindOf(item.expression, scope)
            types[item.name]?.let { next.planned[item.name] = it }
        }
        // An item that passes a name from outside the subquery on as it is, WITH m1, keeps it from outside, so it is bound again no more after (drivine4j#819).
        projection.items.forEach { if ((it.expression as? Expression.Variable)?.name == it.name && it.name in scope.shadowing) next.shadowing += it.name }
        val groups = projection.distinct || projection.items.any { aggregates(it.expression) }
        // Its own WHERE and order are within it, where it groups: they read its items, and what a subquery reads from outside it,
        // within a projection that groups outside it too (drivine4j#681).
        val horizon = if (!groups) scope.horizon else (next.kinds.keys + kept).toSet()
        // What an outer WITH's WHERE reads that it drops stays shadowing in a subquery's order, as in its WHERE, and what a
        // WITH outside dropped stays dropped there, as after it.
        val reading = Scope(scope.kinds.mapValuesTo(LinkedHashMap()) { Kind.ANY }.apply { putAll(next.kinds) }, LinkedHashSet(next.dropped), LinkedHashSet(next.shadowing), horizon, LinkedHashSet(next.hidden), LinkedHashSet(next.outer), LinkedHashMap(next.planned))
        where?.let {
            val dropped = scope.kinds.keys.filterTo(LinkedHashSet(next.dropped)) { name -> next[name] == null && name !in kept }
            // Not one a WITH before had dropped already, which Neo4j reads here no more than there.
            val shadowing = if (groups) LinkedHashSet(next.shadowing) else dropped.filterTo(LinkedHashSet(next.shadowing)) { it !in scope.dropped }
            expression(it, Scope(LinkedHashMap(reading.kinds), dropped, shadowing, horizon, LinkedHashSet(next.hidden), LinkedHashSet(next.outer), LinkedHashMap(next.planned)))
        }
        val items = Scope(scope.kinds.filterKeys { it in kept }.mapValuesTo(LinkedHashMap()) { Kind.ANY }.apply { putAll(next.kinds) }, LinkedHashSet(next.dropped), LinkedHashSet(next.shadowing), horizon, LinkedHashSet(next.hidden), LinkedHashSet(next.outer), LinkedHashMap(next.planned))
        // Read first, so a pattern that names a variable the order can't read is refused for that (42N29), before as a value (42I34), as Neo4j does.
        projection.orderBy.forEach {
            expression(it.expression, if (groups && !aggregates(it.expression)) items.copy() else reading)
            valued(it.expression, condition = false)
        }
        projection.skip?.let { expression(it, scope) }
        projection.limit?.let { expression(it, scope) }
        return next
    }

    /** The kind of [expression], where the statement fixes it: see [VariableKinds]. */
    private fun kindOf(expression: Expression, scope: Scope): Kind = when (expression) {
        is Expression.Variable -> scope[expression.name] ?: Kind.ANY
        // A value's kinds are named as Value.Known names them.
        is Expression.Literal -> Value.Known.of(expression.value)?.let { Kind.valueOf(it.name) } ?: Kind.ANY
        is Expression.ListLiteral -> Kind.LIST
        is Expression.MapLiteral -> Kind.MAP
        is Expression.MapProjection -> Kind.SIZED_MAP
        is Expression.Function -> if (temporal(expression, scope)) Kind.TEMPORAL else Kind.ANY
        else -> Kind.ANY
    }

    /**
     * Whether the statement makes [expression] a temporal value, as Neo4j types it when it plans the statement: a temporal
     * function's value, a variable bound to one ([Kind.TEMPORAL]), an item of a list written of them, or an entry of a map
     * written that holds one. One that only may be, as a `coalesce()`'s or an item unwound beside values of other kinds, is not.
     */
    private fun temporal(expression: Expression, scope: Scope): Boolean = when (expression) {
        is Expression.Function -> expression.name.lowercase().let {
            Temporal.ofFunction(it) != null || it == "datetime.fromepoch" || it == "datetime.fromepochmillis" || it.removeSuffix(".truncate").let { kind -> kind != it && Temporal.ofFunction(kind) != null }
        }
        is Expression.Variable -> scope[expression.name] == Kind.TEMPORAL
        is Expression.Index -> (expression.subject as? Expression.ListLiteral)?.items?.let { items -> items.isNotEmpty() && items.all { temporal(it, scope) } } == true
        is Expression.Property -> (expression.subject as? Expression.MapLiteral)?.entries?.firstOrNull { it.first == expression.key }?.let { temporal(it.second, scope) } == true
        else -> false
    }

    /** Whether the statement makes [key] a text: a text written, a variable bound to one, or a parameter given one ([textGiven]). */
    private fun textKey(key: Expression, scope: Scope): Boolean = when (key) {
        is Expression.Literal -> key.value is String
        is Expression.Parameter -> textGiven(key.name)
        is Expression.Variable -> scope[key.name].let { it == Kind.TEXT || it == Kind.UNWOUND_TEXT }
        else -> false
    }

    /**
     * A pattern a `MATCH` finds, over [scope]: what it names, bound as it names it, or used as it is bound. Its path
     * variable is new, but in a pattern within an expression, [within], where it is the pattern's own.
     */
    private fun matched(pattern: Pattern, scope: Scope, within: Boolean = false) {
        // In the order written, so the first of two kinds is the one the variable is bound as.
        pattern.nodes.forEachIndexed { i, node ->
            node.properties?.let { expression(it, scope) }
            node.variable?.let { use(it, Kind.NODE, scope) }
            val relationship = pattern.relationships.getOrNull(i) ?: return@forEachIndexed
            relationship.properties?.let { expression(it, scope) }
            relationship.group?.let { group -> grouped(group, scope) }
            relationship.variable?.let { use(it, if (relationship.range != null) Kind.RELATIONSHIPS else Kind.RELATIONSHIP, scope) }
        }
        pattern.variable?.let { variable ->
            if (!within && scope[variable] != null) throw CompilerException("$variable is bound already, so a pattern binds no path to it, as in Neo4j.")
            scope[variable] = Kind.PATH
        }
    }

    /**
     * A quantified path pattern's [group]: what it names is a list outside it, of whatever it matched. A name bound outside
     * it, one Neo4j reads where it is, is refused, as Neo4j refuses it (its 42N07): one in scope, and one a `WITH` that
     * neither groups nor is DISTINCT drops, in its `WHERE` ([Scope.shadowing]). The compiler, which no longer has the one a
     * `WITH` dropped, nor in the order of a projection that groups one a subquery reads from outside it, would take it as the
     * group's own (drivine4j#681). One the `WITH` dropped, in its `WHERE` ([Scope.dropped]), is no longer read there.
     */
    private fun grouped(group: RelationshipPattern.Group, scope: Scope) {
        val names = group.pattern.nodes.mapNotNull { it.variable } + group.pattern.relationships.mapNotNull { it.variable }
        names.firstOrNull { (scope[it] != null && it !in scope.dropped) || it in scope.shadowing }?.let { throw CompilerException("$it is bound outside the quantified path pattern that names it.") }
        names.forEach { if (scope[it] == null) scope[it] = Kind.ANY }
    }

    /**
     * [variable] bound again within a subquery, by a `WITH`'s or an `UNWIND`'s alias, a `CALL`'s item, or an `EXISTS { … }`'s
     * or a `COUNT { … }`'s `RETURN` alias, where it is one of [outside], the names the subquery has from outside it (see
     * [Scope.shadowing] and [Scope.outer]), after a `WITH` that passes it on as it is too: Neo4j refuses it (its 42N07,
     * drivine4j#819), where the compiler gave the subquery's own value for it. A `FOREACH`'s variable, and a pattern's,
     * which reads the one from outside, are not refused, as Neo4j takes them. One a `CALL { … }`'s leading `WITH` imports is
     * not from outside: see [redeclared].
     */
    private fun rebinding(variable: String, outside: Set<String>) {
        if (variable !in outside) return
        val refused = CompilerException("The variable $variable is shadowing a variable with the same name from the outer scope, as in Neo4j: rename it.")
        if (!making) throw refused
        shadowed = shadowed ?: refused
    }

    /**
     * [variable] bound again by an `UNWIND` while it is in scope, `MATCH (m1) UNWIND ['u'] AS m1`, after a `WITH` that passes
     * it on, or where a `CALL { … }`'s leading `WITH` imports it, `CALL { WITH m1 UNWIND ['u'] AS m1 … }`, which Neo4j has
     * declared in the subquery's own scope, as at the top: Neo4j refuses it as declared already (its 42N59, "Variable `m1`
     * already declared"), where the compiler gave the `UNWIND`'s value for it (drivine4j#819). One from outside a subquery is
     * refused as shadowing instead (see [rebinding]); a `WITH`'s alias projects it anew, as Neo4j takes it.
     */
    private fun redeclared(variable: String) =
        CompilerException("Variable `$variable` already declared, as in Neo4j: an UNWIND binds no variable in scope again. Rename it.")

    /**
     * Within a property a `CREATE` or a `MERGE` makes ([making]), the first binding again [rebinding] finds, held until
     * [madeHere] has looked: Neo4j refuses a subquery there that binds a variable the same clause makes for that (its 42I58),
     * `CREATE (a), (m {f: COUNT { UNWIND [1] AS a RETURN a }})`, before as one shadowing it (its 42N07).
     */
    private var shadowed: CompilerException? = null
    private var making = false

    /** [properties] a `CREATE` or a `MERGE` makes, read over [scope] as any expression is, but a binding again held in [shadowed]. */
    private fun madeExpression(properties: Expression, scope: Scope) {
        making = true
        try {
            expression(properties, scope)
        } finally {
            making = false
        }
    }

    /** [variable] where a pattern binds it as [kind]: bound so, or used so where it is bound already as that kind. */
    private fun use(variable: String, kind: Kind, scope: Scope) {
        // One a WITH does not pass on, in its WHERE: read there as a new node, it would match every row (drivine4j#504).
        if (variable in scope.dropped) throw CompilerException("$variable is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.")
        read(variable, scope)
        val bound = scope[variable] ?: return scope.set(variable, kind)
        if (!fits(bound, kind)) throw conflict(variable, bound, kind)
    }

    /** [variable] read where it is: one [Scope.hidden] is refused, after a variable not defined anywhere (see [inaccessible]). */
    private fun read(variable: String, scope: Scope) {
        if (variable in scope.hidden) inaccessible = inaccessible ?: CompilerException("$variable is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.")
    }

    /** Whether a variable bound as [bound] may be used where a pattern takes [kind]. */
    private fun fits(bound: Kind, kind: Kind) =
        bound == kind || bound == Kind.ANY || bound == Kind.SIZED_MAP || bound == Kind.TEMPORAL || bound == Kind.UNWOUND_TEXT ||
            (kind == Kind.RELATIONSHIPS && bound == Kind.LIST)

    private fun conflict(variable: String, bound: Kind, used: Kind) =
        CompilerException("$variable is ${bound.noun}, and is used as ${used.noun}: a variable is of one kind, as in Neo4j.")

    /**
     * A pattern a `CREATE` or a `MERGE` makes, over [scope]: each node of it new, or one bound already that it joins
     * up, and each relationship new: a node a pattern of the same `CREATE` made before it is bound already. [made] holds
     * the relationships the clause made before. A relationship bound before the clause, as one, is left to the compiler,
     * which refuses it as not compiled yet, as the spec has it. Within a `FOREACH`, [foreach], Neo4j takes a variable bound
     * already in each of these places, and only one of another kind is refused. [before] is the scope before the clause,
     * and [own] the variables the clause makes (see [madeBy]): a property it makes reads none of them (see [madeHere]), and
     * a pattern in the properties of a node made with no relationship names none of those bound before it either (see
     * [declared]); and none is a node, a relationship, a path or a map, nor a list of maps or lists (see [stored]).
     */
    private fun made(pattern: Pattern, scope: Scope, before: Scope, own: Set<String>, made: MutableSet<String>, merging: Boolean, foreach: Boolean) {
        val clause = if (merging) "MERGE" else "CREATE"
        pattern.nodes.forEach { node ->
            node.properties?.let {
                madeExpression(it, scope)
                madeHere(it, own, clause)
                shadowed?.let { shadowed = null; throw it }
                if (pattern.relationships.isEmpty() && !foreach) declared(it, before)
                valued(it, condition = false)
                properties(it, scope)
            }
            val variable = node.variable ?: return@forEach
            val bound = scope[variable]
            if (bound == null) {
                scope[variable] = Kind.NODE
                return@forEach
            }
            if (!foreach && (node.labels.isNotEmpty() || node.mapped)) {
                throw CompilerException("$variable is bound already, so a CREATE or MERGE makes no node of it with labels or properties.")
            }
            if (pattern.relationships.isEmpty()) {
                if (!foreach) throw CompilerException("$variable is bound already, so a $clause makes no node of it, as in Neo4j.")
                return@forEach
            }
            if (!fits(bound, Kind.NODE)) throw conflict(variable, bound, Kind.NODE)
        }
        pattern.relationships.forEach { relationship ->
            relationship.properties?.let {
                madeExpression(it, scope)
                madeHere(it, own, clause)
                shadowed?.let { shadowed = null; throw it }
                valued(it, condition = false)
                properties(it, scope)
            }
            val variable = relationship.variable ?: return@forEach
            if (foreach) return@forEach scope.set(variable, scope[variable] ?: Kind.RELATIONSHIP)
            val bound = scope[variable]
            if (bound != null && (bound != Kind.RELATIONSHIP || variable in made)) {
                throw CompilerException("$variable is bound already, so a $clause makes no relationship of it, as in Neo4j.")
            }
            scope[variable] = Kind.RELATIONSHIP
            made += variable
        }
        pattern.variable?.let { variable -> if (scope[variable] == null) scope[variable] = Kind.PATH }
    }

    /** The variables [patterns] make, a `CREATE`'s or a `MERGE`'s: each its nodes, its relationships or its path name that [before] has not bound. */
    private fun madeBy(patterns: List<Pattern>, before: Scope): Set<String> =
        patterns.flatMap { named(it) + listOfNotNull(it.variable) }.filterTo(LinkedHashSet()) { before[it] == null }

    /**
     * Refuses a property a `CREATE` or a `MERGE` makes, [properties], that reads a variable the same [clause] makes, of [own],
     * as Neo4j refuses it: in a pattern used as an expression (its 42N29, as for a variable not bound at all), `CREATE (a),
     * (m {f: NOT (a)-->()})`; and anywhere else (its 42I58), as the variable, a property of it or in `EXISTS { … }` or
     * `COUNT { … }`, `CREATE (a {name: 'x'}), (m {f: a.name})`, the node itself `CREATE (m {f: m.k})` among them. A
     * comprehension's variable, and what a pattern comprehension's pattern names, are bound anew, as in Neo4j, and are not
     * refused for it: `[(a)-->(x) | x]` matches any node as `a`, and so does a pattern in its `WHERE` that names it; any
     * other read of it there is refused (see [reads]).
     */
    private fun madeHere(properties: Expression, own: Set<String>, clause: String) {
        if (own.isEmpty()) return
        patternsIn(properties, emptySet()) { pattern, comprehension, inner ->
            if (comprehension) return@patternsIn
            named(pattern).firstOrNull { it in own && it !in inner }?.let { throw undefined(it) }
        }
        reads(properties, own, emptySet())?.let {
            throw CompilerException(
                "Creating an entity ($it) and referencing that entity in a property definition in the same $clause is not allowed, as in Neo4j: " +
                    "only reference variables created in earlier clauses. Make it in a clause before, or SET the property after."
            )
        }
        // Any other name of the clause's own, at any depth, is one Neo4j reads as a variable bound anew there (drivine4j#814).
        if (mentionsIn(properties).any { it in own }) {
            throw CompilerException("A variable a CREATE or a MERGE makes, read inside a pattern or a comprehension in its own properties, is Cypher, and is not compiled to SQL yet.")
        }
    }

    /**
     * Refuses [properties], those of any node or relationship a `CREATE` or a `MERGE` makes, within a `FOREACH` too, as not
     * compiled yet where it holds, at any depth, a pattern, a pattern comprehension, `EXISTS { … }` or `COUNT { … }`
     * (drivine4j#814). No position is kept: Neo4j reads such a read of the graph at another moment than a SQL store, which
     * reads each row's before it writes it. Neo4j reads a `CREATE`'s before it writes any of its rows, so `UNWIND [1, 2] AS i
     * CREATE (m:M {c: COUNT { (:M) }})` stores 0 and 0, not 0 and 1; and a `MERGE`'s after it makes the element, so
     * `MERGE (n)-[r:R {f: NOT (n)-->()}]->(m)` stores false, and `UNWIND [1, 2, 3] AS i MERGE (m:M {f: size([(x:M)-[*0..1]->()
     * | x])})` makes one node, counting itself, where a SQL store makes three. Read after what Neo4j refuses of the clause.
     */
    private fun timed(properties: Expression) {
        val reads = mutableListOf<Expression>()
        mentionsIn(properties, reads)
        if (reads.isNotEmpty()) {
            throw CompilerException("A pattern or a subquery in the properties a CREATE or a MERGE makes is Cypher, and is not compiled to SQL yet. Work it out in a WITH before the clause.")
        }
    }

    /**
     * Every name [expression] holds, at any depth, whatever binds it: each variable it reads, each a comprehension, a
     * quantifier or `reduce()` binds, each a pattern names, a map projection's and its selectors, and each a subquery's query
     * holds (see [mentionsIn]). Each pattern, pattern comprehension, `EXISTS { … }` and `COUNT { … }` it holds, at any depth,
     * is added to [reads] (see [timed]).
     */
    private fun mentionsIn(expression: Expression, reads: MutableList<Expression>? = null): Set<String> {
        val names = LinkedHashSet<String>()
        fun pattern(pattern: Pattern) {
            names += named(pattern) + listOfNotNull(pattern.variable)
            (pattern.nodes.mapNotNull { it.properties } + pattern.relationships.mapNotNull { it.properties }).forEach { names += mentionsIn(it, reads) }
            // A quantified path pattern's own pattern and its WHERE.
            pattern.relationships.forEach { relationship -> relationship.group?.let { group -> pattern(group.pattern); group.where?.let { names += mentionsIn(it, reads) } } }
        }
        if (expression is Expression.PatternPredicate || expression is Expression.PatternComprehension || expression is Expression.Exists || expression is Expression.Subquery) {
            reads?.add(expression)
        }
        when (expression) {
            is Expression.Variable -> names += expression.name
            is Expression.MapProjection -> {
                names += expression.variable
                expression.elements.forEach { if (it is Expression.MapProjection.Element.Variable) names += it.name }
            }
            is Expression.PatternPredicate -> pattern(expression.pattern)
            is Expression.PatternComprehension -> pattern(expression.pattern)
            is Expression.Exists -> expression.patterns.forEach(::pattern)
            is Expression.ListComprehension -> names += expression.variable
            is Expression.Quantifier -> names += expression.variable
            is Expression.Reduce -> names += listOf(expression.accumulator, expression.variable)
            is Expression.Subquery -> names += mentionsIn(expression.query, reads)
            else -> {}
        }
        parts(expression).forEach { names += mentionsIn(it, reads) }
        return names
    }

    /** Every name [query] holds, at any depth, as [mentionsIn] reads an expression: what each clause binds or reads. */
    private fun mentionsIn(query: Query, reads: MutableList<Expression>? = null): Set<String> {
        val names = LinkedHashSet<String>()
        fun expression(expression: Expression?) { if (expression != null) names += mentionsIn(expression, reads) }
        fun pattern(pattern: Pattern) = expression(Expression.PatternPredicate(pattern))
        fun projection(projection: Projection) {
            projection.items.forEach { names += it.name; expression(it.expression) }
            projection.orderBy.forEach { expression(it.expression) }
            expression(projection.skip)
            expression(projection.limit)
        }
        fun item(item: SetItem) {
            names += when (item) {
                is SetItem.Property -> item.variable
                is SetItem.Replace -> item.variable
                is SetItem.Add -> item.variable
                is SetItem.Labels -> item.variable
            }
            expression(setValue(item))
        }
        fun clauses(clauses: List<Clause>) {
            clauses.forEach { clause ->
                when (clause) {
                    is Clause.Match -> { clause.patterns.forEach(::pattern); expression(clause.where) }
                    is Clause.Unwind -> { names += clause.variable; expression(clause.list) }
                    is Clause.With -> { projection(clause.projection); expression(clause.where) }
                    is Clause.Return -> projection(clause.projection)
                    is Clause.Create -> clause.patterns.forEach(::pattern)
                    is Clause.Merge -> { pattern(clause.pattern); (clause.onCreate + clause.onMatch).forEach(::item) }
                    is Clause.Set -> clause.items.forEach(::item)
                    is Clause.Remove -> {}
                    is Clause.Delete -> clause.expressions.forEach(::expression)
                    is Clause.VectorSearch -> { names += listOfNotNull(clause.node, clause.score); expression(clause.k); expression(clause.vector); expression(clause.where) }
                    is Clause.Foreach -> { names += clause.variable; expression(clause.list); clauses(clause.clauses) }
                    is Clause.Call -> { names += clause.imports.orEmpty(); names += mentionsIn(clause.query, reads) }
                }
            }
        }
        clauses(query.clauses)
        query.unions.forEach { clauses(it.clauses) }
        return names
    }

    /**
     * The first of [names] that [expression] reads, and that is not bound anew within it ([bound]): as a variable, a map
     * projection's or its variable selector's, `x {a}`, in a pattern's properties, or named in `EXISTS { … }`'s patterns or
     * in a subquery's query (any variable it names there, see [namedIn]). Not the names of a pattern used as an expression,
     * which [madeHere] reads first, or of a pattern comprehension's pattern, which binds them anew; its `WHERE` and its
     * projection still read the clause's variable, `[(a)-->(x) WHERE a.id = 'b' | x]`, as Neo4j has it: only a
     * comprehension's, a quantifier's or `reduce()`'s variable is bound within.
     */
    private fun reads(expression: Expression, names: Set<String>, bound: Set<String>): String? {
        fun read(part: Expression, inner: Set<String> = bound) = reads(part, names, inner)
        fun own(name: String) = name.takeIf { it in names && it !in bound }
        fun properties(pattern: Pattern): String? = (pattern.nodes.mapNotNull { it.properties } + pattern.relationships.mapNotNull { it.properties }).firstNotNullOfOrNull { read(it) }
            // A quantified path pattern's own properties and its WHERE.
            ?: pattern.relationships.firstNotNullOfOrNull { relationship -> relationship.group?.let { group -> properties(group.pattern) ?: group.where?.let { read(it) } } }
        return when (expression) {
            is Expression.Variable -> own(expression.name)
            is Expression.MapProjection -> own(expression.variable)
                ?: expression.elements.firstNotNullOfOrNull { (it as? Expression.MapProjection.Element.Variable)?.let { element -> own(element.name) } }
                ?: parts(expression).firstNotNullOfOrNull { read(it) }
            is Expression.PatternPredicate -> properties(expression.pattern)
            is Expression.PatternComprehension -> properties(expression.pattern) ?: parts(expression).firstNotNullOfOrNull { read(it) }
            is Expression.ListComprehension ->
                read(expression.list) ?: listOfNotNull(expression.where, expression.projection).firstNotNullOfOrNull { read(it, bound + expression.variable) }
            is Expression.Quantifier -> read(expression.list) ?: expression.where?.let { read(it, bound + expression.variable) }
            is Expression.Reduce -> read(expression.initial) ?: read(expression.list) ?: read(expression.expression, bound + expression.accumulator + expression.variable)
            is Expression.Exists -> expression.patterns.flatMap { named(it) }.firstNotNullOfOrNull { own(it) }
                ?: expression.patterns.firstNotNullOfOrNull { properties(it) } ?: expression.where?.let { read(it) }
            is Expression.Subquery -> namedIn(expression.query).firstNotNullOfOrNull { own(it) }
            else -> parts(expression).firstNotNullOfOrNull { read(it) }
        }
    }

    /**
     * Refuses a pattern in [properties], a property of a node a `CREATE` or a `MERGE` makes with no relationship, that names
     * a variable bound before it, of [before] or a comprehension's within, as Neo4j refuses it (its 42N59, which reads such a
     * pattern as declaring the variable again): `MATCH (n) CREATE (m {f: NOT (n)-->()})`, and a pattern comprehension's
     * pattern, `[(n)-->(x) | x]`. A pattern of new variables alone is taken, and so are `EXISTS { … }` and `COUNT { … }`, in
     * a `CREATE` (a `MERGE` refuses them: see [merged]), and a relationship's properties, as Neo4j takes them.
     */
    private fun declared(properties: Expression, before: Scope) =
        patternsIn(properties, emptySet()) { pattern, _, inner ->
            named(pattern).firstOrNull { it in inner || before[it] != null }?.let {
                throw CompilerException(
                    "Variable `$it` already declared, as in Neo4j: a pattern in the properties of a node that a CREATE or a MERGE makes with no " +
                        "relationship names no variable bound before it. Work the value out in a WITH before, as in WITH n, EXISTS { (n)-->() } AS f CREATE (m {f: f})."
                )
            }
        }

    /**
     * Refuses [merge] where Neo4j refuses a subquery in a `MERGE` (its 42I48): an `EXISTS { … }` or a `COUNT { … }` in a
     * property it matches or makes, a node's or a relationship's, and a pattern, a pattern comprehension or a subquery in a
     * value its `ON CREATE` or `ON MATCH` sets. Read before the rest of it, as Neo4j does: `MERGE (m {f: NOT (n)-->(), g:
     * EXISTS { … }})` is refused for this. A pattern in a property it matches is read as in a `CREATE` (see [made]).
     */
    private fun merged(merge: Clause.Merge, scope: Scope) {
        val properties = merge.pattern.nodes.mapNotNull { it.properties } + merge.pattern.relationships.mapNotNull { it.properties }
        val values = (merge.onCreate + merge.onMatch).mapNotNull { setValue(it) }
        // A pattern in an ON CREATE or ON MATCH SET that names a variable bound nowhere is refused for that first, as Neo4j does (its 42N29).
        val bound = madeBy(listOf(merge.pattern), scope)
        values.forEach { value ->
            patternsIn(value, emptySet()) { pattern, comprehension, inner ->
                if (!comprehension) named(pattern).firstOrNull { it !in inner && scope[it] == null && it !in bound }?.let { throw undefined(it) }
            }
        }
        if (properties.any { holds(it, ::subquery) } || values.any { value -> holds(value) { subquery(it) || it is Expression.PatternPredicate || it is Expression.PatternComprehension } }) {
            throw CompilerException(
                "Subqueries are not allowed in a MERGE clause, as in Neo4j: no EXISTS { … } or COUNT { … } in what it matches, and no pattern, " +
                    "pattern comprehension or subquery in its ON CREATE or ON MATCH SET. Work the value out in a WITH before the MERGE, or SET it after."
            )
        }
    }

    private fun subquery(expression: Expression) = expression is Expression.Exists || expression is Expression.Subquery

    /**
     * A `SET` item's value, over [scope]: a pattern is no value to set, as Neo4j refuses it (see [valued]); nor is a node, a
     * relationship or a path, `SET m.f = m`, a list written of one, `SET m.f = [m]`, or an entry of a map set, `SET n += {f: m}`,
     * which Neo4j refuses when it runs (its 22N01, "Property values can only be of primitive types or arrays thereof"), and
     * the store would hold as a document, nor a map or a list of maps or lists (see [stored]). Read after the rest of it, as Neo4j refuses what it refuses before
     * it runs first: `SET n.p = [b, zz]` is refused for `zz`, which is not defined.
     */
    private fun set(item: SetItem, scope: Scope) {
        val value = setValue(item) ?: return
        expression(value, scope)
        valued(value, condition = false)
        if (item is SetItem.Property) stored(value, scope) else properties(value, scope)
    }

    /**
     * Refuses [value], a property written, as Neo4j refuses it when it runs (its 22N01, inside 22G03): a variable of [scope]
     * bound as a node, a relationship or a path, or a list written that holds one, `[b]`; a map, written, projected
     * (`n {.id}`) or a variable bound to one written (`WITH {a: 1} AS m`); and a list written that holds a map or a list,
     * `[{a: 1}]`, `[[1, 2]]`, `[m]` (liberation-data/drivine4j#561). The store would hold each as a document. A map or a list
     * the statement doesn't fix the kind of, as a parameter's, is left to the write, which fails as it writes one, given or
     * worked out as it runs, that is no property (drivine4j#820).
     */
    private fun stored(value: Expression, scope: Scope) {
        when (value) {
            is Expression.Variable -> when (val kind = scope[value.name]) {
                Kind.NODE, Kind.RELATIONSHIP, Kind.RELATIONSHIPS, Kind.PATH ->
                    throw CompilerException("${value.name} is ${kind.noun}, and a property holds no node, relationship or path, as in Neo4j: set a property of it, or its elementId(), instead.")
                Kind.MAP -> throw notProperty("a map")
                else -> {}
            }
            is Expression.MapLiteral, is Expression.MapProjection -> throw notProperty("a map")
            is Expression.ListLiteral -> value.items.forEach { item ->
                val container = item is Expression.MapLiteral || item is Expression.MapProjection || item is Expression.ListLiteral ||
                    item is Expression.Variable && scope[item.name].let { it == Kind.MAP || it == Kind.LIST }
                if (container) throw notProperty("a list of maps or lists")
                stored(item, scope)
            }
            else -> {}
        }
    }

    /** The refusal of a property written as [what], a map or a list of maps or lists, in #448's words (see `SqlCypherCompiler`'s `SET`). */
    private fun notProperty(what: String) =
        CompilerException("A property is a number, a text, a truth value, a temporal value or a list of them, not $what, as in Neo4j.")

    /**
     * Refuses each entry of [properties], a map written of the properties a write makes or sets, as [stored] refuses a property;
     * and [properties] whole where the statement makes it no map, as Neo4j refuses it when it plans the statement
     * (liberation-data/drivine-cypher-spec#485): `SET n = 'text'`, `SET n += n.k`, `SET n = date()`, `CREATE (n $p)` of a
     * parameter given a list. Stored, it took the place of every property. A value only the row tells is tested as it is written.
     */
    private fun properties(properties: Expression, scope: Scope) {
        if (properties is Expression.MapLiteral) properties.entries.forEach { stored(it.second, scope) }
        noMap(properties, scope)?.let { throw CompilerException("$NO_MAP, not $it, as in Neo4j.") }
    }

    /**
     * What [expression] is where the statement makes it no map, node or relationship, as Neo4j types it when it plans the
     * statement, in words: a value written, a parameter given ([noMapGiven]), a property of a node or a relationship, which holds
     * no map, a variable bound to a value of another kind, an operator's value, a temporal or other function's of a fixed kind,
     * a list made, and a `CASE` or a `coalesce()` each of whose values is one ([coalesced]). Null where it may be a map, or null,
     * which is left to the write (#485): null written, an item unwound but of a list written of texts or of temporal values, a key of a row, `head()`'s. Neo4j refuses a property of
     * a node or a relationship, which holds no map, when it plans, of no row too: `MATCH (n:None) SET n += n.k` (measured).
     */
    private fun noMap(expression: Expression, scope: Scope): String? = when (expression) {
        is Expression.Literal -> if (expression.value == null) null else kindOf(expression, scope).takeUnless { it == Kind.ANY }?.noun ?: "a value of another kind"
        is Expression.Parameter -> noMapGiven(expression.name)
        is Expression.Variable -> scope[expression.name]?.takeIf { it in NO_MAPS }?.noun
        is Expression.Property -> when (val subject = expression.subject) {
            is Expression.Variable -> if (scope[subject.name] == Kind.NODE || scope[subject.name] == Kind.RELATIONSHIP) "a property" else null
            is Expression.MapLiteral -> subject.entries.lastOrNull { it.first == expression.key }?.let { noMap(it.second, scope) }
            else -> null
        }
        is Expression.ListLiteral, is Expression.ListComprehension, is Expression.PatternComprehension, is Expression.Slice -> Kind.LIST.noun
        is Expression.Binary, is Expression.Unary, is Expression.HasLabels, is Expression.Quantifier, is Expression.Exists,
        is Expression.PatternPredicate, is Expression.Subquery -> "an operator's value"
        is Expression.Function -> expression.name.lowercase().let { name ->
            when {
                temporal(expression, scope) -> Kind.TEMPORAL.noun
                name == "coalesce" -> coalesced(expression.arguments, scope)
                name in NO_MAP_FUNCTIONS -> "${expression.name}()'s value"
                else -> null
            }
        }
        is Expression.Case -> expression.otherwise?.let { coalesced(expression.alternatives.map { it.second } + it, scope) }
        else -> null
    }

    /**
     * What [values] are, the values of a `coalesce()` or a `CASE`, where each is no map ([noMap]). Null where one is null
     * written, or a `CASE` has no `ELSE`: Neo4j types the whole as any value then, and runs `MATCH (n:None) SET n =
     * coalesce(null, 'text')` of no row, so it is left to the write.
     */
    private fun coalesced(values: List<Expression>, scope: Scope): String? {
        val kinds = values.map { noMap(it, scope) ?: return null }
        return kinds.distinct().singleOrNull() ?: kinds.firstOrNull()?.let { "a value of another kind" }
    }

    /**
     * The patterns within [expression], each over [scope] and what it names only within it, and the functions of a
     * variable whose kind they do not take.
     */
    private fun expression(expression: Expression, scope: Scope) {
        when (expression) {
            is Expression.Literal, is Expression.Parameter, Expression.CountStar -> {}
            is Expression.Variable -> read(expression.name, scope)
            is Expression.Property -> expression(expression.subject, scope)
            is Expression.HasLabels -> expression(expression.subject, scope)
            is Expression.ListLiteral -> expression.items.forEach { expression(it, scope) }
            is Expression.MapLiteral -> expression.entries.forEach { expression(it.second, scope) }
            is Expression.MapProjection -> {
                read(expression.variable, scope)
                expression.elements.forEach {
                    if (it is Expression.MapProjection.Element.Entry) expression(it.value, scope)
                    if (it is Expression.MapProjection.Element.Variable) read(it.name, scope)
                }
            }
            is Expression.Binary -> {
                expression(expression.left, scope)
                expression(expression.right, scope)
                // IN a node, a relationship, or a map Neo4j types as one, `properties(n)`, `head([{a: 1}])` or a parameter a WITH
                // carries, is refused, as Neo4j refuses it when it plans the statement, where Postgres failed with a raw SQL error
                // and Oracle and SQLite gave false or true (#688). See [ENTITIES]. So is IN a union of no list, `coalesce({a: 1}, n)`
                // or a `CASE` of a node and a map, or of a text and a truth value, and IN a temporal value, `1 IN date()` or one a
                // WITH carries, which Neo4j refuses too (measured). A union that may be a path or a point is left to the message of
                // its own, as a bare one is ([REFUSED_ELSEWHERE], #715).
                if (expression.operator == Operator.IN) planned(expression.right, scope)?.takeIf { it.type in ENTITIES || it.type.temporal != null || it.type == Type.UNION && !listed(it) && it.union.none(REFUSED_ELSEWHERE::contains) }?.let {
                    throw CompilerException("IN takes a list, not ${nounOf(it)}, as in Neo4j.")
                }
                // IN a number, a text or a truth value the statement works out, `1 IN size(n.l)`, `1 IN toString(n.vn)` or
                // `1 IN (n.vn > 1)`, is refused too, as Neo4j refuses it when it plans the statement, where Postgres failed with a
                // raw SQL error and Oracle and SQLite gave false or true (#715, measured): after the compiler's own test, which
                // names a number's kind where it knows it, as of `1 IN 1 + 1` ([deferred]).
                if (expression.operator == Operator.IN) planned(expression.right, scope)?.takeIf { it.type in SCALARS }?.let {
                    defer(CompilerException("IN takes a list, not ${nounOf(it)}, as in Neo4j."))
                }
                // =~ of a node or a relationship, on either side, is refused, as Neo4j 2026.11.0 refuses it when it plans the
                // statement, over no rows too (22NB1, "expected to be STRING but was 'NODE'"), where the SQL stores gave null (#932,
                // measured). STARTS WITH, ENDS WITH and CONTAINS of one are null in Neo4j, as on the SQL stores.
                if (expression.operator == Operator.MATCHES) listOf(expression.left, expression.right).firstNotNullOfOrNull { side -> planned(side, scope)?.takeIf(::entityTyped) }?.let {
                    throw CompilerException("=~ takes a text, not ${nounOf(it)}, as in Neo4j.")
                }
                if (expression.operator == Operator.ADD) summed(expression, scope)
                if (expression.operator == Operator.SUBTRACT) subtracted(expression, scope)
            }
            is Expression.Unary -> expression(expression.operand, scope)
            is Expression.Index -> {
                expression(expression.subject, scope)
                expression(expression.index, scope)
                // A temporal value is no map, a node or a relationship: Neo4j refuses a text key of it (liberation-data/drivine-cypher-spec#484).
                if (temporal(expression.subject, scope) && textKey(expression.index, scope)) {
                    throw CompilerException("A temporal value is not a map, a node or a relationship, and has no key, as in Neo4j: read its parts by name, as d.days.")
                }
            }
            is Expression.Slice -> {
                listOfNotNull(expression.subject, expression.from, expression.to).forEach { expression(it, scope) }
                iterated(expression.subject, scope, "A slice")
            }
            is Expression.Function -> {
                expression.arguments.forEach { expression(it, scope) }
                function(expression, scope)
            }
            is Expression.Case -> {
                listOfNotNull(expression.subject, expression.otherwise).forEach { expression(it, scope) }
                expression.alternatives.forEach { (key, value) ->
                    expression(key, scope)
                    expression(value, scope)
                }
            }
            is Expression.ListComprehension -> {
                expression(expression.list, scope)
                iterated(expression.list, scope, "A list comprehension")
                val inner = scope.binding(expression.variable, itemOf(expression.list, scope))
                listOfNotNull(expression.where, expression.projection).forEach { expression(it, inner) }
            }
            is Expression.Quantifier -> {
                expression(expression.list, scope)
                iterated(expression.list, scope, "${expression.kind.name.lowercase()}()")
                val inner = scope.binding(expression.variable, itemOf(expression.list, scope))
                expression.where?.let { expression(it, inner) }
            }
            is Expression.Reduce -> {
                expression(expression.initial, scope)
                expression(expression.list, scope)
                iterated(expression.list, scope, "reduce()")
                val first = planned(expression.initial, scope)
                val inner = scope.binding(expression.accumulator, first).binding(expression.variable, itemOf(expression.list, scope))
                expression(expression.expression, inner)
                accumulated(accumulable(first), accumulable(planned(expression.expression, inner)))
            }
            is Expression.PatternComprehension -> {
                val inner = scope.copy()
                matched(expression.pattern, inner, within = true)
                expression.where?.let { expression(it, inner) }
                expression(expression.projection, inner)
            }
            is Expression.PatternPredicate -> {
                predicated(expression.pattern, scope)
                matched(expression.pattern, scope.copy(), within = true)
            }
            is Expression.Exists -> {
                val inner = scope.copy()
                expression.patterns.forEach { matched(it, inner, within = true) }
                expression.where?.let { expression(it, inner) }
            }
            is Expression.Subquery -> query(expression.query, scope)
        }
    }

    /**
     * A pattern used as an expression, `WHERE (n)-[r]->(a)`, that names a variable not bound in [scope]: Neo4j refuses it
     * (its 42N29), as such a pattern only tests for a match, and binds nothing.
     */
    private fun predicated(pattern: Pattern, scope: Scope) {
        named(pattern).firstOrNull { scope[it] == null }?.let { throw undefined(it) }
    }

    private fun undefined(variable: String) =
        CompilerException("$variable is not defined: a pattern used as an expression binds no new variable, as in Neo4j. Bind it in a MATCH, or test the pattern with EXISTS { … }.")

    /**
     * Each pattern within [expression], to [visit]: a pattern used as a condition, and a pattern comprehension's
     * (`comprehension`), each with the names bound within [expression] around it (`inner`), from [bound]: a comprehension's or
     * a quantifier's variable, `reduce()`'s, and what a pattern comprehension's pattern names, in its `WHERE` and its
     * projection. Not within `EXISTS { … }` or `COUNT { … }`, a query of its own.
     */
    private fun patternsIn(expression: Expression, bound: Set<String>, visit: (pattern: Pattern, comprehension: Boolean, inner: Set<String>) -> Unit) {
        fun walk(part: Expression, inner: Set<String> = bound) = patternsIn(part, inner, visit)
        when (expression) {
            is Expression.PatternPredicate -> visit(expression.pattern, false, bound)
            is Expression.PatternComprehension -> {
                visit(expression.pattern, true, bound)
                val inner = bound + named(expression.pattern) + listOfNotNull(expression.pattern.variable)
                expression.where?.let { walk(it, inner) }
                walk(expression.projection, inner)
            }
            is Expression.ListComprehension -> {
                walk(expression.list)
                listOfNotNull(expression.where, expression.projection).forEach { walk(it, bound + expression.variable) }
            }
            is Expression.Quantifier -> {
                walk(expression.list)
                expression.where?.let { walk(it, bound + expression.variable) }
            }
            is Expression.Reduce -> {
                walk(expression.initial)
                walk(expression.list)
                walk(expression.expression, bound + expression.accumulator + expression.variable)
            }
            is Expression.Exists, is Expression.Subquery -> {}
            else -> parts(expression).forEach { walk(it) }
        }
    }

    /** Whether [expression], or any expression within it, a comprehension's and a subquery's `WHERE` among them, is one [test] takes. */
    private fun holds(expression: Expression, test: (Expression) -> Boolean): Boolean = test(expression) || parts(expression).any { holds(it, test) }

    /**
     * Refuses a pattern used as a value in [expression], an item of a `WITH` or a `RETURN`, an order term, an `UNWIND`'s or a
     * `FOREACH`'s list, a `SET` item's value, or a property a `CREATE` or a `MERGE` makes, as Neo4j refuses it (its 42I34):
     * `RETURN (n)-->()`. A pattern is only a condition there, where [condition] is, as Neo4j takes one: an operand of `NOT`,
     * `AND`, `OR` or `XOR`, a searched `CASE`'s `WHEN`, the `WHERE` of a comprehension, a quantifier or a pattern. Read after [expression], so `size()` of one is refused for that first (see
     * [function]); a subquery's own items are read as its own projection's.
     */
    private fun valued(expression: Expression, condition: Boolean) {
        fun value(part: Expression) = valued(part, condition = false)
        fun test(part: Expression) = valued(part, condition = true)
        when (expression) {
            is Expression.PatternPredicate -> if (!condition) {
                throw CompilerException(
                    "A pattern expression can only be used to test the existence of a pattern, as in Neo4j: as a condition, as in a WHERE. " +
                        "Use a pattern comprehension instead, as in [(a)-->(b) | b], or EXISTS { … } or COUNT { … }."
                )
            }
            is Expression.Binary -> {
                val logical = expression.operator in setOf(Expression.Binary.Operator.AND, Expression.Binary.Operator.OR, Expression.Binary.Operator.XOR)
                listOf(expression.left, expression.right).forEach { valued(it, logical) }
            }
            is Expression.Unary -> valued(expression.operand, expression.operator == Expression.Unary.Operator.NOT)
            is Expression.Function -> expression.arguments.forEach(::value)
            is Expression.Case -> {
                listOfNotNull(expression.subject, expression.otherwise).forEach(::value)
                expression.alternatives.forEach { (key, result) ->
                    valued(key, condition = expression.subject == null)
                    value(result)
                }
            }
            is Expression.ListComprehension -> {
                value(expression.list)
                expression.where?.let(::test)
                expression.projection?.let(::value)
            }
            is Expression.Quantifier -> {
                value(expression.list)
                expression.where?.let(::test)
            }
            is Expression.Reduce -> listOf(expression.initial, expression.list, expression.expression).forEach(::value)
            is Expression.PatternComprehension -> {
                expression.where?.let(::test)
                value(expression.projection)
            }
            is Expression.Exists -> expression.where?.let(::test)
            is Expression.Property -> value(expression.subject)
            is Expression.HasLabels -> value(expression.subject)
            is Expression.ListLiteral -> expression.items.forEach(::value)
            is Expression.MapLiteral -> expression.entries.forEach { value(it.second) }
            is Expression.MapProjection -> expression.elements.forEach { if (it is Expression.MapProjection.Element.Entry) value(it.value) }
            is Expression.Index -> listOf(expression.subject, expression.index).forEach(::value)
            is Expression.Slice -> listOfNotNull(expression.subject, expression.from, expression.to).forEach(::value)
            is Expression.Literal, is Expression.Parameter, is Expression.Variable, Expression.CountStar, is Expression.Subquery -> {}
        }
    }

    /**
     * A function of a value whose kind it does not take, as Neo4j refuses it: `size()` of a path, `size()` of a pattern,
     * `size((a)-->())` (Neo4j's 42I52), and `size()` of a map written, `{a: 1}` or `n {.a}`, of a variable a `WITH` binds to
     * one, a map projection, or of one an `UNWIND` gives of a list written of maps, and `size()` of a node or a relationship (Neo4j's 22G03,
     * drivine-cypher-spec#364; the SQL stores gave null), and a function of numbers of a value Neo4j types as no number
     * ([numbers], #632), and a function of texts of a value Neo4j types as no text ([texts], #932, #997), or a length or a start
     * of one Neo4j types as no number ([counts], #997). Read after its arguments, so a pattern there that names a new variable
     * is refused for that first, as Neo4j does.
     */
    private fun function(function: Expression.Function, scope: Scope) {
        numbers(function, scope)
        entity(function, scope)
        texts(function, scope)
        counts(function, scope)
        if (function.name.lowercase() in LIST_FUNCTIONS) function.arguments.singleOrNull()?.let { iterated(it, scope, "${function.name}()") }
        if (!function.name.equals("size", ignoreCase = true)) return
        val argument = function.arguments.singleOrNull() ?: return
        if (argument is Expression.PatternPredicate) {
            throw CompilerException("size() takes a list or a text, not a pattern, as in Neo4j: COUNT { … } counts a pattern's matches.")
        }
        val kind = kindOf(argument, scope)
        if (kind == Kind.PATH) throw CompilerException("size() takes a list or a text, not a path, as in Neo4j: length() takes a path.")
        if (kind == Kind.MAP || kind == Kind.SIZED_MAP) throw CompilerException("size() takes a list or a text, not a map, as in Neo4j.")
        if (kind == Kind.NODE || kind == Kind.RELATIONSHIP) throw CompilerException("size() takes a list or a text, not ${kind.noun}, as in Neo4j.")
        // Of a value Neo4j types as no list or text when it plans the statement, a map given or a list written of maps gives,
        // `properties()`'s, a number, a truth value, a temporal value, or a union of none, as `coalesce({a: 1}, n)` or a `CASE`
        // of a map and a number (#715, measured: 22N27, "Invalid input 'MAP' for argument at index 0 of function size()").
        // A parameter given a float is left to the row ([givenType]), as Neo4j fails `size($f)` of 1.5 only as it reads one, and
        // runs it over none (#715, measured), where it refuses an integer, a truth value or a map given when it plans the statement.
        // A path names length(), as one bound to a variable does above, `size(head([p]))` as `size(p)`.
        planned(argument, scope)?.takeIf { !sized(it) }?.let {
            throw CompilerException("size() takes a list or a text, not ${nounOf(it)}, as in Neo4j${if (it.type == Type.PATH) ": length() takes a path" else ""}.")
        }
    }

    /**
     * Refuses labels() of a value Neo4j types as no node when it plans the statement ([planned]), and type() of one it types as
     * no relationship: a map projection, `a {x: a}`, a list (`[a] + [1]`, `reverse([a, 1])`), a map, or a union of none,
     * `CASE WHEN c THEN [a, 1] ELSE 1 END`, through a `WITH` too, whatever the row holds, over no rows too, as Neo4j refuses it
     * (drivine-cypher-spec#772). A value it types as any value, `[a, 1][0]`, or as a union with a node among it, is read as the
     * row has it. After the compiler's own tests ([deferred]), which refuse a kind they know alike.
     */
    private fun entity(function: Expression.Function, scope: Scope) {
        val (wanted, refusal) = when (function.name.lowercase()) {
            "labels" -> Type.NODE to "labels() takes a node."
            "type" -> Type.RELATIONSHIP to "type() takes a relationship."
            else -> return
        }
        val type = planned(function.arguments.singleOrNull() ?: return, scope) ?: return
        if (type.type != wanted && !(type.type == Type.UNION && wanted in type.union)) defer(CompilerException(refusal))
    }

    /**
     * Refuses [function], a function of texts ([TEXT_ARGUMENTS]), where an argument it takes as a text is of a [Planned] type that
     * is no text, nor a union with a text among it: a node or a relationship, `trim(n)`, `substring(r, 0)`, `replace('a', n, 'b')`,
     * `split('a', n)`, through a `WITH`, `coalesce(n, n)`, `head([n])`, `[n][0]` or `{k: n}.k` too, as Neo4j 2026.11.0 refuses each
     * when it plans the statement, over no rows too (22N27, "Invalid input 'NODE' for argument at index 0 of function trim().
     * Expected to be STRING."), where the SQL stores gave null (liberation-data/drivine-cypher-spec#932, measured); and a number,
     * a truth value, a list, a map or a temporal value, written, bound by a `WITH` or an `UNWIND`, or a parameter given one,
     * `trim(1)`, `toUpper(true)`, `left([1], 1)`, `trim(${'$'}p)` of a list, a map, an integer or a truth value, as Neo4j refuses
     * each then ("Type mismatch: expected String but was Integer", or of a parameter "Type mismatch for parameter 'p'"), where the
     * SQL stores gave null (#997, measured). `split()`'s separator may be a list, as Neo4j takes a list of texts there. A parameter
     * given a float, which Neo4j types as any value ([givenType]) and fails as a row reads it, fails as a row reads it
     * (`SqlCypherCompiler`'s `textTaken`, #1004), and a path or a point to the message of its own ([REFUSED_ELSEWHERE]).
     * `reverse()` of one Neo4j fails only as a row reads it, and so does a function of texts of a value it types as any value,
     * `[n, 'x'][0]` or a `CASE` of a node and a text: the compiler fails those as the row reads a node there.
     */
    private fun texts(function: Expression.Function, scope: Scope) {
        val positions = TEXT_ARGUMENTS[function.name.lowercase()] ?: return
        positions.forEach { position ->
            val argument = function.arguments.getOrNull(position) ?: return@forEach
            val separator = function.name.equals("split", ignoreCase = true) && position == 1
            val type = untaken(argument, scope) { it == Type.TEXT || separator && it == Type.LIST } ?: return@forEach
            throw CompilerException("${function.name}() takes ${if (positions.size > 1) "texts" else "a text"}, not ${nounOf(type)}, as in Neo4j.")
        }
    }

    /**
     * Refuses [function], `left()`, `right()` or `substring()` ([COUNT_ARGUMENTS]), where a length or a start it takes is of a
     * [Planned] type that is no number, nor a union with a number among it: a node or a relationship, `left('a', n)`, a text, a
     * truth value, a list, a map or a temporal value, written, made, bound by a `WITH` or an `UNWIND`, or a parameter given one,
     * through `coalesce(n, n)`, `head([n])`, `[n][0]` or `{k: n}.k` too, as Neo4j 2026.11.0 refuses each when it plans the
     * statement, over no rows and beside a null text too ("Type mismatch: expected Integer but was Node"), where the SQL stores
     * gave null (liberation-data/drivine-cypher-spec#997, measured). A float the compiler refuses itself (`countOf`); a value
     * Neo4j types as any value, `[n, 1][0]`, `n.name` or `coalesce(n, 1)`, fails as a row reads one that is no number.
     */
    private fun counts(function: Expression.Function, scope: Scope) {
        COUNT_ARGUMENTS[function.name.lowercase()]?.forEach { (position, what) ->
            val type = untaken(function.arguments.getOrNull(position) ?: return@forEach, scope) { it == Type.NUMBER } ?: return@forEach
            throw CompilerException("${function.name}() takes an integer for its $what, not ${nounOf(type)}, as in Neo4j.")
        }
    }

    /**
     * The [Planned] type of [argument] where it is of no type [taken] accepts, nor a union with one among it, as [texts] and
     * [counts] refuse it; else null, and null for a path or a point, or a union with one, which are refused by a message of
     * their own ([REFUSED_ELSEWHERE]).
     */
    private fun untaken(argument: Expression, scope: Scope, taken: (Type) -> Boolean): Planned? = planned(argument, scope)?.takeIf { type ->
        fun accepted(of: Type) = taken(of) || of in REFUSED_ELSEWHERE
        if (type.type == Type.UNION) type.union.none(::accepted) else !accepted(type.type)
    }

    /** Whether [type] is a node or a relationship, or a union of only those, as Neo4j types `CASE WHEN c THEN n ELSE r END`. */
    private fun entityTyped(type: Planned): Boolean =
        type.type == Type.NODE || type.type == Type.RELATIONSHIP || type.type == Type.UNION && type.union.all { it == Type.NODE || it == Type.RELATIONSHIP }

    /** Whether [type] may be a list or a text, as `size()` takes: a list, a text, or a union of either. */
    private fun sized(type: Planned): Boolean = listed(type) || type.type == Type.TEXT || type.type == Type.UNION && Type.TEXT in type.union

    /**
     * Refuses [binary], a `+` or a `-` of [left] and [right], where a side is a temporal value and the other a number Neo4j types
     * as one, `date() + 1`, `1 + date()`, `date() - size(n.l)`, `date() - count(*)`, `date() + ${'$'}i` of an integer,
     * `duration('P1D') - 1.5` or `1 - duration('P1D')` (a date taken from a number is [subtracted]'s), as Neo4j refuses it when it plans the statement, over no rows and with EXPLAIN too (22NB1,
     * "expected to be STRING, DURATION or LIST but was 'INTEGER'", "expected to be DURATION but was 'INTEGER'", or 22N27 of an
     * integer given), where the SQL stores compiled it; for the operator, not a function of it, as Neo4j names the operator in
     * `abs(date() + 1)` ([numbers]). After the compiler's own test, which names a number of a kind it knows, `date() + 1`
     * (liberation-data/drivine-cypher-spec#608, [deferred]).
     * A value Neo4j types as any value, `date() + n.vn`, `date() - ${'$'}f` of a float or a `CASE` of a number and a text in a
     * `+`, it fails only as a row reads it, and is compiled as before (#715, measured on Neo4j 2026.10).
     */
    private fun temporalBesideNumber(binary: Expression.Binary, left: Planned?, right: Planned?) {
        temporalBesideNumberRefusal(binary, left, right)?.let(::defer)
    }

    /**
     * What [temporalBesideNumber] refuses [binary] by, of [left] and [right]; null where it is compiled. Deferred, so the
     * compiler's own refusal of a temporal value beside a number it knows the kind of comes first, naming the kind
     * (liberation-data/drivine-cypher-spec#608), and this names one it doesn't, `date() + size(n.l)`.
     */
    private fun temporalBesideNumberRefusal(binary: Expression.Binary, left: Planned?, right: Planned?): CompilerException? {
        if (binary.operator != Operator.ADD && binary.operator != Operator.SUBTRACT) return null
        val (side, other) = listOf(left to right, right to left).firstOrNull { (side, other) -> side?.type?.temporal != null && other?.type == Type.NUMBER } ?: return null
        val subtracted = binary.operator == Operator.SUBTRACT
        val takes = when {
            subtracted -> "a duration"
            side!!.type == Type.DURATION -> "a temporal value, a text or a list"
            else -> "a duration, a text or a list"
        }
        return CompilerException("${if (subtracted) "-" else "+"} of ${nounOf(side!!)} takes $takes, not ${nounOf(other!!)}, as in Neo4j.")
    }

    /**
     * Refuses [difference], a `-`, of a temporal value and a number ([temporalBesideNumber]), and of a temporal value other than
     * a duration taken away from any value, `date() - date()`, `duration('P1D') - date()`, `n.vn - date()` or `${'$'}f - date()`,
     * as Neo4j refuses each when it plans the statement, over no rows too (22NB1, "expected to be FLOAT, INTEGER or DURATION but
     * was 'DATE'", or of a number "expected to be FLOAT or INTEGER but was 'DATE'"), where the SQL stores compiled it (#715,
     * measured on Neo4j 2026.10), after the compiler's own tests ([deferred]): of a text, a truth value, a list or a map on the
     * left, `'a' - date()`, and of a temporal value taken away whose kind it knows, `1 - date()`
     * (liberation-data/drivine-cypher-spec#608), each naming its own. A property or a float given taken from a temporal value,
     * `date() - n.vn`, Neo4j fails only as a row reads it, and is compiled as before.
     */
    private fun subtracted(difference: Expression.Binary, scope: Scope) {
        val left = planned(difference.left, scope)
        val right = planned(difference.right, scope)
        val takenAway = right?.takeIf { it.type.temporal != null && it.type != Type.DURATION }
            ?.let { CompilerException("- takes a number or a duration to take away, not ${nounOf(it)}, as in Neo4j.") }
        temporalBesideNumber(difference, left, right)
        takenAway?.let(::defer)
    }

    /**
     * Refuses a `+` of [left] and [right] where a side is a node or a relationship, or a union of only those ([entityTyped]), and
     * the other a text, a number, a node or a relationship, or a union of only those, as Neo4j 2026.11.0 refuses `'x' + n`,
     * `n + 'x'`, `1 + n`, `n + 1` and `'x' + coalesce(n, n)` when it plans the statement, over no rows too (22NB1, "expected to be
     * LIST but was 'STRING'"), where the SQL stores gave null (liberation-data/drivine-cypher-spec#932, measured); and beside a
     * truth value or a temporal value, `n + true`, `true + n`, `n + date()`, `date() + n`, `duration('P1D') + n`, as Neo4j refuses
     * each then ("Type mismatch: expected List<T> but was Boolean"), where the SQL stores failed as a row read it, or gave null
     * (#997, measured). A node beside a list is a list, as before; beside a value Neo4j types as any value, `[n, 'x'][0] + 'x'`
     * or `'x' + coalesce(n.x, n)`, it fails as the row reads a node there, as Neo4j fails it then. A map beside one is [summed]'s.
     */
    private fun entitySummed(left: Planned?, right: Planned?) {
        fun beside(other: Planned?): Boolean = other != null && when (other.type) {
            Type.UNION -> other.union.all { beside(Planned(it)) }
            else -> other.type == Type.TEXT || other.type == Type.NUMBER || other.type == Type.BOOLEAN || other.type == Type.NODE ||
                other.type == Type.RELATIONSHIP || other.type.temporal != null
        }
        val (entity, other) = when {
            left != null && entityTyped(left) && beside(right) -> left to right!!
            right != null && entityTyped(right) && beside(left) -> right to left!!
            else -> return
        }
        throw CompilerException("+ of ${nounOf(entity)} takes a list, not ${nounOf(other)}, as in Neo4j.")
    }

    /**
     * Refuses [sum], a `+`, where a side is a map Neo4j types as one when it plans the statement and the other a value Neo4j
     * types as no map or list: a number, a text, a truth value, a temporal value, or a union of only such values, as Neo4j refuses
     * `properties(n) + 1`, `properties(n) + 'a'`, `1 + properties(n)` and `properties(n) + size(n.l)` (22NB1, "expected to be
     * MAP or LIST but was 'INTEGER'"), where the SQL stores gave null (#715, measured). So are a node and a relationship on
     * either side of it, `properties(n) + n`, `n + properties(n)` and `properties(n) + e`, and a union of such values,
     * `CASE WHEN c THEN n ELSE 1 END + properties(n)` (measured). A map written beside one is refused by the compiler's own
     * test (liberation-data/drivine-cypher-spec#341), which names a number's kind, so this is thrown after it ([deferred]). A
     * value Neo4j types as any value, `properties(n) + n.vn`, is compiled as before: Neo4j fails it as it runs. So are,
     * unmeasured, a path and a point, and a union that may be one of them. A temporal value beside a number is refused first
     * ([temporalBesideNumber]).
     */
    private fun summed(sum: Expression.Binary, scope: Scope) {
        val left = planned(sum.left, scope)
        val right = planned(sum.right, scope)
        temporalBesideNumber(sum, left, right)
        entitySummed(left, right)
        // A path and a point are left as before, and so is a union with any value not refused alone.
        fun refused(other: Planned?): Boolean = other != null && when (other.type) {
            Type.UNION -> other.union.all { refused(Planned(it)) }
            Type.NODE, Type.RELATIONSHIP -> true
            else -> other.type in SCALARS || other.type.temporal != null
        }
        val other = when {
            left?.type == Type.MAP && refused(right) -> right!!
            right?.type == Type.MAP && refused(left) -> left!!
            else -> return
        }
        defer(CompilerException("+ of a map takes a map or a list, not ${if (other.type.temporal != null) "a temporal value" else nounOf(other)}, as in Neo4j."))
    }

    /**
     * Refuses [list], what a list comprehension, a quantifier, `reduce()`, `head()`, `last()`, `tail()` or a slice ([what])
     * takes as a list, where Neo4j types it when it plans the statement ([planned]) as a value that can be no list ([listed]):
     * a map written, `[x IN {a: n.vs} | x]`, or one a list written of maps gives, `[x IN head([{a: n.vs}]) | x]`, `properties()`'s,
     * a node, a relationship, a map given as a parameter or bound by a `WITH` or an `UNWIND`, a number, a text, a truth value,
     * a temporal value, or a `CASE` of a text and a truth value. Neo4j refuses each (22NB1, "expected to be LIST but was 'MAP'",
     * or 22N27 of a variable or a parameter), in a read as in a write, with EXPLAIN too, where the SQL stores gave a raw SQL
     * error, the map whole, its values or null, and wrote (liberation-data/drivine-cypher-spec#688, each kind measured on
     * Neo4j 2026.10). A value Neo4j types as any value, a property, a sum with one (`n.vs + 'a'`, `n.vn + 1`), a `coalesce()`
     * or a `CASE` that may be a list, or null written, is compiled as before; so are a path and a point ([REFUSED_ELSEWHERE]).
     */
    private fun iterated(list: Expression, scope: Scope, what: String) {
        val type = planned(list, scope)?.takeIf { !listed(it) && it.type !in REFUSED_ELSEWHERE } ?: return
        throw CompilerException("$what takes a list, not ${nounOf(type)}, as in Neo4j.")
    }

    /**
     * Refuses [function], a function of numbers ([takesNumbers]), where its value or its precision (`round()`'s first two, both
     * of `atan2()`'s) is of a [Planned] type that is no number, as Neo4j refuses it when it plans the statement, in a read as in a
     * write, of no row too (liberation-data/drivine-cypher-spec#632): `WITH 'a' AS s RETURN abs(s)`, `abs(toString(1))`,
     * `abs(CASE WHEN n.x THEN 'a' END)`, `abs(n.name + 'x')`. The SQL stores gave null, where the row was read. A value Neo4j
     * types as any value, as a property, or a parameter's key, is compiled as before, and a statement that writes tests it as
     * it runs (#607).
     */
    private fun numbers(function: Expression.Function, scope: Scope) {
        if (!takesNumbers(function)) return
        function.arguments.take(2).forEach { argument ->
            val type = planned(argument, scope) ?: return@forEach
            // A temporal value beside a number is refused for its `+` or `-`, as Neo4j names the operator in `abs(date() + 1)`.
            if (argument is Expression.Binary && temporalBesideNumberRefusal(argument, planned(argument.left, scope), planned(argument.right, scope)) != null) return@forEach
            // A union that may be a number, `CASE WHEN c THEN 1 ELSE {a: 1} END`, is taken, as Neo4j takes it (#607, #715).
            if (type.type != Type.NUMBER && !(type.type == Type.UNION && Type.NUMBER in type.union)) throw numberRefusal(function, nounOf(type))
        }
    }

    /**
     * Refuses a `reduce()` whose expression gives a value of a [Planned] type, [step], other than [first], its accumulator's
     * first value's, as Neo4j refuses it when it plans the statement, in a read as in a write, of no row too
     * (liberation-data/drivine-cypher-spec#653): `reduce(a = 0, x IN [1] | a + 'b')`, `reduce(a = [1], x IN [1] | ['a'])`,
     * `reduce(a = date(), x IN [1] | datetime())`. The SQL stores ran it. Neo4j types the accumulator by its first value, and
     * takes an integer for a float as a step, and a map for a map whatever their entries; a first value or a step of any type,
     * a property or null written, is compiled as before, and a `CASE` of a number and a text is taken for either (all measured
     * on Neo4j 2026.10; #715 measured it refused for a list on 2026.11).
     * A parameter is told apart as Neo4j types it there ([accumulable]).
     */
    private fun accumulated(first: Planned?, step: Planned?) {
        if (first == null || step == null || !differs(first, step)) return
        throw CompilerException("reduce()'s expression is of its accumulator's first value's type, ${listedNoun(first)}, not ${listedNoun(step)}, as in Neo4j.")
    }

    /**
     * Whether a value of [step] differs in its type from [first], as Neo4j tells a `reduce()`'s step from its accumulator: of
     * another [Type], but a map for a node or a relationship, one a union does not hold, and of a list the type of its items, where both are known (`[]` and
     * `[x, 'a']` have none); a union is not told from a union. A number is not told from a number, in a list too, though
     * Neo4j refuses a list of integers for a list of floats, which the plan here does not tell.
     */
    private fun differs(first: Planned, step: Planned, item: Boolean = false): Boolean = when {
        first.type == Type.UNION -> step.type != Type.UNION && step.type !in first.union
        step.type == Type.UNION -> first.type !in step.union
        // A map for a node or a relationship, as `reduce(a = n, x IN [1] | {k: 1})` runs, where a node for a map is refused; as
        // a list's items, either for the other, as `reduce(a = [{k: 1}], x IN [1] | [n])` runs.
        (first.type == Type.NODE || first.type == Type.RELATIONSHIP) && step.type == Type.MAP -> false
        item && first.type == Type.MAP && (step.type == Type.NODE || step.type == Type.RELATIONSHIP) -> false
        first.type != step.type -> true
        first.type == Type.LIST -> first.item != null && step.item != null && differs(first.item, step.item, item = true)
        else -> false
    }

    /**
     * [type] as Neo4j types it as a `reduce()`'s first value or step: a list a parameter gives ([Planned.given]) as a list of any
     * value, and a map one gives as a map, a node or a relationship, whether a `WITH`, a `reduce()`, `tail()`, a slice, a
     * `CASE` or a `coalesce()` carries it or not, as an item of a list written, at any depth (`[$ls]`, `[$m]`), and a `+` of
     * two such lists; a `+` of one and a list written is typed as before, so `reduce(a = $ls + ['b'], x IN [1] | [1])` is
     * refused, as Neo4j refuses it. As
     * `reduce(a = $ls, x IN [1] | [1])` and `WITH $ls AS l RETURN reduce(a = l, x IN [1] | [1])` run where `$ls` is a list of
     * texts, and `reduce(a = $m, x IN [1] | 1)` is refused as no map, node or relationship (measured).
     */
    private fun accumulable(type: Planned?): Planned? = when {
        type == null -> null
        type.given && type.type == Type.LIST -> Planned(Type.LIST)
        // A list of a list given's items, a comprehension's or `collect()`'s, as `reduce(a = [y IN $ls | y], x IN [1] | [1])` runs,
        // and so of a list or a map given itself, `[$ls]` or `[$m]`, which is a list of any value here.
        type.type == Type.LIST && type.item?.given == true -> Planned(Type.LIST)
        type.given && type.type == Type.MAP -> union(setOf(Type.MAP, Type.NODE, Type.RELATIONSHIP))
        // A union with a map given among its values, `CASE WHEN c THEN $m ELSE 'a' END`, takes a node or a relationship too.
        type.given && type.type == Type.UNION && Type.MAP in type.union -> union(type.union + setOf(Type.NODE, Type.RELATIONSHIP))
        // An item of a list written below the first, `[[$ls]]`, at any depth, as `reduce(a = [[$ls]], x IN [1] | [[[1]]])` compiles.
        type.type == Type.LIST && type.item != null -> type.copy(item = accumulable(type.item))
        else -> type
    }

    /** [type] named, as [accumulated] names it: a list by the type of its items, where it has one, `a list of texts`. */
    private fun listedNoun(type: Planned): String = if (type.type == Type.LIST && type.item != null) "a list of " + plural(type.item) else nounOf(type)

    /** Values of [type], named as [listedNoun] names a list's items: `texts`, `lists of numbers`, `texts or truth values`. */
    private fun plural(type: Planned): String = when {
        type.type == Type.LIST && type.item != null -> "lists of " + plural(type.item)
        type.type == Type.UNION -> type.union.map { plural(Planned(it)) }.let(::alternatives)
        else -> nounOf(type).removePrefix("a ").removePrefix("an ") + "s"
    }

    /** [nouns] as alternatives: `a text`, `a text or a number`, `a text, a number or a node`. */
    private fun alternatives(nouns: List<String>): String = if (nouns.size == 1) nouns.single() else nouns.dropLast(1).joinToString(", ") + " or " + nouns.last()

    /** [type] named, as a refusal names it: a temporal value by its kind ([temporalNoun]), and a union by each of its types. */
    private fun nounOf(type: Planned): String =
        if (type.type == Type.UNION) type.union.map { nounOf(Planned(it)) }.let(::alternatives)
        else type.type.temporal?.let(temporalNoun) ?: type.type.noun

    /**
     * A type Neo4j gives a value when it plans the statement, read from the statement alone: see [Planned]. [temporal] is the
     * kind of a temporal value of the type.
     */
    private enum class Type(val noun: String, val temporal: Temporal? = null) {
        NUMBER("a number"), TEXT("a text"), BOOLEAN("a truth value"), LIST("a list"), MAP("a map"), NODE("a node"),
        RELATIONSHIP("a relationship"), PATH("a path"), POINT("a point"),
        DATE("a date", Temporal.DATE), LOCAL_TIME("a local time", Temporal.LOCAL_TIME), TIME("a time", Temporal.TIME),
        LOCAL_DATE_TIME("a local datetime", Temporal.LOCAL_DATE_TIME), DATE_TIME("a datetime", Temporal.DATE_TIME),
        DURATION("a duration", Temporal.DURATION),

        /**
         * A value of one of several types ([Planned.union]): Neo4j names it as any value, and takes it where one of them is
         * taken, as `abs()` a union that may be a number, and refuses it where none is, as IN one that may be no list.
         */
        UNION("a value of another kind");

        companion object {
            /** The type of a temporal value of the kind [temporal]. */
            fun of(temporal: Temporal): Type = entries.first { it.temporal == temporal }
        }
    }

    /**
     * The type Neo4j gives a value when it plans the statement, where it is narrower than any value: its [type], and of a list
     * the type of each [item] where every item is of one, of a map written the type of each of its [entries]. Neo4j types a value
     * whatever null it may be: `CASE WHEN c THEN 'a' END` is a text, though `CASE WHEN c THEN 'a' ELSE null END` is any value.
     * Of a [Type.UNION], the types it may be: `CASE WHEN c THEN 'a' ELSE true END` is a text or a truth value, which Neo4j
     * refuses as no number, and `CASE WHEN c THEN {a: 1} ELSE 1 END` a map or a number, which `abs()` takes and IN, `size()`
     * and `head()` refuse, as Neo4j does (22NB1, "expected to be LIST but was 'ANY'", #715, measured).
     */
    private data class Planned(
        val type: Type,
        val item: Planned? = null,
        val entries: Map<String, Planned?> = emptyMap(),
        val union: Set<Type> = emptySet(),
        /**
         * Whether a parameter gives the list or the map, which Neo4j types more loosely as a `reduce()`'s accumulator ([accumulable]).
         * Left out of equality: a list given is alike one written of items of its type, in a `CASE`, a `coalesce()`, a `+` or a `UNION`.
         */
        val given: Boolean = false,
    ) {
        override fun equals(other: Any?) = other is Planned && type == other.type && item == other.item && entries == other.entries && union == other.union
        override fun hashCode() = listOf(type, item, entries, union).hashCode()
    }

    /**
     * The [Planned] type of [expression] over [scope], as Neo4j 2026.10 types it when it plans the statement (each form measured,
     * liberation-data/drivine-cypher-spec#632); null where Neo4j types it as any value, as a property, a parameter's key, a
     * null written, a number's arithmetic with any of them ([arithmetic]), and a function not named here. A parameter is of its
     * value's type, as the statement is compiled for each call ([given]), but one given a float is any value ([givenType]).
     */
    private fun planned(expression: Expression, scope: Scope): Planned? = when (expression) {
        is Expression.Literal -> when (expression.value) {
            is String -> Planned(Type.TEXT)
            is Boolean -> Planned(Type.BOOLEAN)
            is Number -> Planned(Type.NUMBER)
            else -> null
        }
        is Expression.Parameter -> givenType(given(expression.name))
        is Expression.Variable -> scope.planned[expression.name] ?: when (scope[expression.name]) {
            Kind.NODE -> Planned(Type.NODE)
            Kind.RELATIONSHIP -> Planned(Type.RELATIONSHIP)
            Kind.RELATIONSHIPS -> Planned(Type.LIST, Planned(Type.RELATIONSHIP))
            Kind.PATH -> Planned(Type.PATH)
            else -> null
        }
        is Expression.ListLiteral -> Planned(Type.LIST, items(expression.items.map { planned(it, scope) }))
        is Expression.MapLiteral -> Planned(Type.MAP, entries = expression.entries.associate { (key, value) -> key to planned(value, scope) })
        is Expression.MapProjection -> Planned(Type.MAP)
        is Expression.ListComprehension -> Planned(
            Type.LIST,
            // Of its projection's type, any value too, where it has one, and else of its list's items.
            if (expression.projection != null) planned(expression.projection, scope.binding(expression.variable, itemOf(expression.list, scope))) else itemOf(expression.list, scope),
        )
        is Expression.PatternComprehension -> Planned(Type.LIST)
        is Expression.Slice -> planned(expression.subject, scope)?.takeIf { it.type == Type.LIST }
        is Expression.Index -> planned(expression.subject, scope)?.let { subject ->
            when (subject.type) {
                Type.LIST -> subject.item
                Type.MAP -> ((expression.index as? Expression.Literal)?.value as? String)?.let { subject.entries[it] }
                else -> null
            }
        }
        // A key of a map written, or of a variable bound to one; any other's, a node's, a parameter's, is any value.
        is Expression.Property -> planned(expression.subject, scope)?.takeIf { it.type == Type.MAP }?.entries?.get(expression.key)
        is Expression.Unary -> when (expression.operator) {
            Expression.Unary.Operator.NEGATE -> planned(expression.operand, scope)
            else -> Planned(Type.BOOLEAN)
        }
        is Expression.Binary -> binaryType(expression, scope)
        is Expression.Function -> functionType(expression, scope)
        // With no ELSE it is null where no WHEN holds, and Neo4j types it by its values alone.
        is Expression.Case -> joined(expression.alternatives.map { planned(it.second, scope) } + listOfNotNull(expression.otherwise).map { planned(it, scope) })
        // Of its accumulator's first value, as Neo4j types it, whatever its expression gives.
        is Expression.Reduce -> planned(expression.initial, scope)
        is Expression.HasLabels, is Expression.Quantifier, is Expression.Exists, is Expression.PatternPredicate -> Planned(Type.BOOLEAN)
        is Expression.Subquery -> Planned(Type.NUMBER).takeIf { expression.kind == Expression.Subquery.Kind.COUNT }
        Expression.CountStar -> Planned(Type.NUMBER)
        else -> null
    }

    /** The [Planned] type of each item of [list], as an `UNWIND`, a comprehension or a quantifier binds its variable: null where they are of any. */
    private fun itemOf(list: Expression, scope: Scope): Planned? = planned(list, scope)?.takeIf { it.type == Type.LIST }?.item

    /**
     * The one [Planned] type of [types], the values of a list, a `CASE` or a `coalesce()`: theirs where it is the same, of a
     * list or a map with no type of its items or entries where they differ there ([Planned.given], either way, where one is, so
     * `coalesce($m, {k: 1})` is as loose a first value as `$m`), and a [Type.UNION] of theirs where they are of several, a
     * number among them too (#715). Null where one is of any type, as null written is.
     */
    private fun joined(types: List<Planned?>): Planned? {
        if (types.isEmpty() || types.any { it == null }) return null
        types.distinct().singleOrNull()?.let { return it.copy(given = types.any { type -> type!!.given }) }
        val all = types.flatMapTo(LinkedHashSet()) { if (it!!.type == Type.UNION) it.union else setOf(it.type) }
        return when {
            all.size == 1 -> Planned(all.single(), given = types.any { it!!.given })
            // Given where a map given is among them, which takes a node or a relationship ([accumulable]); a list given is not.
            else -> union(all).copy(given = types.any { it!!.given && (it.type == Type.MAP || it.type == Type.UNION) })
        }
    }

    /**
     * The type of the items of a list written of values of [types], as Neo4j types it: the one type they share, but a map of no
     * type of its entries, at any depth, and none where they are of several (`['a', true][0]` is any value), as
     * `abs([{a: 'x'}][0].a)`, `abs([collect({a: 'x'})][0][0].a)` and `abs(['a', true][0])` run on Neo4j, where
     * `abs(collect({a: 'x'})[0].a)` and `abs([['a']][0][0])` are refused (measured).
     */
    private fun items(types: List<Planned?>): Planned? = joined(types.map { it?.let(::entriesDropped) })?.takeIf { it.type != Type.UNION }

    /** [type] with a map's entries dropped, of it and of a list's items at any depth: see [items]. */
    private fun entriesDropped(type: Planned): Planned = when (type.type) {
        Type.MAP -> Planned(Type.MAP, given = type.given)
        Type.LIST -> Planned(Type.LIST, type.item?.let(::entriesDropped), given = type.given)
        else -> type
    }

    /** A [Type.UNION] of [types]. */
    private fun union(types: Set<Type>) = Planned(Type.UNION, union = types)

    /** Whether [type] may be a list: a list, a union of one, or any value (null). */
    private fun listed(type: Planned?): Boolean = type == null || type.type == Type.LIST || type.type == Type.UNION && Type.LIST in type.union

    /** The [Planned] type of [binary]: a comparison's, and `AND`'s, `OR`'s and `XOR`'s whatever their sides, is a truth value; see [arithmetic]. */
    private fun binaryType(binary: Expression.Binary, scope: Scope): Planned? = when (binary.operator) {
        Operator.ADD, Operator.SUBTRACT, Operator.MULTIPLY, Operator.DIVIDE, Operator.MODULO, Operator.POWER ->
            arithmetic(binary.operator, planned(binary.left, scope), planned(binary.right, scope))
        else -> Planned(Type.BOOLEAN)
    }

    /**
     * The [Planned] type of [left] and [right] worked by [operator], as Neo4j types it: a `+` of a list is a list; of a text
     * and a value that is no list, a text, and of a text and one that may be a list, a text or a list ([listed]), as is one
     * that may be a text or a list beside any value, `'a' + n.x + 1`; a temporal value and a duration added or taken away
     * give a value of its kind, two durations a duration, a duration times or divided by a number a duration, and a temporal
     * value added to or a duration multiplied or divided by a value of any type no number either, nor a temporal value added
     * to a number, which Neo4j refuses as it plans the statement (`date() + size(n.l)`, 22NB1, liberation-data/drivine-cypher-spec#715);
     * numbers give a number. Null otherwise, as `1 + n.x` and `date() - n.x`, which Neo4j types as any value.
     */
    private fun arithmetic(operator: Operator, left: Planned?, right: Planned?): Planned? {
        val sides = listOf(left, right)
        val types = sides.map { it?.type }
        val textOrList = union(setOf(Type.TEXT, Type.LIST))
        fun temporal(of: Planned?) = of?.type?.temporal != null
        return when (operator) {
            Operator.ADD -> when {
                Type.LIST in types -> Planned(Type.LIST, left?.item?.takeIf { left.type == Type.LIST && right?.type == Type.LIST && it == right.item }?.copy(given = left?.item?.given == true && right?.item?.given == true), given = left?.given == true && right?.given == true)
                Type.TEXT in types -> if (sides.any { it?.type != Type.TEXT && listed(it) }) textOrList else Planned(Type.TEXT)
                sides.any { it?.type == Type.UNION && it.union.all { type -> type == Type.TEXT || type == Type.LIST } } -> textOrList
                temporal(left) && temporal(right) -> when {
                    types.all { it == Type.DURATION } -> Planned(Type.DURATION)
                    Type.DURATION in types -> sides.first { it!!.type != Type.DURATION }
                    else -> null
                }
                sides.any(::temporal) && (null in types || Type.NUMBER in types) -> union(setOf(sides.first(::temporal)!!.type, Type.TEXT, Type.LIST))
                types.all { it == Type.NUMBER } -> Planned(Type.NUMBER)
                else -> null
            }
            Operator.SUBTRACT -> when {
                temporal(left) && right?.type == Type.DURATION -> Planned(left!!.type)
                types.all { it == Type.NUMBER } -> Planned(Type.NUMBER)
                else -> null
            }
            Operator.MULTIPLY -> when {
                Type.DURATION in types && types.all { it == Type.DURATION || it == Type.NUMBER || it == null } -> Planned(Type.DURATION)
                types.all { it == Type.NUMBER } -> Planned(Type.NUMBER)
                else -> null
            }
            Operator.DIVIDE -> when {
                left?.type == Type.DURATION && (right == null || right.type == Type.NUMBER) -> Planned(Type.DURATION)
                types.all { it == Type.NUMBER } -> Planned(Type.NUMBER)
                else -> null
            }
            else -> Planned(Type.NUMBER).takeIf { types.all { it == Type.NUMBER } }
        }
    }

    /**
     * The [Planned] type of [function]'s value, as Neo4j types it by its name: a text of a text's function, a truth value of a
     * test, a number of `size()`, `abs()` and the others of [NUMBER_FUNCTIONS], a list of texts, numbers, nodes or relationships
     * of `keys()`, `labels()`, `split()`, `range()`, `nodes()` and `relationships()`, a list of its argument's type of `collect()`, a list of its list's items of `tail()`, its argument's of `min()`
     * and `max()`, the type of its list's items of
     * `head()` and `last()`, its argument's of `reverse()`, its values' of `coalesce()` ([joined]), a temporal value of a
     * temporal function, a point of `point()`, and a map of `properties()` of a map, a node or a relationship. Null of any other.
     */
    private fun functionType(function: Expression.Function, scope: Scope): Planned? {
        val name = function.name.lowercase()
        val argument = function.arguments.firstOrNull()?.let { planned(it, scope) }
        return when {
            name in TEXT_FUNCTIONS -> Planned(Type.TEXT)
            name in BOOLEAN_FUNCTIONS -> Planned(Type.BOOLEAN)
            name in NUMBER_FUNCTIONS -> Planned(Type.NUMBER)
            name == "keys" || name == "labels" || name == "split" -> Planned(Type.LIST, Planned(Type.TEXT))
            name == "range" -> Planned(Type.LIST, Planned(Type.NUMBER))
            name == "nodes" -> Planned(Type.LIST, Planned(Type.NODE))
            name == "relationships" -> Planned(Type.LIST, Planned(Type.RELATIONSHIP))
            name == "collect" -> Planned(Type.LIST, argument)
            name == "min" || name == "max" -> argument
            name == "tail" -> argument?.takeIf { it.type == Type.LIST }.let { list -> Planned(Type.LIST, list?.item, given = list?.given == true) }
            name == "head" || name == "last" -> argument?.takeIf { it.type == Type.LIST }?.item
            name == "reverse" -> argument?.takeIf { it.type == Type.TEXT || it.type == Type.LIST }
            name == "coalesce" -> joined(function.arguments.map { planned(it, scope) })
            name == "point" -> Planned(Type.POINT)
            // A map of a node's, a relationship's or a map's properties, as Neo4j types it (#688, measured).
            name == "properties" && argument?.type in ENTITIES -> Planned(Type.MAP)
            else -> Temporal.ofFunction(name.substringBefore('.'))?.let { Planned(Type.of(it)) }
        }
    }

    /**
     * The [Planned] type of a parameter given [value], null of null and of a float, which Neo4j types as any value when it plans
     * the statement, and fails only as a row reads it where it takes no number: `size($f)`, `head($f)`, `properties(n) + $f` and
     * `size($f + 1)` of 1.5 fail as a row reaches them (22N01), and run over no rows, where `[x IN $f | x]`, `$f[0..1]`,
     * `any(x IN $f WHERE true)`, `reduce(s = 0, x IN $f | s)`, `tail($f)` and `1 IN $f + 1` run, as of a list of it, though
     * Neo4j refuses each of an integer given when it plans the statement (liberation-data/drivine-cypher-spec#715, measured on
     * Neo4j 2026.10). So a float given is compiled as a property is. A list's items are texts where each is one, and else of any
     * type: Neo4j refuses `UNWIND $l AS x RETURN abs(x)` of `['a']`, but runs it of a list of temporal values, of truth values,
     * of maps, or of texts beside another value or a null (measured).
     */
    private fun givenType(value: Any?): Planned? = Temporal.ofValue(value)?.let { Planned(Type.of(it)) } ?: when (value) {
        is String -> Planned(Type.TEXT)
        is Boolean -> Planned(Type.BOOLEAN)
        is Double, is Float -> null
        is Number -> Planned(Type.NUMBER)
        is List<*> -> Planned(Type.LIST, Planned(Type.TEXT, given = true).takeIf { value.isNotEmpty() && value.all { it is String } }, given = true)
        is Map<*, *> -> Planned(Type.MAP, given = true)
        else -> null
    }
}
