package org.drivine.cypher.store.migrate

import com.ionspin.kotlin.bignum.decimal.BigDecimal
import com.ionspin.kotlin.bignum.integer.BigInteger
import org.drivine.DrivineInternalApi
import org.drivine.cypher.api.Store
import org.drivine.cypher.json.ArrayNode
import org.drivine.cypher.json.BigIntegerNode
import org.drivine.cypher.json.BooleanNode
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.DecimalNode
import org.drivine.cypher.json.DoubleNode
import org.drivine.cypher.json.FastJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.LongNode
import org.drivine.cypher.json.NullNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.json.TemporalValue
import org.drivine.cypher.json.TextNode
import org.drivine.cypher.json.jvmDoubleText
import org.drivine.cypher.store.StoreValues
import org.drivine.cypher.store.ValueLayout
import org.drivine.cypher.store.migrate.LayoutMigration.Change
import org.drivine.cypher.store.migrate.LayoutMigration.Changed
import org.drivine.cypher.store.migrate.LayoutMigration.Declaration
import org.drivine.cypher.store.migrate.LayoutMigration.Invalid
import org.drivine.cypher.store.migrate.LayoutMigration.Kind
import org.drivine.cypher.store.migrate.LayoutMigration.Rewrite

/**
 * A row of a graph already in store layout 2 that a client of layout 1 wrote to after the stamp, re-encoded as layout 2
 * holds it (liberation-data/drivine-cypher-spec#623): the repair pass. Where [LayoutMigration.rewrite] reads a row as
 * layout 1 and is never to be run on one it wrote, this reads a row as layout 2, keeps every value layout 2 wrote, and
 * re-encodes only what is shaped as layout 1 wrote it, so a row repaired, or written by layout 2, is not changed: a
 * repair of a graph of layout 2 is a no-op, safe to run again and again.
 *
 * What it re-encodes, as [LayoutMigration.rewrite] would of a layout-1 row, and why each is told apart from layout 2's:
 * - **A name, or a map's key, that begins with one `$`.** Layout 2 holds a user's `$x` as `$$x`, and its only key of one
 *   `$` is a tag's `$t`, so `$x` was written by layout 1: it is held as `$$x` ([Change.ESCAPED_KEY]). A name of two, `$$x`,
 *   is read as layout 2's escape of `$x`: a layout-1 user's own `$$x` is read so too, which no row tells apart.
 * - **A text in a property declared temporal.** Layout 2 holds a temporal value as its tag: a text there was written by
 *   layout 1, and is made its tag ([Change.TEMPORAL]); a tag, of any kind, is kept. In a list, item by item.
 * - **A whole number in a property declared a float**: layout 1's `2.0` on every store that kept it whole, and on Oracle
 *   any `NUMBER`, as layout 2 writes a float a binary double ([Change.FLOAT]).
 * - **Bytes declared, as base64 text or a list with an unsigned byte** (128 to 255) ([Change.BYTES]). A list of bytes
 *   from -128 to 127 is the same list in both layouts.
 *
 * What it doesn't, as it reads the same in both layouts (`migrate.yaml`'s `repairKeeps`):
 * - **A user's own name `$$x`**, which layout 1 wrote as it is: it reads as layout 2's escape of `$x`.
 * - **An Oracle `NUMBER` with a fraction in a property declared nothing.** The migration makes one a float
 *   ([Change.DOUBLE]), as layout 1 wrote no decimal; layout 2 writes a host's decimal (a `BigDecimal`) as one, so here it
 *   may be either, and is kept, every digit, in a row written for another change too. Declare the property a float to
 *   have it re-encoded.
 * - **A value in a property declared nothing**: a date's text stays a text, and a whole float stays whole. A number with a
 *   fraction there, on any store, is kept every digit, as layout 2 writes a host's decimal so, not the double nearest it.
 *
 * A row written by a client of layout 1 that holds a name both ways, `$x` and `$$x`, the second written by layout 2, the
 * first after it: the first is kept, as the later write.
 */
@DrivineInternalApi
object LayoutRepair {

