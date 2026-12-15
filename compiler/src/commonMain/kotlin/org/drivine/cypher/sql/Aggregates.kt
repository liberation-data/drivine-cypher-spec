package org.drivine.cypher.sql

import org.drivine.cypher.CompilerException
import org.drivine.cypher.ast.Clause
import org.drivine.cypher.ast.Expression
import org.drivine.cypher.ast.Pattern
import org.drivine.cypher.ast.Projection
import org.drivine.cypher.ast.Query
import org.drivine.cypher.ast.SetItem

/**
 * Where a statement aggregates, as Neo4j refuses it when it plans the statement (its InvalidAggregation): an aggregate in
 * a `WHERE`, of a `MATCH`, a `WITH`, a comprehension, a quantifier, a pattern's or `EXISTS { … }`'s, and one in the
 * `ORDER BY` of a `WITH` or a `RETURN` that neither aggregates nor is `DISTINCT` (#439), in a `CALL { … }` or a subquery
 * too. Read from the statement alone, before it is compiled, so a statement that compiles is compiled as it was. A
 * subquery's own query, `COUNT { MATCH … RETURN count(*) }`, aggregates in its own projections. The `WHERE` of a `WITH`
 * that aggregates, or is `DISTINCT`, filters its groups, and holds an aggregate as Neo4j has it (#497). An aggregate in a
 * list comprehension's `WHERE` or projection, a quantifier's `WHERE` or a reduce's step, anywhere, is refused as Neo4j
 * refuses it there (its 42I24, #686), before any `WHERE` that holds it is refused as one. An aggregate whose argument
 * calls `rand()` or `randomUUID()`, at any depth but a subquery's own query, a pattern comprehension's, a pattern's or
 * `EXISTS { … }`'s, which Neo4j plans apart, is refused, as Neo4j refuses it (its runtime's AggregationExpression: "Can't
 * use non-deterministic (random) functions inside of aggregate functions", #735).
 *
 * [isAggregate], [children] and [isAnew] are the compiler's, passed in so that its companion, part of what a subclass outside
 * Drivine sees, stays as it is.
 */
