package com.xmlcalabash.test

import com.xmlcalabash.XmlCalabashBuilder
import com.xmlcalabash.datamodel.CompileEnvironment
import com.xmlcalabash.datamodel.AtomicExpressionStepInstruction
import com.xmlcalabash.datamodel.Location
import com.xmlcalabash.datamodel.XProcExpression
import com.xmlcalabash.documents.DocumentProperties
import com.xmlcalabash.documents.XProcDocument
import com.xmlcalabash.exceptions.XProcException
import com.xmlcalabash.io.MediaType
import com.xmlcalabash.namespace.Ns
import com.xmlcalabash.runtime.LazyValue
import com.xmlcalabash.runtime.ProcessMatch
import com.xmlcalabash.runtime.ProcessMatchingNodes
import com.xmlcalabash.runtime.RuntimeEnvironment
import com.xmlcalabash.runtime.XProcStepConfiguration
import com.xmlcalabash.runtime.api.Receiver
import com.xmlcalabash.runtime.parameters.RuntimeStepParameters
import com.xmlcalabash.runtime.parameters.ExpressionStepParameters
import com.xmlcalabash.steps.AbstractAtomicStep
import com.xmlcalabash.steps.UnwrapStep
import com.xmlcalabash.steps.WrapStep
import com.xmlcalabash.steps.internal.ExpressionStep
import com.xmlcalabash.util.BufferingReceiver
import net.sf.saxon.s9api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.lang.ref.WeakReference
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.xml.transform.stream.StreamSource

class MatcherLifetimeTest {
    private class Fixture(val wrap: Boolean) {
        val calabash = XmlCalabashBuilder().build()
        private val parser = calabash.newXProcParser()
        val config = XProcStepConfiguration(calabash.saxonConfiguration, parser.builder.stepConfig,
            RuntimeEnvironment("matcher-test", CompileEnvironment("", calabash)))
        val step: AbstractAtomicStep = if (wrap) WrapStep() else UnwrapStep()
        val outputs = mutableListOf<XProcDocument>()
        val marker = QName("urn:test", "marker")
        val params = RuntimeStepParameters(QName("http://www.w3.org/ns/xproc", if (wrap) "wrap" else "unwrap"),
            3.0, "test", Location(URI("https://example.test/pipeline.xpl"), 7, 3), emptyMap(), emptyMap(), emptyMap())
        var onOutput: (XProcDocument) -> Unit = {}

        init {
            config.updateWith(Location(URI("https://example.test/pipeline.xpl"), 7, 3))
            step.setup(config, object : Receiver {
                override fun output(port: String, document: XProcDocument) {
                    assertEquals("result", port)
                    assertNotNull(matcher(), "Matcher must remain available during synchronous output")
                    outputs.add(document) // Deliberately do not read the value here.
                    onOutput(document)
                }
            }, params)
        }

        fun matcher(): ProcessMatch? = if (step is WrapStep) step._matcher else (step as UnwrapStep)._matcher

        fun option(name: QName, value: XdmValue) {
            step.option(name, LazyValue(XProcDocument.ofValue(value, config), config))
        }

        fun prepare(xml: String = "<doc><item>A</item></doc>", pattern: String = "item") {
            step.reset()
            option(Ns.match, XdmAtomicValue(pattern))
            if (wrap) option(Ns.wrapper, XdmAtomicValue(QName("w", "urn:wrapper", "group")))
            val props = DocumentProperties()
            props[marker] = "kept"
            props.setSerialization(XdmMap().put(XdmAtomicValue(QName("indent")), XdmAtomicValue(false)))
            step.input("source", XProcDocument.ofXml(parse(xml), config, MediaType.XML, props))
        }

        fun parse(xml: String): XdmNode {
            val source = StreamSource(StringReader(xml))
            source.systemId = "https://example.test/input.xml"
            return config.processor.newDocumentBuilder().build(source)
        }

        fun assertXml(expected: String, output: XProcDocument = outputs.last()) {
            // Independent, authored expected trees; deep-equal ignores incidental prefixes/attribute order.
            assertTrue(config.typeUtils.xpathDeepEqual(parse(expected), output.value), output.value.toString())
            assertEquals("kept", output.properties.getString(marker))
            assertEquals(URI("https://example.test/input.xml"), output.baseURI)
            assertEquals(MediaType.XML, output.contentType)
            assertTrue(output.properties.has(Ns.serialization))
            val bytes = ByteArrayOutputStream()
            output.serialize(bytes)
            assertTrue(bytes.size() > 0)
        }

