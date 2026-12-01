package org.drivine.cypher.json

import org.drivine.cypher.number.DoubleParse
import org.drivine.cypher.number.DoubleText
import org.drivine.cypher.sql.Temporal

actual fun platformTree(value: Any): JsonNode? = null

actual fun platformTemporal(value: Any): Temporal? = null

/** A host there gives its values as JSON, so the compiler's are Kotlin's own; an encoder, which none gives, is asked of any other. */
actual fun platformOwn(value: Any): Boolean = value is Map<*, *> || value is Iterable<*> || value is Array<*>

actual fun jvmDoubleText(value: Double): String = DoubleText.of(value)

actual fun jvmFloatText(value: Float): String = value.toString()

actual fun parseDoubleOrNull(text: String): Double? = DoubleParse.parseOrNull(text)
