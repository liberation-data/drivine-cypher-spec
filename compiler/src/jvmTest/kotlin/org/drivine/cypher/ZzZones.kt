package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File
import kotlin.test.Test

/** Not committed: runs temporal.yaml's zone cases on SQLite and writes each step's result beside Neo4j's. */
class ZzZones {
    @Test fun run() {
        val spec = ObjectMapper(YAMLFactory()).readTree(File("../temporal.yaml"))
        val json = ObjectMapper()
        val out = StringBuilder()
        var ok = 0; var bad = 0
        for (case in spec["cases"]) {
            if (!case["description"].asText().contains("#255")) continue
            SqliteStore().use { store ->
                out.append("## ").append(case["name"].asText()).append('\n')
                for (step in case["steps"]) {
                    val got = store.run(step["cypher"].asText())
                    val want = step["rows"]?.let { json.writeValueAsString(it) } ?: "error"
                    val same = if (want == "error") got.startsWith("fails") else runCatching { json.readTree(got.replace(Regex("^\\[(.*)\\]$"), "[$1]")) }.getOrNull()?.let { normal(json, it) == normal(json, step["rows"]) } == true
                    if (same) ok++ else bad++
                    out.append(if (same) "OK   " else "DIFF ").append(step["cypher"].asText().replace('\n', ' ').take(140)).append("\n     got:  ").append(got.take(400)).append("\n     want: ").append(want.take(400)).append('\n')
                }
            }
        }
        out.append("\nOK $ok, DIFF $bad\n")
        File(System.getenv("ZZ_OUT") ?: "/tmp/zz.txt").writeText(out.toString())
    }

    private fun normal(json: ObjectMapper, node: com.fasterxml.jackson.databind.JsonNode): String = json.writeValueAsString(json.readTree(json.writeValueAsString(node)))
}