        fun assertReleased() = assertNull(matcher(), "Completed invocation must release its matcher")
    }

    @Test
    fun wrapRetainsContentAndPropertiesForDelayedConsumer() {
        val f = Fixture(true)
        f.prepare("""<doc xmlns:t="urn:content" xml:base="https://example.test/book/" xml:lang="de"> <t:item xml:id="i1" href="chapter.xhtml#x">One</t:item> <t:item xml:id="i2">Two</t:item> </doc>""", "*:item")
        f.option(Ns.groupAdjacent, XdmAtomicValue("true()"))
        f.step.run()
        f.assertReleased()
        f.assertXml("""<doc xmlns:t="urn:content" xml:base="https://example.test/book/" xml:lang="de"> <w:group xmlns:w="urn:wrapper"><t:item xml:id="i1" href="chapter.xhtml#x">One</t:item> <t:item xml:id="i2">Two</t:item></w:group> </doc>""")
        val xpath = f.config.newXPathCompiler().compile("string(base-uri(//*[@xml:id='i1']))").load()
        xpath.contextItem = f.outputs.single().value as XdmNode
        assertEquals("https://example.test/book/", xpath.evaluate().toString())
    }

    @Test
    fun unwrapRetainsContentAndPropertiesForDelayedConsumer() {
        val f = Fixture(false)
        f.prepare("""<doc xmlns:t="urn:content" xml:base="https://example.test/book/" xml:lang="de"> <group><t:item xml:id="i1" href="chapter.xhtml#x">One</t:item> <t:item xml:id="i2">Two</t:item></group> </doc>""", "group")
        f.step.run()
        f.assertReleased()
        f.assertXml("""<doc xmlns:t="urn:content" xml:base="https://example.test/book/" xml:lang="de"> <t:item xml:id="i1" href="chapter.xhtml#x">One</t:item> <t:item xml:id="i2">Two</t:item> </doc>""")
    }

    @Test
    fun wrapDocumentAndNonElementNodes() {
        val f = Fixture(true)
        f.prepare("<doc>A<!--B--><?pi C?></doc>", "/")
        f.step.run()
        f.assertReleased()
        f.assertXml("""<w:group xmlns:w="urn:wrapper"><doc>A<!--B--><?pi C?></doc></w:group>""")
        f.prepare("<doc>A<!--B--><?pi C?></doc>", "text() | comment() | processing-instruction()")
        f.step.run()
        f.assertReleased()
        f.assertXml("""<doc><w:group xmlns:w="urn:wrapper">A</w:group><w:group xmlns:w="urn:wrapper"><!--B--></w:group><w:group xmlns:w="urn:wrapper"><?pi C?></w:group></doc>""")
    }