internal class Aggregates(
    private val isAggregate: (Expression) -> Boolean,
    private val children: (Expression) -> List<Expression>,
    private val isAnew: (Expression) -> Boolean,
) {

    /** Refuses [query] where it aggregates as Cypher does not. */
    fun check(query: Query) = query(query)

    private fun query(query: Query) = (listOf(query.clauses) + query.unions.map { it.clauses }).forEach(::clauses)

    private fun clauses(clauses: List<Clause>): Unit = clauses.forEach { clause ->
        when (clause) {
            is Clause.Match -> { clause.patterns.forEach(::pattern); where(clause.where) }
            is Clause.Unwind -> expression(clause.list)
            is Clause.With -> {
                projection(clause.projection)
                if (groups(clause.projection)) having(clause.where) else where(clause.where)
            }
            is Clause.Create -> clause.patterns.forEach(::pattern)
            is Clause.Merge -> { pattern(clause.pattern); (clause.onCreate + clause.onMatch).forEach(::setItem) }
            is Clause.Set -> clause.items.forEach(::setItem)
            is Clause.Remove -> {}
            is Clause.Delete -> clause.expressions.forEach(::expression)
            is Clause.Call -> query(clause.query)
            is Clause.VectorSearch -> { expression(clause.k); expression(clause.vector); where(clause.where) }
            is Clause.Foreach -> { expression(clause.list); clauses(clause.clauses) }
            is Clause.Return -> projection(clause.projection)
        }
    }

    private fun setItem(item: SetItem) {
        when (item) {
            is SetItem.Property -> expression(item.value)
            is SetItem.Replace -> expression(item.value)
            is SetItem.Add -> expression(item.value)
            is SetItem.Labels -> {}
        }
    }

    private fun projection(projection: Projection) {
        projection.items.forEach { expression(it.expression) }
        // One that doesn't group has none for its ORDER BY to aggregate over (Neo4j's InvalidAggregation, #439): compiled,
        // the aggregate would make the query aggregate with no GROUP BY.
        if (!groups(projection)) {
            projection.orderBy.firstNotNullOfOrNull { grouped(it.expression) }?.let(::refuseInOrder)
        }
        projection.orderBy.forEach { expression(it.expression) }
        expression(projection.skip)
        expression(projection.limit)
    }

    /** Whether [projection] groups its rows: by its items where it is DISTINCT, by those that don't aggregate where one does. */
    private fun groups(projection: Projection) = projection.distinct || projection.items.any { grouped(it.expression) != null }

    private fun pattern(pattern: Pattern) {
        pattern.nodes.forEach { expression(it.properties) }
        pattern.relationships.forEach { relationship ->
            expression(relationship.properties)
            relationship.group?.let { pattern(it.pattern); where(it.where) }
        }
    }

    /** Refuses a `WHERE`, [where], that aggregates outside a subquery's own query; then reads it as any expression. */
    private fun where(where: Expression?) {
        if (where == null) return
        overList(where)?.let(::refuseOverList)
        aggregateIn(where)?.let(::refuse)
        expression(where)
    }

    /**
     * The `WHERE`, [where], of a `WITH` that aggregates: it filters the groups, as SQL's HAVING does, so an aggregate is
     * read in it as Neo4j reads it (#497), but not in a comprehension's, a quantifier's, a reduce's or a pattern's own expressions.
     */
    private fun having(where: Expression?) {
        if (where == null) return
        overList(where)?.let(::refuseOverList)
        beyondGroups(where)?.let(::refuse)
        expression(where)
    }

    private fun refuseInOrder(aggregate: Expression): Nothing = throw CompilerException(
        "${named(aggregate)} aggregates, and an ORDER BY holds no aggregate unless its WITH or RETURN aggregates or is DISTINCT, " +
            "as in Neo4j: give the aggregate as an item, and order by its name, as in RETURN x, count(*) AS c ORDER BY c."
    )

    private fun refuseOverList(aggregate: Expression): Nothing = throw CompilerException(
        "${named(aggregate)} aggregates, and a list comprehension's WHERE or projection, a quantifier's WHERE or a reduce()'s step holds no aggregate, " +
            "as in Neo4j: aggregate in a WITH first, and read the list it gives, " +
            "as in WITH collect(x) AS l RETURN [y IN l | y * 2]."
    )

    /**
     * The first aggregate [expression] holds in a list comprehension's WHERE or projection, a quantifier's WHERE or a reduce's
     * step, at any depth, but not in a subquery's own query: Neo4j checks those as expressions that hold no aggregate, and
     * refuses one there as it plans the statement (its 42I24, drivine-cypher-spec#686), where the SQL stores worked it out
     * over the rows of the subquery the body compiles to, or failed. The list each reads may be an aggregate, `[x IN collect(y) | x]`.
     */
    private fun overList(expression: Expression?): Expression? = when (expression) {
        null, is Expression.Subquery -> null
        is Expression.ListComprehension -> aggregateIn(expression.where) ?: aggregateIn(expression.projection) ?: overList(expression.list)
        is Expression.Quantifier -> aggregateIn(expression.where) ?: overList(expression.list)
        is Expression.Reduce -> aggregateIn(expression.expression) ?: overList(expression.initial) ?: overList(expression.list)
        else -> parts(expression).firstNotNullOfOrNull(::overList)
    }

    private fun refuse(aggregate: Expression): Nothing = throw CompilerException(
        "${named(aggregate)} aggregates, and a WHERE holds no aggregate unless its WITH aggregates, as in Neo4j: aggregate in a WITH first, " +
            "and filter what it gives in that WITH's WHERE, as in WITH x, count(*) AS c WHERE c > 1."
    )

    /**
     * The first aggregate [expression] holds outside a comprehension's, a quantifier's, a reduce's and a pattern's own
     * expressions and a subquery's own query, where [children] finds its parts: one the compiler reads over a WITH's groups.
     */
    private fun grouped(expression: Expression): Expression? =
        if (isAggregate(expression)) expression else children(expression).firstNotNullOfOrNull(::grouped)

    /** The first aggregate [expression] holds that [grouped] does not find, but [aggregateIn] does. */
    private fun beyondGroups(expression: Expression): Expression? {
        if (isAggregate(expression)) return null
        val near = children(expression)
        return near.firstNotNullOfOrNull(::beyondGroups) ?: (parts(expression) - near.toSet()).firstNotNullOfOrNull(::aggregateIn)
    }

    /** An aggregate's name as a message gives it. */
    private fun named(aggregate: Expression) = if (aggregate == Expression.CountStar) "count(*)" else "${(aggregate as Expression.Function).name}()"

    /** The first aggregate [expression] holds, a comprehension's, a pattern's or `EXISTS { … }`'s among them, but not one a subquery's own query holds. */
    private fun aggregateIn(expression: Expression?): Expression? {
        if (expression == null) return null
        if (isAggregate(expression)) return expression
        return when (expression) {
            is Expression.Subquery -> null
            else -> parts(expression).firstNotNullOfOrNull(::aggregateIn)
        }
    }

    /** Reads [expression] for the `WHERE`s and subqueries it holds, and each aggregate's argument for a value made anew. */
    private fun expression(expression: Expression?) {
        if (expression != null && isAggregate(expression)) parts(expression).firstNotNullOfOrNull(::anewIn)?.let(::refuseAnew)
        when (expression) {
            null -> {}
            is Expression.Subquery -> query(expression.query)
            is Expression.ListComprehension, is Expression.Quantifier, is Expression.Reduce -> {
                overList(expression)?.let(::refuseOverList)
                parts(expression).forEach(::expression)
            }
            is Expression.PatternComprehension -> { pattern(expression.pattern); where(expression.where); expression(expression.projection) }
            is Expression.Exists -> { expression.patterns.forEach(::pattern); where(expression.where) }
            is Expression.PatternPredicate -> pattern(expression.pattern)
            else -> parts(expression).forEach(::expression)
        }
    }

    /**
     * The first call of `rand()` or `randomUUID()` [expression] holds, at any depth, but not in a subquery's own query, nor
     * a pattern comprehension's, a pattern's or `EXISTS { … }`'s, which Neo4j plans as subqueries too, so its check never sees them.
     */
    private fun anewIn(expression: Expression): Expression? = when {
        isAnew(expression) -> expression
        expression is Expression.PatternComprehension || expression is Expression.PatternPredicate || expression is Expression.Exists -> null
        else -> parts(expression).firstNotNullOfOrNull(::anewIn)
    }

    private fun refuseAnew(call: Expression): Nothing = throw CompilerException(
        "${(call as Expression.Function).name}() makes a value anew each time it is called, and an aggregate's argument calls none, as in Neo4j: " +
            "make it first in a WITH, and aggregate what it gives, as in WITH rand() AS r RETURN collect(r)."
    )

    /** Each expression [expression] holds directly: a comprehension's, a quantifier's, a reduce's and a pattern's parts too. */
    private fun parts(expression: Expression): List<Expression> = when (expression) {
        is Expression.ListComprehension -> listOfNotNull(expression.list, expression.where, expression.projection)
        is Expression.Quantifier -> listOfNotNull(expression.list, expression.where)
        is Expression.Reduce -> listOf(expression.initial, expression.list, expression.expression)
        is Expression.PatternComprehension -> patternParts(expression.pattern) + listOfNotNull(expression.where, expression.projection)
        is Expression.PatternPredicate -> patternParts(expression.pattern)
        is Expression.Exists -> expression.patterns.flatMap(::patternParts) + listOfNotNull(expression.where)
        is Expression.Subquery -> emptyList()
        else -> children(expression)
    }

    private fun patternParts(pattern: Pattern): List<Expression> =
        pattern.nodes.mapNotNull { it.properties } + pattern.relationships.flatMap { relationship ->
            listOfNotNull(relationship.properties) + (relationship.group?.let { patternParts(it.pattern) + listOfNotNull(it.where) } ?: emptyList())
        }
}
