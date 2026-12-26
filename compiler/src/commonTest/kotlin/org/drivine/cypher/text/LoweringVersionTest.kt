package org.drivine.cypher.text

import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.number.oracleFile
import org.drivine.cypher.store.LowerCopies
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `LowerCopies.LOWERING`, the version of the module's lowering, `drivine_lower`'s on SQLite and the store's `<graph>_lower`'s
 * on Postgres and Oracle, which each SQL store's record of its lowercased copies holds (liberation-data/drivine-cypher-spec#960,
 * #953): it is the digest of the tables and rules it lowers by and of the SQL Postgres and Oracle lower by, on every
 * target, and the one `host.yaml`'s `drivine_lower` case pins.
 */
class LoweringVersionTest {

    @Test
    fun theLoweringsVersionIsTheDigestOfWhatItLowersBy() {
        assertTrue(Regex("[0-9a-f]{16}").matches(LowerCopies.LOWERING), LowerCopies.LOWERING)
        assertEquals(
            CommonUnicode.loweringDigest(), LowerCopies.LOWERING,
            "The lowering's tables or rules changed (gen/unicode-data.sh, or CommonUnicode's LOWERING_RULES), or the SQL Postgres or " +
                "Oracle lowers by (PostgresCasing, OracleCasing): set LowerCopies.LOWERING and host.yaml's drivine_lower version to the " +
                "new digest, and the rows of plans.yaml's readLowerCopies that hold it, so each SQL store's copies lowered by the old " +
                "one are filled in again",
        )
    }

    @Test
    fun hostYamlPinsTheLoweringsVersion() {
        val case = CypherJson.readTree(oracleFile("host.json"))["cases"]!!.toList().single { it["name"]!!.textValue() == "drivine_lower" }
        assertEquals(LowerCopies.LOWERING, case["version"]?.textValue(), "host.yaml's drivine_lower version")
    }
}