    @ParameterizedTest
    @ValueSource(strings = ["text", " ", ""])
    fun unwrapTextWhitespaceAndEmpty(text: String) {
        val f = Fixture(false)
        f.prepare("<doc>$text</doc>", "doc")
        f.step.run()
        f.assertReleased()
        val output = f.outputs.single()
        assertEquals(text, (output.value as XdmNode).stringValue)
        assertEquals(if (text.isEmpty()) MediaType.XML else MediaType.TEXT, output.contentType)
        assertEquals(text.isEmpty(), output.properties.has(Ns.serialization))
        assertEquals("kept", output.properties.getString(f.marker))
        assertEquals(URI("https://example.test/input.xml"), output.baseURI)
        val bytes = ByteArrayOutputStream()
        output.serialize(bytes)
        if (text.isNotEmpty()) assertEquals(text, bytes.toString("UTF-8"))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun callbackAndPatternFailuresReleaseThenReuse(wrap: Boolean) {
        val f = Fixture(wrap)
        val patterns = if (wrap) listOf("@*") else listOf("@*", "text()", "comment()", "processing-instruction()")
        for (match in patterns) {
            f.prepare("<doc bad='value'>text<!--comment--><?pi data?></doc>", match)
            val callback = assertThrows(XProcException::class.java) { f.step.run() }
            assertEquals(QName("http://www.w3.org/ns/xproc-error", "XC0023"), callback.error.code)
            assertNull(callback.cause)
            assertEquals("https://example.test/pipeline.xpl", callback.error.errorLocation.baseUri.toString())
            assertEquals(7, callback.error.errorLocation.lineNumber)
            f.assertReleased()
            assertTrue(f.outputs.isEmpty())
        }

        f.prepare(pattern = "[")
        val pattern = assertThrows(SaxonApiException::class.java) { f.step.run() }
        assertEquals(QName("http://www.w3.org/2005/xqt-errors", "XTSE0340"), pattern.errorCode)
        assertNotNull(pattern.cause)
        f.assertReleased()
        assertTrue(f.outputs.isEmpty())
        assertReuse(f)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun outputExceptionsAndErrorsAreUnchangedAndReleaseThenReuse(wrap: Boolean) {
        val f = Fixture(wrap)
        val cause = IllegalArgumentException("original cause")
        for (failure in listOf(RuntimeException("receiver failed", cause), AssertionError("receiver error", cause))) {
            f.prepare()
            f.onOutput = { throw failure }
            assertSame(failure, assertThrows(Throwable::class.java) { f.step.run() })
            assertSame(cause, failure.cause)
            f.assertReleased()
        }
        f.onOutput = {}
        assertReuse(f)
    }

    private fun assertReuse(f: Fixture) {
        for (text in listOf("A", "B", "A")) {
            f.prepare("<doc><item>$text</item></doc>")
            f.step.run()
            f.assertReleased()
            f.assertXml(if (f.wrap) """<doc><w:group xmlns:w="urn:wrapper"><item>$text</item></w:group></doc>"""
                else "<doc>$text</doc>")
        }
        // Even earlier outputs remain valid after reset and subsequent invocations.
        assertTrue(f.outputs.first().value.toString().contains("A"))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun cancellationKeepsMatcherUntilExecutingThreadUnwinds(wrap: Boolean) {
        val f = Fixture(wrap)
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = InterruptedException("owned cancellation")
        val thrown = AtomicReference<Throwable>()
        f.prepare()
        f.onOutput = {
            entered.countDown()
            try {
                release.await()
            } catch (_: InterruptedException) {
                interrupted.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
                throw failure
            }
        }
        val worker = Thread {
            try { f.step.run() } catch (ex: Throwable) { thrown.set(ex) }
        }
        worker.start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val active = f.matcher()
            assertNotNull(active)
            f.step.abort()
            worker.interrupt()
            assertTrue(interrupted.await(10, TimeUnit.SECONDS))
            assertSame(active, f.matcher(), "Signalling cancellation cannot clear an active callback's matcher")
        } finally {
            release.countDown()
            worker.join(10000)
        }
        assertFalse(worker.isAlive, "Executing thread must actually terminate before cleanup is asserted")
        assertSame(failure, thrown.get())
        f.assertReleased()
        f.onOutput = {}
        assertReuse(f)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun cleanupDoesNotClearAReplacementMatcher(wrap: Boolean) {
        val f = Fixture(wrap)
        f.prepare()
        val replacement = ProcessMatch(f.config, f.step as ProcessMatchingNodes, emptyMap())
        f.onOutput = {
            if (f.step is WrapStep) f.step._matcher = replacement else (f.step as UnwrapStep)._matcher = replacement
        }
        f.step.run()
        assertSame(replacement, f.matcher())
    }

    @Test
    fun distinctInstancesCanOutputConcurrently() {
        val fixtures = listOf(Fixture(true), Fixture(false))
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val workers = fixtures.map { f ->
            f.prepare()
            f.onOutput = { entered.countDown(); assertTrue(release.await(10, TimeUnit.SECONDS)) }
            Thread { try { f.step.run() } catch (ex: Throwable) { failure.set(ex) } }.also { it.start() }
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertNotSame(fixtures[0].matcher(), fixtures[1].matcher())
        } finally {
            release.countDown()
            workers.forEach { it.join(10000) }
        }
        assertTrue(workers.none { it.isAlive })
        assertNull(failure.get())
        fixtures.forEach { it.assertReleased(); assertReuse(it) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun matcherCanBeCollectedWhileStepInputAndDelayedOutputStayAlive(wrap: Boolean) {
        val f = Fixture(wrap)
        f.prepare()
        lateinit var weak: WeakReference<ProcessMatch>
        f.onOutput = { weak = WeakReference(f.matcher()!!) }
        f.step.run()
        f.assertReleased() // Deterministic primary oracle, independent of GC scheduling.
        val control = ProcessMatch(f.config, f.step as ProcessMatchingNodes, emptyMap())
        val held = WeakReference(control)
        for (attempt in 1..40) {
            if (weak.get() == null) break
            System.gc()
            Thread.sleep(25)
        }
        assertNull(weak.get(), "Completed matcher should be collectible with the step and documents held")
        assertSame(control, held.get(), "Strongly held control must remain reachable")
        assertEquals(1, f.step.queues["source"]!!.size)
        f.assertXml(if (wrap) """<doc><w:group xmlns:w="urn:wrapper"><item>A</item></w:group></doc>""" else "<doc>A</doc>")
    }

    @Test
    fun expressionOutputKeepsPropertiesAndDefersErrorsUntilConsumption() {
        val f = Fixture(true)
        f.prepare()
        f.step.run()
        val input = f.outputs.single()
        val builder = f.calabash.newPipelineBuilder()
        val location = Location(URI("https://example.test/lazy.xpl"), 17, 5)
        val config = f.config.copy()
        config.updateWith(location)
        for (select in listOf(".", "error(QName('urn:test', 'LATE'), string(.))")) {
            val expression = XProcExpression.variableInitializer(config, QName("delayed"), select)
            val instruction = AtomicExpressionStepInstruction(builder.newDeclareStep(), QName("delayed"), expression)
            val params = ExpressionStepParameters("delayed", 3.0, location, emptyMap(), emptyMap(), emptyMap(), instruction)
            val producer = ExpressionStep(params)
            val receiver = BufferingReceiver()
            producer.setup(config, receiver, params)
            producer.input("source", input)
            producer.run() // The receiver stores the lazy document without evaluating it.
            val delayed = receiver.outputs["result"]!!.single()
            if (select == ".") {
                assertTrue(config.typeUtils.xpathDeepEqual(input.value, delayed.value))
                assertEquals(input.properties.asMap(), delayed.properties.asMap())
            } else {
                val error = assertThrows(SaxonApiException::class.java) { delayed.value }
                assertEquals(QName("urn:test", "LATE"), error.errorCode)
                assertEquals("https://example.test/lazy.xpl", error.systemId)
                // Saxon reports the line within this single-line XPath expression.
                assertEquals(1, error.lineNumber)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun lazyBindingsThroughChooseAndRepeatedForEachOrViewport(viewport: Boolean) {
        val f = Fixture(true)
        val loop = if (viewport) "viewport match='item'" else "for-each"
        val close = if (viewport) "viewport" else "for-each"
        val pipelineXml = """
            <p:declare-step xmlns:p="http://www.w3.org/ns/xproc" xmlns:t="urn:test" version="3.0">
              <p:input port="source" sequence="true"/>
              <p:output port="result" sequence="true"/>
              <p:option name="unused" select="error(QName('urn:test','UNUSED'), string(.))"/>
              <p:$loop>
                <p:wrap match="/" wrapper="group"/>
                <p:variable name="delayed" select="."/>
                <p:choose>
                  <p:when test="exists(${'$'}delayed/*)">
                    <p:unwrap match="group"/>
                    <p:identity><p:with-input select="${'$'}delayed"/></p:identity>
                  </p:when>
                  <p:otherwise><p:error code="t:WRONG-BRANCH"/></p:otherwise>
                </p:choose>
              </p:$close>
            </p:declare-step>
        """.trimIndent()
        val pipeline = f.calabash.newXProcParser().parse(f.parse(pipelineXml)).runtime().executable()
        val receiver = BufferingReceiver()
        pipeline.receiver = receiver
        val inputs = if (viewport) listOf("<doc><item>A</item><item>B</item></doc>")
            else listOf("<item>A</item>", "<item>B</item>")
        for (xml in inputs) {
            val props = DocumentProperties()
            props[f.marker] = "kept"
            pipeline.input("source", XProcDocument.ofXml(f.parse(xml), pipeline.config, MediaType.XML, props))
        }
        pipeline.run()
        val expected = if (viewport) listOf("<doc><group><item>A</item></group><group><item>B</item></group></doc>")
            else listOf("<group><item>A</item></group>", "<group><item>B</item></group>")
        val outputs = receiver.outputs["result"]!!
        assertEquals(expected.size, outputs.size)
        for ((xml, output) in expected.zip(outputs)) {
            assertTrue(f.config.typeUtils.xpathDeepEqual(f.parse(xml), output.value), output.value.toString())
            assertEquals("kept", output.properties.getString(f.marker))
            assertEquals(URI("https://example.test/input.xml"), output.baseURI)
        }
    }
}