    /**
     * The row [props], the JSON text [store] gives of a node's or relationship's properties in a graph of layout 2, as
     * [LayoutMigration.rewrite] reads it, re-encoded where it holds what layout 1 wrote, for a node of [labels] under
     * [declarations]. [Rewrite.changed] is false for a row layout 2 wrote, so it is not written.
     */
    fun repair(props: String, store: Store, labels: List<String>, declarations: List<Declaration>): Rewrite {
        val tree = CypherJson.readTree(props) as? ObjectNode
            ?: throw IllegalArgumentException("A row's properties are a JSON object, not $props.")
        // A number with a fraction kept as it is, an Oracle NUMBER or a host's decimal layout 2 wrote on any store, is kept
        // every digit, as read off the text, not as the double nearest it.
        val exact = FastJson.read(props, decimals = true) as? ObjectNode ?: tree
        val changes = mutableListOf<Changed>()
        val invalid = mutableListOf<Invalid>()
        val values = LinkedHashMap<String, Any?>()
        val later = mutableSetOf<String>()
        for ((held, node) in tree.properties()) {
            val oneDollar = held.startsWith('$') && !held.startsWith("$$")
            val name = if (oneDollar) held else ValueLayout.unescape(held)
            // Layout 2's `$$x` and layout 1's `$x`, both the user's `$x`: the second is the later write.
            if (name in later) continue
            if (oneDollar) {
                // What a `$$x` before it gave is dropped with its value: none of it is written or named.
                changes.removeAll { it.property == name }
                invalid.removeAll { it.property == name }
                changes += Changed(name, Change.ESCAPED_KEY)
                later += name
            }
            val was = held(exact[held] ?: node, store, name, changes)
            val declared = declarations.filter { it.property == name && it.label in labels }.map { it.kind }.distinct()
            val kind = declared.singleOrNull()
            if (kind == null) {
                if (declared.size > 1) {
                    invalid += Invalid(name, declared.first(), CypherJson.writeValueAsString(node),
                        "A node of the labels ${labels.joinToString()} has $name declared ${declared.joinToString(" and ") { it.word }}: it is kept as it was.")
                }
                values[name] = was
                continue
            }
            val made = try {
                declaredValue(node, kind, store)
            } catch (e: LayoutMigration.Kept) {
                invalid += Invalid(name, kind, CypherJson.writeValueAsString(node), e.message!!)
                values[name] = was
                continue
            }
            // Compared as the store reads it: a float stored with a fraction is the double it reads as, on Oracle a NUMBER's decimal.
            if (!LayoutMigration.same(held(node, store, name, changes), made)) changes += Changed(name, change(kind))
            values[name] = made
            StoreValues.refusal(made, store)?.let { message ->
                changes.removeAll { it.property == name && it.change != Change.ESCAPED_KEY }
                invalid += Invalid(name, kind, CypherJson.writeValueAsString(node), message)
                values[name] = was
            }
        }
        return Rewrite(StoreValues.text(values, store, widen = false), changes, invalid)
    }

    private fun change(kind: Kind) = when {
        kind.temporal != null -> Change.TEMPORAL
        kind == Kind.BYTES -> Change.BYTES
        else -> Change.FLOAT
    }

    /** [node], declared [kind], as layout 2 holds it: what layout 2 wrote kept, what layout 1 wrote made the kind's. */
    private fun declaredValue(node: JsonNode, kind: Kind, store: Store): Any? = when {
        kind == Kind.BYTES -> LayoutMigration.bytes(node)
        node is ArrayNode -> node.map { item -> item(it = item, kind = kind, store = store) }
        else -> item(node, kind, store)
    }

    private fun item(it: JsonNode, kind: Kind, store: Store): Any? = when {
        // A tag is layout 2's, of the kind declared or another, which a client of layout 2 wrote: kept.
        kind.temporal != null && ValueLayout.isTag(it) -> tagValue(it as ObjectNode)
        else -> LayoutMigration.one(it, kind, store)
    }

    private fun tagValue(node: ObjectNode) = TemporalValue(ValueLayout.kindOf(node[ValueLayout.KIND]!!.textValue()!!)!!, node[ValueLayout.TEXT]!!.textValue()!!)

    /**
     * [node], a value of the property [name], read as layout 2 holds it: a tag its temporal value, a key of two `$` the
     * user's of one, an Oracle binary double a float and its `NUMBER` the number it is, whole or a decimal. A map's key of
     * one `$`, layout 1's, is the user's as it is, and [Change.ESCAPED_KEY] noted.
     */
    private fun held(node: JsonNode, store: Store, name: String, changes: MutableList<Changed>): Any? {
        LayoutMigration.oracleExtended(node, store)?.let { return it }
        return when {
            ValueLayout.isTag(node) -> tagValue(node as ObjectNode)
            node is ArrayNode -> node.map { held(it, store, name, changes) }
            node is ObjectNode -> LinkedHashMap<String, Any?>().apply {
                node.properties().forEach { (key, value) ->
                    val oneDollar = key.startsWith('$') && !key.startsWith("$$")
                    if (oneDollar && changes.none { it.property == name && it.change == Change.ESCAPED_KEY }) changes += Changed(name, Change.ESCAPED_KEY)
                    put(if (oneDollar) key else ValueLayout.unescape(key), held(value, store, name, changes))
                }
            }
            // An Oracle NUMBER: whole, the integer; with a fraction, a decimal layout 2 wrote or a float layout 1 did, kept as it is.
            node is DoubleNode && store == Store.ORACLE ->
                if (node.value == kotlin.math.floor(node.value)) BigInteger.parseString(org.drivine.cypher.time.CommonTime.exactWhole(node.value)).let { if (it.bitLength() < 64) it.longValue(exactRequired = true) else it }
                else BigDecimal.parseString(jvmDoubleText(node.value))
            node is DoubleNode -> node.value
            node is LongNode -> node.value
            node is BigIntegerNode -> node.value
            node is DecimalNode -> node.value
            node is BooleanNode -> node.value
            node is TextNode -> node.value
            node is NullNode -> null
            else -> throw IllegalArgumentException("A row holds ${CypherJson.writeValueAsString(node)}, which is no value.")
        }
    }
}
