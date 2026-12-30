package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The fail channel's code (liberation-data/drivine-cypher-spec#1019): its text, its reading out of a store's error, and deferred sites. */
class FailCodeTest {

    @Test
    fun `a failure's text is its code, a bar and its message, and a code of more than one cause chains them`() {
        assertEquals("22G03>22N01|A condition is", FailCode.TYPE_MISMATCH("A condition is").text)
        assertEquals("25N13|x", FailCode.DELETED_ENTITY("x").payload())
        assertEquals("52N37", FailCode.VECTOR_TYPE.gqlStatus)
        assertEquals(listOf("22N38", "22N01"), FailCode.VECTOR_TYPE.causes)
        assertEquals(emptyList(), FailCode.DRIVINE_NOT_HELD.causes)
    }

    @Test
    fun `the code is read out of each store's words around it, and a token that is no code is none`() {
        assertEquals(FailCode.ARGUMENT_TYPE, FailCode.of("ERROR: invalid input syntax for type integer: \"22N38>22N01|head() of a number\""))
        assertEquals(FailCode.MERGE_NULL, FailCode.of("ORA-20000: 22G03>22N31|Cannot merge\nORA-06512: at line 3"))
        assertEquals(FailCode.DRIVINE_NOT_HELD, FailCode.of("DRIVINE_NOT_HELD|A year"))
        assertEquals(FailCode.TYPE_MISMATCH, FailCode.of("ERROR: 22G03>22N01|a: 25N13|b"))
        assertNull(FailCode.of("ERROR: division by zero"))
        assertNull(FailCode.of("ERROR: \"ABCDE|x\""))
        assertNull(FailCode.of("ERROR: 22G03>22N01 without a bar"))
    }

    @Test
    fun `deferred sites are numbered from 1, once each, and their CASE gives the eager failure's text`() {
        val sites = FailureSites()
        assertNull(sites.payloads("k") { "'$it'" })
        val merge = FailCode.MERGE_NULL("Cannot merge")
        assertEquals(1, sites.site(merge))
        assertEquals(2, sites.site(FailCode.DELETE_CONNECTED("A node is deleted")))
        assertEquals(1, sites.site(FailCode.MERGE_NULL("Cannot merge")))
        val case = sites.payloads("cy_bad") { "'${it.replace("'", "''")}'" }!!
        assertEquals("CASE cy_bad WHEN 1 THEN '22G03>22N31|Cannot merge' WHEN 2 THEN 'G1001|A node is deleted' END", case)
        assertContains(case, merge.text)
    }
}
