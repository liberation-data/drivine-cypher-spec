package org.drivine.cypher.sql

import org.drivine.cypher.CompilerException
import org.drivine.cypher.store.ValueLayout

/**
 * The parameters of a statement as the SQL binds them. A Cypher parameter is a value, so it is bound as
 * the JSON text of its value and read as JSON, and compares as a property it is compared with does.
 * A count (`SKIP`, `LIMIT`) is bound as the number it is. A parameter the statement names and the caller
 * did not bind is refused, as on a graph engine.
 *
 * With [inObject], every parameter is bound at once, as one JSON object at [OBJECT], and [asJson] and
 * [asCount] are given a parameter's name and read it from there: a procedure takes its parameters so.
 */
class Parameters(
    private val given: Map<String, Any?>,
    /**
     * The bound JSON text at a marker, or with [inObject] the parameter of a name, as the store's JSON: given the marker,
     * and the text bound at it, or the name and null.
     */
    private val asJson: (String, String?) -> String,
    /** The bound whole number at a marker, or with [inObject] the parameter of a name, as the store's number. */
    private val asCount: (String) -> String,
    private val inObject: Boolean = false,
    /**
     * The JSON text a value is bound as, with [inObject] the map of all the parameters: the store's, see
     * [SqlCypherCompiler.parameterText] and [SqlCypherCompiler.parametersText].
     */
    private val text: (Any?) -> String,
    /**
     * The value at a path of keys in a parameter that is a map, read straight from the text it is bound as: given the
     * marker and the text as [asJson] is given them, the keys, and the value at them as the caller gave it; null where
     * the store reads the parameter, then each key of it.
     */
    private val asPath: ((String, String?, List<String>, Any?) -> String)? = null,
) {
    private val bound = linkedMapOf<String, Any?>()

    /** What the SQL binds. */
    val values: Map<String, Any?>
        get() = if (inObject) mapOf(OBJECT to text(given)) else bound

    /** The parameter [name], as JSON. */
    fun json(name: String): String {
        given(name)
        if (inObject) return asJson(name, null)
        val key = "_cy_$name"
        val written = given(name)?.let(text)
        bound[key] = written
        return asJson("\$$key", written)
    }

    /**
     * The value at [keys] in the parameter [name], as JSON, where the store reads it from the text the parameter is
     * bound as (see [asPath]) and the parameter is a map that holds a map at each key but the last; null otherwise.
     */
    fun json(name: String, keys: List<String>): String? {
        val read = asPath ?: return null
        var map = given(name)
        // The keys as the statement reads them, escaped as the bound text holds them; the caller's map has them as written.
        for (key in keys.dropLast(1)) map = (map as? Map<*, *>)?.get(ValueLayout.unescape(key))
        if (map !is Map<*, *>) return null
        val value = map[ValueLayout.unescape(keys.last())]
        if (inObject) return read(name, null, keys, value)
        val key = "_cy_$name"
        val written = text(given(name))
        bound[key] = written
        return read("\$$key", written, keys, value)
    }

    /** The parameter [name], as a whole number. */
    fun count(name: String): String {
        given(name)
        if (inObject) return asCount(name)
        val key = "_cyn_$name"
        bound[key] = given(name)
        return asCount("\$$key")
    }

    /**
     * Marks the parameter [name]'s own marker, `_cy_<name>`, as one the SQL may not read: a comparison by the value's key
     * ([derived]) reads the key in its place (liberation-data/drivine-cypher-spec#287), and `replace` of the empty
     * text given, which its SQL needn't read (drivine4j#416). [valuesOf] binds it only where the SQL
     * holds it, so no statement binds a name its SQL doesn't hold. Its key ([derived]) and its count ([count]) are marked so
     * too, as a value compiled where no row reads it binds them (`CASE WHEN n.k = ${'$'}k THEN n.n END AND false`,
     * drivine-cypher-spec#555).
     */
    fun mayLeaveUnread(name: String) {
        if (!inObject) unread += listOf("_cy_$name", "_cyk_$name", "_cyn_$name")
    }

    private val unread = mutableSetOf<String>()

    /** What the SQL [sql] binds: [values], but a marker [mayLeaveUnread] names only where [sql] holds it. */
    fun valuesOf(sql: String): Map<String, Any?> =
        if (inObject || unread.isEmpty()) values else bound.filterKeys { it !in unread || Regex("\\$" + Regex.escape(it) + "(?![A-Za-z0-9_])").containsMatchIn(sql) }

    /** The value bound to the parameter [name], as the caller gave it. */
    fun value(name: String): Any? = given(name)

    /**
     * The text [text], which the compiler works out of the value of the parameter [name], bound once as itself beside the
     * parameters, and its marker, `_cyk_<name>`: named after the parameter, as `_cy_<name>` is, so the fragments of one
     * statement, which a library gives parameters of names no other uses, bind theirs apart. Null where every parameter is
     * bound as one map ([inObject]), which holds only the caller's, so the SQL works it out of the parameter instead. A key a
     * lookup compares with an index's is bound so (`IndexKey`, liberation-data/drivine-cypher-spec#286).
     */
    fun derived(name: String, text: String): String? {
        given(name)
        if (inObject) return null
        val key = "_cyk_$name"
        bound[key] = text
        return "\$$key"
    }

    /**
     * The pattern [text], which the value of the parameter [name] is written over as for the store's regular expressions
     * (`PatternWriter`), bound beside it at `_cyp_<name>` as [derived] binds a key: null [inObject].
     */
    fun pattern(name: String, text: String): String? {
        mayLeaveUnread(name)
        if (inObject) return null
        val key = "_cyp_$name"
        unread += key
        bound[key] = text
        return "\$$key"
    }

    private fun given(name: String): Any? {
        if (!given.containsKey(name)) throw CompilerException("The statement has a parameter \$$name, and no value is bound to it.")
        return given[name]
    }

    companion object {
        /** The marker every parameter is bound at, as one JSON object, [inObject]. */
        const val OBJECT = "_cy_params"
    }
}

/** SPIKE: `String.format` with `%s` alone, which common Kotlin has no `format` for. */
internal fun String.formatted(vararg args: Any?): String {
    var i = 0
    return Regex("%s").replace(this) { args[i++].toString() }
}
