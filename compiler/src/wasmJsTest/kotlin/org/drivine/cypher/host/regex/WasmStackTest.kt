package org.drivine.cypher.host.regex

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * On Kotlin/Wasm a match that overflows the JavaScript stack, which no Kotlin code catches, fails by name as on Kotlin/Native,
 * at the stack the host gives, and the module answers on after it (drivine-cypher-spec#320).
 */
class WasmStackTest {

    @Test
    fun `a group repeated past the stack is refused by name, and the module answers after it`() {
        // Past the 4 MB the tests give Node (build.gradle.kts), as past any stack a host gives.
        val failure = assertFailsWith<StackRoomException> { JavaPatterns.of("(a|b)*").find("ab".repeat(500_000)) }
        assertEquals(true, failure.message!!.startsWith("the regular expression takes more of this thread's stack"))
        assertFailsWith<StackRoomException> { JavaPatterns.of("(a|b)*").count("ab".repeat(500_000)) }
        assertFailsWith<StackRoomException> { JavaPatterns.of("(a|b)*").replaceAll("ab".repeat(500_000), "x") }
        assertEquals("ab", JavaPatterns.of("(a|b)*").find("ab")!![0])
        assertEquals(listOf("aBaB", "B"), JavaPatterns.of("^(aB)+\\z").find("aBaB")!!.let { listOf(it[0], it[1]?.takeLast(1)) })
    }

    @Test
    fun `a group repeated 2,500 times is matched where the stack holds it`() {
        assertEquals(10_000, JavaPatterns.of("^(aB)+\\z").find("aB".repeat(5_000))!![0]!!.length)
    }

    @Test
    fun `a Kotlin failure within the match is thrown as itself`() {
        assertFailsWith<IndexOutOfBoundsException> { JavaPatterns.of("(a)").replaceAll("a", "$2") }
    }
}
