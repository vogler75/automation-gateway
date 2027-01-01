package at.rocworks.gateway.core.graphql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue

/** Checks each line of the text format of Prometheus. */
object PrometheusText {
    private val HELP = Regex("""# HELP ([a-zA-Z_:][a-zA-Z0-9_:]*) (.+)""")
    private val TYPE = Regex("""# TYPE ([a-zA-Z_:][a-zA-Z0-9_:]*) (counter|gauge|summary)""")
    private const val LABEL = """[a-zA-Z_][a-zA-Z0-9_]*="(?:[^"\\\n]|\\\\|\\"|\\n)*""""
    private val SAMPLE = Regex("""([a-zA-Z_:][a-zA-Z0-9_:]*)(\{$LABEL(?:,$LABEL)*})? (\S+)""")

    /** The samples with their labels as they are in the text */
    fun parse(text: String): Map<String, Double> {
        assertTrue(text.endsWith("\n"))
        val samples = LinkedHashMap<String, Double>()
        val types = HashMap<String, String>()
        var help: String? = null
        var current = ""
        text.removeSuffix("\n").split("\n").forEach { line ->
            val helpLine = HELP.matchEntire(line)
            val typeLine = TYPE.matchEntire(line)
            if (helpLine != null) {
                help = helpLine.groupValues[1]
            } else if (typeLine != null) {
                current = typeLine.groupValues[1]
                assertEquals(help, current)
                assertNull(types.put(current, typeLine.groupValues[2])) { "$current is there twice" }
                assertEquals(types[current] == "counter", current.endsWith("_total")) { line }
            } else {
                val sample = SAMPLE.matchEntire(line)
                assertNotNull(sample) { "Invalid line: $line" }
                val (name, labels, value) = sample!!.destructured
                assertTrue(name == current || types[current] == "summary" && name in listOf("${current}_sum", "${current}_count")) { line }
                assertNull(samples.put(name + labels, value.toDouble())) { "$name$labels is there twice" }
            }
        }
        return samples
    }
}
