import com.xmlcalabash.XmlCalabash
import com.xmlcalabash.util.BufferingReceiver
import net.sf.saxon.s9api.XdmNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SmokeTestTemplate {
    @Test
    fun testTemplate() {
        val calabash = XmlCalabash.newInstance()
        val parser = calabash.newXProcParser()
        val decl = parser.parse("src/test/resources/pipe.xpl")

        val exec = decl.getExecutable()
        val receiver = BufferingReceiver()
        exec.receiver = receiver

        exec.run()

        val results = receiver.outputs["result"]!!
        assertEquals(1, results.size)
        val result = results.single().value as XdmNode
        // The four fixture inputs contain two JSON documents, one text and one XML.
        // The stylesheet runs after the service-loaded Kotlin extension step.
        assertEquals("2 JSON, 1 markup, 1 text, 0 binary", result.stringValue)
    }
}
